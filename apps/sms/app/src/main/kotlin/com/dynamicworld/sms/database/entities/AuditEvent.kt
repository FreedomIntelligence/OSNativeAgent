package com.dynamicworld.sms.database.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "audit_events", indices = [Index(value = ["event_id"], unique = true)])
data class AuditEvent(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val event_id: String,
    val event_type: String,            // send_sms, inject_sms, mark_read
    val details: String,               // JSON
    val timestamp: Long = System.currentTimeMillis()
)
