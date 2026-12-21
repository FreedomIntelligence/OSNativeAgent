package com.dynamicworld.hotelbooking.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** Canonical saved membership shared by list, detail, map, restart and readback. */
@Entity(tableName = "saved_hotels")
data class SavedHotelState(
    @PrimaryKey val hotel_id: Long,
    val saved: Boolean = true,
    val resource_version: Int = 1,
    val updated_at: Long = System.currentTimeMillis(),
)
