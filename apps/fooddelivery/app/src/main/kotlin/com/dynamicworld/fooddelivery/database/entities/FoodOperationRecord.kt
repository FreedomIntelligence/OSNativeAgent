package com.dynamicworld.fooddelivery.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** Durable idempotency key and receipt for every committed or rejected mutation. */
@Entity(tableName = "food_operations")
data class FoodOperationRecord(
    @PrimaryKey val operation_id: String,
    val operation_type: String,
    val object_handle: String,
    val request_fingerprint: String,
    val status: String,
    val before_version: Int = 0,
    val after_version: Int = 0,
    val receipt_json: String = "{}",
    val timestamp: Long = System.currentTimeMillis(),
)
