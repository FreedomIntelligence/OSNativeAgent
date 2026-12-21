package com.dynamicworld.fooddelivery.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.fooddelivery.database.entities.FoodOperationRecord

@Dao
interface FoodOperationDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(record: FoodOperationRecord)

    @Query("SELECT * FROM food_operations WHERE operation_id = :operationId LIMIT 1")
    suspend fun get(operationId: String): FoodOperationRecord?

    @Query("SELECT * FROM food_operations ORDER BY timestamp DESC LIMIT :limit")
    suspend fun list(limit: Int = 100): List<FoodOperationRecord>

    @Query("DELETE FROM food_operations")
    suspend fun deleteAll()
}
