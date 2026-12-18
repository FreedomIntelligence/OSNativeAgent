package com.dynamicworld.calendar.database.entities

import androidx.room.Entity
import androidx.room.ColumnInfo
import androidx.room.PrimaryKey

/** Durable idempotency/receipt record for every domain operation. */
@Entity(tableName = "calendar_operations")
data class CalendarOperationRecord(
    @PrimaryKey val operation_id: String,
    val operation_type: String,
    val event_id: String,
    val request_fingerprint: String,
    val status: String,
    val before_version: Int = 0,
    val after_version: Int = 0,
    val receipt_json: String = "{}",
    val timestamp: Long,
    @ColumnInfo(defaultValue = "0") val observed_at_ms: Long = System.currentTimeMillis(),
)
