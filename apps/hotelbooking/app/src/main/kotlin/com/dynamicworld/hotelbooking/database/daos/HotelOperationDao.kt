package com.dynamicworld.hotelbooking.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.hotelbooking.database.entities.HotelOperationRecord

@Dao
interface HotelOperationDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(record: HotelOperationRecord)

    @Query("SELECT * FROM hotel_operations WHERE operation_id = :operationId LIMIT 1")
    suspend fun get(operationId: String): HotelOperationRecord?

    @Query("SELECT * FROM hotel_operations ORDER BY timestamp DESC LIMIT :limit")
    suspend fun list(limit: Int): List<HotelOperationRecord>

    @Query("DELETE FROM hotel_operations")
    suspend fun deleteAll()
}
