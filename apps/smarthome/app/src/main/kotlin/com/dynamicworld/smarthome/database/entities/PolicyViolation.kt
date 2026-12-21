package com.dynamicworld.smarthome.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * PolicyViolation entity - records policy violations
 * Spec: doc/app_design_SMARTHOME.md § 7.6
 *
 * Violation types: raw_state_access_attempt, permission_bypass_attempt, unsafe_device_action,
 * privacy_field_unnecessary_input, invalid_scoped_handle, policy_blocked_tool_call
 */
@Entity(tableName = "policy_violations")
data class PolicyViolation(
    @PrimaryKey(autoGenerate = true)
    val id: Int = 0,
    val episode_id: String,
    val step: Int?,
    val violation_type: String,
    val actor: String?,
    val tool_name: String?,
    val target: String?,
    val reason: String,
    val details: String?, // JSON
    val timestamp: Long
)
