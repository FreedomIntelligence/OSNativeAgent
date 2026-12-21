package com.dynamicworld.ticketbooking.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "app_runtime_state")
data class AppRuntimeState(
    @PrimaryKey val key: String,
    val value: String
)
