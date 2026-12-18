package com.dynamicworld.hotelbooking.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.hotelbooking.database.entities.HotelMapState
import kotlinx.coroutines.flow.Flow

@Dao
interface HotelMapStateDao {
    @Query("SELECT * FROM hotel_map_state WHERE state_id = 1 LIMIT 1")
    fun observe(): Flow<HotelMapState?>

    @Query("SELECT * FROM hotel_map_state WHERE state_id = 1 LIMIT 1")
    suspend fun get(): HotelMapState?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: HotelMapState)

    @Query("DELETE FROM hotel_map_state")
    suspend fun deleteAll()
}
