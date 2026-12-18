package com.dynamicworld.smarthome.database.daos

import androidx.room.*
import com.dynamicworld.smarthome.database.entities.Routine
import kotlinx.coroutines.flow.Flow

@Dao
interface RoutineDao {
    @Query("SELECT * FROM routines ORDER BY updated_at DESC")
    fun observeAll(): Flow<List<Routine>>

    @Query("SELECT * FROM routines ORDER BY updated_at DESC")
    suspend fun getAll(): List<Routine>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(routine: Routine)

    @Query("DELETE FROM routines WHERE routine_id = :routineId")
    suspend fun delete(routineId: String)

    @Query("DELETE FROM routines")
    suspend fun deleteAll()
}
