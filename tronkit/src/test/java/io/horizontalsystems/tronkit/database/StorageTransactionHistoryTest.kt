package io.horizontalsystems.tronkit.database

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.horizontalsystems.tronkit.models.Transaction
import io.horizontalsystems.tronkit.models.TransactionTag
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StorageTransactionHistoryTest {

    private lateinit var database: MainDatabase
    private lateinit var storage: Storage

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Application>(), MainDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        storage = Storage(database)
    }

    @After
    fun tearDown() {
        database.close()
    }

    private fun hash(id: Int) = ByteArray(32) { id.toByte() }

    private fun save(id: Int, timestamp: Long, vararg tags: String) {
        storage.saveTransactions(listOf(Transaction(hash(id), timestamp, confirmed = true)))
        database.tagsDao().insert(tags.map { TransactionTag(it, hash(id)) })
    }

    private fun seed() {
        save(1, 1_000, "TRX")
        save(2, 2_000, "TRX")
        save(3, 3_000, "trc10")
        save(4, 4_000, "TRX")
    }

    private fun before(
        tags: List<List<String>> = emptyList(),
        from: ByteArray? = null,
        since: Long? = null,
        until: Long? = null
    ) = runBlocking { storage.getTransactionsBefore(tags, from, null, since, until) }.map { it.timestamp }

    @Test
    fun getTransactionsBefore_noBounds_returnsAllDescending() {
        seed()

        assertEquals(listOf(4_000L, 3_000L, 2_000L, 1_000L), before())
    }

    @Test
    fun getTransactionsBefore_since_isInclusive() {
        seed()

        assertEquals(listOf(4_000L, 3_000L, 2_000L), before(since = 2_000))
    }

    @Test
    fun getTransactionsBefore_until_isExclusive() {
        seed()

        assertEquals(listOf(2_000L, 1_000L), before(until = 3_000))
    }

    @Test
    fun getTransactionsBefore_sinceAndUntil_returnsHalfOpenPeriod() {
        seed()

        assertEquals(listOf(3_000L, 2_000L), before(since = 2_000, until = 4_000))
    }

    @Test
    fun getTransactionsBefore_cursorAndPeriod_appliesBoth() {
        seed()

        assertEquals(listOf(2_000L), before(from = hash(3), since = 2_000, until = 4_000))
    }

    @Test
    fun getTransactionsBefore_periodWithoutTransactions_returnsEmpty() {
        seed()

        assertEquals(emptyList<Long>(), before(since = 5_000, until = 6_000))
    }

    @Test
    fun getTransactionsBefore_tagsAndPeriod_appliesBoth() {
        seed()

        assertEquals(listOf(4_000L), before(tags = listOf(listOf("TRX")), since = 3_000))
    }

    @Test
    fun getOldestTransactionTimestamp_noTags_returnsMinimum() {
        seed()

        assertEquals(1_000L, runBlocking { storage.getOldestTransactionTimestamp(emptyList()) })
    }

    @Test
    fun getOldestTransactionTimestamp_withTags_returnsMinimumOfMatching() {
        seed()

        assertEquals(3_000L, runBlocking { storage.getOldestTransactionTimestamp(listOf(listOf("trc10"))) })
    }

    @Test
    fun getOldestTransactionTimestamp_noMatchingTransactions_returnsNull() {
        seed()

        assertNull(runBlocking { storage.getOldestTransactionTimestamp(listOf(listOf("missing"))) })
    }

    @Test
    fun getOldestTransactionTimestamp_emptyStorage_returnsNull() {
        assertNull(runBlocking { storage.getOldestTransactionTimestamp(emptyList()) })
    }

    @Test
    fun getPendingTransactions_failedAndConfirmed_areExcluded() {
        storage.saveTransactions(
            listOf(
                Transaction(hash(1), 1_000, confirmed = false),
                Transaction(hash(2), 2_000, confirmed = false, isFailed = true),
                Transaction(hash(3), 3_000, confirmed = true),
            )
        )

        assertEquals(listOf(1_000L), runBlocking { storage.getPendingTransactions(emptyList()) }.map { it.timestamp })
    }

    @Test
    fun markUnconfirmedAsFailed_confirmedRow_staysAsItIs() {
        save(1, 1_000)

        assertFalse(storage.markUnconfirmedAsFailed(hash(1)))

        assertFalse(storage.getTransactions().single().isFailed)
    }
}
