package com.dynamicworld.hotelbooking.database.entities

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "room_offers",
    foreignKeys = [
        ForeignKey(
            entity = Hotel::class,
            parentColumns = ["hotel_id"],
            childColumns = ["hotel_id"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [Index("hotel_id")],
)
data class RoomOffer(
    @PrimaryKey val room_id: String,
    val hotel_id: Long,
    val name: String,
    val bed_config: String,
    val max_guests: Int,
    val price_per_night: Double,
    val available_units: Int,
    val breakfast_included: Boolean,
    val cancellation_policy: String,
    val amenity_summary: String,
    val photo_key: String,
    val resource_version: Int = 1,
    val updated_at: Long,
)
