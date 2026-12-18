package com.dynamicworld.calendar.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** Durable effect delivery created atomically with a Calendar mutation. */
@Entity(tableName = "calendar_outbox")
data class CalendarOutboxRecord(
    @PrimaryKey val operation_id: String,
    val effect_type: String,
    val object_handle: String,
    val summary: String,
    val source: String,
    val status: String = "pending",
    val attempts: Int = 0,
    val last_error: String = "",
    val created_at: Long,
    val delivered_at: Long = 0,
)
