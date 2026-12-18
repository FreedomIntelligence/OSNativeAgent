package com.dynamicworld.sms.database.daos

import androidx.room.*
import com.dynamicworld.sms.database.entities.AppRuntimeState

@Dao
interface AppRuntimeStateDao {
    @Query("SELECT * FROM app_runtime_state")
    suspend fun getAll(): List<AppRuntimeState>

    @Query("SELECT * FROM app_runtime_state WHERE key = :key LIMIT 1")
    suspend fun getByKey(key: String): AppRuntimeState?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(state: AppRuntimeState)

    @Query("DELETE FROM app_runtime_state")
    suspend fun deleteAll()
}
