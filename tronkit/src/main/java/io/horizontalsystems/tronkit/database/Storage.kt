package io.horizontalsystems.tronkit.database

import androidx.room.RoomRawQuery
import io.horizontalsystems.tronkit.models.Balance
import io.horizontalsystems.tronkit.models.ChainParameter
import io.horizontalsystems.tronkit.models.InternalTransaction
import io.horizontalsystems.tronkit.models.LastBlockHeight
import io.horizontalsystems.tronkit.models.RawTransactionBroadcastRecord
import io.horizontalsystems.tronkit.models.Transaction
import io.horizontalsystems.tronkit.models.TransactionSyncState
import io.horizontalsystems.tronkit.models.TransactionTag
import io.horizontalsystems.tronkit.models.Trc20Balance
import io.horizontalsystems.tronkit.models.Trc20EventRecord
import java.math.BigInteger

class Storage(
    private val database: MainDatabase
) {
    fun getLastBlockHeight(): Long? {
        return database.lastBlockHeightDao().getLastBlockHeight()?.height
    }

    fun saveLastBlockHeight(lastBlockHeight: Long) {
        database.lastBlockHeightDao().insert(LastBlockHeight(lastBlockHeight))
    }

    fun getTrxBalance(): BigInteger? {
        return database.balanceDao().getBalance(trxBalanceId())?.balance
    }

    fun saveBalances(trxBalance: BigInteger, balances: List<Trc20Balance>) {
        database.inTransaction {
            database.balanceDao().deleteAll()

            database.balanceDao().insert(Balance(trxBalanceId(), trxBalance))
            database.balanceDao().insert(balances.map { (contractAddress, balance) -> Balance(trc20BalanceId(contractAddress), balance) })
        }
    }

    fun getTrc20Balance(contractAddress: String): BigInteger? {
        return database.balanceDao().getBalance(trc20BalanceId(contractAddress))?.balance
    }

    fun getTransactionSyncBlockTimestamp(): Long? {
        val syncState = database.transactionDao().getTransactionSyncState(TransactionSourceType.Native.id)
        return syncState?.blockTimestamp
    }

    fun saveTransactionSyncTimestamp(timestamp: Long) {
        database.transactionDao().insert(TransactionSyncState(TransactionSourceType.Native.id, timestamp))
    }

    fun getContractTransactionSyncBlockTimestamp(): Long? {
        val syncState = database.transactionDao().getTransactionSyncState(TransactionSourceType.Contract.id)
        return syncState?.blockTimestamp
    }

    fun saveContractTransactionSyncTimestamp(timestamp: Long) {
        database.transactionDao().insert(TransactionSyncState(TransactionSourceType.Contract.id, timestamp))
    }

    fun getUnprocessedTransactions(): List<Transaction> {
        return database.transactionDao().getUnprocessedTransactions()
    }

    fun getTransactions(hashes: List<ByteArray>): List<Transaction> =
        database.transactionDao().getTransactions(hashes)

    fun getTransactions(): List<Transaction> {
        return database.transactionDao().getTransactions()
    }

    suspend fun getPendingTransactions(tags: List<List<String>>): List<Transaction> {
        val whereConditions = mutableListOf<String>()
        var transactionTagJoinStatements = ""

        if (tags.isNotEmpty()) {
            val tagCondition = tags
                .mapIndexed { index, andTags ->
                    val tagsString = andTags.joinToString(", ") { "'$it'" }
                    "transaction_tags_$index.name IN ($tagsString)"
                }
                .joinToString(" AND ")

            whereConditions.add(tagCondition)

            transactionTagJoinStatements += tags
                .mapIndexed { index, _ ->
                    "INNER JOIN TransactionTag AS transaction_tags_$index ON tx.hash = transaction_tags_$index.hash"
                }
                .joinToString("\n")
        }

        whereConditions.add(
            "tx.confirmed = 0 AND tx.isFailed = 0"
        )

        val whereClause = if (whereConditions.isNotEmpty()) "WHERE ${whereConditions.joinToString(" AND ")}" else ""

        val sqlQuery = """
                      SELECT tx.*
                      FROM `Transaction` as tx
                      $transactionTagJoinStatements
                      $whereClause
                      """

        return database.transactionDao().getTransactionsByRawQuery(RoomRawQuery(sqlQuery))
    }

    /** False when the transaction is confirmed or not stored. */
    fun markUnconfirmedAsFailed(hash: ByteArray): Boolean =
        database.transactionDao().markUnconfirmedAsFailed(hash) > 0

    /** Token history holds only transfers that happened, so its event outweighs a pending or failed state. */
    fun confirmTransactionsWithTrc20Events() {
        database.transactionDao().confirmTransactionsWithTrc20Events()
    }

    fun saveTransactions(transactions: List<Transaction>) {
        database.transactionDao().insertTransactions(transactions)
    }

    fun saveTransactionsIfNotExists(transactions: List<Transaction>) {
        database.transactionDao().insertTransactionsIfNotExists(transactions)
    }

    suspend fun getTransactionsBefore(
        tags: List<List<String>>,
        hash: ByteArray?,
        limit: Int?,
        sinceTimestamp: Long? = null,
        untilTimestamp: Long? = null
    ): List<Transaction> {
        return getTransactionsFrom(tags, hash, true, limit, sinceTimestamp, untilTimestamp)
    }

    suspend fun getTransactionsAfter(tags: List<List<String>>, hash: ByteArray?, limit: Int?): List<Transaction> {
        return getTransactionsFrom(tags, hash, false, limit)
    }

    /** Oldest timestamp (milliseconds) among stored transactions matching [tags], or null when none. */
    suspend fun getOldestTransactionTimestamp(tags: List<List<String>>): Long? {
        val filter = TransactionFilter(tags)
        val sqlQuery = """
                      SELECT MIN(tx.timestamp)
                      FROM `Transaction` as tx
                      ${filter.joins}
                      ${filter.whereClause}
                      """

        return database.transactionDao().getTimestampByRawQuery(RoomRawQuery(sqlQuery))
    }

    private suspend fun getTransactionsFrom(
        tags: List<List<String>>,
        hash: ByteArray?,
        descending: Boolean,
        limit: Int?,
        sinceTimestamp: Long? = null,
        untilTimestamp: Long? = null
    ): List<Transaction> {
        val filter = TransactionFilter(tags, sinceTimestamp, untilTimestamp)

        hash?.let { database.transactionDao().getTransaction(hash) }?.let { fromTransaction ->
            val comparisonOperator = if (descending) "<" else ">"
            filter.conditions.add(
                """
                           (
                                tx.timestamp $comparisonOperator ${fromTransaction.timestamp} OR 
                                (
                                    tx.timestamp = ${fromTransaction.timestamp} AND 
                                    LOWER(HEX(tx.hash)) $comparisonOperator "${fromTransaction.hashString.lowercase()}"
                                )
                           )
                           """
            )
        }

        val orderByType = if (descending) "DESC" else "ASC"
        val orderClause = "ORDER BY tx.timestamp $orderByType, HEX(tx.hash) $orderByType"
        val limitClause = limit?.let { "LIMIT $limit" } ?: ""

        val sqlQuery = """
                      SELECT tx.*
                      FROM `Transaction` as tx
                      ${filter.joins}
                      ${filter.whereClause}
                      $orderClause
                      $limitClause
                      """

        return database.transactionDao().getTransactionsByRawQuery(RoomRawQuery(sqlQuery))
    }

    private class TransactionFilter(tags: List<List<String>>, sinceTimestamp: Long? = null, untilTimestamp: Long? = null) {
        val conditions = mutableListOf<String>()

        val joins = tags
            .mapIndexed { index, _ ->
                "INNER JOIN TransactionTag AS transaction_tags_$index ON tx.hash = transaction_tags_$index.hash"
            }
            .joinToString("\n")

        val whereClause: String
            get() = if (conditions.isNotEmpty()) "WHERE ${conditions.joinToString(" AND ")}" else ""

        init {
            if (tags.isNotEmpty()) {
                conditions.add(
                    tags
                        .mapIndexed { index, andTags ->
                            val tagsString = andTags.joinToString(", ") { "'$it'" }
                            "transaction_tags_$index.name IN ($tagsString)"
                        }
                        .joinToString(" AND ")
                )
            }
            sinceTimestamp?.let { conditions.add("tx.timestamp >= $it") }
            untilTimestamp?.let { conditions.add("tx.timestamp < $it") }
        }
    }

    fun getInternalTransactions(): List<InternalTransaction> {
        return database.transactionDao().getInternalTransactions()
    }

    fun getInternalTransactionsByHashes(hashes: List<ByteArray>): List<InternalTransaction> {
        return database.transactionDao().getInternalTransactionsByHashes(hashes)
    }

    fun saveInternalTransactions(transactions: List<InternalTransaction>) {
        database.transactionDao().insertInternalTransactions(transactions)
    }

    fun getTrc20Events(): List<Trc20EventRecord> {
        return database.transactionDao().getTrc20Events()
    }

    fun getTrc20EventsByHashes(hashes: List<ByteArray>): List<Trc20EventRecord> {
        return database.transactionDao().getTrc20EventsByHashes(hashes)
    }

    fun saveTrc20Events(trc20Events: List<Trc20EventRecord>) {
        database.transactionDao().insertTrc20Events(trc20Events)
    }

    fun saveTags(tags: List<TransactionTag>) {
        database.tagsDao().insert(tags)
    }

    fun markTransactionsAsProcessed() {
        database.transactionDao().markTransactionsAsProcessed()
    }

    fun getChainParameter(key: String): ChainParameter? {
        return database.chainParameterDao().getChainParameter(key)
    }

    fun saveChainParameters(chainParameters: List<ChainParameter>) {
        database.chainParameterDao().insert(chainParameters)
    }

    fun insertRawTransactionBroadcastRecord(record: RawTransactionBroadcastRecord) {
        database.rawTransactionBroadcastDao().insert(record)
    }

    fun updateRawTransactionBroadcastRecord(record: RawTransactionBroadcastRecord) {
        database.rawTransactionBroadcastDao().update(record)
    }

    fun deleteRawTransactionBroadcastRecord(txId: String) {
        database.rawTransactionBroadcastDao().delete(txId)
    }

    fun rawTransactionBroadcastRecord(txId: String): RawTransactionBroadcastRecord? =
        database.rawTransactionBroadcastDao().record(txId)

    fun rawTransactionBroadcastRecords(): List<RawTransactionBroadcastRecord> =
        database.rawTransactionBroadcastDao().records()

    fun saveTrxBalance(balance: BigInteger) {
        database.balanceDao().insert(Balance(trxBalanceId(), balance))
    }

    fun saveTrc20Balance(balance: BigInteger, contractAddress: String) {
        database.balanceDao().insert(Balance(trc20BalanceId(contractAddress), balance))
    }

    fun clearTrc20Balances() {
        database.balanceDao().deleteTrc20Balances()
    }

    private fun trxBalanceId() = "TRX"
    private fun trc10BalanceId(assetId: String) = "TRC10|$assetId"
    private fun trc20BalanceId(contractAddress: String) = "TRC20|$contractAddress"

    private enum class TransactionSourceType(val id: String) {
        Native("native"), Contract("contract")
    }

}
