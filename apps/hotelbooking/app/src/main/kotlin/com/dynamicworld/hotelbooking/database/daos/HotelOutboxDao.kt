package com.dynamicworld.hotelbooking.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.hotelbooking.database.entities.HotelOutboxRecord

@Dao
interface HotelOutboxDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(record: HotelOutboxRecord)

    @Query("SELECT * FROM hotel_outbox WHERE operation_id = :operationId LIMIT 1")
    suspend fun get(operationId: String): HotelOutboxRecord?

    @Query("SELECT * FROM hotel_outbox WHERE status = 'pending' ORDER BY created_at ASC LIMIT :limit")
    suspend fun pending(limit: Int = 100): List<HotelOutboxRecord>

    @Query("SELECT COUNT(*) FROM hotel_outbox WHERE status = 'pending'")
    suspend fun pendingCount(): Int

    @Query("UPDATE hotel_outbox SET status = 'delivered', attempts = attempts + 1, last_error = '', delivered_at = :deliveredAt WHERE operation_id = :operationId AND status = 'pending'")
    suspend fun markDelivered(operationId: String, deliveredAt: Long): Int

    @Query("UPDATE hotel_outbox SET attempts = attempts + 1, last_error = :error WHERE operation_id = :operationId AND status = 'pending'")
    suspend fun markFailed(operationId: String, error: String): Int

    @Query("DELETE FROM hotel_outbox")
    suspend fun deleteAll()
}
