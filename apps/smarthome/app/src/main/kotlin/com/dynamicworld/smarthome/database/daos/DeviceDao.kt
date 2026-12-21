package com.dynamicworld.smarthome.database.daos

import androidx.room.*
import com.dynamicworld.smarthome.database.entities.Device
import kotlinx.coroutines.flow.Flow

@Dao
interface DeviceDao {
    @Query("SELECT * FROM devices WHERE added = 1 ORDER BY created_at DESC")
    fun getAddedDevices(): Flow<List<Device>>

    @Query("SELECT * FROM devices WHERE discoverable = 1 AND added = 0 ORDER BY created_at DESC")
    fun getDiscoverableDevices(): Flow<List<Device>>

    @Query("SELECT * FROM devices WHERE device_id = :deviceId LIMIT 1")
    suspend fun getDeviceById(deviceId: String): Device?

    @Query("SELECT * FROM devices WHERE device_id = :deviceId LIMIT 1")
    fun observeDeviceById(deviceId: String): Flow<Device?>

    @Query("SELECT * FROM devices WHERE id = :id LIMIT 1")
    suspend fun getDeviceByRowId(id: Int): Device?

    @Query("SELECT * FROM devices ORDER BY created_at DESC")
    suspend fun getAll(): List<Device>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(device: Device): Long

    @Update
    suspend fun update(device: Device)

    @Query("DELETE FROM devices")
    suspend fun deleteAll()

    @Query("UPDATE devices SET added = 1, name = :name, room = :room, resource_version = resource_version + 1, updated_at = :updatedAt WHERE device_id = :deviceId")
    suspend fun markDeviceAsAdded(deviceId: String, name: String?, room: String?, updatedAt: Long)

    @Query("UPDATE devices SET state = :state, resource_version = resource_version + 1, updated_at = :updatedAt WHERE device_id = :deviceId AND resource_version = :expectedVersion")
    suspend fun updateDeviceState(
        deviceId: String,
        state: String,
        expectedVersion: Long,
        updatedAt: Long,
    ): Int

    @Query("UPDATE devices SET favorite = :favorite, resource_version = resource_version + 1, updated_at = :updatedAt WHERE device_id = :deviceId AND resource_version = :expectedVersion")
    suspend fun updateFavorite(
        deviceId: String,
        favorite: Int,
        expectedVersion: Long,
        updatedAt: Long,
    ): Int
}
