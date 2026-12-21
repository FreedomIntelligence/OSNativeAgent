package com.dynamicworld.ticketbooking.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.dynamicworld.ticketbooking.database.entities.AuditEvent

@Dao
interface AuditEventDao {
    @Insert
    fun insert(event: AuditEvent)

    @Query("SELECT * FROM audit_events ORDER BY id DESC")
    fun getAll(): List<AuditEvent>

    @Query("DELETE FROM audit_events")
    fun deleteAll()
}
