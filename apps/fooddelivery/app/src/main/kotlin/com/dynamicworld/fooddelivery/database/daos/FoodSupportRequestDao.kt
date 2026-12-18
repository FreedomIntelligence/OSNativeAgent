package com.dynamicworld.fooddelivery.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.fooddelivery.database.entities.FoodSupportRequest

@Dao
interface FoodSupportRequestDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(request: FoodSupportRequest)

    @Query("SELECT * FROM food_support_requests ORDER BY created_at DESC")
    suspend fun getAll(): List<FoodSupportRequest>

    @Query("SELECT * FROM food_support_requests WHERE order_id = :orderId ORDER BY created_at DESC")
    suspend fun getForOrder(orderId: Long): List<FoodSupportRequest>

    @Query("DELETE FROM food_support_requests")
    suspend fun deleteAll()
}
