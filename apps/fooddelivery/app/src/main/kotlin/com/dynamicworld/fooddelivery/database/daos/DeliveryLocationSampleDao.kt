package com.dynamicworld.fooddelivery.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.fooddelivery.database.entities.DeliveryLocationSample

@Dao
interface DeliveryLocationSampleDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(row: DeliveryLocationSample)

    @Query("SELECT * FROM delivery_location_samples ORDER BY route_id, sequence")
    suspend fun getAll(): List<DeliveryLocationSample>

    @Query("SELECT * FROM delivery_location_samples WHERE route_id = :routeId ORDER BY sequence")
    suspend fun getForRoute(routeId: String): List<DeliveryLocationSample>

    @Query("SELECT * FROM delivery_location_samples WHERE route_id = :routeId ORDER BY sequence DESC LIMIT 1")
    suspend fun latestForRoute(routeId: String): DeliveryLocationSample?

    @Query("SELECT * FROM delivery_location_samples WHERE sample_id = :sampleId")
    suspend fun getById(sampleId: String): DeliveryLocationSample?

    @Query("DELETE FROM delivery_location_samples")
    suspend fun deleteAll()
}
