package io.horizontalsystems.tronkit.transaction

import io.horizontalsystems.tronkit.TronKit.TransactionError
import io.horizontalsystems.tronkit.database.Storage
import io.horizontalsystems.tronkit.models.RawTransactionBroadcastResult
import io.horizontalsystems.tronkit.models.RawTransactionBroadcastStatus
import io.horizontalsystems.tronkit.models.RawTransactionRetryMetadata
import io.horizontalsystems.tronkit.network.BroadcastAttempts
import io.horizontalsystems.tronkit.network.INodeApiProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap

class RawTransactionBroadcaster(
    private val nodeApiProvider: INodeApiProvider,
    private val storage: Storage,
    private val currentTimeProvider: () -> Long = { System.currentTimeMillis() },
    private val networkTimeoutMs: Long = DEFAULT_NETWORK_TIMEOUT_MS
) {
    private val inFlightTxIds = ConcurrentHashMap.newKeySet<String>()
    private val deliveryCheck = DeliveryCheck(nodeApiProvider)

    suspend fun broadcast(
        rawTransaction: ByteArray,
        retryMetadata: RawTransactionRetryMetadata?
    ): RawTransactionBroadcastResult {
        val decoded = RawTransactionUtils.decode(rawTransaction)
        validateRetryMetadata(decoded, retryMetadata)

        if (!inFlightTxIds.add(decoded.txId)) {
            return RawTransactionBroadcastResult(decoded.txId, RawTransactionBroadcastStatus.Queued)
        }

        return try {
            broadcastDecoded(rawTransaction, decoded, retryMetadata)
        } finally {
            inFlightTxIds.remove(decoded.txId)
        }
    }

    private suspend fun broadcastDecoded(
        rawTransaction: ByteArray,
        decoded: DecodedRawTransaction,
        retryMetadata: RawTransactionRetryMetadata?
    ): RawTransactionBroadcastResult {
        val now = currentTimeProvider()
        if (now >= decoded.expiration) throw TransactionError.RawTransactionExpired(decoded.txId, decoded.expiration)

        return try {
            send(decoded)
            logFailure { storage.rememberRawTransaction(decoded.txId, rawTransaction, decoded.expiration, now) }
            RawTransactionBroadcastResult(decoded.txId, RawTransactionBroadcastStatus.Submitted)
        } catch (error: TimeoutCancellationException) {
            handleBroadcastError(error, decoded, rawTransaction, retryMetadata, now)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            handleBroadcastError(error, decoded, rawTransaction, retryMetadata, now)
        }
    }

    private suspend fun handleBroadcastError(
        error: Throwable,
        decoded: DecodedRawTransaction,
        rawTransaction: ByteArray,
        retryMetadata: RawTransactionRetryMetadata?,
        now: Long
    ): RawTransactionBroadcastResult {
        if (error.isKnownSubmitted(decoded.txId, canRetry = retryMetadata != null) ||
            deliveryCheck.isDelivered(error, decoded.txId)
        ) {
            return RawTransactionBroadcastResult(decoded.txId, RawTransactionBroadcastStatus.AlreadyKnown)
        }

        // Still sent by the queue, and an earlier attempt may have reached a node: not a final refusal.
        if (storage.rawTransactionBroadcastRecord(decoded.txId) != null) {
            return RawTransactionBroadcastResult(decoded.txId, RawTransactionBroadcastStatus.Queued)
        }

        if (error.isPermanent() || retryMetadata == null) throw error

        storage.rememberRawTransaction(decoded.txId, rawTransaction, decoded.expiration, now)

        return RawTransactionBroadcastResult(decoded.txId, RawTransactionBroadcastStatus.Queued)
    }

    private suspend fun send(decoded: DecodedRawTransaction) {
        val rpcTxId = withTimeout(networkTimeoutMs) {
            nodeApiProvider.broadcastTransaction(decoded.signedTransaction)
        }

        if (rpcTxId.isNotBlank() && !rpcTxId.equals(decoded.txId, ignoreCase = true)) {
            throw TransactionError.InvalidRawTransaction("Broadcast response txid does not match raw transaction")
        }
    }

    private fun validateRetryMetadata(
        decoded: DecodedRawTransaction,
        retryMetadata: RawTransactionRetryMetadata?
    ) {
        if (retryMetadata != null && retryMetadata.expiration != decoded.expiration) {
            throw TransactionError.InvalidRawTransaction("Retry metadata expiration does not match raw transaction")
        }
    }

    // java-tron echoes the txid in refusals too, so the echo alone does not mean delivery.
    // With an unclear outcome it is only a reason to repeat the same bytes, when that is possible.
    private fun Throwable.isKnownSubmitted(txId: String, canRetry: Boolean): Boolean {
        if (this !is TransactionError.BroadcastFailed) return false
        if (code == DeliveryCheck.CODE_DUP_TRANSACTION) return true
        val notTaken = certainlyNotTaken || canRetry && !isPermanent() && code in BroadcastAttempts.NOT_TAKEN_CODES
        return !notTaken && this.txId?.equals(txId, ignoreCase = true) == true
    }

    private fun Throwable.isPermanent(): Boolean {
        return this is TransactionError.InvalidRawTransaction ||
                this is TransactionError.RawTransactionExpired ||
                this is TransactionError.BroadcastFailed && code in PERMANENT_CODES
    }

    companion object {
        private const val DEFAULT_NETWORK_TIMEOUT_MS = 30_000L

        private val PERMANENT_CODES = setOf(
            "TRANSACTION_EXPIRATION_ERROR",
            "SIGERROR",
            "CONTRACT_VALIDATE_ERROR"
        )
    }
}
