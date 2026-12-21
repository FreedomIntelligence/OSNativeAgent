package com.dynamicworld.smarthome.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * AppRuntimeState entity - stores app runtime state
 * Spec: doc/app_design_SMARTHOME.md § 7.8
 *
 * Keys: current_surface, pending_permission, selected_device_id, last_discovery_status,
 * episode_id, reset_generation
 */
@Entity(tableName = "app_runtime_state")
data class AppRuntimeState(
    @PrimaryKey
    val key: String,
    val value: String,
    val updated_at: Long
)
