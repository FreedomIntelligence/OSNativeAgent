package com.dynamicworld.smarthome.database.daos

import androidx.room.*
import com.dynamicworld.smarthome.database.entities.AuditEvent
import kotlinx.coroutines.flow.Flow

@Dao
interface AuditEventDao {
    @Query("SELECT * FROM audit_events ORDER BY timestamp DESC")
    fun observeAll(): Flow<List<AuditEvent>>

    @Query("SELECT * FROM audit_events ORDER BY timestamp ASC")
    suspend fun getAll(): List<AuditEvent>

    @Query("SELECT * FROM audit_events WHERE episode_id = :episodeId ORDER BY timestamp ASC")
    suspend fun getEventsForEpisode(episodeId: String): List<AuditEvent>

    @Query("SELECT * FROM audit_events WHERE episode_id = :episodeId AND event_type = :eventType ORDER BY timestamp ASC")
    suspend fun getEventsByType(episodeId: String, eventType: String): List<AuditEvent>

    @Insert
    suspend fun insert(event: AuditEvent): Long

    @Query("DELETE FROM audit_events WHERE episode_id = :episodeId")
    suspend fun deleteForEpisode(episodeId: String)

    @Query("DELETE FROM audit_events")
    suspend fun deleteAll()
}
