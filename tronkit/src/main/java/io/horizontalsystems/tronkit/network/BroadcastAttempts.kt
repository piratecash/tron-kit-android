package io.horizontalsystems.tronkit.network

import io.horizontalsystems.tronkit.TronKit.TransactionError
import okhttp3.Interceptor
import okhttp3.Response
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * One broadcast call may POST several times: transport retries, key rotation, failover.
 * Counts the POSTs after which a node may still hold the transaction.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class BroadcastAttempts {
    private val unresolved = AtomicInt(0)

    val certainlyNotTaken: Boolean
        get() = unresolved.load() == 0

    fun onPosted() {
        unresolved.incrementAndFetch()
    }

    fun onNotTaken() {
        unresolved.decrementAndFetch()
    }

    /** A network interceptor sees every physical POST, OkHttp's own resends included. */
    object Counter : Interceptor {
        private const val HTTP_TOO_MANY_REQUESTS = 429

        override fun intercept(chain: Interceptor.Chain): Response {
            val attempts = chain.request().tag(BroadcastAttempts::class.java)
            attempts?.onPosted()
            val response = chain.proceed(chain.request())
            if (response.code == HTTP_TOO_MANY_REQUESTS) attempts?.onNotTaken()
            return response
        }
    }

    companion object {
        /** The network refused the transaction itself. */
        val REJECTED_CODES = setOf(
            "SIGERROR",
            "CONTRACT_VALIDATE_ERROR",
            "CONTRACT_EXE_ERROR",
            // java-tron spells it this way
            "BANDWITH_ERROR",
            "TOO_BIG_TRANSACTION_ERROR",
            "TRANSACTION_EXPIRATION_ERROR",
        )

        /** java-tron returns these before it keeps the transaction, unlike NOT_ENOUGH_EFFECTIVE_CONNECTION. */
        val NOT_TAKEN_CODES = REJECTED_CODES + setOf(
            "TAPOS_ERROR",
            "SERVER_BUSY",
            "NO_CONNECTION",
            "BLOCK_UNSOLIDIFIED",
        )

        /** Runs a whole broadcast call and marks its refusal with what is known about all of its POSTs. */
        suspend fun track(broadcast: suspend (BroadcastAttempts) -> String): String {
            val attempts = BroadcastAttempts()
            try {
                return broadcast(attempts)
            } catch (error: TransactionError.BroadcastFailed) {
                throw TransactionError.BroadcastFailed(error.code, error.message, error.txId, attempts.certainlyNotTaken)
            }
        }
    }
}
