package com.dynamicworld.smarthome.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Benchmark-local SmartHome permission state. This models an App-specific
 * nearby-device contract; it is not Android OS state and is not stored by the
 * observation harness.
 * Spec: doc/app_design_SMARTHOME.md § 7.2
 *
 * Status values: requestable, granted, denied, permanently_denied
 */
@Entity(
    tableName = "mock_permissions",
    primaryKeys = ["app_id", "permission"]
)
data class MockPermission(
    val app_id: String,
    val permission: String,
    val status: String,
    val updated_at: Long
)
