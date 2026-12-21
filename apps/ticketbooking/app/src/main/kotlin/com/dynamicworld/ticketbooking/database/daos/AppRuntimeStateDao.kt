package com.dynamicworld.ticketbooking.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.ticketbooking.database.entities.AppRuntimeState
import kotlinx.coroutines.flow.Flow

@Dao
interface AppRuntimeStateDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(state: AppRuntimeState)

    @Query("SELECT * FROM app_runtime_state")
    fun getAll(): List<AppRuntimeState>

    @Query("SELECT * FROM app_runtime_state")
    fun observeAll(): Flow<List<AppRuntimeState>>

    @Query("SELECT * FROM app_runtime_state WHERE `key` = :key LIMIT 1")
    fun get(key: String): AppRuntimeState?

    @Query("DELETE FROM app_runtime_state")
    fun deleteAll()

    @Query("DELETE FROM app_runtime_state WHERE `key` = :key")
    fun delete(key: String)
}
