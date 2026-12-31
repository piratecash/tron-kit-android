package io.horizontalsystems.tronkit.network

import com.google.gson.JsonParser
import io.horizontalsystems.tronkit.CountingEventListenerFactory
import io.horizontalsystems.tronkit.TronKit.TransactionError
import io.horizontalsystems.tronkit.rpc.BlockNumberJsonRpc
import io.horizontalsystems.tronkit.transaction.CreatedTransactionVector
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.math.BigInteger

class TronGridProviderTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun createProvider(
        apiKeys: List<String> = listOf("testKey"),
        auth: String? = null
    ): TronGridProvider =
        TronGridProvider(server.url("/").toUrl(), apiKeys, auth)

    private fun enqueueJson(body: String) {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(body)
        )
    }

    // --- JSON-RPC ---

    @Test
    fun fetch_blockNumber_returnsBlockHeight() = runBlocking {
        val provider = createProvider()

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"jsonrpc":"2.0","id":1,"result":"0x1234"}""")
        )

        val blockNumber = provider.fetch(BlockNumberJsonRpc())

        // 0x1234 == 4660
        assertEquals(4660L, blockNumber)
    }

    // --- fetchAccount ---

    @Test
    fun fetchAccount_validResponse_returnsBalance() = runBlocking {
        val provider = createProvider()

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"balance": 1000000}""")
        )

        val account = provider.fetchAccount("someAddress")

        assertEquals(BigInteger.valueOf(1_000_000), account?.balance)
    }

    @Test
    fun fetchAccount_emptyResponse_returnsNull() = runBlocking {
        val provider = createProvider()

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{}""")
        )

        val account = provider.fetchAccount("someAddress")

        assertNull(account)
    }

    @Test
    fun fetchAccount_errorResponse_throwsInsteadOfNotActivated() = runBlocking {
        enqueueJson("""{"Error": "class java.lang.NullPointerException : null"}""")

        val error = nodeError { createProvider().fetchAccount("someAddress") }

        assertEquals("getAccount error: class java.lang.NullPointerException : null", error.message)
        assertTrue(error.isNodeState)
    }

    // --- triggerConstantContract ---

    @Test
    fun triggerConstantContract_ret482Failed_throwsExecutionError() = assertConstantCallFails("""{"ret":"FAILED"}""")

    @Test
    fun triggerConstantContract_ret483FailedAndRevert_throwsExecutionError() =
        assertConstantCallFails("""{"ret":"FAILED","contractRet":"REVERT"}""")

    @Test
    fun triggerConstantContract_onlyContractRetRevert_throwsExecutionError() =
        assertConstantCallFails("""{"contractRet":"REVERT"}""")

    @Test
    fun triggerConstantContract_emptyRet_returnsEnergy() = runBlocking {
        enqueueJson(constantCall("{}"))

        assertEquals(541L, createProvider().triggerConstantContract("41aa", "41bb", "transfer(address,uint256)", "00"))
    }

    private fun assertConstantCallFails(ret: String) = runBlocking {
        enqueueJson(constantCall(ret))

        val error = nodeError {
            createProvider().triggerConstantContract("41aa", "41bb", "transfer(address,uint256)", "00")
        }

        assertEquals("CONTRACT_EXE_ERROR", error.code)
        assertTrue(error.message.orEmpty().endsWith("REVERT opcode executed"))
    }

    private fun constantCall(ret: String): String {
        val message = "REVERT opcode executed".toByteArray().joinToString("") { "%02x".format(it) }
        return """{"result":{"result":true,"message":"$message"},"energy_used":541,"transaction":{"ret":[$ret]}}"""
    }

    // --- broadcast outcome ---

    @Test
    fun broadcastTransaction_onlyPostRefusedForTheTransaction_isRejected() = runBlocking {
        listOf(
            "SIGERROR", "CONTRACT_VALIDATE_ERROR", "CONTRACT_EXE_ERROR",
            "BANDWITH_ERROR", "TOO_BIG_TRANSACTION_ERROR", "TRANSACTION_EXPIRATION_ERROR",
        ).forEach { code ->
            enqueueJson(refusal(code))
            assertTrue(code, broadcastError(createProvider()).isRejected)
        }
    }

    @Test
    fun broadcastTransaction_nodeMayHoldTransaction_isNotCertainlyNotTaken() = runBlocking {
        listOf("NOT_ENOUGH_EFFECTIVE_CONNECTION", "OTHER_ERROR", "SOMETHING_NEW").forEach { code ->
            enqueueJson(refusal(code))
            assertFalse(code, broadcastError(createProvider()).certainlyNotTaken)
        }
    }

    @Test
    fun broadcastTransaction_rateLimitedThenRefusedWithAnotherKey_isRejected() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "60"))
        enqueueJson(refusal("CONTRACT_VALIDATE_ERROR"))

        assertTrue(broadcastError(createProvider(apiKeys = listOf("first", "second"))).isRejected)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun broadcastTransaction_okHttpResendsAfterLostAnswer_isNotRejected() = runBlocking {
        val provider = createProvider()
        enqueueJson("""{"balance": 1}""")
        provider.fetchAccount("someAddress")
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        enqueueJson(refusal("CONTRACT_VALIDATE_ERROR"))

        val error = broadcastError(provider)

        assertEquals(3, server.requestCount)
        assertEquals("CONTRACT_VALIDATE_ERROR", error.code)
        assertFalse(error.certainlyNotTaken)
    }

    private fun refusal(code: String) = """{"result":false,"code":"$code","message":"","txid":"abc"}"""

    private suspend fun broadcastError(provider: TronGridProvider): TransactionError.BroadcastFailed = try {
        provider.broadcastTransaction(SIGNED_TRANSACTION)
        throw AssertionError("expected BroadcastFailed")
    } catch (error: TransactionError.BroadcastFailed) {
        error
    }

    private suspend fun nodeError(request: suspend () -> Unit): NodeResponseError = try {
        request()
        throw AssertionError("expected NodeResponseError")
    } catch (error: NodeResponseError) {
        error
    }

    @Test
    fun fetchAccount_addressWithoutBalance_returnsZeroBalance() = runBlocking {
        enqueueJson("""{"address": "41ce7ba9c4618bc93f00c6673f73042fc0a33f1b62"}""")

        val account = createProvider().fetchAccount("someAddress")

        assertEquals(BigInteger.ZERO, account?.balance)
    }

    @Test
    fun fetchAccount_noPermissions_returnsNoPermissions() = runBlocking {
        enqueueJson("""{"address": "41aa", "balance": 5}""")

        val account = createProvider().fetchAccount("someAddress")

        assertEquals(NodeAccountResponse(BigInteger.valueOf(5)), account)
    }

    @Test
    fun fetchAccount_liveShapedPermissions_parsesThem() = runBlocking {
        enqueueJson(
            """
            {
              "address": "41aa",
              "owner_permission": {
                "permission_name": "owner",
                "threshold": 100,
                "keys": [{"address": "41AA", "weight": 1}, {"address": "41bb"}]
              },
              "active_permission": [
                {
                  "type": "Active",
                  "id": 2,
                  "threshold": 2,
                  "operations": "0200",
                  "keys": [{"address": "41cc", "weight": 50}]
                },
                {"type": "Active", "id": 3, "keys": []}
              ],
              "witness_permission": {"threshold": 1, "keys": [{"address": "41dd", "weight": 1}]}
            }
            """
        )

        val account = createProvider().fetchAccount("someAddress")

        val expected = NodeAccountResponse(
            balance = BigInteger.ZERO,
            ownerPermission = NodePermission(
                threshold = 100,
                keys = listOf(NodePermissionKey("41AA", 1), NodePermissionKey("41bb", 0)),
            ),
            activePermissions = listOf(
                NodePermission(2, listOf(NodePermissionKey("41cc", 50)), "0200"),
                NodePermission(0, emptyList()),
            ),
        )
        assertEquals(expected, account)
    }

    @Test
    fun fetchAccount_malformedPermissions_returnsAccountWithoutPermissions() = runBlocking {
        val provider = createProvider()
        listOf(
            """"owner_permission": "broken"""",
            """"owner_permission": {"threshold": "abc", "keys": []}""",
            """"owner_permission": {"threshold": 1, "keys": "broken"}""",
            """"owner_permission": {"threshold": 1, "keys": [{"weight": 1}]}""",
            """"owner_permission": {"threshold": 1, "keys": [{"address": "41aa", "weight": "abc"}]}""",
            """"owner_permission": {"threshold": 1, "keys": []}, "active_permission": {}""",
            """"owner_permission": {"threshold": 1, "keys": []}, "active_permission": ["broken"]""",
        ).forEach { permissions ->
            enqueueJson("""{"address": "41aa", "balance": 7, $permissions}""")

            assertEquals(permissions, NodeAccountResponse(BigInteger.valueOf(7)), provider.fetchAccount("someAddress"))
        }
    }

    // --- fetchAccountInfo ---

    @Test
    fun fetchAccountInfo_validResponse_returnsAccountInfo() = runBlocking {
        val provider = createProvider()

        val json = """
            {
              "data": [{
                "account_resource": {
                  "energy_usage": 0,
                  "latest_consume_time_for_energy": 0,
                  "energy_window_size": 0
                },
                "address": "TAddr",
                "create_time": 1609459200000,
                "latest_opration_time": 1609459200000,
                "balance": 5000000,
                "trc20": [
                  {"TContractA": "100"},
                  {"TContractB": "200"}
                ]
              }]
            }
        """.trimIndent()

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(json)
        )

        val accountInfo = provider.fetchAccountInfo("TAddr")

        assertEquals(BigInteger.valueOf(5_000_000), accountInfo.balance)
        assertEquals(2, accountInfo.trc20Balances.size)
        assertEquals("TContractA", accountInfo.trc20Balances[0].contractAddress)
        assertEquals(BigInteger.valueOf(100), accountInfo.trc20Balances[0].balance)
        assertEquals("TContractB", accountInfo.trc20Balances[1].contractAddress)
        assertEquals(BigInteger.valueOf(200), accountInfo.trc20Balances[1].balance)
    }

    @Test
    fun fetchAccountInfo_emptyData_throwsFailedToFetch() = runBlocking {
        val provider = createProvider()

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"data":[]}""")
        )

        try {
            provider.fetchAccountInfo("TAddr")
            fail("Expected FailedToFetchAccountInfo")
        } catch (e: IHistoryProvider.RequestError) {
            assertTrue(e is IHistoryProvider.RequestError.FailedToFetchAccountInfo)
        }
    }

    // --- broadcastTransaction ---

    @Test
    fun broadcastTransaction_failure_throwsTypedError() = runBlocking {
        val provider = createProvider()

        val createdTransaction = CreatedTransaction(
            visible = false,
            txID = "abc123",
            raw_data = RawData(
                contract = emptyList(),
                ref_block_bytes = "0000",
                ref_block_hash = "00000000",
                expiration = 0,
                timestamp = 0,
                fee_limit = null
            ),
            raw_data_hex = "00",
            Error = null
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"result":false,"code":"SIGERROR","message":"7369676e6174757265206572726f72"}""")
        )

        try {
            provider.broadcastTransaction(createdTransaction, byteArrayOf(0x01, 0x02))
            fail("Expected BroadcastFailed")
        } catch (e: TransactionError.BroadcastFailed) {
            assertEquals("SIGERROR", e.code)
            assertEquals("signature error", e.message)
        }
    }

    @Test
    fun broadcastTransaction_transactionWithMemo_sendsMemoInRawData() = runBlocking {
        enqueueJson("""{"result":true}""")

        createProvider().broadcastTransaction(CreatedTransactionVector.withMemo(), byteArrayOf(0x01, 0x02))

        val rawData = JsonParser.parseString(server.takeRequest().body.readUtf8()).asJsonObject.getAsJsonObject("raw_data")
        assertEquals(CreatedTransactionVector.MEMO_HEX, rawData.get("data").asString)
    }

    @Test
    fun transactionExists_emptyObject_returnsFalse() = runBlocking {
        val provider = createProvider()

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{}""")
        )

        assertEquals(false, provider.transactionExists("abc123"))
    }

    @Test
    fun transactionExists_matchingTxId_returnsTrue() = runBlocking {
        val provider = createProvider()

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"txID":"abc123"}""")
        )

        assertTrue(provider.transactionExists("ABC123"))
    }

    // --- Rate limiting / key rotation ---

    @Test
    fun rateLimit_429_rotatesKeyAndRetries() = runBlocking {
        val provider = createProvider(apiKeys = listOf("keyA", "keyB"))

        // First request returns 429 with Retry-After
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .addHeader("Retry-After", "5")
        )
        // Second request succeeds
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"balance": 999}""")
        )

        val account = provider.fetchAccount("someAddr")

        assertEquals(BigInteger.valueOf(999), account?.balance)

        val firstRequest = server.takeRequest()
        val secondRequest = server.takeRequest()

        val firstKey = firstRequest.getHeader("TRON-PRO-API-KEY")
        val secondKey = secondRequest.getHeader("TRON-PRO-API-KEY")

        assertNotEquals(
            "Second request should use a different API key after 429",
            firstKey,
            secondKey
        )
    }

    // --- Empty API keys ---

    @Test
    fun emptyApiKeys_noApiKeyHeader() = runBlocking {
        val provider = createProvider(apiKeys = emptyList())

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"balance": 42}""")
        )

        provider.fetchAccount("someAddr")

        val request = server.takeRequest()
        assertNull(
            "No TRON-PRO-API-KEY header expected when apiKeys is empty",
            request.getHeader("TRON-PRO-API-KEY")
        )
    }

    @Test
    fun eventListenerFactory_whenProvided_isInvokedForRequest() = runBlocking {
        val factory = CountingEventListenerFactory()
        val provider = TronGridProvider(server.url("/").toUrl(), listOf("testKey"), null, factory)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"jsonrpc":"2.0","id":1,"result":"0x1234"}""")
        )

        provider.fetch(BlockNumberJsonRpc())

        assertTrue("EventListener.Factory must be invoked for the request", factory.count.get() > 0)
    }

    private companion object {
        val SIGNED_TRANSACTION = SignedTransaction(
            visible = false,
            txID = "abc",
            raw_data = RawData(emptyList(), "0000", "00000000", 1, 1, null),
            raw_data_hex = "00",
            signature = listOf("00"),
        )
    }

    // --- getTransactionInfoById ---

    @Test
    fun getTransactionInfoById_emptyObject_returnsNull() = runBlocking {
        enqueueJson("{}")

        assertNull(createProvider().getTransactionInfoById("abc"))
    }

    @Test
    fun getTransactionInfoById_objectWithoutBlockNumber_throws() = runBlocking {
        enqueueJson("""{"message":"try again later"}""")

        try {
            createProvider().getTransactionInfoById("abc")
            fail("expected NodeResponseError")
        } catch (error: NodeResponseError) {
            assertTrue(error.isNodeState)
        }
    }
}
