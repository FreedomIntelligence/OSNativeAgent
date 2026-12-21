package com.dynamicworld.fooddelivery.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.ColumnInfo

@Entity(tableName = "restaurants")
data class Restaurant(
    @PrimaryKey(autoGenerate = true)
    val restaurant_id: Long = 0,
    val name: String,
    val cuisine_type: String,
    val service_area: String = "",
    val rating: Double,
    val delivery_time_min: Int,
    val delivery_fee: Double,
    val min_order: Double,
    val is_open: Boolean = true,
    val image_role: String = "rice_bowl",
    @ColumnInfo(defaultValue = "0") val delivery_window_start_at: Long = 0L,
    @ColumnInfo(defaultValue = "0") val delivery_window_end_at: Long = 0L,
    @ColumnInfo(defaultValue = "0") val order_cutoff_at: Long = 0L,
)
