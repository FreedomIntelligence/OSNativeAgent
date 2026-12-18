package com.dynamicworld.fooddelivery.database.daos

import androidx.room.*
import com.dynamicworld.fooddelivery.database.entities.OrderItem

@Dao
interface OrderItemDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(orderItem: OrderItem): Long

    @Query("SELECT * FROM order_items WHERE order_id = :orderId")
    suspend fun getByOrder(orderId: Long): List<OrderItem>

    @Query("SELECT * FROM order_items ORDER BY order_id, item_id")
    suspend fun getAll(): List<OrderItem>

    @Query("DELETE FROM order_items WHERE order_id = :orderId")
    suspend fun deleteByOrder(orderId: Long)

    @Query("DELETE FROM order_items")
    suspend fun deleteAll()
}
