package com.dynamicworld.calendar.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.calendar.database.entities.CalendarOperationRecord

@Dao
interface CalendarOperationDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(record: CalendarOperationRecord)

    @Query("SELECT * FROM calendar_operations WHERE operation_id = :operationId LIMIT 1")
    suspend fun get(operationId: String): CalendarOperationRecord?

    @Query("SELECT * FROM calendar_operations ORDER BY timestamp DESC LIMIT :limit")
    suspend fun list(limit: Int): List<CalendarOperationRecord>

    @Query("UPDATE calendar_operations SET receipt_json = :receiptJson WHERE operation_id = :operationId")
    suspend fun updateReceipt(operationId: String, receiptJson: String): Int

    @Query("DELETE FROM calendar_operations")
    suspend fun deleteAll()
}
