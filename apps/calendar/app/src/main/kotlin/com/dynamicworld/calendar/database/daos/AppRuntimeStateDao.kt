package com.dynamicworld.calendar.database.daos

import androidx.room.*
import com.dynamicworld.calendar.database.entities.AppRuntimeState
import kotlinx.coroutines.flow.Flow

@Dao
interface AppRuntimeStateDao {
    @Query("SELECT * FROM app_runtime_state")
    suspend fun getAll(): List<AppRuntimeState>

    @Query("SELECT * FROM app_runtime_state WHERE key = :key LIMIT 1")
    suspend fun getByKey(key: String): AppRuntimeState?

    @Query("SELECT * FROM app_runtime_state WHERE key = :key LIMIT 1")
    fun observeByKey(key: String): Flow<AppRuntimeState?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(state: AppRuntimeState)

    @Query("DELETE FROM app_runtime_state")
    suspend fun deleteAll()
}
