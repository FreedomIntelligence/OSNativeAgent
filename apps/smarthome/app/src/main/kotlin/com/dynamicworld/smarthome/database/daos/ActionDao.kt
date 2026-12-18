package com.dynamicworld.smarthome.database.daos

import androidx.room.*
import com.dynamicworld.smarthome.database.entities.Action
import kotlinx.coroutines.flow.Flow

@Dao
interface ActionDao {
    @Query("SELECT * FROM actions ORDER BY timestamp DESC")
    fun observeAllActions(): Flow<List<Action>>

    @Query("SELECT * FROM actions ORDER BY timestamp DESC")
    suspend fun getAllActions(): List<Action>

    @Query("SELECT * FROM actions WHERE device_id = :deviceId ORDER BY timestamp DESC")
    suspend fun getActionsForDevice(deviceId: String): List<Action>

    @Insert
    suspend fun insert(action: Action): Long

    @Query("DELETE FROM actions")
    suspend fun deleteAll()
}
