package com.dynamicworld.hotelbooking.database.entities

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

/** Canonical rate and remaining stock for one room SKU on one stay night. */
@Entity(
    tableName = "room_night_inventory",
    primaryKeys = ["room_id", "stay_date"],
    foreignKeys = [
        ForeignKey(
            entity = RoomOffer::class,
            parentColumns = ["room_id"],
            childColumns = ["room_id"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [Index("room_id"), Index("stay_date")],
)
data class RoomNightInventory(
    val room_id: String,
    /** ISO local hotel night, inclusive check-in and exclusive check-out. */
    val stay_date: String,
    val nightly_rate: Double,
    /** Sellable capacity for this date before booking reservations. */
    val capacity_units: Int,
    /** Remaining capacity after reservations; always in 0..capacity_units. */
    val available_units: Int,
    val resource_version: Int = 1,
    val updated_at: Long,
)
