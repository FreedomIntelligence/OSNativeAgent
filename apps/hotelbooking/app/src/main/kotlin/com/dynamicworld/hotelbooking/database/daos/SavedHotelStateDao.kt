package com.dynamicworld.hotelbooking.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.hotelbooking.database.entities.SavedHotelState
import kotlinx.coroutines.flow.Flow

@Dao
interface SavedHotelStateDao {
    @Query("SELECT * FROM saved_hotels ORDER BY hotel_id")
    fun observeAll(): Flow<List<SavedHotelState>>

    @Query("SELECT * FROM saved_hotels ORDER BY hotel_id")
    suspend fun getAll(): List<SavedHotelState>

    @Query("SELECT * FROM saved_hotels WHERE hotel_id = :hotelId LIMIT 1")
    suspend fun getByHotelId(hotelId: Long): SavedHotelState?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: SavedHotelState)

    @Query("DELETE FROM saved_hotels")
    suspend fun deleteAll()
}
