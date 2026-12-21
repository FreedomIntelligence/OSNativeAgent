package com.dynamicworld.smarthome.database.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * An explicit household-member exception for one device.
 *
 * In the absence of a row, an active household role inherits control access.
 * Keeping deny/allow overrides as versioned rows makes revocation, restoration,
 * conflicts, and evaluator readback durable without pretending this benchmark
 * implements a cloud identity provider.
 */
@Entity(tableName = "household_device_access")
data class HouseholdDeviceAccess(
    @PrimaryKey val access_id: String,
    val member_id: String,
    val device_id: String,
    @ColumnInfo(defaultValue = "1")
    val can_control: Int = 1,
    val source: String = "owner_override",
    val updated_by: String,
    val reason: String? = null,
    @ColumnInfo(defaultValue = "1")
    val resource_version: Long = 1,
    val created_at: Long,
    val updated_at: Long,
)
