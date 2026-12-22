package io.horizontalsystems.tronkit.network

import io.horizontalsystems.tronkit.TronKit.TransactionError
import io.horizontalsystems.tronkit.models.Address
import io.horizontalsystems.tronkit.models.RpcSource
import io.horizontalsystems.tronkit.models.TriggerSmartContract
import io.horizontalsystems.tronkit.rpc.BlockNumberJsonRpc
import io.horizontalsystems.tronkit.sync.ChainParameterManager
import io.horizontalsystems.tronkit.transaction.Fee
import io.horizontalsystems.tronkit.transaction.FeeProvider
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.math.BigInteger
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class FailoverNodeProviderTest {

    /** Answers the bodies set per path; any other path gets a 503. */
    private class Node {
        val answers = ConcurrentHashMap<String, MockResponse>()
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    answers[request.path.orEmpty()] ?: MockResponse().setResponseCode(503)
            }
            start()
        }
        val url = server.url("/").toUrl()

        fun answer(path: String, body: String) {
            answers[path] = MockResponse().addHeader("Content-Type", "application/json").setBody(body)
        }

        fun takeRequest(): RecordedRequest =
            server.takeRequest(1, TimeUnit.SECONDS) ?: throw AssertionError("no request")
    }

    private val first = Node()
    private val second = Node()

    @After
    fun tearDown() {
        first.server.shutdown()
        second.server.shutdown()
    }

    private fun provider(
        firstEndpoint: RpcSource.Endpoint = RpcSource.Endpoint(first.url),
        secondEndpoint: RpcSource.Endpoint = RpcSource.Endpoint(second.url),
    ) = FailoverNodeProvider.forSource(RpcSource(listOf(firstEndpoint, secondEndpoint)))

    @Test
    fun fetch_firstEndpointUnreachable_answersFromSecond() = runBlocking {
        val provider = provider()
        first.server.shutdown()
        second.answer(JSON_RPC, BLOCK_NUMBER)

        assertEquals(4660L, provider.fetch(BlockNumberJsonRpc()))
    }

    @Test
    fun fetch_firstEndpointHttp503_answersFromSecond() = runBlocking {
        second.answer(JSON_RPC, BLOCK_NUMBER)

        assertEquals(4660L, provider().fetch(BlockNumberJsonRpc()))
        assertEquals(1, first.server.requestCount)
    }

    @Test
    fun fetchAccount_allEndpointsUnreachable_throwsIOException() = runBlocking {
        val provider = provider()
        first.server.shutdown()
        second.server.shutdown()

        try {
            provider.fetchAccount(OWNER_HEX)
            fail("expected IOException")
        } catch (_: IOException) {
        }
    }

    @Test
    fun fetch_eachEndpoint_sendsOnlyItsOwnApiKeyAndAuth() = runBlocking {
        second.answer(JSON_RPC, BLOCK_NUMBER)
        val provider = provider(
            firstEndpoint = RpcSource.Endpoint(first.url, apiKeys = listOf("first-key")),
            secondEndpoint = RpcSource.Endpoint(second.url, auth = "second-auth"),
        )

        provider.fetch(BlockNumberJsonRpc())

        val toFirst = first.takeRequest()
        val toSecond = second.takeRequest()
        assertEquals("first-key", toFirst.getHeader(API_KEY_HEADER))
        assertNull(toFirst.getHeader("Authorization"))
        assertNull(toSecond.getHeader(API_KEY_HEADER))
        assertEquals("Basic " + Base64.getEncoder().encodeToString("second-auth".toByteArray()), toSecond.getHeader("Authorization"))
    }

    @Test
    fun createTransaction_nodeRefusal_isNotRetriedOnNextEndpoint() = runBlocking {
        first.answer("/wallet/createtransaction", """{"Error":"${"balance is not sufficient".hex()}"}""")
        second.answer("/wallet/createtransaction", """{"txID":"abc"}""")

        try {
            provider().createTransaction(OWNER_HEX, CONTRACT_HEX, BigInteger.ONE)
            fail("expected NodeResponseError")
        } catch (error: NodeResponseError) {
            assertEquals("createTransaction error: balance is not sufficient", error.message)
        }
        assertEquals(0, second.server.requestCount)
    }

    @Test
    fun everyNodeCall_firstAnswersError_answersFromSecond() = runBlocking {
        nodeCalls.forEach { call ->
            second.answer(call.path, call.healthyAnswer)
            NODE_ERRORS.forEach { text ->
                first.answer(call.path, """{"Error":"$text"}""")
                assertEquals(call.path, call.expected, call.request(provider()))
            }
        }
    }

    @Test
    fun everyNodeCall_bothAnswerError_throwsWithNodeText() = runBlocking {
        nodeCalls.forEach { call ->
            NODE_ERRORS.forEach { text ->
                listOf(first, second).forEach { it.answer(call.path, """{"Error":"$text"}""") }
                try {
                    call.request(provider())
                    fail("expected NodeResponseError for ${call.path}")
                } catch (error: NodeResponseError) {
                    assertTrue(call.path, error.isNodeState)
                    assertTrue(call.path, error.message.orEmpty().endsWith(" error: $text"))
                }
            }
        }
    }

    private class NodeCall(
        val path: String,
        val healthyAnswer: String,
        val expected: Any,
        val request: suspend (FailoverNodeProvider) -> Any?,
    )

    private val nodeCalls = listOf(
        NodeCall(JSON_RPC, BLOCK_NUMBER, 4660L) { it.fetch(BlockNumberJsonRpc()) },
        NodeCall("/wallet/getaccount", """{"address":"41aa","balance":7}""", 7L) {
            it.fetchAccount(OWNER_HEX)?.balance?.toLong()
        },
        NodeCall("/wallet/getchainparameters", """{"chainParameter":[{"key":"getEnergyFee","value":100}]}""", 100L) {
            it.fetchChainParameters().single().value
        },
        NodeCall(
            "/wallet/getnowblock",
            """{"blockID":"b","block_header":{"raw_data":{"number":5,"timestamp":6}}}""",
            NowBlock(number = 5, blockId = "b", timestamp = 6),
        ) { it.getNowBlock() },
        NodeCall("/wallet/createtransaction", """{"txID":"abc"}""", "abc") {
            it.createTransaction(OWNER_HEX, CONTRACT_HEX, BigInteger.ONE).txID
        },
        NodeCall("/wallet/triggersmartcontract", """{"result":{"result":true},"transaction":{"txID":"abc"}}""", "abc") {
            it.triggerSmartContract(OWNER_HEX, CONTRACT_HEX, "f()", "", 0, 1).txID
        },
        NodeCall("/wallet/estimateenergy", """{"result":{"result":true},"energy_required":9}""", 9L) {
            it.estimateEnergy(OWNER_HEX, CONTRACT_HEX, "f()", "")
        },
        NodeCall("/wallet/triggerconstantcontract", """{"result":{"result":true},"energy_used":8}""", 8L) {
            it.triggerConstantContract(OWNER_HEX, CONTRACT_HEX, "f()", "")
        },
        NodeCall("/wallet/getaccountresource", """{"freeNetLimit":600}""", 600L) {
            it.getAccountResource(OWNER_HEX).freeBandwidth.available
        },
        NodeCall("/wallet/getcontract", """{"consume_user_resource_percent":30}""", 30L) {
            it.getContract(CONTRACT_HEX).consumeUserResourcePercent
        },
        NodeCall("/wallet/gettransactioninfobyid", """{"blockNumber":3}""", 3L) {
            it.getTransactionInfoById("abc")?.blockNumber
        },
        NodeCall(BROADCAST, """{"result":true,"txid":"abc"}""", "abc") { it.broadcastTransaction(signedTransaction()) },
    )

    // --- what a refusal proves about the whole broadcast call ---

    @Test
    fun broadcast_firstLosesAnswerSecondRefuses_isNotRejected() = runBlocking {
        first.answers[BROADCAST] = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

        assertFalse(errorAfterSecondRefuses().isRejected)
    }

    @Test
    fun broadcast_firstFailsInsideSecondRefuses_isNotRejected() = runBlocking {
        first.answers[BROADCAST] = MockResponse().setResponseCode(503)
        assertFalse("503", errorAfterSecondRefuses().isRejected)

        listOf("""{"Error":"internal server error"}""", refusal("NOT_ENOUGH_EFFECTIVE_CONNECTION")).forEach { body ->
            first.answer(BROADCAST, body)
            assertFalse(body, errorAfterSecondRefuses().isRejected)
        }
    }

    @Test
    fun broadcast_firstNeverTookItSecondRefuses_isRejected() = runBlocking {
        listOf("""{"Error":"lack of computing resources"}""", refusal("SERVER_BUSY")).forEach { body ->
            first.answer(BROADCAST, body)
            assertTrue(body, errorAfterSecondRefuses().isRejected)
        }

        first.server.shutdown()
        assertTrue("unreachable", errorAfterSecondRefuses().isRejected)
    }

    @Test
    fun broadcast_oneOfNodesMayHoldIt_isNotCertainlyNotTakenInAnyOrder() = runBlocking {
        val codes = listOf("SERVER_BUSY", "NOT_ENOUGH_EFFECTIVE_CONNECTION")

        listOf(codes, codes.reversed()).forEach { (firstCode, secondCode) ->
            first.answer(BROADCAST, refusal(firstCode))
            second.answer(BROADCAST, refusal(secondCode))
            assertFalse(firstCode, broadcastError().certainlyNotTaken)
        }
    }

    @Test
    fun broadcast_bothBusy_isCertainlyNotTakenButNotRejected() = runBlocking {
        listOf(first, second).forEach { it.answer(BROADCAST, refusal("SERVER_BUSY")) }

        val error = broadcastError()

        assertTrue(error.certainlyNotTaken)
        assertFalse(error.isRejected)
    }

    private fun refusal(code: String) = """{"result":false,"code":"$code","message":"","txid":"abc"}"""

    private suspend fun errorAfterSecondRefuses(): TransactionError.BroadcastFailed {
        second.answer(BROADCAST, refusal("CONTRACT_VALIDATE_ERROR"))
        return broadcastError().also { assertEquals("CONTRACT_VALIDATE_ERROR", it.code) }
    }

    private suspend fun broadcastError(): TransactionError.BroadcastFailed = try {
        provider().broadcastTransaction(signedTransaction())
        throw AssertionError("expected BroadcastFailed")
    } catch (error: TransactionError.BroadcastFailed) {
        error
    }

    @Test
    fun broadcast_serverBusy_retriedOnNextEndpoint() = assertBroadcastRetriedOnNextEndpoint("SERVER_BUSY")

    @Test
    fun broadcast_taposErrorOnLaggingNode_retriedOnNextEndpoint() = assertBroadcastRetriedOnNextEndpoint("TAPOS_ERROR")

    private fun assertBroadcastRetriedOnNextEndpoint(firstCode: String) = runBlocking {
        first.answer(BROADCAST, """{"result":false,"code":"$firstCode","message":"${"refused".hex()}"}""")
        second.answer(BROADCAST, """{"result":true,"txid":"abc"}""")

        assertEquals("abc", provider().broadcastTransaction(signedTransaction()))
        assertEquals(1, second.server.requestCount)
    }

    @Test
    fun estimateFee_firstUnreachableSecondNoEstimateEnergy_fallsBackToTriggerConstantContract() = runBlocking {
        val provider = provider()
        first.server.shutdown()

        assertEnergyEstimatedBySecondConstantCall(provider)
    }

    @Test
    fun estimateFee_firstServerBusySecondNoEstimateEnergy_fallsBackToTriggerConstantContract() = runBlocking {
        first.answer(ESTIMATE_ENERGY, """{"result":{"code":"SERVER_BUSY","message":"${"busy".hex()}"}}""")

        assertEnergyEstimatedBySecondConstantCall(provider())
    }

    private suspend fun assertEnergyEstimatedBySecondConstantCall(provider: FailoverNodeProvider) {
        second.answer(
            ESTIMATE_ENERGY,
            """{"result":{"code":"CONTRACT_VALIDATE_ERROR","message":"${"this node does not support estimate energy".hex()}"}}"""
        )
        second.answer("/wallet/triggerconstantcontract", """{"result":{"result":true},"energy_used":64300}""")
        val chainParameterManager = mockk<ChainParameterManager> {
            every { energyFee } returns 420L
            every { transactionFee } returns 1_000L
        }

        val fees = FeeProvider(provider, chainParameterManager).estimateFee(triggerSmartContract())

        assertEquals(64_300L, fees.filterIsInstance<Fee.Energy>().single().required)
    }

    @Test
    fun preferredEndpoint_afterFailover_staysUntilTtl_thenFirstAgain() = runBlocking {
        val timeSource = TestTimeSource()
        val provider = FailoverNodeProvider(
            listOf(TronGridProvider(first.url, emptyList()), TronGridProvider(second.url, emptyList())),
            timeSource
        )
        second.answer(JSON_RPC, BLOCK_NUMBER)
        provider.fetch(BlockNumberJsonRpc())
        first.answer(JSON_RPC, BLOCK_NUMBER)

        timeSource += FailoverNodeProvider.PREFERRED_TTL - 1.seconds
        provider.fetch(BlockNumberJsonRpc())
        assertEquals(1, first.server.requestCount)
        assertEquals(2, second.server.requestCount)

        timeSource += 1.minutes
        provider.fetch(BlockNumberJsonRpc())
        assertEquals(2, first.server.requestCount)
        assertEquals(2, second.server.requestCount)
    }

    @Test
    fun transactionExists_oneOfNodesHasIt_true() = runBlocking {
        first.answer(GET_TRANSACTION, "{}")
        second.answer(GET_TRANSACTION, """{"txID":"abc"}""")

        assertTrue(provider().transactionExists("abc"))
    }

    @Test
    fun transactionExists_allFail_false() = runBlocking {
        assertFalse(provider().transactionExists("abc"))
    }

    @Test
    fun fetch_firstEndpointRateLimitedAllKeysBanned_answersFromSecondWithoutWaiting() = runBlocking {
        first.answers[JSON_RPC] = MockResponse().setResponseCode(429).setHeader("Retry-After", "30")
        second.answer(JSON_RPC, BLOCK_NUMBER)
        val provider = provider(firstEndpoint = RpcSource.Endpoint(first.url, apiKeys = listOf("first-key")))

        val startedAt = System.nanoTime()
        provider.fetch(BlockNumberJsonRpc())
        provider.fetch(BlockNumberJsonRpc())
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

        assertTrue("took $elapsedMs ms", elapsedMs < 5_000)
        assertEquals(1, first.server.requestCount)
        assertEquals(2, second.server.requestCount)
    }

    private fun String.hex() = toByteArray().joinToString("") { "%02x".format(it) }

    private fun signedTransaction() = SignedTransaction(
        visible = false,
        txID = "abc",
        raw_data = RawData(emptyList(), "0001", "0002", expiration = 60_000, timestamp = 0, fee_limit = null),
        raw_data_hex = "0a02",
        signature = listOf("00"),
    )

    private fun triggerSmartContract() = TriggerSmartContract(
        data = "a9059cbb00000000",
        ownerAddress = Address.fromHex(OWNER_HEX),
        contractAddress = Address.fromHex(CONTRACT_HEX),
        callValue = BigInteger.ZERO,
        callTokenValue = null,
        tokenId = null,
        functionSelector = "transfer(address,uint256)",
        parameter = "00000000"
    )

    private companion object {
        // java-tron 4.8.3 and 4.8.2 spell the limiter's refusal differently.
        val NODE_ERRORS = listOf(
            "lack of computing resources",
            "class java.lang.IllegalAccessException : lack of computing resources",
            "internal server error",
        )
        const val JSON_RPC = "/jsonrpc"
        const val BROADCAST = "/wallet/broadcasttransaction"
        const val GET_TRANSACTION = "/wallet/gettransactionbyid"
        const val ESTIMATE_ENERGY = "/wallet/estimateenergy"
        const val BLOCK_NUMBER = """{"jsonrpc":"2.0","id":1,"result":"0x1234"}"""
        const val API_KEY_HEADER = "TRON-PRO-API-KEY"
        const val OWNER_HEX = "41ce7ba9c4618bc93f00c6673f73042fc0a33f1b62"
        const val CONTRACT_HEX = "410a38028ed6146aa29c687c052b233131468b6635"
    }
}
