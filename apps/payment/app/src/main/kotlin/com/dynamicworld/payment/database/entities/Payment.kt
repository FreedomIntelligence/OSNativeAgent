package com.dynamicworld.payment.database.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * A committed, versioned payment. Production rows are created only by the
 * review-and-confirm GUI and are uniquely bound to one checkout/order.
 */
@Entity(
    tableName = "payments",
    indices = [Index(value = ["checkout_id"], unique = true)]
)
data class Payment(
    @PrimaryKey val payment_id: String,
    val checkout_id: String,           // which pending checkout was settled
    val order_handle: String,          // business order credential carried through
    val method_id: String,             // which payment method was used
    val amount: Double,
    val user_confirmed: Boolean = true,
    val status: String = "completed",
    val version: Long = 1,
    val receipt_id: String,
    val created_at: Long,
)
