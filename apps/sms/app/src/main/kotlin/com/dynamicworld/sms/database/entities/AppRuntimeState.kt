package com.dynamicworld.sms.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "app_runtime_state")
data class AppRuntimeState(
    @PrimaryKey val key: String,       // episode_id, reset_generation
    val value: String,
    val updated_at: Long = System.currentTimeMillis()
)
