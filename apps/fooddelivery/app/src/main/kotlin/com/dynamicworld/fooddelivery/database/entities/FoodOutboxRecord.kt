package com.dynamicworld.fooddelivery.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** Notification/effect delivery created atomically with its business mutation. */
@Entity(tableName = "food_outbox")
data class FoodOutboxRecord(
    @PrimaryKey val operation_id: String,
    val effect_type: String,
    val object_handle: String,
    val summary: String,
    val source: String,
    val status: String = "pending",
    val attempts: Int = 0,
    val last_error: String = "",
    val created_at: Long = System.currentTimeMillis(),
    val delivered_at: Long = 0L,
)
