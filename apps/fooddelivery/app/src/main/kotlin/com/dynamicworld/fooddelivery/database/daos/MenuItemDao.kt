package com.dynamicworld.fooddelivery.database.daos

import androidx.room.*
import com.dynamicworld.fooddelivery.database.entities.MenuItem

@Dao
interface MenuItemDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(menuItem: MenuItem): Long

    @Query("SELECT * FROM menu_items WHERE restaurant_id = :restaurantId ORDER BY category, item_id")
    suspend fun getByRestaurant(restaurantId: Long): List<MenuItem>

    @Query("SELECT * FROM menu_items WHERE item_id = :itemId")
    suspend fun getById(itemId: Long): MenuItem?

    @Query("SELECT * FROM menu_items ORDER BY restaurant_id, item_id")
    suspend fun getAll(): List<MenuItem>

    @Update
    suspend fun update(menuItem: MenuItem)

    @Query("SELECT * FROM menu_items WHERE restaurant_id = :restaurantId AND category = :category")
    suspend fun getByCategory(restaurantId: Long, category: String): List<MenuItem>

    @Query("DELETE FROM menu_items")
    suspend fun deleteAll()
}
