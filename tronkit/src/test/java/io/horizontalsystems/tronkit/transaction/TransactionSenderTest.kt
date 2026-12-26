package io.horizontalsystems.tronkit.transaction

import io.horizontalsystems.hdwalletkit.Utils
import io.horizontalsystems.tronkit.TronKit.TransactionError
import io.horizontalsystems.tronkit.hexStringToByteArray
import io.horizontalsystems.tronkit.network.CreatedTransaction
import io.horizontalsystems.tronkit.network.INodeApiProvider
import io.horizontalsystems.tronkit.network.RawData
import io.horizontalsystems.tronkit.network.SignedTransaction
import io.horizontalsystems.tronkit.toRawHexString
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class TransactionSenderTest {
    private interface TestNodeApiProvider : INodeApiProvider

    private val nodeApiProvider = mockk<TestNodeApiProvider>()
    private val signer = mockk<Signer>()
    private val transactionSender = TransactionSender(nodeApiProvider)

    @Test
    fun signedRawTransaction_validTransaction_doesNotBroadcast() = runTest {
        every { signer.sign(CREATED_TRANSACTION) } returns SIGNATURE

        val signedRawTransaction = transactionSender.signedRawTransaction(CREATED_TRANSACTION, signer)

        assertEquals(TX_ID, signedRawTransaction.txId)
        assertEquals(EXPIRATION, signedRawTransaction.expiration)
        coVerify(exactly = 0) { nodeApiProvider.broadcastTransaction(any<SignedTransaction>()) }
    }

    @Test
    fun signedRawTransaction_trc20PreservesFeeLimit() = runTest {
        val createdTransaction = createdTransaction(feeLimit = FEE_LIMIT)
        every { signer.sign(createdTransaction) } returns SIGNATURE

        val signedRawTransaction = transactionSender.signedRawTransaction(createdTransaction, signer)
        val decoded = RawTransactionUtils.decode(signedRawTransaction.raw)

        assertEquals(FEE_LIMIT, decoded.signedTransaction.raw_data.fee_limit)
    }

    @Test
    fun broadcastTransaction_validTransaction_usesSignedTransaction() = runTest {
        val signedTransactionSlot = slot<SignedTransaction>()

        every { signer.sign(CREATED_TRANSACTION) } returns SIGNATURE
        coEvery { nodeApiProvider.broadcastTransaction(capture(signedTransactionSlot)) } returns TX_ID

        val txId = transactionSender.broadcastTransaction(CREATED_TRANSACTION, signer)

        assertEquals(TX_ID, txId)
        assertEquals(listOf(SIGNATURE.toRawHexString()), signedTransactionSlot.captured.signature)
        assertEquals(CREATED_TRANSACTION.raw_data_hex, signedTransactionSlot.captured.raw_data_hex)
    }

    @Test
    fun broadcastTransaction_duplicateError_returnsTxId() = runTest {
        every { signer.sign(CREATED_TRANSACTION) } returns SIGNATURE
        coEvery { nodeApiProvider.broadcastTransaction(any<SignedTransaction>()) } throws
            TransactionError.BroadcastFailed("DUP_TRANSACTION_ERROR", "duplicate", null)

        assertEquals(TX_ID, transactionSender.broadcastTransaction(CREATED_TRANSACTION, signer))
        coVerify(exactly = 0) { nodeApiProvider.transactionExists(any()) }
    }

    @Test
    fun broadcastTransaction_failedButOnChain_returnsTxId() = runTest {
        every { signer.sign(CREATED_TRANSACTION) } returns SIGNATURE
        coEvery { nodeApiProvider.broadcastTransaction(any<SignedTransaction>()) } throws IOException("network")
        coEvery { nodeApiProvider.transactionExists(TX_ID) } returns true

        assertEquals(TX_ID, transactionSender.broadcastTransaction(CREATED_TRANSACTION, signer))
    }

    @Test
    fun broadcastTransaction_failedFoundOnThirdLookup_returnsTxId() = runTest {
        every { signer.sign(CREATED_TRANSACTION) } returns SIGNATURE
        coEvery { nodeApiProvider.broadcastTransaction(any<SignedTransaction>()) } throws IOException("network")
        coEvery { nodeApiProvider.transactionExists(TX_ID) } returnsMany listOf(false, false, true)

        assertEquals(TX_ID, transactionSender.broadcastTransaction(CREATED_TRANSACTION, signer))
        coVerify(exactly = 3) { nodeApiProvider.transactionExists(TX_ID) }
    }

    @Test
    fun broadcastTransaction_failedNeverOnChain_throwsUnconfirmedAfterLookupWindow() = runTest {
        val originalError = IOException("network")
        val createdTransaction = CREATED_TRANSACTION.copy(txID = TX_ID.uppercase())
        every { signer.sign(createdTransaction) } returns SIGNATURE
        coEvery { nodeApiProvider.broadcastTransaction(any<SignedTransaction>()) } throws originalError
        coEvery { nodeApiProvider.transactionExists(any()) } returns false

        val error = broadcastError(createdTransaction) as TransactionError.BroadcastUnconfirmed

        assertEquals(TX_ID.lowercase(), error.txId)
        assertSame(originalError, error.cause)
        assertEquals(15_000L, testScheduler.currentTime)
    }

    @Test
    fun broadcastTransaction_nodeRefusedNotOnChain_throwsUnconfirmedWithRefusal() = runTest {
        val refusal = TransactionError.BroadcastFailed("CONTRACT_VALIDATE_ERROR", "balance is not sufficient", null)
        every { signer.sign(CREATED_TRANSACTION) } returns SIGNATURE
        coEvery { nodeApiProvider.broadcastTransaction(any<SignedTransaction>()) } throws refusal
        coEvery { nodeApiProvider.transactionExists(TX_ID) } returns false

        val error = broadcastError() as TransactionError.BroadcastUnconfirmed

        assertSame(refusal, error.cause)
    }

    @Test
    fun broadcastTransaction_rejectedNotOnChain_throwsRefusalAfterLookupWindow() = runTest {
        every { signer.sign(CREATED_TRANSACTION) } returns SIGNATURE
        coEvery { nodeApiProvider.broadcastTransaction(any<SignedTransaction>()) } throws REJECTION
        coEvery { nodeApiProvider.transactionExists(TX_ID) } returns false

        assertSame(REJECTION, broadcastError())
        assertEquals(15_000L, testScheduler.currentTime)
    }

    @Test
    fun broadcastTransaction_rejectedButOnChain_returnsTxId() = runTest {
        every { signer.sign(CREATED_TRANSACTION) } returns SIGNATURE
        coEvery { nodeApiProvider.broadcastTransaction(any<SignedTransaction>()) } throws REJECTION
        coEvery { nodeApiProvider.transactionExists(TX_ID) } returns true

        assertEquals(TX_ID, transactionSender.broadcastTransaction(CREATED_TRANSACTION, signer))
    }

    @Test
    fun broadcastTransaction_busyNodesNotOnChain_throwsUnconfirmed() = runTest {
        every { signer.sign(CREATED_TRANSACTION) } returns SIGNATURE
        coEvery { nodeApiProvider.broadcastTransaction(any<SignedTransaction>()) } throws
            TransactionError.BroadcastFailed("SERVER_BUSY", "busy", TX_ID, certainlyNotTaken = true)
        coEvery { nodeApiProvider.transactionExists(TX_ID) } returns false

        assertTrue(broadcastError() is TransactionError.BroadcastUnconfirmed)
    }

    @Test
    fun broadcastTransaction_lookupAlwaysFails_throwsUnconfirmed() = runTest {
        every { signer.sign(CREATED_TRANSACTION) } returns SIGNATURE
        coEvery { nodeApiProvider.broadcastTransaction(any<SignedTransaction>()) } throws IOException("network")
        coEvery { nodeApiProvider.transactionExists(TX_ID) } throws IOException("lookup")

        assertTrue(broadcastError() is TransactionError.BroadcastUnconfirmed)
    }

    @Test
    fun broadcastTransaction_onChainCheckHangs_throwsUnconfirmed() = runTest {
        every { signer.sign(CREATED_TRANSACTION) } returns SIGNATURE
        coEvery { nodeApiProvider.broadcastTransaction(any<SignedTransaction>()) } throws IOException("network")
        coEvery { nodeApiProvider.transactionExists(TX_ID) } coAnswers { awaitCancellation() }

        assertTrue(broadcastError() is TransactionError.BroadcastUnconfirmed)
    }

    @Test
    fun broadcastTransaction_signerFails_throwsSignerErrorWithoutBroadcast() = runTest {
        val signerError = IllegalStateException("device")
        every { signer.sign(CREATED_TRANSACTION) } throws signerError

        assertSame(signerError, broadcastError())
        coVerify(exactly = 0) { nodeApiProvider.broadcastTransaction(any<SignedTransaction>()) }
        coVerify(exactly = 0) { nodeApiProvider.transactionExists(any()) }
    }

    private suspend fun broadcastError(createdTransaction: CreatedTransaction = CREATED_TRANSACTION): Throwable? = try {
        transactionSender.broadcastTransaction(createdTransaction, signer)
        null
    } catch (error: Throwable) {
        error
    }

    companion object {
        private const val RAW_DATA_HEX = "0a020001"
        private val TX_ID = Utils.sha256(RAW_DATA_HEX.hexStringToByteArray()).toRawHexString()
        private const val EXPIRATION = 1_700_000_300_000L
        private const val FEE_LIMIT = 10_000_000L
        private val SIGNATURE = ByteArray(65) { 1 }
        private val CREATED_TRANSACTION = createdTransaction(feeLimit = null)
        private val REJECTION = TransactionError.BroadcastFailed(
            "CONTRACT_VALIDATE_ERROR", "balance is not sufficient", TX_ID, certainlyNotTaken = true,
        )

        private fun createdTransaction(feeLimit: Long?) = CreatedTransaction(
            visible = false,
            txID = TX_ID,
            raw_data = RawData(
                contract = emptyList(),
                ref_block_bytes = "0000",
                ref_block_hash = "00000000",
                expiration = EXPIRATION,
                timestamp = 1_700_000_000_000,
                fee_limit = feeLimit
            ),
            raw_data_hex = RAW_DATA_HEX,
            Error = null
        )
    }
}
