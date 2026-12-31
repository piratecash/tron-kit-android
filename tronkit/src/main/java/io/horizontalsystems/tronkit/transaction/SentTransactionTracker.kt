package io.horizontalsystems.tronkit.transaction

import io.horizontalsystems.tronkit.database.Storage
import io.horizontalsystems.tronkit.logWarning
import io.horizontalsystems.tronkit.models.RawTransactionBroadcastRecord
import io.horizontalsystems.tronkit.network.INodeApiProvider
import io.horizontalsystems.tronkit.network.SignedTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * A node's SUCCESS only means that the transaction waits in that node's memory and can still be lost.
 * The tracker repeats the same signed bytes to every node until the transaction is in a block or has expired,
 * and marks it as failed once no block can contain it.
 */
class SentTransactionTracker(
    private val nodes: List<INodeApiProvider>,
    private val storage: Storage,
    private val transactionManager: TransactionManager,
    private val currentTimeProvider: () -> Long = { System.currentTimeMillis() },
    private val networkTimeoutMs: Long = DEFAULT_NETWORK_TIMEOUT_MS,
) {
    private class NodeView(val headTime: Long?, val inBlock: Boolean?)

    private val running = AtomicBoolean(false)

    // Written only inside followAll(), which never runs twice at once.
    @Volatile
    private var latestHeadTime = 0L

    fun track(signedTransaction: SignedTransaction) {
        val encoded = RawTransactionUtils.encode(signedTransaction)
        storage.rememberRawTransaction(encoded.txId, encoded.raw, encoded.expiration, now = currentTimeProvider())
    }

    /** Rows left pending by earlier versions: their bytes are lost, so they are only watched until they can be closed. */
    suspend fun adoptOldRows() = logFailure {
        storage.confirmTransactionsWithTrc20Events()
        storage.getPendingTransactions(tags = emptyList()).forEach {
            storage.rememberRawTransaction(
                txId = it.hashString,
                rawTransaction = ByteArray(0),
                expiration = it.timestamp + MAX_LIFETIME_MS,
                now = currentTimeProvider()
            )
        }
    }

    suspend fun push(txId: String) = logFailure {
        storage.rawTransactionBroadcastRecord(txId)?.let { push(it) }
    }

    suspend fun followAll() {
        if (!running.compareAndSet(false, true)) return

        try {
            logFailure {
                storage.rawTransactionBroadcastRecords().forEach { logFailure { follow(it) } }
            }
        } finally {
            running.set(false)
        }
    }

    private suspend fun follow(record: RawTransactionBroadcastRecord) {
        val views = askNodes { view(it, record.txId) }
        latestHeadTime = maxOf(latestHeadTime, views.maxOf { it.headTime ?: 0 })

        when {
            views.any { it.inBlock == true } -> storage.deleteRawTransactionBroadcastRecord(record.txId)
            isDropped(record, views) -> {
                transactionManager.markDropped(record.txId)
                storage.deleteRawTransactionBroadcastRecord(record.txId)
            }
            latestHeadTime < record.expiration -> push(record)
        }
    }

    /** The margins cover a server that is behind the head it reported; a silent node may know more than the others. */
    private fun isDropped(record: RawTransactionBroadcastRecord, views: List<NodeView>): Boolean {
        val absentAfterExpiry = views.filter { it.inBlock == false }.mapNotNull { it.headTime?.minus(record.expiration) }
        // A public node forgets old transactions, so without the others its answer counts only for a while.
        val conclusive = if (absentAfterExpiry.size == nodes.size) {
            ALL_NODES_MARGIN_MS..Long.MAX_VALUE
        } else {
            SOME_NODES_MARGIN_MS..SOME_NODES_MEMORY_MS
        }
        return absentAfterExpiry.isNotEmpty() && absentAfterExpiry.all { it in conclusive }
    }

    // Asked together: the answers are at most a timeout apart, which the margins cover.
    private suspend fun view(node: INodeApiProvider, txId: String): NodeView = coroutineScope {
        val headTime = async { answerOrNull { node.getNowBlock().timestamp } }
        val inBlock = async { answerOrNull { node.getTransactionInfoById(txId) != null } }
        NodeView(headTime.await(), inBlock.await())
    }

    // The answers prove nothing: a node refuses a transaction it already has or has already applied.
    private suspend fun push(record: RawTransactionBroadcastRecord) {
        if (record.rawTransaction.isEmpty()) return
        val signedTransaction = RawTransactionUtils.decode(record.rawTransaction).signedTransaction
        askNodes { node -> answerOrNull { node.broadcastTransaction(signedTransaction) } }
        storage.updateRawTransactionBroadcastRecord(record.retried(currentTimeProvider()))
    }

    private suspend fun <T> askNodes(request: suspend (INodeApiProvider) -> T): List<T> = coroutineScope {
        nodes.map { node -> async { request(node) } }.awaitAll()
    }

    private suspend fun <T> answerOrNull(request: suspend () -> T): T? =
        try {
            withTimeoutOrNull(networkTimeoutMs) { request() }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            null
        }

    companion object {
        private const val DEFAULT_NETWORK_TIMEOUT_MS = 30_000L

        // java-tron refuses a transaction that expires later than this after the head block.
        private val MAX_LIFETIME_MS = 24.hours.inWholeMilliseconds

        private val ALL_NODES_MARGIN_MS = 5.minutes.inWholeMilliseconds
        private val SOME_NODES_MARGIN_MS = 1.hours.inWholeMilliseconds
        private val SOME_NODES_MEMORY_MS = 3.days.inWholeMilliseconds
    }
}

/** Keeps the record that is already there. */
internal fun Storage.rememberRawTransaction(txId: String, rawTransaction: ByteArray, expiration: Long, now: Long) =
    insertRawTransactionBroadcastRecord(
        RawTransactionBroadcastRecord(
            txId = txId,
            rawTransaction = rawTransaction,
            expiration = expiration,
            createdAt = now,
            lastAttemptAt = null,
            retriesCount = 0
        )
    )

/** The transaction is already out: reporting a failure after that as a failed send invites a second transfer. */
internal inline fun logFailure(block: () -> Unit) {
    try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        logWarning("Failed to follow a sent transaction", error)
    }
}
