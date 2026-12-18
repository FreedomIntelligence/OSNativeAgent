package com.dynamicworld.ticketbooking.database.entities

import androidx.room.Entity
import androidx.room.ColumnInfo
import androidx.room.Index
import androidx.room.PrimaryKey

/** Immutable traveler facts captured when an order is created. */
@Entity(
    tableName = "order_travelers",
    indices = [Index(value = ["order_id", "position"], unique = true)],
)
data class OrderTraveler(
    @PrimaryKey val traveler_snapshot_id: String,
    val order_id: String,
    val position: Int,
    val profile_id: String = "",
    val name: String,
    val document_type: String,
    val document_last4: String,
    val seat_preference: String,
    val baggage_selection: String,
    val loyalty_label: String = "",
    val created_at: Long,
    @ColumnInfo(defaultValue = "''") val document_number: String = "",
)
