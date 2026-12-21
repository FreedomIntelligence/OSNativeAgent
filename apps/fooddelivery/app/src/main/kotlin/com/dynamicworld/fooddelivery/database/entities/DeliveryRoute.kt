package com.dynamicworld.fooddelivery.database.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "delivery_routes",
    foreignKeys = [
        ForeignKey(
            entity = DeliveryAssignment::class,
            parentColumns = ["assignment_id"],
            childColumns = ["assignment_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["assignment_id"], unique = true)],
)
data class DeliveryRoute(
    @PrimaryKey val route_id: String,
    val assignment_id: String,
    val origin_label: String,
    val destination_label: String,
    val distance_m: Int,
    val planned_duration_s: Int,
    val traffic_level: String,
    val eta_at: Long,
    @ColumnInfo(defaultValue = "-1") val current_sample_sequence: Int = -1,
    @ColumnInfo(defaultValue = "0") val current_progress: Double = 0.0,
    @ColumnInfo(defaultValue = "0") val current_latitude: Double = 0.0,
    @ColumnInfo(defaultValue = "0") val current_longitude: Double = 0.0,
    @ColumnInfo(defaultValue = "1") val resource_version: Int = 1,
    val updated_at: Long,
)
