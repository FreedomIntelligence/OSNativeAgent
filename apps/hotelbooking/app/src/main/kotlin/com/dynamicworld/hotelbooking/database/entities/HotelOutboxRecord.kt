package com.dynamicworld.hotelbooking.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** Effect delivery created in the same transaction as its Hotel mutation. */
@Entity(tableName = "hotel_outbox")
data class HotelOutboxRecord(
    @PrimaryKey val operation_id: String,
    val effect_type: String,
    val object_handle: String,
    val summary: String,
    val source: String,
    val status: String = "pending",
    val attempts: Int = 0,
    val last_error: String = "",
    val created_at: Long = System.currentTimeMillis(),
    val delivered_at: Long = 0,
)
