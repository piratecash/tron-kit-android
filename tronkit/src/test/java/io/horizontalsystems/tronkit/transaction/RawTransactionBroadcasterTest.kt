package io.horizontalsystems.tronkit.transaction

import io.horizontalsystems.hdwalletkit.Utils
import io.horizontalsystems.tronkit.TronKit.TransactionError
import io.horizontalsystems.tronkit.database.Storage
import io.horizontalsystems.tronkit.hexStringToByteArray
import io.horizontalsystems.tronkit.models.RawTransactionBroadcastRecord
import io.horizontalsystems.tronkit.models.RawTransactionBroadcastStatus
import io.horizontalsystems.tronkit.models.RawTransactionRetryMetadata
import io.horizontalsystems.tronkit.network.INodeApiProvider
import io.horizontalsystems.tronkit.network.NodeResponseError
import io.horizontalsystems.tronkit.network.RawData
import io.horizontalsystems.tronkit.network.SignedTransaction
import io.horizontalsystems.tronkit.toRawHexString
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RawTransactionBroadcasterTest {
    private interface TestNodeApiProvider : INodeApiProvider

    private val nodeApiProvider = mockk<TestNodeApiProvider>()
    private val storage = mockk<Storage>(relaxed = true)
    private var now = NOW
    private val broadcaster = RawTransactionBroadcaster(
        nodeApiProvider = nodeApiProvider,
        storage = storage,
        currentTimeProvider = { now },
        networkTimeoutMs = 1_000
    )

    init {
        coEvery { nodeApiProvider.transactionExists(any()) } returns false
        every { storage.rawTransactionBroadcastRecord(any()) } returns null
    }

    @Test
    fun broadcast_success_leavesRecordWithAndWithoutMetadata() = runTest {
        coEvery { nodeApiProvider.broadcastTransaction(any()) } returns TX_ID

        listOf(RawTransactionRetryMetadata(EXPIRATION), null).forEach { metadata ->
            val result = broadcaster.broadcast(RAW_TRANSACTION, metadata)
            assertEquals(TX_ID, result.txId)
            assertEquals(RawTransactionBroadcastStatus.Submitted, result.status)
        }

        verify(exactly = 2) {
            storage.insertRawTransactionBroadcastRecord(
                match { it.txId == TX_ID && it.expiration == EXPIRATION && it.rawTransaction.contentEquals(RAW_TRANSACTION) }
            )
        }
    }

    @Test
    fun broadcast_storageFailsAfterSuccess_returnsSubmitted() = runTest {
        coEvery { nodeApiProvider.broadcastTransaction(any()) } returns TX_ID
        every { storage.insertRawTransactionBroadcastRecord(any()) } throws IllegalStateException("database")

        assertEquals(RawTransactionBroadcastStatus.Submitted, broadcaster.broadcast(RAW_TRANSACTION, null).status)
    }

    @Test
    fun broadcast_knownSubmitted_returnsAlreadyKnownWithoutQueue() = runTest {
        coEvery { nodeApiProvider.broadcastTransaction(any()) } throws TransactionError.BroadcastFailed(
            code = "DUP_TRANSACTION_ERROR",
            message = "duplicate",
            txId = null
        )

        val result = broadcaster.broadcast(RAW_TRANSACTION, RawTransactionRetryMetadata(EXPIRATION))

        assertEquals(RawTransactionBroadcastStatus.AlreadyKnown, result.status)
        verify(exactly = 0) { storage.insertRawTransactionBroadcastRecord(any()) }
    }

    @Test
    fun broadcast_matchingTxIdError_returnsAlreadyKnownWithoutQueue() = runTest {
        coEvery { nodeApiProvider.broadcastTransaction(any()) } throws TransactionError.BroadcastFailed(
            code = "UNKNOWN_ERROR",
            message = "already known",
            txId = TX_ID
        )

        val result = broadcaster.broadcast(RAW_TRANSACTION, RawTransactionRetryMetadata(EXPIRATION))

        assertEquals(RawTransactionBroadcastStatus.AlreadyKnown, result.status)
        verify(exactly = 0) { storage.insertRawTransactionBroadcastRecord(any()) }
    }

    @Test
    fun broadcast_rejectedWithEchoedTxId_throwsInsteadOfAlreadyKnown() = runTest {
        val refusal = notTaken("CONTRACT_VALIDATE_ERROR")
        coEvery { nodeApiProvider.broadcastTransaction(any()) } throws refusal

        assertSame(refusal, broadcastError(RawTransactionRetryMetadata(EXPIRATION)))
        verify(exactly = 0) { storage.insertRawTransactionBroadcastRecord(any()) }
    }

    @Test
    fun broadcast_busyWithEchoedTxId_queues() = runTest {
        coEvery { nodeApiProvider.broadcastTransaction(any()) } throws notTaken("SERVER_BUSY")

        val result = broadcaster.broadcast(RAW_TRANSACTION, RawTransactionRetryMetadata(EXPIRATION))

        assertEquals(RawTransactionBroadcastStatus.Queued, result.status)
        verify { storage.insertRawTransactionBroadcastRecord(match { it.txId == TX_ID }) }
    }

    @Test
    fun broadcast_busyWithEchoedTxIdWithoutMetadata_throwsWithoutQueue() = runTest {
        val refusal = notTaken("SERVER_BUSY")
        coEvery { nodeApiProvider.broadcastTransaction(any()) } throws refusal

        assertSame(refusal, broadcastError(retryMetadata = null))
        verify(exactly = 0) { storage.insertRawTransactionBroadcastRecord(any()) }
    }

    @Test
    fun broadcast_refusedAfterLostAnswerWithoutMetadata_returnsAlreadyKnown() = runTest {
        coEvery { nodeApiProvider.broadcastTransaction(any()) } throws
            unclear("CONTRACT_VALIDATE_ERROR")

        val result = broadcaster.broadcast(RAW_TRANSACTION, retryMetadata = null)

        assertEquals(RawTransactionBroadcastStatus.AlreadyKnown, result.status)
    }

    @Test
    fun broadcast_nodeError_queues() = runTest {
        coEvery { nodeApiProvider.broadcastTransaction(any()) } throws
            NodeResponseError("broadcastTransaction error: internal server error", NodeResponseError.NODE_ERROR)

        val result = broadcaster.broadcast(RAW_TRANSACTION, RawTransactionRetryMetadata(EXPIRATION))

        assertEquals(RawTransactionBroadcastStatus.Queued, result.status)
    }

    @Test
    fun broadcast_busyAfterLostAnswer_queuesOrReportsKnownWithoutMetadata() = runTest {
        coEvery { nodeApiProvider.broadcastTransaction(any()) } throws unclear("SERVER_BUSY")

        val queued = broadcaster.broadcast(RAW_TRANSACTION, RawTransactionRetryMetadata(EXPIRATION))
        val known = broadcaster.broadcast(RAW_TRANSACTION, retryMetadata = null)

        assertEquals(RawTransactionBroadcastStatus.Queued, queued.status)
        assertEquals(RawTransactionBroadcastStatus.AlreadyKnown, known.status)
    }

    @Test
    fun broadcast_refusedWhileQueued_staysQueued() = runTest {
        every { storage.rawTransactionBroadcastRecord(TX_ID) } returns RECORD
        coEvery { nodeApiProvider.broadcastTransaction(any()) } throws notTaken("CONTRACT_VALIDATE_ERROR")

        val result = broadcaster.broadcast(RAW_TRANSACTION, retryMetadata = null)

        assertEquals(RawTransactionBroadcastStatus.Queued, result.status)
        verify(exactly = 0) { storage.deleteRawTransactionBroadcastRecord(any()) }
    }

    private fun unclear(code: String) =
        TransactionError.BroadcastFailed(code, "refused", TX_ID, certainlyNotTaken = false)

    private fun notTaken(code: String) =
        TransactionError.BroadcastFailed(code, "refused", TX_ID, certainlyNotTaken = true)

    private suspend fun broadcastError(retryMetadata: RawTransactionRetryMetadata?): Throwable? = try {
        broadcaster.broadcast(RAW_TRANSACTION, retryMetadata)
        null
    } catch (error: Throwable) {
        error
    }

    @Test
    fun broadcast_transientWithMetadata_queues() = runTest {
        coEvery { nodeApiProvider.broadcastTransaction(any()) } throws IOException("network")

        val result = broadcaster.broadcast(RAW_TRANSACTION, RawTransactionRetryMetadata(EXPIRATION))

        assertEquals(RawTransactionBroadcastStatus.Queued, result.status)
        verify {
            storage.insertRawTransactionBroadcastRecord(
                match { it.txId == TX_ID && it.expiration == EXPIRATION && it.lastAttemptAt == null && it.retriesCount == 0 }
            )
        }
    }

    @Test
    fun broadcast_transientWithoutMetadata_throwsWithoutQueue() = runTest {
        coEvery { nodeApiProvider.broadcastTransaction(any()) } throws IOException("network")

        val error = try {
            broadcaster.broadcast(RAW_TRANSACTION, null)
            null
        } catch (error: Throwable) {
            error
        }

        assertTrue(error is IOException)
        coVerify(exactly = 1) { nodeApiProvider.transactionExists(TX_ID) }
        verify(exactly = 0) { storage.insertRawTransactionBroadcastRecord(any()) }
    }

    @Test
    fun broadcast_networkErrorButOnChain_returnsAlreadyKnown() = runTest {
        coEvery { nodeApiProvider.broadcastTransaction(any()) } throws IOException("network")
        coEvery { nodeApiProvider.transactionExists(TX_ID) } returns true

        val result = broadcaster.broadcast(RAW_TRANSACTION, null)

        assertEquals(RawTransactionBroadcastStatus.AlreadyKnown, result.status)
        verify(exactly = 0) { storage.insertRawTransactionBroadcastRecord(any()) }
    }

    @Test
    fun broadcast_expired_throwsWithoutQueue() = runTest {
        now = EXPIRATION

        val error = try {
            broadcaster.broadcast(RAW_TRANSACTION, RawTransactionRetryMetadata(EXPIRATION))
            null
        } catch (error: Throwable) {
            error
        }

        assertTrue(error is TransactionError.RawTransactionExpired)
        verify(exactly = 0) { storage.insertRawTransactionBroadcastRecord(any()) }
        coVerify(exactly = 0) { nodeApiProvider.broadcastTransaction(any()) }
    }

    @Test
    fun broadcast_signatureCode_isPermanent() = runTest {
        coEvery { nodeApiProvider.broadcastTransaction(any()) } throws TransactionError.BroadcastFailed(
            code = "SIGERROR",
            message = "bad signature",
            txId = null
        )

        val error = try {
            broadcaster.broadcast(RAW_TRANSACTION, RawTransactionRetryMetadata(EXPIRATION))
            null
        } catch (error: Throwable) {
            error
        }

        assertTrue(error is TransactionError.BroadcastFailed)
        verify(exactly = 0) { storage.insertRawTransactionBroadcastRecord(any()) }
    }

    @Test
    fun broadcast_expirationCode_isPermanent() = runTest {
        coEvery { nodeApiProvider.broadcastTransaction(any()) } throws TransactionError.BroadcastFailed(
            code = "TRANSACTION_EXPIRATION_ERROR",
            message = "expired",
            txId = null
        )

        val error = try {
            broadcaster.broadcast(RAW_TRANSACTION, RawTransactionRetryMetadata(EXPIRATION))
            null
        } catch (error: Throwable) {
            error
        }

        assertTrue(error is TransactionError.BroadcastFailed)
        verify(exactly = 0) { storage.insertRawTransactionBroadcastRecord(any()) }
    }

    @Test
    fun broadcast_serverBusyCode_queues() = runTest {
        coEvery { nodeApiProvider.broadcastTransaction(any()) } throws TransactionError.BroadcastFailed(
            code = "SERVER_BUSY",
            message = "busy",
            txId = null
        )

        val result = broadcaster.broadcast(RAW_TRANSACTION, RawTransactionRetryMetadata(EXPIRATION))

        assertEquals(RawTransactionBroadcastStatus.Queued, result.status)
        verify { storage.insertRawTransactionBroadcastRecord(match { it.txId == TX_ID }) }
    }

    @Test
    fun broadcast_hangingRequest_timesOutQueuesAndAllowsNextAttempt() = runTest {
        coEvery { nodeApiProvider.broadcastTransaction(any()) } coAnswers {
            delay(2_000)
            TX_ID
        }

        val queued = broadcaster.broadcast(RAW_TRANSACTION, RawTransactionRetryMetadata(EXPIRATION))

        assertEquals(RawTransactionBroadcastStatus.Queued, queued.status)
        verify { storage.insertRawTransactionBroadcastRecord(match { it.txId == TX_ID }) }

        coEvery { nodeApiProvider.broadcastTransaction(any()) } returns TX_ID

        val submitted = broadcaster.broadcast(RAW_TRANSACTION, RawTransactionRetryMetadata(EXPIRATION))

        assertEquals(RawTransactionBroadcastStatus.Submitted, submitted.status)
    }

    companion object {
        private const val RAW_DATA_HEX = "0a020001"
        private val TX_ID = Utils.sha256(RAW_DATA_HEX.hexStringToByteArray()).toRawHexString()
        private const val EXPIRATION = 1_700_000_300_000L
        private const val NOW = 1_700_000_000_000L
        private val SIGNATURE = "01".repeat(65)
        private val RAW_TRANSACTION = rawTransaction(TX_ID, RAW_DATA_HEX)
        private val RECORD = RawTransactionBroadcastRecord(
            txId = TX_ID,
            rawTransaction = RAW_TRANSACTION,
            expiration = EXPIRATION,
            createdAt = NOW,
            lastAttemptAt = NOW - 2_000,
            retriesCount = 0
        )

        private fun rawTransaction(txId: String, rawDataHex: String) = RawTransactionUtils.encode(
            SignedTransaction(
                visible = false,
                txID = txId,
                raw_data = RawData(
                    contract = emptyList(),
                    ref_block_bytes = "0000",
                    ref_block_hash = "00000000",
                    expiration = EXPIRATION,
                    timestamp = NOW,
                    fee_limit = null
                ),
                raw_data_hex = rawDataHex,
                signature = listOf(SIGNATURE)
            )
        ).raw
    }
}
