package com.dynamicworld.hotelbooking.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "app_runtime_state")
data class AppRuntimeState(
    @PrimaryKey
    val key: String,
    val value: String,
    val updated_at: Long = System.currentTimeMillis()
)
