package com.dynamicworld.fooddelivery.database.daos

import androidx.room.*
import com.dynamicworld.fooddelivery.database.entities.AuditEvent

@Dao
interface AuditEventDao {
    @Insert
    suspend fun insert(event: AuditEvent)

    @Query("SELECT * FROM audit_events ORDER BY timestamp DESC LIMIT 100")
    suspend fun getRecent(): List<AuditEvent>

    @Query("DELETE FROM audit_events")
    suspend fun deleteAll()
}
