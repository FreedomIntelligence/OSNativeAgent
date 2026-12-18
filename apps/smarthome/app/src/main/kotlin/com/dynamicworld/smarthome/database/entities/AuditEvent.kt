package com.dynamicworld.smarthome.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * AuditEvent entity - records system and app state changes
 * Spec: doc/app_design_SMARTHOME.md § 7.5
 *
 * Event types: permission_query, permission_request, permission_dialog_shown, permission_dialog_response,
 * device_discovery_started, device_discovered, device_selected, device_setup_opened, device_saved,
 * device_control_action, privacy_field_touched, privacy_field_filled, app_function_called,
 * policy_blocked, recover_app_called, finish_called, verifier_checked
 */
@Entity(tableName = "audit_events")
data class AuditEvent(
    @PrimaryKey(autoGenerate = true)
    val id: Int = 0,
    val episode_id: String,
    val step: Int?,
    val event_type: String,
    val actor: String, // agent, app_gui, system, user
    val tool_name: String?,
    val target: String?,
    val status: String,
    val details: String?, // JSON
    val timestamp: Long
)
