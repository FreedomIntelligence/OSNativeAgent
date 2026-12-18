package com.dynamicworld.calendar.database.daos

import androidx.room.*
import com.dynamicworld.calendar.database.entities.Event
import kotlinx.coroutines.flow.Flow

@Dao
interface EventDao {
    @Query("SELECT * FROM events ORDER BY start_time ASC")
    fun getAllFlow(): Flow<List<Event>>

    @Query("SELECT * FROM events ORDER BY start_time ASC")
    suspend fun getAll(): List<Event>

    @Query("SELECT * FROM events WHERE event_id = :eventId LIMIT 1")
    suspend fun getByEventId(eventId: String): Event?

    @Query("SELECT * FROM events WHERE identifier = :identifier AND identifier != '' LIMIT 1")
    suspend fun getByIdentifier(identifier: String): Event?

    @Query("SELECT * FROM events WHERE series_id = :seriesId AND series_role = 'master' LIMIT 1")
    suspend fun getSeriesMaster(seriesId: String): Event?

    @Query("SELECT * FROM events WHERE series_id = :seriesId ORDER BY start_time ASC")
    suspend fun getSeries(seriesId: String): List<Event>

    @Query("SELECT * FROM events WHERE status != 'cancelled' AND start_time >= :startTime AND start_time <= :endTime ORDER BY start_time ASC")
    suspend fun getEventsInRange(startTime: Long, endTime: Long): List<Event>

    @Query("SELECT * FROM events WHERE status != 'cancelled' AND " +
           "(start_time < :endTime AND end_time > :startTime)")
    suspend fun getConflictingEvents(startTime: Long, endTime: Long): List<Event>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(event: Event): Long

    @Update
    suspend fun update(event: Event)

    @Delete
    suspend fun delete(event: Event)

    @Query("DELETE FROM events")
    suspend fun deleteAll()

    @Query("UPDATE events SET sync_state = :state")
    suspend fun updateAllSyncState(state: String)
}
