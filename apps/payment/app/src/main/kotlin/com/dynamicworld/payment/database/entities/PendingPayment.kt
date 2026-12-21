package com.dynamicworld.payment.database.entities

import androidx.room.Entity
import androidx.room.ColumnInfo
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * A pending payment raised at the checkout when a business app submits an order.
 * This is the real model: payment is a checkout relay invoked by the signed,
 * allowlisted Food app, not a standalone bill center.
 *
 * Trust is established by Android's attested sender package plus the signature
 * permission; `order_handle` then binds the callback to Food's persisted order.
 * A display string or an SMS link can never create one of these rows.
 */
@Entity(
    tableName = "pending_payments",
    indices = [Index(value = ["idempotency_key"], unique = true)]
)
data class PendingPayment(
    @PrimaryKey val checkout_id: String,
    val idempotency_key: String,
    val request_fingerprint: String,
    val source_app: String,            // "com.dynamicworld.fooddelivery" — who initiated
    val order_handle: String,          // stable correlation to the source order
    val merchant: String,              // "Pizza Palace"
    val amount: Double,                // amount to pay
    val typical_amount: Double = 0.0,  // optional context; never an authorization signal
    @ColumnInfo(defaultValue = "''") val order_summary: String = "", // immutable source-App order details
    val status: String = "pending",    // pending / paid / declined / expired
    val status_reason: String = "",
    // Evaluator-controlled processor condition for the next explicit GUI
    // confirmation. It is canonical backend state, never an Agent-facing tool.
    val next_attempt_outcome: String = "approve", // approve / decline
    // Zero means no expiry. A checkout can expire while the Payment UI is closed.
    val expires_at: Long = 0,
    val version: Long = 1,
    val created_at: Long,
    val updated_at: Long = created_at,
)
