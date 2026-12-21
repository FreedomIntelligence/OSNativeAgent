package com.dynamicworld.hotelbooking.database.daos

import androidx.room.*
import com.dynamicworld.hotelbooking.database.entities.AuditEvent

@Dao
interface AuditEventDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(event: AuditEvent)

    @Query("SELECT * FROM audit_events ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 50): List<AuditEvent>

    @Query("DELETE FROM audit_events")
    suspend fun deleteAll()
}
