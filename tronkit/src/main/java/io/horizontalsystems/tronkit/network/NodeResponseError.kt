package io.horizontalsystems.tronkit.network

/** The node answered and refused the request. [code] is the node's result code where it gives one. */
class NodeResponseError(message: String, val code: String? = null) : IllegalStateException(message) {

    /** The refusal is about this node (overloaded, cut off from peers, behind), so another node may accept it. */
    val isNodeState: Boolean
        get() = isNodeStateCode(code)

    /** The node lacks the feature, e.g. PublicNode: "this node does not support estimate energy". */
    val isNodeLimit: Boolean
        get() = isNodeLimitMessage(message)

    internal companion object {
        /** Ours: the node failed to process the request and said so in an `Error` member. */
        const val NODE_ERROR = "NODE_ERROR"

        private const val RATE_LIMITED = "lack of computing resources"
        private const val INTERNAL_ERROR = "internal server error"

        private val nodeStateCodes = setOf(
            NODE_ERROR,
            "SERVER_BUSY",
            "NO_CONNECTION",
            "NOT_ENOUGH_EFFECTIVE_CONNECTION",
            "BLOCK_UNSOLIDIFIED",
            // A lagging node does not know the referenced block yet
            "TAPOS_ERROR",
        )

        fun isNodeStateCode(code: String?) = code in nodeStateCodes

        /** The limiter refuses before the request is processed. java-tron 4.8.2 puts a class name in front. */
        fun isRateLimited(errorText: String) = errorText.contains(RATE_LIMITED, ignoreCase = true)

        fun isNodeFailure(errorText: String) =
            isRateLimited(errorText) || errorText.contains(INTERNAL_ERROR, ignoreCase = true)

        fun isNodeLimitMessage(message: String?) = message?.contains("does not support", ignoreCase = true) == true
    }
}
