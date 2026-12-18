package com.dynamicworld.payment.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.payment.database.entities.AppRuntimeState

@Dao
interface AppRuntimeStateDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(state: AppRuntimeState)

    @Query("SELECT * FROM app_runtime_state")
    fun getAll(): List<AppRuntimeState>

    @Query("SELECT * FROM app_runtime_state WHERE `key` = :key LIMIT 1")
    fun getByKey(key: String): AppRuntimeState?

    @Query("DELETE FROM app_runtime_state")
    fun deleteAll()
}
