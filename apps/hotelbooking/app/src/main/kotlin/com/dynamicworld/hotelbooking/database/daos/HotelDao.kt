package com.dynamicworld.hotelbooking.database.daos

import androidx.room.*
import com.dynamicworld.hotelbooking.database.entities.Hotel
import kotlinx.coroutines.flow.Flow

@Dao
interface HotelDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(hotel: Hotel): Long

    @Query("SELECT * FROM hotels WHERE is_available = 1 ORDER BY rating DESC")
    suspend fun getAllAvailable(): List<Hotel>

    @Query("SELECT * FROM hotels ORDER BY hotel_id ASC")
    suspend fun getAll(): List<Hotel>

    @Query("SELECT * FROM hotels ORDER BY hotel_id ASC")
    fun getAllFlow(): Flow<List<Hotel>>

    @Query("SELECT * FROM hotels WHERE hotel_id = :hotelId")
    suspend fun getById(hotelId: Long): Hotel?

    @Update
    suspend fun update(hotel: Hotel)

    @Query("SELECT * FROM hotels WHERE location LIKE '%' || :location || '%' AND is_available = 1")
    suspend fun getByLocation(location: String): List<Hotel>

    @Query("DELETE FROM hotels")
    suspend fun deleteAll()
}
