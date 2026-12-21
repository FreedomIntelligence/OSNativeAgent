package com.dynamicworld.calendar.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "audit_events")
data class AuditEvent(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val event_id: String,
    val event_type: String,            // create_event, update_event, delete_event, check_conflict
    val details: String,               // JSON
    val timestamp: Long,
)
