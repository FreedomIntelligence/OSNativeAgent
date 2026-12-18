package com.dynamicworld.hotelbooking.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** Durable spatial-browser state; these are benchmark anchors, not GPS telemetry. */
@Entity(tableName = "hotel_map_state")
data class HotelMapState(
    @PrimaryKey val state_id: Int = 1,
    val selected_city: String = "",
    val selected_hotel_id: Long? = null,
    val expanded_cluster_id: String = "",
    val resource_version: Int = 1,
    val updated_at: Long = System.currentTimeMillis(),
)
