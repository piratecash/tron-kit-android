package io.horizontalsystems.tronkit

import io.horizontalsystems.hdwalletkit.Utils
import io.horizontalsystems.tronkit.TronKit.TransactionError
import io.horizontalsystems.tronkit.account.AccountInfoManager
import io.horizontalsystems.tronkit.hexStringToByteArray
import io.horizontalsystems.tronkit.models.Address
import io.horizontalsystems.tronkit.models.RawTransactionBroadcastResult
import io.horizontalsystems.tronkit.models.RawTransactionBroadcastStatus
import io.horizontalsystems.tronkit.network.Network
import io.horizontalsystems.tronkit.network.CreatedTransaction
import io.horizontalsystems.tronkit.network.RawData
import io.horizontalsystems.tronkit.network.signedTransaction
import io.horizontalsystems.tronkit.sync.ChainParameterManager
import io.horizontalsystems.tronkit.sync.Syncer
import io.horizontalsystems.tronkit.toRawHexString
import io.horizontalsystems.tronkit.transaction.FeeProvider
import io.horizontalsystems.tronkit.transaction.RawTransactionBroadcaster
import io.horizontalsystems.tronkit.transaction.SentTransactionTracker
import io.horizontalsystems.tronkit.transaction.Signer
import io.horizontalsystems.tronkit.transaction.TransactionManager
import io.horizontalsystems.tronkit.transaction.TransactionSender
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
class TronKitTest {
    private val transactionSender = mockk<TransactionSender> {
        every { signTransaction(CREATED_TRANSACTION, any()) } returns SIGNED_TRANSACTION
    }
    private val sentTransactionTracker = mockk<SentTransactionTracker>(relaxed = true)
    private val rawTransactionBroadcaster = mockk<RawTransactionBroadcaster>()
    private val transactionManager = mockk<TransactionManager>(relaxed = true)
    private val signer = mockk<Signer>()
    private val tronKit = TronKit(
        address = Address.fromHex("410000000000000000000000000000000000000000"),
        network = Network.Mainnet,
        syncer = mockk<Syncer>(relaxed = true),
        transactionSyncer = null,
        accountInfoManager = mockk<AccountInfoManager>(relaxed = true),
        transactionManager = transactionManager,
        transactionSender = transactionSender,
        rawTransactionBroadcaster = rawTransactionBroadcaster,
        sentTransactionTracker = sentTransactionTracker,
        feeProvider = mockk<FeeProvider>(relaxed = true),
        chainParameterManager = mockk<ChainParameterManager>(relaxed = true),
        allowanceManager = mockk<AllowanceManager>(relaxed = true)
    )

    @Test
    fun send_accepted_recordsAndPushesToEveryNode() = runBlocking {
        val pushed = CompletableDeferred<Unit>()
        coEvery { sentTransactionTracker.push(TX_ID) } coAnswers { pushed.complete(Unit) }
        coEvery { transactionSender.broadcastTransaction(SIGNED_TRANSACTION) } returns TX_ID
        tronKit.start()

        assertEquals(TX_ID, tronKit.send(CREATED_TRANSACTION, signer))

        verifyOrder {
            sentTransactionTracker.track(SIGNED_TRANSACTION)
            transactionManager.handle(CREATED_TRANSACTION)
        }
        withTimeout(5.seconds) { pushed.await() }
    }

    @Test
    fun send_unconfirmed_recordsAndRethrows() = runBlocking {
        val pushed = CompletableDeferred<Unit>()
        coEvery { sentTransactionTracker.push(TX_ID) } coAnswers { pushed.complete(Unit) }
        val unconfirmed = TransactionError.BroadcastUnconfirmed(TX_ID, IOException("network"))
        coEvery { transactionSender.broadcastTransaction(SIGNED_TRANSACTION) } throws unconfirmed
        tronKit.start()

        assertSame(unconfirmed, sendError())

        verify { sentTransactionTracker.track(SIGNED_TRANSACTION) }
        verify { transactionManager.handle(CREATED_TRANSACTION) }
        withTimeout(5.seconds) { pushed.await() }
    }

    @Test
    fun send_refused_recordsNothing() = runBlocking {
        val refusal = TransactionError.BroadcastFailed("CONTRACT_VALIDATE_ERROR", "refused", TX_ID, certainlyNotTaken = true)
        coEvery { transactionSender.broadcastTransaction(SIGNED_TRANSACTION) } throws refusal

        assertSame(refusal, sendError())

        verify(exactly = 0) { sentTransactionTracker.track(any()) }
        verify(exactly = 0) { transactionManager.handle(any()) }
    }

    @Test
    fun send_signerFails_throwsWithoutBroadcast() = runBlocking {
        val signerError = IllegalStateException("device")
        every { transactionSender.signTransaction(CREATED_TRANSACTION, signer) } throws signerError

        assertSame(signerError, sendError())

        coVerify(exactly = 0) { transactionSender.broadcastTransaction(any()) }
    }

    @Test
    fun send_storageFailsAfterBroadcast_returnsTxId() = runBlocking {
        coEvery { transactionSender.broadcastTransaction(SIGNED_TRANSACTION) } returns TX_ID
        every { sentTransactionTracker.track(SIGNED_TRANSACTION) } throws TransactionError.InvalidRawTransaction("encoding")
        every { transactionManager.handle(CREATED_TRANSACTION) } throws IllegalStateException("database")

        assertEquals(TX_ID, tronKit.send(CREATED_TRANSACTION, signer))

        verify { sentTransactionTracker.track(SIGNED_TRANSACTION) }
        verify { transactionManager.handle(CREATED_TRANSACTION) }
    }

    @Test
    fun broadcastRawTransaction_submitted_pushesToEveryNode() = runBlocking {
        val pushed = CompletableDeferred<Unit>()
        coEvery { sentTransactionTracker.push(TX_ID) } coAnswers { pushed.complete(Unit) }
        coEvery { rawTransactionBroadcaster.broadcast(any(), any()) } returns
            RawTransactionBroadcastResult(TX_ID, RawTransactionBroadcastStatus.Submitted)
        tronKit.start()

        tronKit.broadcastRawTransaction(byteArrayOf(1))

        withTimeout(5.seconds) { pushed.await() }
    }

    // The syncer is a mock that never calls sync(), as with a connection state that went stale.
    @Test
    fun startAndRefresh_silentSyncer_followSentTransactions() = runBlocking {
        val passes = Channel<Unit>(Channel.UNLIMITED)
        coEvery { sentTransactionTracker.followAll() } coAnswers { passes.send(Unit) }

        tronKit.start()
        withTimeout(5.seconds) { passes.receive() }
        coVerifyOrder {
            sentTransactionTracker.adoptOldRows()
            sentTransactionTracker.followAll()
        }

        tronKit.refresh()
        withTimeout(5.seconds) { passes.receive() }
    }

    private suspend fun sendError(): Throwable? = try {
        tronKit.send(CREATED_TRANSACTION, signer)
        null
    } catch (error: Throwable) {
        error
    }

    @After
    fun tearDown() {
        tronKit.stop()
    }

    companion object {
        private const val RAW_DATA_HEX = "0a020001"
        private val TX_ID = Utils.sha256(RAW_DATA_HEX.hexStringToByteArray()).toRawHexString()
        private val CREATED_TRANSACTION = CreatedTransaction(
            visible = false,
            txID = TX_ID,
            raw_data = RawData(
                contract = emptyList(),
                ref_block_bytes = "0000",
                ref_block_hash = "00000000",
                expiration = 1_700_000_300_000,
                timestamp = 1_700_000_000_000,
                fee_limit = null
            ),
            raw_data_hex = RAW_DATA_HEX,
            Error = null
        )
        private val SIGNED_TRANSACTION = CREATED_TRANSACTION.signedTransaction(ByteArray(65) { 1 })
    }
}
