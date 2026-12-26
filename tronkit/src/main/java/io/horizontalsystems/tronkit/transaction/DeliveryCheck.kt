package io.horizontalsystems.tronkit.transaction

import io.horizontalsystems.tronkit.TronKit.TransactionError
import io.horizontalsystems.tronkit.network.INodeApiProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A failed broadcast may still have delivered the transaction: an answer lost on the way back,
 * or the failover resending it to a node that already has it. Reporting that as a failure invites a second send.
 */
internal class DeliveryCheck(
    private val nodeApiProvider: INodeApiProvider,
    private val timeout: Duration = 5.seconds,
) {
    suspend fun isDelivered(error: Throwable, txId: String): Boolean =
        error.isDuplicateTransaction() || existsOnChain(txId)

    /** `gettransactionbyid` sees a transaction only once it is in a block, so one look right after a failure misses it. */
    suspend fun awaitOnChain(txId: String): Boolean =
        withTimeoutOrNull(15.seconds) {
            while (!existsOnChain(txId)) delay(1.seconds)
            true
        } == true

    private suspend fun existsOnChain(txId: String): Boolean =
        try {
            withTimeoutOrNull(timeout) { nodeApiProvider.transactionExists(txId) } == true
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            false
        }

    companion object {
        const val CODE_DUP_TRANSACTION = "DUP_TRANSACTION_ERROR"

        fun Throwable.isDuplicateTransaction() =
            this is TransactionError.BroadcastFailed && code == CODE_DUP_TRANSACTION
    }
}
