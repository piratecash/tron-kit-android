package io.horizontalsystems.tronkit

import com.google.gson.Gson
import io.horizontalsystems.databasenaming.DatabaseNameResolver
import io.horizontalsystems.sqlcipher.room.DatabaseKeyMismatchException
import io.horizontalsystems.sqlcipher.room.DatabaseMigrationConflictException
import io.horizontalsystems.sqlcipher.room.DatabaseMigrationInProgressException
import io.horizontalsystems.sqlcipher.room.DatabaseMigrationRequiredException
import io.horizontalsystems.sqlcipher.room.DatabaseMigrationResult
import io.horizontalsystems.tronkit.account.AccountInfoManager
import io.horizontalsystems.tronkit.contracts.ContractMethodHelper
import io.horizontalsystems.tronkit.contracts.trc20.TransferMethod
import io.horizontalsystems.tronkit.crypto.InternalBouncyCastleProvider
import io.horizontalsystems.tronkit.database.Storage
import io.horizontalsystems.tronkit.database.TronDatabaseManager
import io.horizontalsystems.tronkit.decoration.DecorationManager
import io.horizontalsystems.tronkit.decoration.trc20.Trc20TransactionDecorator
import io.horizontalsystems.tronkit.models.AccountResources
import io.horizontalsystems.tronkit.models.AccountStatus
import io.horizontalsystems.tronkit.models.Address
import io.horizontalsystems.tronkit.models.Contract
import io.horizontalsystems.tronkit.models.FullTransaction
import io.horizontalsystems.tronkit.models.RawTransactionBroadcastResult
import io.horizontalsystems.tronkit.models.RawTransactionBroadcastStatus
import io.horizontalsystems.tronkit.models.RawTransactionRetryMetadata
import io.horizontalsystems.tronkit.models.RpcSource
import io.horizontalsystems.tronkit.models.SignedRawTronTransaction
import io.horizontalsystems.tronkit.models.TransactionSource
import io.horizontalsystems.tronkit.models.TransferContract
import io.horizontalsystems.tronkit.models.TriggerSmartContract
import io.horizontalsystems.tronkit.network.BroadcastAttempts
import io.horizontalsystems.tronkit.network.ConnectionManager
import io.horizontalsystems.tronkit.network.CreatedTransaction
import io.horizontalsystems.tronkit.network.FailoverNodeProvider
import io.horizontalsystems.tronkit.network.NowBlock
import io.horizontalsystems.tronkit.network.IHistoryProvider
import io.horizontalsystems.tronkit.network.Network
import io.horizontalsystems.tronkit.network.SignedTransaction
import io.horizontalsystems.tronkit.network.TronGridProvider
import io.horizontalsystems.tronkit.network.TronScanProvider
import io.horizontalsystems.tronkit.sync.ChainParameterManager
import io.horizontalsystems.tronkit.sync.SyncTimer
import io.horizontalsystems.tronkit.sync.Syncer
import io.horizontalsystems.tronkit.sync.TransactionSyncer
import io.horizontalsystems.tronkit.transaction.Fee
import io.horizontalsystems.tronkit.transaction.FeeProvider
import io.horizontalsystems.tronkit.transaction.OfflineTransactionBuilder
import io.horizontalsystems.tronkit.transaction.RawTransactionBroadcaster
import io.horizontalsystems.tronkit.transaction.SentTransactionTracker
import io.horizontalsystems.tronkit.transaction.Signer
import io.horizontalsystems.tronkit.transaction.TransactionManager
import io.horizontalsystems.tronkit.transaction.TransactionSender
import io.horizontalsystems.tronkit.transaction.logFailure
import io.horizontalsystems.tronkit.transaction.withExtendedExpiration
import okhttp3.EventListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.math.BigInteger
import java.security.Security
import java.util.Objects

class TronKit(
    val address: Address,
    val network: Network,
    private val syncer: Syncer,
    private val transactionSyncer: TransactionSyncer?,
    private val accountInfoManager: AccountInfoManager,
    private val transactionManager: TransactionManager,
    private val transactionSender: TransactionSender,
    private val rawTransactionBroadcaster: RawTransactionBroadcaster,
    private val sentTransactionTracker: SentTransactionTracker,
    private val feeProvider: FeeProvider,
    private val chainParameterManager: ChainParameterManager,
    private val allowanceManager: AllowanceManager
) {
    private var started = false
    private var scope: CoroutineScope? = null

    val lastBlockHeight: Long
        get() = syncer.lastBlockHeight

    val lastBlockHeightFlow: StateFlow<Long>
        get() = syncer.lastBlockHeightFlow

    val accountActive: Boolean
        get() = accountInfoManager.accountActive

    val accountActiveFlow: StateFlow<Boolean>
        get() = accountInfoManager.accountActiveFlow

    val trxBalance: BigInteger
        get() = accountInfoManager.trxBalance

    val trxBalanceFlow: StateFlow<BigInteger>
        get() = accountInfoManager.trxBalanceFlow

    val syncState: SyncState
        get() = syncer.syncState

    val syncStateFlow: StateFlow<SyncState>
        get() = syncer.syncStateFlow

    val transactionsSyncState: SyncState
        get() = transactionSyncer?.syncState ?: SyncState.NotSynced(SyncError.NoTransactionSource())

    val transactionsSyncStateFlow: StateFlow<SyncState>?
        get() = transactionSyncer?.syncStateFlow

    val transactionsFlow: StateFlow<Pair<List<FullTransaction>, Boolean>>
        get() = transactionManager.transactionsFlow

    val accountResourcesFlow: StateFlow<AccountResources?>
        get() = feeProvider.accountResourcesFlow

    suspend fun refreshAccountResources() {
        feeProvider.refreshAccountResources(address)
    }

    /** Stores the on-chain receipt of [hash] and re-emits the transaction; false while it is not in a block. */
    suspend fun fetchTransactionReceipt(hash: String): Boolean {
        return transactionManager.fetchReceipt(hash)
    }

    fun watchTrc20(contractAddress: Address) {
        accountInfoManager.watchTrc20(contractAddress)
    }

    fun start() {
        if (started) return
        started = true

        scope = CoroutineScope(Dispatchers.IO).also { s ->
            syncer.start(s)
            transactionSyncer?.start(s)
            transactionSyncer?.sync()
            s.launch {
                sentTransactionTracker.adoptOldRows()
                sentTransactionTracker.followAll()
            }
        }
    }

    fun stop() {
        started = false
        syncer.stop()
        transactionSyncer?.stop()

        scope?.cancel()
    }

    fun pause() {
        syncer.pause()
    }

    fun resume() {
        syncer.resume()
    }

    fun refresh() {
        syncer.refresh()
        transactionSyncer?.sync()
        scope?.launch { sentTransactionTracker.followAll() }
    }

    fun getTrc20Balance(contractAddress: String): BigInteger {
        return accountInfoManager.getTrc20Balance(contractAddress)
    }

    fun getTrc20BalanceFlow(contractAddress: String): Flow<BigInteger> {
        return accountInfoManager.getTrc20BalanceFlow(contractAddress)
    }

    suspend fun getTrc20Allowance(contract: Address, spender: Address): BigInteger {
        return allowanceManager.allowance(contract, spender)
    }

    fun getFullTransactionsFlow(tags: List<List<String>>): Flow<List<FullTransaction>> {
        return transactionManager.getFullTransactionsFlow(tags)
    }

    /** [sinceTimestampMs] is inclusive and [untilTimestampMs] exclusive, both in milliseconds. */
    suspend fun getFullTransactionsBefore(
        tags: List<List<String>>,
        fromHash: ByteArray? = null,
        limit: Int? = null,
        sinceTimestampMs: Long? = null,
        untilTimestampMs: Long? = null
    ): List<FullTransaction> {
        return transactionManager.getFullTransactionsBefore(tags, fromHash, limit, sinceTimestampMs, untilTimestampMs)
    }

    /** Oldest stored transaction timestamp in milliseconds matching [tags], or null when none. */
    suspend fun getOldestTransactionTimestamp(tags: List<List<String>>): Long? {
        return transactionManager.getOldestTransactionTimestamp(tags)
    }

    suspend fun getFullTransactions(hashes: List<ByteArray>): List<FullTransaction> {
        return transactionManager.getFullTransactions(hashes)
    }

    suspend fun getFullTransactionsAfter(tags: List<List<String>>, fromHash: ByteArray? = null, limit: Int? = null): List<FullTransaction> {
        return transactionManager.getFullTransactionsAfter(tags, fromHash, limit)
    }

    suspend fun getPendingTransactions(tags: List<List<String>>): List<FullTransaction> {
        return transactionManager.getPendingTransactions(tags)
    }

    suspend fun estimateFee(contract: Contract): List<Fee> {
        return feeProvider.estimateFee(contract)
    }

    suspend fun estimateFee(createdTransaction: CreatedTransaction): List<Fee> {
        return feeProvider.estimateFee(createdTransaction)
    }

    // Known without the network, so it is there even when the rest of the fee cannot be estimated.
    fun memoFee(createdTransaction: CreatedTransaction): Fee.Memo? {
        return feeProvider.memoFee(createdTransaction)
    }

    fun accountActivationFees(): List<Fee> {
        return feeProvider.feesAccountActivation()
    }

    suspend fun isAccountActive(address: Address): Boolean {
        return feeProvider.isAccountActive(address)
    }

    suspend fun accountStatus(address: Address): AccountStatus {
        return feeProvider.accountStatus(address)
    }

    fun transferContract(amount: BigInteger, toAddress: Address) = TransferContract(
        amount = amount,
        ownerAddress = address,
        toAddress = toAddress
    )

    fun transferTrc20TriggerSmartContract(
        contractAddress: Address,
        toAddress: Address,
        amount: BigInteger
    ): TriggerSmartContract {
        val transferMethod = TransferMethod(toAddress, amount)
        val data = transferMethod.encodedABI().toRawHexString()
        val parameter = ContractMethodHelper
            .encodedABI(methodId = byteArrayOf(), arguments = transferMethod.getArguments())
            .toRawHexString()

        return TriggerSmartContract(
            data = data,
            ownerAddress = address,
            contractAddress = contractAddress,
            callTokenValue = null,
            callValue = null,
            tokenId = null,
            functionSelector = TransferMethod.methodSignature,
            parameter = parameter
        )
    }

    fun approveTrc20TriggerSmartContract(contract: Address, spender: Address, amount: BigInteger): TriggerSmartContract {
        return allowanceManager.approveTrc20TriggerSmartContract(contract, spender, amount)
    }

    suspend fun send(contract: Contract, signer: Signer, feeLimit: Long? = null): String {
        val createdTransaction = transactionSender.createTransaction(contract, feeLimit)
        return send(createdTransaction, signer)
    }

    suspend fun signedTransaction(contract: Contract, signer: Signer, feeLimit: Long? = null): SignedRawTronTransaction {
        val createdTransaction = transactionSender.createTransaction(contract, feeLimit)
        return signedTransaction(createdTransaction, signer)
    }

    /**
     * Builds a transaction via the node (needs network) and re-stamps it with a later expiration so
     * it can be signed offline and broadcast within [expirationDurationMs] instead of the node's short
     * default. Call this while online; sign the result later offline via [signedTransaction].
     */
    suspend fun createOfflineTransaction(
        contract: Contract,
        expirationDurationMs: Long,
        feeLimit: Long? = null,
    ): CreatedTransaction {
        require(expirationDurationMs > 0) { "expirationDurationMs must be positive" }
        return transactionSender.createTransaction(contract, feeLimit)
            .withExtendedExpiration(expirationDurationMs)
    }

    suspend fun getNowBlock(): NowBlock = transactionSender.getNowBlock()

    /**
     * Assembles a signable transaction locally (NO network) from a [block] anchor fetched earlier
     * via [getNowBlock] while online. Enables fully offline building + signing for account-based
     * Tron: fetch [block] online, then build and sign with no connectivity. The anchor stays usable
     * until the block leaves the TAPOS window (~54h).
     */
    fun buildOfflineTransaction(
        contract: Contract,
        block: NowBlock,
        timestamp: Long,
        expiration: Long,
        feeLimit: Long? = null,
    ): CreatedTransaction = OfflineTransactionBuilder.build(
        contract = contract,
        refBlockNumber = block.number,
        refBlockHashHex = block.blockId,
        timestamp = timestamp,
        expiration = expiration,
        feeLimit = feeLimit,
    )

    suspend fun signedTransaction(createdTransaction: CreatedTransaction, signer: Signer): SignedRawTronTransaction {
        return transactionSender.signedRawTransaction(createdTransaction, signer)
    }

    suspend fun broadcastRawTransaction(
        rawTransaction: ByteArray,
        retryMetadata: RawTransactionRetryMetadata? = null
    ): RawTransactionBroadcastResult {
        val result = rawTransactionBroadcaster.broadcast(rawTransaction, retryMetadata)
        if (result.status == RawTransactionBroadcastStatus.Submitted) pushToEveryNode(result.txId)
        return result
    }

    suspend fun retryRawTransactionBroadcasts() {
        sentTransactionTracker.followAll()
    }

    suspend fun send(createdTransaction: CreatedTransaction, signer: Signer): String {
        val signedTransaction = transactionSender.signTransaction(createdTransaction, signer)
        val txId = try {
            transactionSender.broadcastTransaction(signedTransaction)
        } catch (error: TransactionError.BroadcastUnconfirmed) {
            rememberSent(createdTransaction, signedTransaction, error.txId)
            throw error
        }
        rememberSent(createdTransaction, signedTransaction, txId)
        return txId
    }

    private fun rememberSent(createdTransaction: CreatedTransaction, signedTransaction: SignedTransaction, txId: String) {
        // Tracked first: a row without tracked bytes is taken for one of an earlier version.
        logFailure { sentTransactionTracker.track(signedTransaction) }
        logFailure { transactionManager.handle(createdTransaction) }
        pushToEveryNode(txId)
    }

    private fun pushToEveryNode(txId: String) {
        scope?.launch { sentTransactionTracker.push(txId) }
    }

    fun statusInfo(): Map<String, Any> {
        val statusInfo = LinkedHashMap<String, Any>()

        statusInfo["Started"] = started
        statusInfo["Last Block Height"] = lastBlockHeight
        statusInfo["Sync State"] = syncState
        statusInfo["Transactions Sync State"] = transactionsSyncState
        statusInfo["Chain Parameters Sync State"] = chainParameterManager.syncState

        return statusInfo
    }

    sealed class SyncState {
        class Synced : SyncState()
        class NotSynced(val error: Throwable) : SyncState()
        class Syncing(val progress: Double? = null) : SyncState()

        override fun toString(): String = when (this) {
            is Syncing -> "Syncing ${progress?.let { "${it * 100}" } ?: ""}"
            is NotSynced -> "NotSynced ${error.javaClass.simpleName} - message: ${error.message}"
            else -> this.javaClass.simpleName
        }

        override fun equals(other: Any?): Boolean {
            if (other !is SyncState) return false
            if (other.javaClass != this.javaClass) return false
            if (other is Syncing && this is Syncing) return other.progress == this.progress
            return true
        }

        override fun hashCode(): Int {
            if (this is Syncing) return Objects.hashCode(this.progress)
            return Objects.hashCode(this.javaClass.name)
        }
    }

    sealed class SyncError : Throwable() {
        class NotStarted : SyncError()
        class NoNetworkConnection : SyncError()
        class NoTransactionSource : SyncError()
    }

    sealed class TransactionError : Throwable() {
        class NotSupportedContract(val contract: Contract) : TransactionError()
        class InvalidCreatedTransaction(val rawDataHex: String) : TransactionError()
        class NoFunctionSelector(val triggerSmartContract: TriggerSmartContract) : TransactionError()
        class NoParameter(val triggerSmartContract: TriggerSmartContract) : TransactionError()
        class NoFeeLimit(val triggerSmartContract: TriggerSmartContract) : TransactionError()
        class InvalidRawTransaction(override val message: String?) : TransactionError()
        class RawTransactionExpired(val txId: String, val expiration: Long) : TransactionError()
        class BroadcastFailed(
            val code: String,
            override val message: String?,
            val txId: String?,
            /** No node can hold the transaction, whatever other nodes and retries were tried in this call. */
            val certainlyNotTaken: Boolean = false,
        ) : TransactionError() {
            /** The network refused the transaction itself, so it will not land. */
            val isRejected: Boolean
                get() = certainlyNotTaken && code in BroadcastAttempts.REJECTED_CODES
        }

        /** The broadcast failed and the transaction was not found on chain afterwards: it may still land. */
        class BroadcastUnconfirmed(
            val txId: String,
            override val cause: Throwable?
        ) : TransactionError() {
            override val message: String get() = "Broadcast of $txId unconfirmed"
        }
    }

    companion object {

        fun init() {
            Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
            Security.addProvider(InternalBouncyCastleProvider.getInstance())
        }

        /**
         * Deletes the wallet's database files together with any leftovers of an interrupted migration.
         * Throws [DatabaseMigrationConflictException] while another migration or clear runs in the same
         * directory; retry later. Stop the kit first.
         */
        fun clear(
            context: PlatformContext,
            network: Network,
            walletId: String,
            nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
        ) {
            TronDatabaseManager.clear(context, network, walletId, nameResolver)
        }

        /**
         * Encrypts the wallet's existing plaintext database with [databaseKey] (exactly 32 bytes), keeping its
         * data, and recovers an interrupted migration. Call it before [getInstance] for this [walletId], with
         * the same key; it is idempotent. [DatabaseKeyMismatchException] means the stored database was
         * encrypted with another key: it is kept unchanged, and only [clear] plus a new key (data lost)
         * recovers. [DatabaseMigrationConflictException]: another migration or clear is running; retry later.
         */
        suspend fun migrateDatabase(
            context: PlatformContext,
            network: Network,
            walletId: String,
            databaseKey: ByteArray,
            nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
        ): DatabaseMigrationResult = TronDatabaseManager.migrateMainDatabase(context, network, walletId, databaseKey, nameResolver)

        fun getAddress(seed: ByteArray, network: Network): Address {
            val privateKey = Signer.privateKey(seed, network)
            return Signer.address(privateKey, network)
        }

        /**
         * [databaseKey] must be exactly 32 bytes and the same key given to [migrateDatabase], which must run
         * first for this [walletId]. Throws [DatabaseMigrationRequiredException] or
         * [DatabaseMigrationInProgressException] (call [migrateDatabase]) and [DatabaseKeyMismatchException]
         * (the database is kept; only [clear] plus a new key recovers, losing the data).
         */
        fun getInstance(
            application: PlatformContext,
            seed: ByteArray,
            network: Network,
            rpcSource: RpcSource,
            transactionSource: TransactionSource?,
            walletId: String,
            databaseKey: ByteArray,
            eventListenerFactory: EventListener.Factory? = null,
            nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
        ): TronKit {
            val address = getAddress(seed, network)
            return getInstance(application, address, network, rpcSource, transactionSource, walletId, databaseKey, eventListenerFactory, nameResolver)
        }

        /**
         * [databaseKey] must be exactly 32 bytes and the same key given to [migrateDatabase], which must run
         * first for this [walletId]. Throws [DatabaseMigrationRequiredException] or
         * [DatabaseMigrationInProgressException] (call [migrateDatabase]) and [DatabaseKeyMismatchException]
         * (the database is kept; only [clear] plus a new key recovers, losing the data).
         */
        fun getInstance(
            application: PlatformContext,
            address: Address,
            network: Network,
            rpcSource: RpcSource,
            transactionSource: TransactionSource?,
            walletId: String,
            databaseKey: ByteArray,
            eventListenerFactory: EventListener.Factory? = null,
            nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
        ): TronKit {
            val nodes = FailoverNodeProvider.nodes(rpcSource, eventListenerFactory)
            val nodeProvider = FailoverNodeProvider(nodes)

            val historyProvider: IHistoryProvider? = transactionSource?.let { source ->
                when (source.type) {
                    is TransactionSource.SourceType.TronGrid ->
                        TronGridProvider(source.type.url, source.type.apiKeys, eventListenerFactory = eventListenerFactory)
                    is TransactionSource.SourceType.TronScan ->
                        TronScanProvider(source.type.url, source.type.apiKey, eventListenerFactory)
                }
            }

            // Before ConnectionManager: opening the database can throw, and the manager registers a system callback.
            val mainDatabase = TronDatabaseManager.getMainDatabase(application, network, walletId, databaseKey, nameResolver)
            val syncTimer = SyncTimer(30, ConnectionManager(application))
            val storage = Storage(mainDatabase)
            val accountInfoManager = AccountInfoManager(storage)
            val decorationManager = DecorationManager(storage).apply {
                addTransactionDecorator(Trc20TransactionDecorator(address))
            }
            val transactionManager = TransactionManager(address, storage, decorationManager, Gson(), nodeProvider)
            val sentTransactionTracker = SentTransactionTracker(nodes, storage, transactionManager)
            val chainParameterManager = ChainParameterManager(nodeProvider, storage)

            val transactionSyncer = historyProvider?.let {
                TransactionSyncer(it, transactionManager, storage, address)
            }

            val syncer = Syncer(
                address = address,
                syncTimer = syncTimer,
                rpcApiProvider = nodeProvider,
                nodeApiProvider = nodeProvider,
                historyProvider = historyProvider,
                accountInfoManager = accountInfoManager,
                chainParameterManager = chainParameterManager,
                transactionSyncer = transactionSyncer,
                storage = storage,
                sentTransactionTracker = sentTransactionTracker
            )

            val transactionSender = TransactionSender(nodeProvider)
            val rawTransactionBroadcaster = RawTransactionBroadcaster(nodeProvider, storage)
            val feeProvider = FeeProvider(nodeProvider, chainParameterManager)
            val allowanceManager = AllowanceManager(address, nodeProvider)

            return TronKit(
                address,
                network,
                syncer,
                transactionSyncer,
                accountInfoManager,
                transactionManager,
                transactionSender,
                rawTransactionBroadcaster,
                sentTransactionTracker,
                feeProvider,
                chainParameterManager,
                allowanceManager
            )
        }

        // Backward-compatible overloads
        /**
         * [databaseKey] must be exactly 32 bytes and the same key given to [migrateDatabase], which must run
         * first for this [walletId]. Throws [DatabaseMigrationRequiredException] or
         * [DatabaseMigrationInProgressException] (call [migrateDatabase]) and [DatabaseKeyMismatchException]
         * (the database is kept; only [clear] plus a new key recovers, losing the data).
         */
        fun getInstance(
            application: PlatformContext,
            seed: ByteArray,
            network: Network,
            tronGridApiKeys: List<String>,
            walletId: String,
            databaseKey: ByteArray,
            eventListenerFactory: EventListener.Factory? = null,
            nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
        ): TronKit = getInstance(
            application,
            seed,
            network,
            RpcSource.tronGrid(network, tronGridApiKeys),
            TransactionSource.tronGrid(network, tronGridApiKeys),
            walletId,
            databaseKey,
            eventListenerFactory,
            nameResolver
        )

        /**
         * [databaseKey] must be exactly 32 bytes and the same key given to [migrateDatabase], which must run
         * first for this [walletId]. Throws [DatabaseMigrationRequiredException] or
         * [DatabaseMigrationInProgressException] (call [migrateDatabase]) and [DatabaseKeyMismatchException]
         * (the database is kept; only [clear] plus a new key recovers, losing the data).
         */
        fun getInstance(
            application: PlatformContext,
            address: Address,
            network: Network,
            tronGridApiKeys: List<String>,
            walletId: String,
            databaseKey: ByteArray,
            eventListenerFactory: EventListener.Factory? = null,
            nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
        ): TronKit = getInstance(
            application,
            address,
            network,
            RpcSource.tronGrid(network, tronGridApiKeys),
            TransactionSource.tronGrid(network, tronGridApiKeys),
            walletId,
            databaseKey,
            eventListenerFactory,
            nameResolver
        )
    }
}
