package io.horizontalsystems.tronkit.network

import io.horizontalsystems.tronkit.TronKit.TransactionError
import io.horizontalsystems.tronkit.models.AccountResources
import io.horizontalsystems.tronkit.models.ContractInfo
import io.horizontalsystems.tronkit.models.RpcSource
import io.horizontalsystems.tronkit.models.TransactionInfo
import io.horizontalsystems.tronkit.rpc.JsonRpc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import okhttp3.EventListener
import java.math.BigInteger
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Sends each request to the node that answered last and moves on to the next node when it fails.
 * After [PREFERRED_TTL] the first node is tried first again.
 */
internal class FailoverNodeProvider(
    private val providers: List<TronGridProvider>,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : IRpcApiProvider, INodeApiProvider {

    private class Preferred(val index: Int, val since: TimeMark)

    // A racy overwrite only changes which node is tried first.
    @Volatile
    private var preferred: Preferred? = null

    init {
        require(providers.isNotEmpty()) { "At least one node is required" }
    }

    override suspend fun <T> fetch(rpc: JsonRpc<T>): T =
        execute { it.fetch(rpc) }

    override suspend fun fetchAccount(address: String): NodeAccountResponse? =
        execute { it.fetchAccount(address) }

    override suspend fun fetchChainParameters(): List<ChainParameterResponse> =
        execute { it.fetchChainParameters() }

    override suspend fun getNowBlock(): NowBlock =
        execute { it.getNowBlock() }

    override suspend fun createTransaction(ownerAddress: String, toAddress: String, amount: BigInteger): CreatedTransaction =
        execute { it.createTransaction(ownerAddress, toAddress, amount) }

    override suspend fun triggerSmartContract(
        ownerAddress: String,
        contractAddress: String,
        functionSelector: String,
        parameter: String,
        callValue: Long,
        feeLimit: Long
    ): CreatedTransaction =
        execute { it.triggerSmartContract(ownerAddress, contractAddress, functionSelector, parameter, callValue, feeLimit) }

    override suspend fun broadcastTransaction(createdTransaction: CreatedTransaction, signature: ByteArray) {
        broadcastTransaction(createdTransaction.signedTransaction(signature))
    }

    override suspend fun broadcastTransaction(signedTransaction: SignedTransaction): String =
        BroadcastAttempts.track { attempts ->
            execute { it.broadcastTransaction(signedTransaction, attempts) }
        }

    // Any node may be the one that took the transaction, so all are asked and one that has it is enough.
    override suspend fun transactionExists(txId: String): Boolean =
        channelFlow {
            providers.forEach { provider ->
                launch { send(hasTransaction(provider, txId)) }
            }
        }.firstOrNull { it } ?: false

    override suspend fun estimateEnergy(
        ownerAddress: String,
        contractAddress: String,
        functionSelector: String,
        parameter: String
    ): Long =
        execute { it.estimateEnergy(ownerAddress, contractAddress, functionSelector, parameter) }

    override suspend fun triggerConstantContract(
        ownerAddress: String,
        contractAddress: String,
        functionSelector: String,
        parameter: String
    ): Long =
        execute { it.triggerConstantContract(ownerAddress, contractAddress, functionSelector, parameter) }

    override suspend fun getAccountResource(address: String): AccountResources =
        execute { it.getAccountResource(address) }

    override suspend fun getContract(contractAddress: String): ContractInfo =
        execute { it.getContract(contractAddress) }

    override suspend fun getTransactionInfoById(txId: String): TransactionInfo? =
        execute { it.getTransactionInfoById(txId) }

    private suspend fun <T> execute(attempt: suspend (TronGridProvider) -> T): T {
        val start = preferredIndex()
        val errors = mutableListOf<Throwable>()

        for (offset in providers.indices) {
            val index = (start + offset) % providers.size
            try {
                return attempt(providers[index]).also { prefer(index, start) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (isAnswer(error)) {
                    prefer(index, start)
                    throw error
                }
                errors.add(error)
            }
        }
        throw mostTelling(errors)
    }

    private fun preferredIndex(): Int =
        preferred?.takeIf { it.since.elapsedNow() < PREFERRED_TTL }?.index ?: 0

    private fun prefer(index: Int, start: Int) {
        if (index != start) {
            preferred = if (index == 0) null else Preferred(index, timeSource.markNow())
        }
    }

    private suspend fun hasTransaction(provider: TronGridProvider, txId: String): Boolean =
        try {
            provider.transactionExists(txId)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            false
        }

    companion object {
        val PREFERRED_TTL = 5.minutes

        // A node that takes the connection and stays silent must not hold a request for a minute.
        private const val NODE_READ_TIMEOUT_MS = 10_000L

        private const val METHOD_NOT_FOUND = -32601

        fun forSource(rpcSource: RpcSource, eventListenerFactory: EventListener.Factory? = null) =
            FailoverNodeProvider(nodes(rpcSource, eventListenerFactory))

        fun nodes(rpcSource: RpcSource, eventListenerFactory: EventListener.Factory? = null): List<TronGridProvider> =
            rpcSource.endpoints.map { endpoint ->
                TronGridProvider(
                    endpoint.url,
                    endpoint.apiKeys,
                    endpoint.auth,
                    eventListenerFactory,
                    readTimeoutMs = NODE_READ_TIMEOUT_MS,
                    waitForRateLimit = false,
                )
            }

        // The chain's answer about the request: every other node would give the same one.
        private fun isAnswer(error: Throwable): Boolean = when (error) {
            is NodeResponseError -> !error.isNodeState && !error.isNodeLimit
            is TransactionError.BroadcastFailed -> !error.isNodeState()
            else -> false
        }

        // A refusal for the call says more than a node's own limit, which still lets FeeProvider fall back;
        // a busy node says least.
        private fun mostTelling(errors: List<Throwable>): Throwable =
            errors.filter { it.isNodeRefusal() }.minByOrNull { it.refusalRank() } ?: errors.last()

        private fun Throwable.refusalRank(): Int = when {
            isNodeState() -> 2
            isNodeLimit() -> 1
            else -> 0
        }

        private fun Throwable.isNodeState(): Boolean = when (this) {
            is NodeResponseError -> isNodeState
            is TransactionError.BroadcastFailed -> NodeResponseError.isNodeStateCode(code)
            else -> false
        }

        private fun Throwable.isNodeRefusal() =
            this is NodeResponseError || this is TransactionError.BroadcastFailed || this is JsonRpc.ResponseError.RpcError

        private fun Throwable.isNodeLimit(): Boolean = when (this) {
            is NodeResponseError -> isNodeLimit
            is JsonRpc.ResponseError.RpcError -> error.code == METHOD_NOT_FOUND || NodeResponseError.isNodeLimitMessage(error.message)
            else -> false
        }
    }
}
