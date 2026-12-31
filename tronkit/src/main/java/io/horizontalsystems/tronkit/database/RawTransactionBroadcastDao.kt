package io.horizontalsystems.tronkit.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import io.horizontalsystems.tronkit.models.RawTransactionBroadcastRecord

@Dao
interface RawTransactionBroadcastDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(record: RawTransactionBroadcastRecord)

    @Update
    fun update(record: RawTransactionBroadcastRecord)

    @Query("DELETE FROM RawTransactionBroadcastRecord WHERE txId = :txId")
    fun delete(txId: String)

    @Query("SELECT * FROM RawTransactionBroadcastRecord WHERE txId = :txId")
    fun record(txId: String): RawTransactionBroadcastRecord?

    @Query("SELECT * FROM RawTransactionBroadcastRecord ORDER BY createdAt ASC")
    fun records(): List<RawTransactionBroadcastRecord>
}
