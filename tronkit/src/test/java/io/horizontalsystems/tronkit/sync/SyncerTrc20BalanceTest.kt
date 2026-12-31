package io.horizontalsystems.tronkit.sync

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.horizontalsystems.tronkit.TronKit
import io.horizontalsystems.tronkit.account.AccountInfoManager
import io.horizontalsystems.tronkit.database.MainDatabase
import io.horizontalsystems.tronkit.database.Storage
import io.horizontalsystems.tronkit.models.AccountInfo
import io.horizontalsystems.tronkit.models.Address
import io.horizontalsystems.tronkit.models.Trc20Balance
import io.horizontalsystems.tronkit.network.IHistoryProvider
import io.horizontalsystems.tronkit.network.INodeApiProvider
import io.horizontalsystems.tronkit.network.IRpcApiProvider
import io.horizontalsystems.tronkit.network.NodeAccountResponse
import io.horizontalsystems.tronkit.rpc.BlockNumberJsonRpc
import io.horizontalsystems.tronkit.rpc.CallJsonRpc
import io.horizontalsystems.tronkit.rpc.JsonRpc
import io.horizontalsystems.tronkit.rpc.RpcResponse
import io.mockk.MockKMatcherScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.math.BigInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncerTrc20BalanceTest {

    private val address = Address.fromHex("41ce7ba9c4618bc93f00c6673f73042fc0a33f1b62")
    private val token = Address.fromHex("410a38028ed6146aa29c687c052b233131468b6635")
    private val otherToken = Address.fromHex("41a614f803b6fd780986a42c78ec9c7f77e6ded13c")

    private val rpcApiProvider = mockk<IRpcApiProvider>()
    private val nodeApiProvider = mockk<INodeApiProvider>()
    private val historyProvider = mockk<IHistoryProvider>()
    private val testScope = TestScope(UnconfinedTestDispatcher())

    private lateinit var database: MainDatabase
    private lateinit var storage: Storage
    private lateinit var accountInfoManager: AccountInfoManager

    @Before
    fun setUp() {
        // Another test may leave a foreign "BC" provider without Keccak; init replaces it as in production.
        TronKit.init()
        database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Application>(), MainDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        storage = Storage(database)
        accountInfoManager = AccountInfoManager(storage)

        var blockHeight = 200L
        coEvery { rpcApiProvider.fetch(ofType<BlockNumberJsonRpc>()) } answers { ++blockHeight }
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun sync_inactiveAccountViaHistory_showsTokenBalance() = testScope.runTest {
        coEvery { historyProvider.fetchAccountInfo(address.base58) } throws IHistoryProvider.RequestError.FailedToFetchAccountInfo
        coEvery { rpcApiProvider.fetch(balanceOf(token)) } returns encoded(42)
        val balanceFlow = watch(token)

        createSyncer(historyProvider).syncNow()

        assertShown(42, token, balanceFlow)
        assertFalse(accountInfoManager.accountActive)
        coVerify(exactly = 0) { nodeApiProvider.fetchAccount(any()) }
    }

    @Test
    fun sync_inactiveAccountViaRpc_showsTokenBalance() = testScope.runTest {
        coEvery { nodeApiProvider.fetchAccount(address.hex) } returns null
        coEvery { rpcApiProvider.fetch(balanceOf(token)) } returns encoded(42)
        val balanceFlow = watch(token)

        createSyncer(historyProvider = null).syncNow()

        assertShown(42, token, balanceFlow)
        assertFalse(accountInfoManager.accountActive)
    }

    @Test
    fun sync_historyDownAfterSuccessfulSync_updatesTokenBalance() = testScope.runTest {
        val balanceFlow = watch(token)
        val syncer = createSyncer(historyProvider)
        coEvery { historyProvider.fetchAccountInfo(any()) } returns accountInfo(token to 100)
        syncer.syncNow()
        assertShown(100, token, balanceFlow)

        coEvery { historyProvider.fetchAccountInfo(any()) } throws IOException("history is down")
        coEvery { nodeApiProvider.fetchAccount(any()) } returns NodeAccountResponse(BigInteger.TEN)
        coEvery { rpcApiProvider.fetch(balanceOf(token)) } returns encoded(70)
        syncer.syncNow()

        assertShown(70, token, balanceFlow)
    }

    @Test
    fun sync_watchedTokenInHistoryAnswer_isNotZeroed() = testScope.runTest {
        coEvery { historyProvider.fetchAccountInfo(any()) } returns accountInfo(token to 100)
        val balanceFlow = watch(token)

        createSyncer(historyProvider).syncNow()

        assertShown(100, token, balanceFlow)
    }

    @Test
    fun sync_watchedTokenAbsentFromHistoryAnswer_becomesZero() = testScope.runTest {
        val balanceFlow = watch(token)
        val syncer = createSyncer(historyProvider)
        coEvery { historyProvider.fetchAccountInfo(any()) } returns accountInfo(token to 100)
        syncer.syncNow()

        coEvery { historyProvider.fetchAccountInfo(any()) } returns accountInfo(otherToken to 5)
        syncer.syncNow()

        assertShown(0, token, balanceFlow)
    }

    @Test
    fun getTrc20BalanceFlow_storedBalanceBecomesZero_emitsZero() = testScope.runTest {
        storage.saveTrc20Balance(BigInteger.valueOf(100), token.base58)
        coEvery { nodeApiProvider.fetchAccount(any()) } returns NodeAccountResponse(BigInteger.TEN)
        coEvery { rpcApiProvider.fetch(balanceOf(token)) } returns encoded(0)
        val balanceFlow = watch(token)
        val emitted = mutableListOf<BigInteger>()
        val collector = launch { balanceFlow.toList(emitted) }

        createSyncer(historyProvider = null).syncNow()
        collector.cancel()

        assertEquals(listOf(BigInteger.valueOf(100), BigInteger.ZERO), emitted)
    }

    @Test
    fun getTrc20BalanceFlow_tokenEnabledAfterItLeftHistory_startsFromZero() = testScope.runTest {
        val syncer = createSyncer(historyProvider)
        coEvery { historyProvider.fetchAccountInfo(any()) } returns accountInfo(token to 100)
        syncer.syncNow()
        coEvery { historyProvider.fetchAccountInfo(any()) } returns accountInfo(otherToken to 5)
        syncer.syncNow()

        assertShown(0, token, watch(token))
    }

    @Test
    fun sync_failedBalanceOf_keepsStoredBalanceAndUpdatesOtherTokens() = testScope.runTest {
        coEvery { historyProvider.fetchAccountInfo(any()) } throws IHistoryProvider.RequestError.FailedToFetchAccountInfo
        coEvery { rpcApiProvider.fetch(ofType<CallJsonRpc>()) } returns encoded(42)
        val balanceFlow = watch(token)
        val otherBalanceFlow = watch(otherToken)
        val syncer = createSyncer(historyProvider)
        syncer.syncNow()
        val contractError = JsonRpc.ResponseError.RpcError(RpcResponse.Error(code = -32000, message = "REVERT"))

        // Each token fails in turn, so one of the failures is always polled first.
        coEvery { rpcApiProvider.fetch(balanceOf(token)) } throws contractError
        coEvery { rpcApiProvider.fetch(balanceOf(otherToken)) } returns encoded(7)
        syncer.syncNow()
        assertShown(42, token, balanceFlow)
        assertShown(7, otherToken, otherBalanceFlow)

        coEvery { rpcApiProvider.fetch(balanceOf(token)) } returns encoded(43)
        coEvery { rpcApiProvider.fetch(balanceOf(otherToken)) } throws contractError
        syncer.syncNow()
        assertShown(43, token, balanceFlow)
        assertShown(7, otherToken, otherBalanceFlow)
    }

    @Test
    fun sync_cancelledDuringBalanceOf_usesHistoryAfterRestart() = testScope.runTest {
        coEvery { historyProvider.fetchAccountInfo(any()) } throws IHistoryProvider.RequestError.FailedToFetchAccountInfo
        coEvery { rpcApiProvider.fetch(ofType<CallJsonRpc>()) } coAnswers { awaitCancellation() }
        watch(token)
        val kitScope = CoroutineScope(coroutineContext + Job())
        val syncer = createSyncer(historyProvider, kitScope)
        syncer.syncNow()
        kitScope.cancel()
        advanceUntilIdle()

        coEvery { rpcApiProvider.fetch(ofType<CallJsonRpc>()) } returns encoded(42)
        syncer.start(testScope)
        syncer.syncNow()

        coVerify(exactly = 2) { historyProvider.fetchAccountInfo(address.base58) }
    }

    @Test
    fun sync_cancelledDuringBalanceOf_doesNotReadNextToken() = testScope.runTest {
        coEvery { nodeApiProvider.fetchAccount(any()) } returns NodeAccountResponse(BigInteger.TEN)
        coEvery { rpcApiProvider.fetch(ofType<CallJsonRpc>()) } coAnswers { awaitCancellation() }
        watch(token)
        watch(otherToken)
        val kitScope = CoroutineScope(coroutineContext + Job())

        createSyncer(historyProvider = null, kitScope).syncNow()
        kitScope.cancel()
        advanceUntilIdle()

        coVerify(exactly = 1) { rpcApiProvider.fetch(ofType<CallJsonRpc>()) }
    }

    private fun createSyncer(historyProvider: IHistoryProvider?, scope: CoroutineScope = testScope) = Syncer(
        address = address,
        syncTimer = mockk(relaxed = true),
        rpcApiProvider = rpcApiProvider,
        nodeApiProvider = nodeApiProvider,
        historyProvider = historyProvider,
        accountInfoManager = accountInfoManager,
        chainParameterManager = mockk(relaxed = true),
        transactionSyncer = null,
        storage = storage,
        sentTransactionTracker = mockk(relaxed = true),
    ).also { it.start(scope) }

    private fun Syncer.syncNow() {
        sync()
        testScope.advanceUntilIdle()
    }

    // The flow is taken before the sync, as the screen does, so that it proves the update and not the initial value.
    private fun watch(token: Address): StateFlow<BigInteger> {
        accountInfoManager.watchTrc20(token)
        return accountInfoManager.getTrc20BalanceFlow(token.base58)
    }

    private fun assertShown(expected: Long, token: Address, balanceFlow: StateFlow<BigInteger>) {
        assertEquals("stored", BigInteger.valueOf(expected), accountInfoManager.getTrc20Balance(token.base58))
        assertEquals("published", BigInteger.valueOf(expected), balanceFlow.value)
    }

    private fun accountInfo(vararg balances: Pair<Address, Long>) = AccountInfo(
        balance = BigInteger.TEN,
        trc20Balances = balances.map { (token, balance) -> Trc20Balance(token.base58, BigInteger.valueOf(balance)) },
    )

    private fun MockKMatcherScope.balanceOf(token: Address): CallJsonRpc =
        match { it.contractAddress == "0x${token.hex}" }

    private fun encoded(balance: Byte) = ByteArray(32).also { it[31] = balance }
}
