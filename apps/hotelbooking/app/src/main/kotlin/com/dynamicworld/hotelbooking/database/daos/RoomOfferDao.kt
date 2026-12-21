package com.dynamicworld.hotelbooking.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.dynamicworld.hotelbooking.database.entities.RoomOffer
import kotlinx.coroutines.flow.Flow

@Dao
interface RoomOfferDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(room: RoomOffer)

    @Update
    suspend fun update(room: RoomOffer)

    @Query("SELECT * FROM room_offers WHERE room_id = :roomId LIMIT 1")
    suspend fun getById(roomId: String): RoomOffer?

    @Query("SELECT * FROM room_offers WHERE hotel_id = :hotelId ORDER BY price_per_night, room_id")
    suspend fun getForHotel(hotelId: Long): List<RoomOffer>

    @Query("SELECT * FROM room_offers WHERE hotel_id = :hotelId ORDER BY price_per_night, room_id")
    fun observeForHotel(hotelId: Long): Flow<List<RoomOffer>>

    @Query("SELECT * FROM room_offers ORDER BY hotel_id, price_per_night, room_id")
    suspend fun getAll(): List<RoomOffer>

    @Query("SELECT * FROM room_offers WHERE hotel_id = :hotelId ORDER BY price_per_night, room_id")
    suspend fun getAllForUpdate(hotelId: Long): List<RoomOffer>

    @Query("DELETE FROM room_offers")
    suspend fun deleteAll()
}
