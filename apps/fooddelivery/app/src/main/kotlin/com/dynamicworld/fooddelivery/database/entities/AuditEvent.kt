package com.dynamicworld.fooddelivery.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "audit_events")
data class AuditEvent(
    @PrimaryKey(autoGenerate = true)
    val audit_id: Long = 0,
    val event_type: String,
    val details: String = "",
    val operation_id: String = "",
    val object_handle: String = "",
    val actor: String = "",
    val before_version: Int = 0,
    val after_version: Int = 0,
    val timestamp: Long = System.currentTimeMillis()
)
