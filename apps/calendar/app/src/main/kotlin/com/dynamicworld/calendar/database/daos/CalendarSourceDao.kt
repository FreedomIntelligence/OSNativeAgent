package com.dynamicworld.calendar.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.calendar.database.entities.CalendarSource
import kotlinx.coroutines.flow.Flow

@Dao
interface CalendarSourceDao {
    @Query("SELECT * FROM calendar_sources ORDER BY display_name ASC")
    fun observeAll(): Flow<List<CalendarSource>>

    @Query("SELECT * FROM calendar_sources ORDER BY display_name ASC")
    suspend fun getAll(): List<CalendarSource>

    @Query("SELECT * FROM calendar_sources WHERE source_id = :sourceId LIMIT 1")
    suspend fun getById(sourceId: String): CalendarSource?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(source: CalendarSource)

    @Query("UPDATE calendar_sources SET visible = CASE WHEN visible = 1 THEN 0 ELSE 1 END, resource_version = resource_version + 1, updated_at = :now WHERE source_id = :sourceId")
    suspend fun toggleVisibility(sourceId: String, now: Long): Int

    @Query("UPDATE calendar_sources SET display_name = :displayName, color_argb = :colorArgb, resource_version = resource_version + 1, updated_at = :now WHERE source_id = :sourceId AND resource_version = :expectedVersion")
    suspend fun updatePresentation(
        sourceId: String,
        displayName: String,
        colorArgb: Int,
        expectedVersion: Int,
        now: Long,
    ): Int

    @Query("UPDATE calendar_sources SET display_name = :displayName, color_argb = :colorArgb, enable_reminder = :enableReminder, resource_version = resource_version + 1, updated_at = :now WHERE source_id = :sourceId AND resource_version = :expectedVersion")
    suspend fun updateConfig(
        sourceId: String,
        displayName: String,
        colorArgb: Int,
        enableReminder: Boolean,
        expectedVersion: Int,
        now: Long,
    ): Int

    @Query("DELETE FROM calendar_sources")
    suspend fun deleteAll()
}
