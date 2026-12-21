package com.dynamicworld.ticketbooking.database.entities

import androidx.room.Entity
import androidx.room.ColumnInfo
import androidx.room.PrimaryKey

@Entity(tableName = "traveler_profiles")
data class TravelerProfile(
    @PrimaryKey val traveler_id: String = "traveler_default",
    val name: String,
    val document_type: String,
    val document_last4: String,
    val contact_email: String,
    val seat_preference: String,
    val baggage_preference: String,
    val loyalty_label: String = "",
    val updated_at: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "''") val document_number: String = "",
)
