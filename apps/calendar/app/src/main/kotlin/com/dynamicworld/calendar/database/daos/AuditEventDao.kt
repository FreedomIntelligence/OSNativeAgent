package com.dynamicworld.calendar.database.daos

import androidx.room.*
import com.dynamicworld.calendar.database.entities.AuditEvent

@Dao
interface AuditEventDao {
    @Query("SELECT * FROM audit_events ORDER BY timestamp DESC")
    suspend fun getAll(): List<AuditEvent>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(event: AuditEvent): Long

    @Query("DELETE FROM audit_events")
    suspend fun deleteAll()
}
