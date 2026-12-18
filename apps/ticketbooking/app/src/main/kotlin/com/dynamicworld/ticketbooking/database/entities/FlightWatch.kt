package com.dynamicworld.ticketbooking.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** Explicit interest in one stored journey; retained if that journey is rescheduled. */
@Entity(tableName = "flight_watches")
data class FlightWatch(@PrimaryKey val trip_id: String, val flight_date: String, val created_at: Long)
