package com.dynamicworld.smarthome.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** User-authored routine definition. Device state is resolved at run time. */
@Entity(tableName = "routines")
data class Routine(
    @PrimaryKey val routine_id: String,
    val title: String,
    val trigger: String,
    val description: String,
    val actions_json: String,
    val enabled: Int = 1,
    val created_at: Long,
    val updated_at: Long,
)
