package com.dynamicworld.fooddelivery.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.fooddelivery.database.entities.FoodOutboxRecord

@Dao
interface FoodOutboxDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(record: FoodOutboxRecord)

    @Query("SELECT * FROM food_outbox WHERE operation_id = :operationId LIMIT 1")
    suspend fun get(operationId: String): FoodOutboxRecord?

    @Query("SELECT * FROM food_outbox WHERE status = 'pending' ORDER BY created_at ASC LIMIT :limit")
    suspend fun pending(limit: Int = 100): List<FoodOutboxRecord>

    @Query("UPDATE food_outbox SET status = 'delivered', attempts = attempts + 1, last_error = '', delivered_at = :deliveredAt WHERE operation_id = :operationId")
    suspend fun markDelivered(operationId: String, deliveredAt: Long): Int

    @Query("UPDATE food_outbox SET attempts = attempts + 1, last_error = :error WHERE operation_id = :operationId")
    suspend fun markFailed(operationId: String, error: String): Int

    @Query("DELETE FROM food_outbox")
    suspend fun deleteAll()
}
