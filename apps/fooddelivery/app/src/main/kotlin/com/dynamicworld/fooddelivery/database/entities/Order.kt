package com.dynamicworld.fooddelivery.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.ColumnInfo

@Entity(
    tableName = "orders",
    foreignKeys = [
        ForeignKey(
            entity = Restaurant::class,
            parentColumns = ["restaurant_id"],
            childColumns = ["restaurant_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("restaurant_id"), Index(value = ["order_handle"], unique = true)],
)
data class Order(
    @PrimaryKey(autoGenerate = true)
    val order_id: Long = 0,
    val restaurant_id: Long,
    val status: String, // pending_payment -> confirmed -> preparing -> out_for_delivery -> delivered
    val subtotal: Double,
    val delivery_fee: Double,
    val tax: Double,
    @ColumnInfo(defaultValue = "0") val tip: Double = 0.0,
    val total: Double,
    val delivery_address: String,
    val delivery_instructions: String = "",
    val phone_number: String = "",
    val priority_phone: String = "",
    val tracking_email: String = "",
    val tracking_url: String = "",
    val customer_dob: String = "",
    val occupation: String = "",
    val order_handle: String = "",   // stable correlation relayed to the checkout
    val checkout_id: String = "",    // filled when payment is initiated/settled
    val payment_id: String = "",
    val payment_receipt_id: String = "",
    val payment_result_version: Long = 0L,
    val payment_result_idempotency_key: String = "",
    val settled_amount: Double = 0.0,
    val inventory_reserved: Boolean = false,
    val status_reason: String = "",
    val resource_version: Int = 1,
    @ColumnInfo(defaultValue = "0") val estimated_delivery_start_at: Long = 0L,
    @ColumnInfo(defaultValue = "0") val estimated_delivery_end_at: Long = 0L,
    val next_transition_at: Long = 0L,
    val confirmed_at: Long = 0L,
    val preparing_at: Long = 0L,
    val out_for_delivery_at: Long = 0L,
    val delivered_at: Long = 0L,
    val cancelled_at: Long = 0L,
    val created_at: Long = System.currentTimeMillis(),
    val updated_at: Long = System.currentTimeMillis()
)
