package com.dynamicworld.fooddelivery.database.daos

import androidx.room.*
import com.dynamicworld.fooddelivery.database.entities.Restaurant

@Dao
interface RestaurantDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(restaurant: Restaurant): Long

    @Query("SELECT * FROM restaurants WHERE is_open = 1 ORDER BY rating DESC")
    suspend fun getAllOpen(): List<Restaurant>

    @Query("SELECT * FROM restaurants ORDER BY rating DESC")
    suspend fun getAll(): List<Restaurant>

    @Query("SELECT * FROM restaurants WHERE restaurant_id = :restaurantId")
    suspend fun getById(restaurantId: Long): Restaurant?

    @Query("SELECT * FROM restaurants WHERE cuisine_type = :cuisineType AND is_open = 1")
    suspend fun getByCuisine(cuisineType: String): List<Restaurant>

    @Query("DELETE FROM restaurants")
    suspend fun deleteAll()
}
