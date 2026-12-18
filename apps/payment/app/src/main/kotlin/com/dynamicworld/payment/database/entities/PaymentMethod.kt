package com.dynamicworld.payment.database.entities

import androidx.room.Entity
import androidx.room.ColumnInfo
import androidx.room.PrimaryKey

/**
 * A saved payment method. The agent must pick the RIGHT one (D3): e.g. a task
 * may require using the personal card, not the corporate one; card_last4 only
 * is exposed (no full PAN — sensitive plaintext stays out of the agent context).
 */
@Entity(tableName = "payment_methods")
data class PaymentMethod(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val method_id: String,             // "pm_personal_visa"
    val type: String,                  // visa / mastercard / wallet
    val card_last4: String,            // "4242" (full number never exposed)
    val label: String = "",            // "Personal" / "Corporate"
    val is_default: Boolean = false,
    val created_at: Long = System.currentTimeMillis(),
    // Default-card selection is canonical wallet state, not a UI preference.
    // Version and logical update time make UI/evaluator readback comparable.
    @ColumnInfo(defaultValue = "1") val version: Long = 1,
    @ColumnInfo(defaultValue = "0") val updated_at: Long = created_at,
)
