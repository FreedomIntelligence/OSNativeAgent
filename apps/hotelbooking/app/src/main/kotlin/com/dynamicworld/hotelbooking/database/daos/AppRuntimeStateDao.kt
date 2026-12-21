package com.dynamicworld.hotelbooking.database.daos

import androidx.room.*
import com.dynamicworld.hotelbooking.database.entities.AppRuntimeState
import kotlinx.coroutines.flow.Flow

@Dao
interface AppRuntimeStateDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(state: AppRuntimeState)

    @Query("SELECT * FROM app_runtime_state WHERE key = :key")
    suspend fun get(key: String): AppRuntimeState?

    @Query("SELECT * FROM app_runtime_state WHERE key = :key")
    fun observe(key: String): Flow<AppRuntimeState?>

    @Query("SELECT * FROM app_runtime_state ORDER BY key ASC")
    suspend fun getAll(): List<AppRuntimeState>

    @Query("DELETE FROM app_runtime_state")
    suspend fun deleteAll()

    @Query("DELETE FROM app_runtime_state WHERE key = :key")
    suspend fun delete(key: String)
}
