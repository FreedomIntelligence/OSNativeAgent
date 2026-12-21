package com.dynamicworld.hotelbooking.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.hotelbooking.database.entities.RoomNightInventory
import kotlinx.coroutines.flow.Flow

@Dao
interface RoomNightInventoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: RoomNightInventory)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(rows: List<RoomNightInventory>)

    @Query("SELECT * FROM room_night_inventory WHERE room_id = :roomId AND stay_date >= :checkIn AND stay_date < :checkOut ORDER BY stay_date")
    suspend fun getRange(roomId: String, checkIn: String, checkOut: String): List<RoomNightInventory>

    @Query("SELECT * FROM room_night_inventory WHERE stay_date >= :checkIn AND stay_date < :checkOut ORDER BY room_id, stay_date")
    fun observeRange(checkIn: String, checkOut: String): Flow<List<RoomNightInventory>>

    @Query("SELECT * FROM room_night_inventory ORDER BY room_id, stay_date")
    suspend fun getAll(): List<RoomNightInventory>

    @Query("SELECT * FROM room_night_inventory WHERE room_id = :roomId ORDER BY stay_date")
    suspend fun getForRoom(roomId: String): List<RoomNightInventory>

    @Query("UPDATE room_night_inventory SET available_units = available_units - :units, resource_version = resource_version + 1, updated_at = :now WHERE room_id = :roomId AND stay_date >= :checkIn AND stay_date < :checkOut AND available_units >= :units")
    suspend fun reserveRange(roomId: String, checkIn: String, checkOut: String, units: Int, now: Long): Int

    @Query("UPDATE room_night_inventory SET available_units = MIN(capacity_units, available_units + :units), resource_version = resource_version + 1, updated_at = :now WHERE room_id = :roomId AND stay_date >= :checkIn AND stay_date < :checkOut")
    suspend fun releaseRange(roomId: String, checkIn: String, checkOut: String, units: Int, now: Long): Int

    @Query("DELETE FROM room_night_inventory")
    suspend fun deleteAll()
}
