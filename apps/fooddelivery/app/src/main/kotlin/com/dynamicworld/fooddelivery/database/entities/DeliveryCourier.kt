package com.dynamicworld.fooddelivery.database.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/** A fictional, evaluator-seeded actor in the canonical synthetic world. */
@Entity(tableName = "delivery_couriers")
data class DeliveryCourier(
    @PrimaryKey val courier_id: String,
    val display_name: String,
    val vehicle_type: String,
    val rating: Double,
    val completed_deliveries: Int,
    val avatar_key: String,
    @ColumnInfo(defaultValue = "1") val fictional_profile: Boolean = true,
    @ColumnInfo(defaultValue = "1") val resource_version: Int = 1,
    val updated_at: Long,
)
