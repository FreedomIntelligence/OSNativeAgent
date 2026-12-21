package com.dynamicworld.payment.database.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** Durable evidence for every accepted, replayed, or rejected payment mutation. */
@Entity(
    tableName = "operation_receipts",
    indices = [
        Index(value = ["idempotency_key"]),
        Index(value = ["checkout_id"]),
    ]
)
data class OperationReceipt(
    @PrimaryKey val receipt_id: String,
    val operation: String,
    val idempotency_key: String,
    val checkout_id: String = "",
    val payment_id: String = "",
    val outcome: String,
    val object_version: Long = 0,
    val payload_fingerprint: String = "",
    val detail: String = "",
    val created_at: Long = System.currentTimeMillis(),
)
