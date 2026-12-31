package io.horizontalsystems.tronkit.transaction

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import io.horizontalsystems.tronkit.FakeNode
import io.horizontalsystems.tronkit.database.MainDatabase
import io.horizontalsystems.tronkit.database.Storage
import io.horizontalsystems.tronkit.decoration.DecorationManager
import io.horizontalsystems.tronkit.hexStringToByteArray
import io.horizontalsystems.tronkit.models.Address
import io.horizontalsystems.tronkit.models.RawTransactionBroadcastRecord
import io.horizontalsystems.tronkit.models.RpcSource
import io.horizontalsystems.tronkit.models.Transaction
import io.horizontalsystems.tronkit.network.ContractTransactionData
import io.horizontalsystems.tronkit.network.FailoverNodeProvider
import io.horizontalsystems.tronkit.network.INodeApiProvider
import io.horizontalsystems.tronkit.network.NowBlock
import io.horizontalsystems.tronkit.network.RegularTransactionData
import io.horizontalsystems.tronkit.network.TokenInfo
import io.horizontalsystems.tronkit.network.TransactionRet
import io.horizontalsystems.tronkit.network.signedTransaction
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SentTransactionTrackerTest {

    private val first = FakeNode()
    private val second = FakeNode()
    private val bothNodes = listOf(first, second)
    private val nodes = FailoverNodeProvider.nodes(RpcSource(bothNodes.map { RpcSource.Endpoint(it.url) }))
    private val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), MainDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    private val storage = Storage(database)
    private val transactionManager = TransactionManager(
        Address.fromHex(CreatedTransactionVector.OWNER_HEX),
        storage,
        DecorationManager(storage),
        Gson(),
        FailoverNodeProvider(nodes)
    )
    private var phoneTime = 0L
    private val tracker = tracker()

    @After
    fun tearDown() {
        database.close()
        bothNodes.forEach { it.server.shutdown() }
    }

    private fun tracker() = SentTransactionTracker(nodes, storage, transactionManager, { phoneTime })

    // --- accepted, then in a block ---

    @Test
    fun push_lookupsHang_sendsSameBytesToEveryNode() = runBlocking {
        send()
        bothNodes.forEach { node ->
            node.accepts()
            LOOKUPS.forEach { node.answers[it] = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        }

        tracker.push(TX_ID)

        assertEquals(1, first.broadcasts().size)
        assertEquals(first.broadcasts(), second.broadcasts())
        assertTrue(first.broadcasts().single().contains(SIGNED.signature.single()))
        assertEquals(setOf(BROADCAST), bothNodes.flatMap { it.received }.map { it.path }.toSet())
    }

    @Test
    fun followAll_inBlock_stopsWithoutConfirmingUntilHistory() = runBlocking {
        send()
        first.sees(EXPIRATION - 30_000, inBlock = false)
        second.sees(EXPIRATION - 30_000, inBlock = true)

        tracker.followAll()

        assertNoBroadcasts()
        assertNull(record())
        assertPending()

        saveHistory()

        assertTrue(row().confirmed)
        assertFalse(row().isFailed)
        assertEquals(1, storage.getTransactions().size)
    }

    // --- accepted, never in a block ---

    @Test
    fun followAll_notInBlock_repeatsSameBytesUntilExpiryThenFails() = runBlocking {
        send()
        bothNodes.forEach { it.accepts() }

        bothNodesSee(EXPIRATION - 30_000)
        tracker.followAll()
        tracker.followAll()
        assertEquals(2, first.broadcasts().size)
        assertEquals(1, (first.broadcasts() + second.broadcasts()).toSet().size)

        bothNodesSee(EXPIRATION)
        tracker.followAll()
        bothNodesSee(EXPIRATION + 5.minutes.inWholeMilliseconds - 1)
        tracker.followAll()
        assertPending()
        assertNotNull(record())

        bothNodesSee(EXPIRATION + 5.minutes.inWholeMilliseconds)
        tracker.followAll()
        assertFailed()
        assertNull(record())
        assertEquals(2, first.broadcasts().size)
        assertEquals(2, second.broadcasts().size)
        assertTrue(transactionManager.transactionsFlow.value.first.single().transaction.isFailed)
        assertTrue(storage.getPendingTransactions(emptyList()).isEmpty())
        assertEquals(1, storage.getTransactions().size)
    }

    @Test
    fun followAll_repeatRefused_keepsFollowing() = runBlocking {
        send()
        bothNodesSee(EXPIRATION - 30_000)
        listOf("DUP_TRANSACTION_ERROR", "CONTRACT_VALIDATE_ERROR", "SIGERROR").forEach { code ->
            bothNodes.forEach { it.refuses(code) }
            tracker.followAll()
        }

        assertEquals(3, first.broadcasts().size)
        assertPending()
        assertNotNull(record())
    }

    @Test
    fun followAll_offlineTransferWithoutRow_followedUntilBlock() = runBlocking {
        tracker.track(SIGNED)
        bothNodes.forEach { it.refuses("CONTRACT_VALIDATE_ERROR") }
        bothNodesSee(EXPIRATION - 30_000)

        tracker.followAll()
        assertNotNull(record())

        first.sees(EXPIRATION - 20_000, inBlock = true)
        tracker.followAll()
        assertNull(record())
        assertEquals(1, first.broadcasts().size)
        assertTrue(storage.getTransactions().isEmpty())
    }

    @Test
    fun followAll_offlineTransferExpired_isForgottenAfterMargin() = runBlocking {
        tracker.track(SIGNED)

        bothNodesSee(EXPIRATION + 5.minutes.inWholeMilliseconds - 1)
        tracker.followAll()
        assertNotNull(record())

        bothNodesSee(EXPIRATION + 5.minutes.inWholeMilliseconds)
        tracker.followAll()
        assertNull(record())
        assertNoBroadcasts()
        assertTrue(storage.getTransactions().isEmpty())
    }

    // --- nodes that do not answer or lag ---

    @Test
    fun followAll_oneNodeSilent_failsOnlyAfterHour() = runBlocking {
        send()
        first.sees(EXPIRATION + 1.hours.inWholeMilliseconds - 1, inBlock = false)
        tracker.followAll()
        assertPending()

        first.sees(EXPIRATION + 1.hours.inWholeMilliseconds, inBlock = false)
        tracker.followAll()
        assertFailed()
    }

    // A public node forgets old transactions and answers `{}` for one that is in a block.
    @Test
    fun followAll_oneNodeSilentLongAfterExpiry_isNotFailed() = runBlocking {
        send()
        first.sees(EXPIRATION + 60.days.inWholeMilliseconds, inBlock = false)

        tracker.followAll()

        assertPending()
        assertNotNull(record())
    }

    @Test
    fun followAll_inBlockWithoutHead_isNotFailed() = runBlocking {
        send()
        first.knows(inBlock = true)
        second.sees(EXPIRATION + 2.hours.inWholeMilliseconds, inBlock = false)

        tracker.followAll()

        assertPending()
        assertNull(record())
    }

    @Test
    fun followAll_absentWithoutHead_countsAsSilent() = runBlocking {
        send()
        first.knows(inBlock = false)
        second.sees(EXPIRATION + 5.minutes.inWholeMilliseconds, inBlock = false)

        tracker.followAll()

        assertPending()
        assertNotNull(record())
    }

    @Test
    fun followAll_allNodesSilent_onlyRepeats() = runBlocking {
        send()
        bothNodes.forEach { it.accepts() }
        phoneTime = EXPIRATION + 48.hours.inWholeMilliseconds

        tracker.followAll()

        assertPending()
        assertNotNull(record())
        assertEquals(1, first.broadcasts().size)
    }

    @Test
    fun followAll_oneNodeLags_staysPending() = runBlocking {
        send()
        first.sees(EXPIRATION + 2.hours.inWholeMilliseconds, inBlock = false)
        second.sees(EXPIRATION - 30_000, inBlock = false)

        tracker.followAll()

        assertPending()
        assertNoBroadcasts()
    }

    @Test
    fun followAll_expirySeenBeforeNodeWentSilent_doesNotRepeat() = runBlocking {
        send()
        // The first node answers with its head only, so its lookup is unknown.
        first.head(EXPIRATION)
        second.sees(EXPIRATION - 30_000, inBlock = false)
        tracker.followAll()

        first.answers.clear()
        tracker.followAll()

        assertPending()
        assertNoBroadcasts()
    }

    @Test
    fun followAll_oneNodeHangs_countsAsSilent() = runTest {
        send()
        val hanging = mockk<INodeApiProvider> {
            coEvery { getNowBlock() } coAnswers { awaitCancellation() }
            coEvery { getTransactionInfoById(TX_ID) } coAnswers { awaitCancellation() }
        }
        val answering = mockk<INodeApiProvider> {
            coEvery { getNowBlock() } returnsMany listOf(5.minutes, 1.hours).map { NowBlock(5, "b", EXPIRATION + it.inWholeMilliseconds) }
            coEvery { getTransactionInfoById(TX_ID) } returns null
        }
        val tracker = SentTransactionTracker(listOf(hanging, answering), storage, transactionManager, { phoneTime })

        tracker.followAll()
        assertPending()

        tracker.followAll()
        assertFailed()
    }

    @Test
    fun followAll_alreadyRunning_skipsSecondPass() = runTest {
        send()
        val head = CompletableDeferred<NowBlock>()
        val node = mockk<INodeApiProvider>(relaxed = true) { coEvery { getNowBlock() } coAnswers { head.await() } }
        val tracker = SentTransactionTracker(listOf(node), storage, transactionManager, { phoneTime })

        repeat(2) { launch { tracker.followAll() } }
        runCurrent()
        coVerify(exactly = 1) { node.getNowBlock() }

        head.complete(NowBlock(5, "b", EXPIRATION - 30_000))
    }

    @Test
    fun followAll_oneRecordFails_continuesWithNext() = runBlocking {
        storage.insertRawTransactionBroadcastRecord(
            RawTransactionBroadcastRecord("broken", byteArrayOf(1), EXPIRATION, createdAt = -1, lastAttemptAt = null, retriesCount = 0)
        )
        send()
        bothNodes.forEach { it.accepts() }
        bothNodesSee(EXPIRATION - 30_000)

        tracker.followAll()

        assertEquals(1, first.broadcasts().size)
    }

    // --- history against our own verdict ---

    @Test
    fun history_afterShownAsFailed_confirmsSingleRow() = runBlocking {
        failSent()

        saveHistory()

        assertTrue(row().confirmed)
        assertFalse(row().isFailed)
        assertEquals(1, storage.getTransactions().size)
    }

    @Test
    fun tokenHistory_afterShownAsFailed_confirmsSingleRow() = runBlocking {
        failSent()

        saveTokenHistory()

        assertTrue(row().confirmed)
        assertFalse(row().isFailed)
        assertEquals(1, storage.getTransactions().size)
        transactionManager.process(initial = false)
        assertFalse(transactionManager.transactionsFlow.value.first.single().transaction.isFailed)
    }

    @Test
    fun tokenHistory_beforeVerdict_isNotOverwritten() = runBlocking {
        send()
        saveTokenHistory()

        bothNodesSee(EXPIRATION + 5.minutes.inWholeMilliseconds)
        tracker.followAll()

        assertTrue(row().confirmed)
        assertFalse(row().isFailed)
    }

    // --- restart and earlier versions ---

    @Test
    fun followAll_newTrackerOverSameDatabase_continues() = runBlocking {
        send()
        bothNodes.forEach { it.accepts() }
        bothNodesSee(EXPIRATION - 30_000)

        tracker().run {
            adoptOldRows()
            followAll()
        }
        assertEquals(1, first.broadcasts().size)

        bothNodesSee(EXPIRATION + 5.minutes.inWholeMilliseconds)
        tracker().followAll()
        assertFailed()
    }

    @Test
    fun adoptOldRows_pendingRowWithoutBytes_failsAfterDayWithoutSending() = runBlocking {
        transactionManager.handle(CREATED)
        val latestExpiration = CREATED.raw_data.timestamp + 24.hours.inWholeMilliseconds
        repeat(2) { tracker.adoptOldRows() }
        tracker.followAll()
        assertPending()

        bothNodesSee(latestExpiration + 5.minutes.inWholeMilliseconds - 1)
        tracker.followAll()
        assertPending()

        bothNodesSee(latestExpiration + 5.minutes.inWholeMilliseconds)
        tracker.followAll()
        assertFailed()
        assertNull(record())
        assertNoBroadcasts()
    }

    @Test
    fun adoptOldRows_oneNodeSilent_isNotFailed() = runBlocking {
        transactionManager.handle(CREATED)
        tracker.adoptOldRows()

        first.sees(EXPIRATION + 60.days.inWholeMilliseconds, inBlock = false)
        tracker.followAll()

        assertPending()
        assertNotNull(record())
    }

    @Test
    fun adoptOldRows_rowInBlock_leavesItToHistory() = runBlocking {
        transactionManager.handle(CREATED)
        tracker.adoptOldRows()
        bothNodes.forEach { it.sees(EXPIRATION + 48.hours.inWholeMilliseconds, inBlock = true) }

        tracker.followAll()

        assertPending()
        assertNull(record())
    }

    @Test
    fun adoptOldRows_rowWithTokenEvent_confirmsIt() = runBlocking {
        saveTokenHistory()
        storage.saveTransactions(listOf(row().copy(confirmed = false)))

        tracker.adoptOldRows()

        assertTrue(row().confirmed)
        assertNull(record())
    }

    @Test
    fun adoptOldRows_closedRows_areNotFollowed() = runBlocking {
        failSent()

        tracker.adoptOldRows()

        assertNull(record())
    }

    private fun send() {
        tracker.track(SIGNED)
        transactionManager.handle(CREATED)
    }

    private suspend fun failSent() {
        send()
        bothNodesSee(EXPIRATION + 5.minutes.inWholeMilliseconds)
        tracker.followAll()
        assertFailed()
    }

    private fun saveHistory() = transactionManager.saveTransactionData(
        listOf(
            RegularTransactionData(
                block_timestamp = EXPIRATION - 30_000,
                ret = listOf(TransactionRet("SUCCESS", 0)),
                withdraw_amount = null,
                txID = TX_ID,
                net_usage = 268,
                raw_data_hex = CREATED.raw_data_hex,
                net_fee = 0,
                energy_usage = 0,
                blockNumber = 5,
                energy_fee = 0,
                energy_usage_total = 0,
                raw_data = CREATED.raw_data,
            )
        ),
        confirmed = true
    )

    private fun saveTokenHistory() = transactionManager.saveContractTransactionData(
        listOf(
            ContractTransactionData(
                transaction_id = TX_ID,
                token_info = TokenInfo(symbol = "USDT", address = TOKEN, decimals = 6, name = "Tether USD"),
                block_timestamp = EXPIRATION - 30_000,
                from = Address.fromHex(CreatedTransactionVector.OWNER_HEX).base58,
                to = Address.fromHex(CreatedTransactionVector.RECIPIENT_HEX).base58,
                type = "Transfer",
                value = "1000000",
            )
        ),
        confirmed = true
    )

    private fun row(): Transaction = storage.getTransactions(listOf(TX_ID.hexStringToByteArray())).single()

    private fun record() = storage.rawTransactionBroadcastRecord(TX_ID)

    private fun assertPending() {
        assertFalse(row().confirmed)
        assertFalse(row().isFailed)
    }

    private fun assertFailed() {
        assertFalse(row().confirmed)
        assertTrue(row().isFailed)
    }

    private fun assertNoBroadcasts() = bothNodes.forEach { assertTrue(it.broadcasts().isEmpty()) }

    private fun bothNodesSee(headTime: Long) = bothNodes.forEach { it.sees(headTime, inBlock = false) }

    private fun FakeNode.sees(headTime: Long, inBlock: Boolean) {
        head(headTime)
        knows(inBlock)
    }

    private fun FakeNode.knows(inBlock: Boolean) =
        answer(TRANSACTION_INFO, if (inBlock) """{"id":"$TX_ID","blockNumber":5}""" else "{}")

    private fun FakeNode.head(time: Long) =
        answer(HEAD, """{"blockID":"b","block_header":{"raw_data":{"number":5,"timestamp":$time}}}""")

    private fun FakeNode.accepts() = answer(BROADCAST, """{"result":true,"txid":"$TX_ID"}""")

    private fun FakeNode.refuses(code: String) =
        answer(BROADCAST, """{"result":false,"code":"$code","message":"","txid":"$TX_ID"}""")

    private fun FakeNode.broadcasts() = received.filter { it.path == BROADCAST }.map { it.body }

    private companion object {
        const val BROADCAST = "/wallet/broadcasttransaction"
        const val HEAD = "/wallet/getblock"
        const val TRANSACTION_INFO = "/wallet/gettransactioninfobyid"
        val LOOKUPS = listOf(HEAD, TRANSACTION_INFO, "/wallet/gettransactionbyid")
        const val TOKEN = "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t"
        val CREATED = CreatedTransactionVector.withoutMemo()
        val SIGNED = CREATED.signedTransaction(ByteArray(65) { 1 })
        val TX_ID = SIGNED.txID
        val EXPIRATION = CREATED.raw_data.expiration
    }
}
