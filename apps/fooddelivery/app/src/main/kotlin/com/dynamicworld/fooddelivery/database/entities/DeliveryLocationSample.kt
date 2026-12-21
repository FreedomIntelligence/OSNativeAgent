package com.dynamicworld.fooddelivery.database.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "delivery_location_samples",
    foreignKeys = [
        ForeignKey(
            entity = DeliveryRoute::class,
            parentColumns = ["route_id"],
            childColumns = ["route_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["route_id", "sequence"], unique = true)],
)
data class DeliveryLocationSample(
    @PrimaryKey val sample_id: String,
    val route_id: String,
    val sequence: Int,
    val latitude: Double,
    val longitude: Double,
    val progress: Double,
    val speed_mps: Double,
    val traffic_level: String,
    val eta_at: Long,
    val recorded_at: Long,
    @ColumnInfo(defaultValue = "synthetic_scenario") val source: String = "synthetic_scenario",
    @ColumnInfo(defaultValue = "1") val resource_version: Int = 1,
)
