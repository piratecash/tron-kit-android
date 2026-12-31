package io.horizontalsystems.tronkit.sync

import io.horizontalsystems.tronkit.TronKit
import io.horizontalsystems.tronkit.TronKit.SyncState
import io.horizontalsystems.tronkit.account.AccountInfoManager
import io.horizontalsystems.tronkit.database.Storage
import io.horizontalsystems.tronkit.models.AccountInfo
import io.horizontalsystems.tronkit.models.Address
import io.horizontalsystems.tronkit.network.FailoverNodeProvider
import io.horizontalsystems.tronkit.network.IHistoryProvider
import io.horizontalsystems.tronkit.network.INodeApiProvider
import io.horizontalsystems.tronkit.network.IRpcApiProvider
import io.horizontalsystems.tronkit.network.NodeAccountResponse
import io.horizontalsystems.tronkit.network.NodeResponseError
import io.horizontalsystems.tronkit.network.TronGridProvider
import io.horizontalsystems.tronkit.rpc.BlockNumberJsonRpc
import io.horizontalsystems.tronkit.rpc.CallJsonRpc
import io.horizontalsystems.tronkit.transaction.SentTransactionTracker
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.math.BigInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

@OptIn(ExperimentalCoroutinesApi::class)
class SyncerTest {

    private val address = mockk<Address> {
        every { base58 } returns "TTestAddress123456789"
        every { hex } returns "41abcdef1234567890abcdef1234567890abcdef12"
    }
    private val syncTimer = mockk<SyncTimer>(relaxed = true)
    private val rpcApiProvider = mockk<IRpcApiProvider>()
    private val nodeApiProvider = mockk<INodeApiProvider>()
    private val accountInfoManager = mockk<AccountInfoManager>(relaxed = true)
    private val chainParameterManager = mockk<ChainParameterManager>(relaxed = true)
    private val transactionSyncer = mockk<TransactionSyncer>(relaxed = true)
    private val storage = mockk<Storage>(relaxed = true)
    private val sentTransactionTracker = mockk<SentTransactionTracker>(relaxed = true)

    private val testDispatcher = UnconfinedTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    private lateinit var syncer: Syncer

    @Before
    fun setUp() {
        every { storage.getLastBlockHeight() } returns 100L
        every { accountInfoManager.trc20AddressesToSync() } returns emptyList()

        syncer = createSyncer(historyProvider = null)
    }

    private fun createSyncer(
        historyProvider: IHistoryProvider?,
        syncAddress: Address = address,
        nodeApi: INodeApiProvider = nodeApiProvider,
        timeSource: TimeSource = TimeSource.Monotonic,
    ): Syncer {
        val s = Syncer(
            address = syncAddress,
            syncTimer = syncTimer,
            rpcApiProvider = rpcApiProvider,
            nodeApiProvider = nodeApi,
            historyProvider = historyProvider,
            accountInfoManager = accountInfoManager,
            chainParameterManager = chainParameterManager,
            transactionSyncer = transactionSyncer,
            storage = storage,
            sentTransactionTracker = sentTransactionTracker,
            timeSource = timeSource,
        )
        s.start(testScope)
        return s
    }

    /**
     * Simulates what SyncTimer does on connection established:
     * transitions the syncer from NotSynced → Syncing.
     */
    private fun simulateTimerReady(target: Syncer) {
        target.onUpdateSyncTimerState(SyncTimer.State.Ready)
    }

    // --- Test 1: new block height triggers account sync and transaction sync ---

    @Test
    fun sync_newBlockHeight_triggersAccountSyncAndTransactionSync() = testScope.runTest {
        coEvery { rpcApiProvider.fetch(any<BlockNumberJsonRpc>()) } returns 200L
        coEvery { nodeApiProvider.fetchAccount(any()) } returns NodeAccountResponse(BigInteger.TEN)
        simulateTimerReady(syncer)

        syncer.sync()
        advanceUntilIdle()

        val addressSlot = slot<String>()
        coVerify { nodeApiProvider.fetchAccount(capture(addressSlot)) }
        assertEquals(address.hex, addressSlot.captured)

        verify { transactionSyncer.sync() }

        val heightSlot = slot<Long>()
        verify { storage.saveLastBlockHeight(capture(heightSlot)) }
        assertEquals(200L, heightSlot.captured)
    }

    @Test
    fun sync_heightRequestFailsOrIsUnchangedOrBusy_followsSentTransactions() = testScope.runTest {
        coEvery { rpcApiProvider.fetch(any<BlockNumberJsonRpc>()) } throws IOException("network")
        syncer.sync()
        coVerify(exactly = 1) { sentTransactionTracker.followAll() }

        coEvery { rpcApiProvider.fetch(any<BlockNumberJsonRpc>()) } returns 100L
        syncer.sync()
        coVerify(exactly = 2) { sentTransactionTracker.followAll() }

        val height = CompletableDeferred<Long>()
        coEvery { rpcApiProvider.fetch(any<BlockNumberJsonRpc>()) } coAnswers { height.await() }
        repeat(2) { syncer.sync() }
        coVerify(exactly = 4) { sentTransactionTracker.followAll() }
        height.complete(100L)
    }

    // --- Test 2: same block height sets Synced without account/tx sync ---

    @Test
    fun sync_sameBlockHeight_setsSynced() = testScope.runTest {
        coEvery { rpcApiProvider.fetch(any<BlockNumberJsonRpc>()) } returns 100L
        simulateTimerReady(syncer)

        syncer.sync()
        advanceUntilIdle()

        assertTrue(syncer.syncState is SyncState.Synced)
        coVerify(exactly = 0) { nodeApiProvider.fetchAccount(any()) }
        verify(exactly = 0) { transactionSyncer.sync() }
    }

    // --- Test 3: block height RPC error sets NotSynced ---

    @Test
    fun sync_blockHeightError_setsNotSynced() = testScope.runTest {
        val rpcError = RuntimeException("RPC unavailable")
        coEvery { rpcApiProvider.fetch(any<BlockNumberJsonRpc>()) } throws rpcError
        simulateTimerReady(syncer)

        syncer.sync()
        advanceUntilIdle()

        val state = syncer.syncState
        assertTrue("Expected NotSynced but was $state", state is SyncState.NotSynced)
        assertTrue((state as SyncState.NotSynced).error === rpcError)
    }

    // --- Test 4: history provider available, uses history path ---

    @Test
    fun sync_historyProviderAvailable_usesHistoryPath() = testScope.runTest {
        val historyProvider = mockk<IHistoryProvider>()
        val accountInfo = AccountInfo(
            balance = BigInteger.valueOf(5000),
            trc20Balances = emptyList()
        )
        coEvery { historyProvider.fetchAccountInfo(any()) } returns accountInfo
        coEvery { rpcApiProvider.fetch(any<BlockNumberJsonRpc>()) } returns 200L

        val syncerWithHistory = createSyncer(historyProvider)
        simulateTimerReady(syncerWithHistory)

        syncerWithHistory.sync()
        advanceUntilIdle()

        val addressSlot = slot<String>()
        coVerify { historyProvider.fetchAccountInfo(capture(addressSlot)) }
        assertEquals(address.base58, addressSlot.captured)

        coVerify { accountInfoManager.handle(accountInfo) }
        coVerify(exactly = 0) { nodeApiProvider.fetchAccount(any()) }
    }

    // --- Test 5: history provider fails, falls back to RPC ---

    @Test
    fun sync_historyProviderFails_fallsBackToRpc() = testScope.runTest {
        val historyProvider = mockk<IHistoryProvider>()
        coEvery { historyProvider.fetchAccountInfo(any()) } throws RuntimeException("History API down")
        coEvery { rpcApiProvider.fetch(any<BlockNumberJsonRpc>()) } returns 200L
        coEvery { nodeApiProvider.fetchAccount(any()) } returns NodeAccountResponse(BigInteger.valueOf(3000))

        val syncerWithHistory = createSyncer(historyProvider)
        simulateTimerReady(syncerWithHistory)

        syncerWithHistory.sync()
        advanceUntilIdle()

        coVerify { historyProvider.fetchAccountInfo(any()) }

        val addressSlot = slot<String>()
        coVerify { nodeApiProvider.fetchAccount(capture(addressSlot)) }
        assertEquals(address.hex, addressSlot.captured)

        val balanceSlot = slot<BigInteger>()
        coVerify { accountInfoManager.handle(capture(balanceSlot)) }
        assertEquals(BigInteger.valueOf(3000), balanceSlot.captured)
    }

    @Test
    fun sync_historyProviderFailed_usesRpcUntilCooldownEnds() = testScope.runTest {
        val historyProvider = mockk<IHistoryProvider>()
        coEvery { historyProvider.fetchAccountInfo(any()) } throws IOException("timeout")
        coEvery { rpcApiProvider.fetch(any<BlockNumberJsonRpc>()) } returnsMany listOf(200L, 201L, 202L)
        coEvery { nodeApiProvider.fetchAccount(any()) } returns NodeAccountResponse(BigInteger.valueOf(3000))
        val timeSource = TestTimeSource()
        val syncerWithHistory = createSyncer(historyProvider, timeSource = timeSource)
        simulateTimerReady(syncerWithHistory)

        syncerWithHistory.sync()
        advanceUntilIdle()
        timeSource += FailoverNodeProvider.PREFERRED_TTL - 1.seconds
        syncerWithHistory.sync()
        advanceUntilIdle()

        coVerify(exactly = 1) { historyProvider.fetchAccountInfo(any()) }
        coVerify(exactly = 2) { nodeApiProvider.fetchAccount(any()) }

        timeSource += 1.seconds
        syncerWithHistory.sync()
        advanceUntilIdle()

        coVerify(exactly = 2) { historyProvider.fetchAccountInfo(any()) }
    }

    // --- Test 6: no history provider, uses RPC path ---

    @Test
    fun sync_noHistoryProvider_usesRpcPath() = testScope.runTest {
        coEvery { rpcApiProvider.fetch(any<BlockNumberJsonRpc>()) } returns 200L
        coEvery { nodeApiProvider.fetchAccount(any()) } returns NodeAccountResponse(BigInteger.valueOf(7000))
        simulateTimerReady(syncer)

        syncer.sync()
        advanceUntilIdle()

        val addressSlot = slot<String>()
        coVerify { nodeApiProvider.fetchAccount(capture(addressSlot)) }
        assertEquals(address.hex, addressSlot.captured)

        val balanceSlot = slot<BigInteger>()
        coVerify { accountInfoManager.handle(capture(balanceSlot)) }
        assertEquals(BigInteger.valueOf(7000), balanceSlot.captured)

        assertTrue(syncer.syncState is SyncState.Synced)
    }

    // --- Test 7: RPC path, inactive account (fetchAccount returns null) ---

    @Test
    fun sync_rpcPathInactiveAccount_handlesInactive() = testScope.runTest {
        coEvery { rpcApiProvider.fetch(any<BlockNumberJsonRpc>()) } returns 200L
        coEvery { nodeApiProvider.fetchAccount(any()) } returns null
        simulateTimerReady(syncer)

        syncer.sync()
        advanceUntilIdle()

        coVerify { accountInfoManager.handleInactiveAccount() }
        assertTrue(syncer.syncState is SyncState.Synced)
    }

    @Test
    fun sync_rpcPathNodeError_keepsBalanceAndReportsNotSynced() = testScope.runTest {
        coEvery { rpcApiProvider.fetch(any<BlockNumberJsonRpc>()) } returns 200L
        coEvery { nodeApiProvider.fetchAccount(any()) } throws NodeResponseError("getAccount error: internal server error")
        simulateTimerReady(syncer)

        syncer.sync()
        advanceUntilIdle()

        assertTrue(syncer.syncState is SyncState.NotSynced)
        verify(exactly = 0) { accountInfoManager.handleInactiveAccount() }
        verify(exactly = 0) { accountInfoManager.handle(any<BigInteger>()) }
    }

    // --- RPC path, existing account with 0 TRX: real provider, it decides what "no balance" means ---

    @Test
    fun sync_rpcPathZeroBalanceAccount_handlesZeroAndSyncsTrc20() = testScope.runTest {
        // Another test may leave a foreign "BC" provider without Keccak; init replaces it as in production.
        TronKit.init()
        val realAddress = Address.fromHex("41ce7ba9c4618bc93f00c6673f73042fc0a33f1b62")
        val tokenAddress = Address.fromHex("410a38028ed6146aa29c687c052b233131468b6635")
        val tokenBalance = BigInteger.valueOf(42)
        every { accountInfoManager.trc20AddressesToSync() } returns listOf(tokenAddress)
        coEvery { rpcApiProvider.fetch(ofType<BlockNumberJsonRpc>()) } returns 200L
        coEvery { rpcApiProvider.fetch(ofType<CallJsonRpc>()) } returns ByteArray(32).also { it[31] = 42 }

        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/json")
                    .setBody("""{"address": "${realAddress.hex}"}""")
            )
            val provider = TronGridProvider(server.url("/").toUrl(), emptyList())
            val zeroBalanceSyncer = createSyncer(null, realAddress, provider)
            simulateTimerReady(zeroBalanceSyncer)

            zeroBalanceSyncer.sync()
            advanceUntilIdle()

            assertTrue(zeroBalanceSyncer.syncState is SyncState.Synced)
        }

        verify(exactly = 0) { accountInfoManager.handleInactiveAccount() }
        verify { accountInfoManager.handle(BigInteger.ZERO) }
        verify { accountInfoManager.handle(tokenBalance, tokenAddress) }
    }

    // --- Test 8: pause delegates to syncTimer ---

    @Test
    fun pause_delegatesToSyncTimer() {
        syncer.pause()

        verify { syncTimer.pause() }
    }

    // --- Test 9: resume delegates to syncTimer ---

    @Test
    fun resume_delegatesToSyncTimer() {
        syncer.resume()

        verify { syncTimer.resume() }
    }
}
