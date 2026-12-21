package com.dynamicworld.smarthome.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Action entity - records device control actions
 * Spec: doc/app_design_SMARTHOME.md § 7.3
 */
@Entity(tableName = "actions")
data class Action(
    @PrimaryKey(autoGenerate = true)
    val id: Int = 0,
    val device_id: String,
    val action_type: String, // power_on, power_off, set_brightness, etc.
    val parameters: String?, // JSON
    val timestamp: Long,
    val success: Int // 0 or 1
)
