package com.dynamicworld.smarthome.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * ScopedHandle entity - maps agent-visible handles to raw IDs
 * Spec: doc/app_design_SMARTHOME.md § 7.7
 *
 * Example: nearby_device_1 -> raw_id=bulb_001, scope=nearby
 */
@Entity(tableName = "scoped_handles")
data class ScopedHandle(
    @PrimaryKey
    val handle: String,
    val raw_id: String,
    val raw_type: String, // device, etc.
    val task_id: String,
    val scope: String, // nearby, added
    val created_at: Long,
    val expires_at: Long?
)
