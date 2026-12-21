package com.dynamicworld.calendar.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.calendar.database.entities.CalendarOutboxRecord

@Dao
interface CalendarOutboxDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(record: CalendarOutboxRecord)

    @Query("SELECT * FROM calendar_outbox WHERE operation_id = :operationId LIMIT 1")
    suspend fun get(operationId: String): CalendarOutboxRecord?

    @Query("SELECT * FROM calendar_outbox WHERE status = 'pending' ORDER BY created_at ASC LIMIT :limit")
    suspend fun pending(limit: Int = 100): List<CalendarOutboxRecord>

    @Query("UPDATE calendar_outbox SET status = 'delivered', attempts = attempts + 1, last_error = '', delivered_at = :deliveredAt WHERE operation_id = :operationId")
    suspend fun markDelivered(operationId: String, deliveredAt: Long): Int

    @Query("UPDATE calendar_outbox SET attempts = attempts + 1, last_error = :error WHERE operation_id = :operationId")
    suspend fun markFailed(operationId: String, error: String): Int

    @Query("DELETE FROM calendar_outbox")
    suspend fun deleteAll()
}
