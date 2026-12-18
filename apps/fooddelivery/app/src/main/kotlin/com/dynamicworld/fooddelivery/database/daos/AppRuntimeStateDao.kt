package com.dynamicworld.fooddelivery.database.daos

import androidx.room.*
import com.dynamicworld.fooddelivery.database.entities.AppRuntimeState

@Dao
interface AppRuntimeStateDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(state: AppRuntimeState)

    @Query("SELECT * FROM app_runtime_state WHERE key = :key")
    suspend fun get(key: String): AppRuntimeState?

    @Query("SELECT * FROM app_runtime_state ORDER BY key ASC")
    suspend fun getAll(): List<AppRuntimeState>

    @Query("DELETE FROM app_runtime_state WHERE key = :key")
    suspend fun delete(key: String)

    @Query("DELETE FROM app_runtime_state")
    suspend fun deleteAll()
}
