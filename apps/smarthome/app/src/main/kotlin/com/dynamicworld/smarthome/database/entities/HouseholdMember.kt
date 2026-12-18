package com.dynamicworld.smarthome.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.ColumnInfo

/** Canonical household access record. The current phone is seeded as the owner. */
@Entity(tableName = "household_members")
data class HouseholdMember(
    @PrimaryKey val member_id: String,
    val display_name: String,
    val contact_hint: String,
    val role: String,
    val status: String = "active",
    val revoked_at: Long? = null,
    val status_reason: String? = null,
    val is_current_user: Int = 0,
    @ColumnInfo(defaultValue = "1")
    val resource_version: Long = 1,
    val joined_at: Long,
    val updated_at: Long,
)
