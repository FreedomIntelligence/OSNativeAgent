package com.dynamicworld.hotelbooking.database.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.ForeignKey

@Entity(
    tableName = "bookings",
    foreignKeys = [
        ForeignKey(
            entity = Hotel::class,
            parentColumns = ["hotel_id"],
            childColumns = ["hotel_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["hotel_id"])],
)
data class Booking(
    @PrimaryKey(autoGenerate = true)
    val booking_id: Long = 0,
    val hotel_id: Long,
    val guest_name: String,
    val guest_phone: String,
    val guest_email: String = "",
    val check_in_date: String,
    val check_out_date: String,
    val num_guests: Int,
    val num_rooms: Int,
    val room_id: String = "",
    val room_name: String = "",
    val room_bed_config: String = "",
    val room_max_guests: Int = 0,
    val room_rate_per_night: Double = 0.0,
    val total_price: Double,
    val special_requests: String = "",
    val passport_number: String = "",
    val customer_dob: String = "",
    val occupation: String = "",
    val loyalty_id: String = "",
    val status: String, // pending_payment, paid, confirmed, refund_pending, refunded, cancelled
    val order_handle: String = "",   // payment credential relayed to the checkout
    val checkout_id: String = "",    // filled when payment is initiated/settled
    val payment_id: String = "",
    val payment_receipt_id: String = "",
    val payment_result_version: Long = 0L,
    val payment_result_idempotency_key: String = "",
    val settled_amount: Double = 0.0,
    val resource_version: Int = 1,
    /** True only while exact RoomNightInventory rows are reserved for this stay. */
    val inventory_reserved: Boolean = false,
    val created_at: Long = System.currentTimeMillis(),
    val updated_at: Long = System.currentTimeMillis()
)
