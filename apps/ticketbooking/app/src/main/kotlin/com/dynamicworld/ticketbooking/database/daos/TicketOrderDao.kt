package com.dynamicworld.ticketbooking.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.ticketbooking.database.entities.TicketOrder
import kotlinx.coroutines.flow.Flow

@Dao
interface TicketOrderDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(order: TicketOrder)

    @Query("SELECT * FROM ticket_orders ORDER BY created_at DESC")
    fun getAll(): List<TicketOrder>

    @Query("SELECT * FROM ticket_orders ORDER BY created_at DESC")
    fun observeAll(): Flow<List<TicketOrder>>

    @Query("SELECT * FROM ticket_orders WHERE trip_id = :tripId")
    fun getByTripId(tripId: String): List<TicketOrder>

    @Query("SELECT * FROM ticket_orders WHERE order_id = :orderId LIMIT 1")
    fun getById(orderId: String): TicketOrder?

    @Query("SELECT * FROM ticket_orders WHERE order_handle = :orderHandle LIMIT 1")
    fun getByHandle(orderHandle: String): TicketOrder?

    @Query("UPDATE ticket_orders SET status = :status WHERE order_id = :orderId")
    fun setStatus(orderId: String, status: String)

    @Query("UPDATE ticket_orders SET journey_status = :status, updated_at = :updatedAt WHERE trip_id = :tripId")
    fun setJourneyStatusForTrip(tripId: String, status: String, updatedAt: Long)

    @Query("UPDATE ticket_orders SET journey_status = :status, updated_at = :updatedAt WHERE order_id = :orderId")
    fun setJourneyStatus(orderId: String, status: String, updatedAt: Long)

    @Query("UPDATE ticket_orders SET checkout_id = :checkoutId WHERE order_id = :orderId")
    fun setCheckout(orderId: String, checkoutId: String)

    @Query("SELECT * FROM ticket_orders WHERE booking_request_id = :requestId AND booking_request_id != '' LIMIT 1")
    fun getByRequestId(requestId: String): TicketOrder?

    @androidx.room.Update
    fun update(order: TicketOrder)

    @Query("DELETE FROM ticket_orders")
    fun deleteAll()
}
