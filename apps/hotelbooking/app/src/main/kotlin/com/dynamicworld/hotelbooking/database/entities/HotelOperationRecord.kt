package com.dynamicworld.hotelbooking.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** Durable idempotency and receipt record for every Hotel domain operation. */
@Entity(tableName = "hotel_operations")
data class HotelOperationRecord(
    @PrimaryKey val operation_id: String,
    val operation_type: String,
    val booking_id: Long,
    val request_fingerprint: String,
    val status: String,
    val before_version: Int = 0,
    val after_version: Int = 0,
    val receipt_json: String = "{}",
    val timestamp: Long = System.currentTimeMillis(),
)
