package com.dynamicworld.smarthome.database.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Device entity - stores IoT device information
 * Spec: doc/app_design_SMARTHOME.md § 7.1
 */
@Entity(tableName = "devices")
data class Device(
    @PrimaryKey(autoGenerate = true)
    val id: Int = 0,
    val device_id: String,
    val name: String?,
    val type: String, // bulb, plug, camera, heater, lock, router
    val room: String?,
    val status: String, // online, offline, error
    val state: String?, // JSON: {"power": "on", "brightness": 80, ...}
    val discoverable: Int = 0, // 0 or 1
    val added: Int = 0, // 0 or 1
    @ColumnInfo(defaultValue = "0")
    val favorite: Int = 0, // 0 or 1; user-pinned to the home overview
    val resource_version: Long = 1,
    val created_at: Long,
    val updated_at: Long
)
