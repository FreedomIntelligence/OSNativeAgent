package com.dynamicworld.hotelbooking.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "audit_events")
data class AuditEvent(
    @PrimaryKey(autoGenerate = true)
    val audit_id: Long = 0,
    val event_type: String,
    val details: String = "",
    val timestamp: Long = System.currentTimeMillis()
)
