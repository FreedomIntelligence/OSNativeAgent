package com.dynamicworld.hotelbooking.database.daos

import androidx.room.*
import com.dynamicworld.hotelbooking.database.entities.Booking
import kotlinx.coroutines.flow.Flow

@Dao
interface BookingDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(booking: Booking): Long

    @Query("SELECT * FROM bookings ORDER BY created_at DESC")
    suspend fun getAll(): List<Booking>

    @Query("SELECT * FROM bookings ORDER BY created_at DESC")
    fun getAllFlow(): Flow<List<Booking>>

    @Query("SELECT * FROM bookings WHERE booking_id = :bookingId")
    suspend fun getById(bookingId: Long): Booking?

    @Query("SELECT * FROM bookings WHERE order_handle = :orderHandle LIMIT 1")
    suspend fun getByHandle(orderHandle: String): Booking?

    @Query("""SELECT COALESCE(SUM(num_rooms), 0) FROM bookings
        WHERE room_id = :roomId AND inventory_reserved = 1
          AND check_in_date <= :stayDate AND check_out_date > :stayDate""")
    suspend fun reservedUnitsForNight(roomId: String, stayDate: String): Int

    @Update
    suspend fun update(booking: Booking)

    @Query("DELETE FROM bookings")
    suspend fun deleteAll()
}
