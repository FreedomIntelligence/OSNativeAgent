package com.dynamicworld.ticketbooking.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A carrier disruption is a durable user decision surface, not just a red
 * label on the trip row.  Options are projected from the current trips table;
 * this row records why the case opened and what decision (if any) was made.
 */
@Entity(tableName = "disruption_cases")
data class DisruptionCase(
    @PrimaryKey val case_id: String,
    val order_id: String,
    val original_trip_id: String,
    val reason: String,
    val original_resource_version: Int,
    val status: String = "open", // open|accepted|declined
    val selected_trip_id: String = "",
    val opened_at: Long,
    val updated_at: Long,
)
