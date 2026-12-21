package com.dynamicworld.fooddelivery.database.daos

import androidx.room.*
import com.dynamicworld.fooddelivery.database.entities.Order

@Dao
interface OrderDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(order: Order): Long

    @Query("SELECT * FROM orders ORDER BY created_at DESC")
    suspend fun getAll(): List<Order>

    @Query("SELECT * FROM orders WHERE order_id = :orderId")
    suspend fun getById(orderId: Long): Order?

    @Query("SELECT * FROM orders WHERE order_handle = :handle LIMIT 1")
    suspend fun getByHandle(handle: String): Order?

    @Query("SELECT * FROM orders WHERE status = :status ORDER BY created_at DESC")
    suspend fun getByStatus(status: String): List<Order>

    @Update
    suspend fun update(order: Order)

    @Query("SELECT * FROM orders WHERE next_transition_at > 0 AND next_transition_at <= :now AND status NOT IN ('delivered', 'cancelled', 'refunded') ORDER BY next_transition_at ASC")
    suspend fun getDue(now: Long): List<Order>

    @Query("SELECT MIN(next_transition_at) FROM orders WHERE next_transition_at > 0 AND status NOT IN ('delivered', 'cancelled', 'refunded')")
    suspend fun nextTransition(): Long?

    @Query("DELETE FROM orders")
    suspend fun deleteAll()
}
