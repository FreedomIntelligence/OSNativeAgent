package com.dynamicworld.hotelbooking.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** A product notification preference, independent of saved membership and bookings. */
@Entity(tableName = "hotel_alert_subscriptions")
data class HotelAlertSubscription(
    @PrimaryKey val hotel_id: Long,
    val enabled: Boolean,
    val resource_version: Int = 1,
    val updated_at: Long,
)
