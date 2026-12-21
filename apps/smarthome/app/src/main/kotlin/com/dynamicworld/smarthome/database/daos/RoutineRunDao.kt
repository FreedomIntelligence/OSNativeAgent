package com.dynamicworld.smarthome.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.smarthome.database.entities.RoutineRun
import kotlinx.coroutines.flow.Flow

@Dao
interface RoutineRunDao {
    @Query("SELECT * FROM routine_runs ORDER BY completed_at DESC")
    fun observeAll(): Flow<List<RoutineRun>>

    @Query("SELECT * FROM routine_runs ORDER BY completed_at DESC")
    suspend fun getAll(): List<RoutineRun>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(run: RoutineRun)

    @Query("DELETE FROM routine_runs")
    suspend fun deleteAll()
}
