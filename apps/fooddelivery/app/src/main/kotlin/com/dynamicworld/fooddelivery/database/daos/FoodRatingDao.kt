package com.dynamicworld.fooddelivery.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.fooddelivery.database.entities.FoodRating

@Dao
interface FoodRatingDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(rating: FoodRating)

    @Query("SELECT * FROM food_ratings ORDER BY created_at DESC")
    suspend fun getAll(): List<FoodRating>

    @Query("SELECT * FROM food_ratings WHERE order_id = :orderId LIMIT 1")
    suspend fun getByOrder(orderId: Long): FoodRating?

    @Query("DELETE FROM food_ratings")
    suspend fun deleteAll()
}
