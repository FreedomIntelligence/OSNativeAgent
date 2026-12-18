package com.dynamicworld.ticketbooking.database.entities

import androidx.room.Entity
import androidx.room.ColumnInfo
import androidx.room.PrimaryKey

/**
 * A placed ticket order. Created at BOOK_TICKET (status=pending_payment) with an
 * order_handle credential that is relayed to the payment app's checkout. status
 * advances to "paid" only after the payment settles and MARK_PAID is called.
 */
@Entity(tableName = "ticket_orders")
data class TicketOrder(
    @PrimaryKey val order_id: String,        // "ticket_order_<ts>"
    val trip_id: String,
    val mode: String,
    val carrier: String,
    val origin: String,
    val destination: String,
    val depart_ts: Long,
    val cabin_class: String,
    /** Total amount committed to Payment for all travelers. */
    val price: Double,
    /** Immutable fare per traveler before multiplying by traveler_count. */
    val unit_price: Double = price,
    val traveler_count: Int = 1,
    val passenger: String = "",
    val seat_preference: String = "no_preference", // no_preference|window|aisle|quiet
    val document_type: String = "not_provided",
    val document_last4: String = "",
    val contact_email: String = "",
    val baggage_selection: String = "cabin_bag",
    val fare_policy_acknowledged: Boolean = false,
    val quote_resource_version: Int = 0,
    val fare_brand_snapshot: String = "Standard",
    val baggage_policy_snapshot: String = "",
    val change_policy_snapshot: String = "",
    val refund_policy_snapshot: String = "",
    val status: String = "pending_payment",  // pending_payment|paid|refund_pending|refunded|cancelled
    val order_handle: String = "",           // payment credential relayed to checkout
    val checkout_id: String = "",            // filled back after payment INITIATE/settle
    val payment_id: String = "",
    val payment_receipt_id: String = "",
    val payment_result_version: Long = 0L,
    val payment_result_idempotency_key: String = "",
    val settled_amount: Double = 0.0,
    val created_at: Long,
    /** Journey fulfillment is not the same thing as payment/order state. */
    val journey_status: String = "upcoming", // upcoming|in_progress|completed|disrupted
    val updated_at: Long,
    val fare_quote_json: String = "",
    val booking_request_id: String = "",
    val booking_request_fingerprint: String = "",
    @ColumnInfo(defaultValue = "''") val document_number: String = "",
)
