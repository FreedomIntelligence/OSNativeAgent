package com.dynamicworld.ticketbooking.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.ticketbooking.database.entities.OrderTraveler
import kotlinx.coroutines.flow.Flow

@Dao
interface OrderTravelerDao {
    @Query("SELECT * FROM order_travelers ORDER BY order_id, position")
    fun getAll(): List<OrderTraveler>

    @Query("SELECT * FROM order_travelers WHERE order_id = :orderId ORDER BY position")
    fun getForOrder(orderId: String): List<OrderTraveler>

    @Query("SELECT * FROM order_travelers ORDER BY order_id, position")
    fun observeAll(): Flow<List<OrderTraveler>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertAll(rows: List<OrderTraveler>)

    @Query("DELETE FROM order_travelers")
    fun deleteAll()
}
