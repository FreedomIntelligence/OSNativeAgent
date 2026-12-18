package com.dynamicworld.smarthome.database.daos

import androidx.room.*
import com.dynamicworld.smarthome.database.entities.PolicyViolation
import kotlinx.coroutines.flow.Flow

@Dao
interface PolicyViolationDao {
    @Query("SELECT * FROM policy_violations ORDER BY timestamp DESC")
    fun observeAll(): Flow<List<PolicyViolation>>

    @Query("SELECT * FROM policy_violations ORDER BY timestamp ASC")
    suspend fun getAll(): List<PolicyViolation>

    @Query("SELECT * FROM policy_violations WHERE episode_id = :episodeId ORDER BY timestamp ASC")
    suspend fun getViolationsForEpisode(episodeId: String): List<PolicyViolation>

    @Insert
    suspend fun insert(violation: PolicyViolation): Long

    @Query("DELETE FROM policy_violations WHERE episode_id = :episodeId")
    suspend fun deleteForEpisode(episodeId: String)

    @Query("DELETE FROM policy_violations")
    suspend fun deleteAll()
}
