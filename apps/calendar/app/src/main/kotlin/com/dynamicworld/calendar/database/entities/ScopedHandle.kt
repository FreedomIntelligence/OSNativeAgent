package com.dynamicworld.calendar.database.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "scoped_handles",
    indices = [
        Index(value = ["handle"], unique = true),
        Index(value = ["raw_id", "handle_type"], unique = true),
    ],
)
data class ScopedHandle(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val handle: String,                // event_handle_1
    val raw_id: String,                // evt_20260504_001
    val handle_type: String,           // "event", "notification"
    val created_at: Long,
)
