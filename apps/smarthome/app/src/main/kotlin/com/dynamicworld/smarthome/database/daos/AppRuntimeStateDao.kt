package com.dynamicworld.smarthome.database.daos

import androidx.room.*
import com.dynamicworld.smarthome.database.entities.AppRuntimeState

@Dao
interface AppRuntimeStateDao {
    @Query("SELECT * FROM app_runtime_state ORDER BY updated_at DESC")
    suspend fun getAll(): List<AppRuntimeState>

    @Query("SELECT * FROM app_runtime_state WHERE key = :key LIMIT 1")
    suspend fun get(key: String): AppRuntimeState?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(state: AppRuntimeState)

    @Query("UPDATE app_runtime_state SET value = :value, updated_at = :updatedAt WHERE key = :key")
    suspend fun update(key: String, value: String, updatedAt: Long)

    @Query("DELETE FROM app_runtime_state WHERE key = :key")
    suspend fun delete(key: String)

    @Query("DELETE FROM app_runtime_state")
    suspend fun deleteAll()
}
