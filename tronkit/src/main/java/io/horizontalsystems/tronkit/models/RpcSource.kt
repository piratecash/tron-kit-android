package io.horizontalsystems.tronkit.models

import io.horizontalsystems.tronkit.network.Network
import java.net.URL

/** Nodes tried in order; each endpoint carries its own credentials, so no node receives another's keys. */
class RpcSource(val endpoints: List<Endpoint>) {

    data class Endpoint(val url: URL, val apiKeys: List<String> = emptyList(), val auth: String? = null) {
        constructor(url: String, apiKeys: List<String> = emptyList(), auth: String? = null) :
            this(URL(url), apiKeys, auth)
    }

    /** Every url shares the same [apiKeys] and [auth]. */
    constructor(urls: List<URL>, apiKeys: List<String> = emptyList(), auth: String? = null) :
        this(urls.map { Endpoint(it, apiKeys, auth) })

    init {
        require(endpoints.isNotEmpty()) { "RpcSource requires at least one URL" }
    }

    val urls: List<URL>
        get() = endpoints.map { it.url }

    companion object {
        fun tronGrid(network: Network, apiKeys: List<String>): RpcSource =
            RpcSource(listOf(network.tronGridUrl), apiKeys)

        fun tronGrid(network: Network, apiKey: String?): RpcSource =
            RpcSource(listOf(network.tronGridUrl), listOfNotNull(apiKey))
    }
}
