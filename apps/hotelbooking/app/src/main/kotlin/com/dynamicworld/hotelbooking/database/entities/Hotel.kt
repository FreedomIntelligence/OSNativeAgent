package com.dynamicworld.hotelbooking.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "hotels")
data class Hotel(
    @PrimaryKey(autoGenerate = true)
    val hotel_id: Long = 0,
    val name: String,
    val location: String,
    val rating: Double,
    val price_per_night: Double,
    val amenities: String, // JSON array
    val available_rooms: Int,
    val is_available: Boolean = true,
    /** Stable property-level visual identity; UI must not infer imagery from row position. */
    val photo_key: String = "property_grand_bund",
)
