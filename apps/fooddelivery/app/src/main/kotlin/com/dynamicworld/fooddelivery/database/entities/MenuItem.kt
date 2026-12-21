package com.dynamicworld.fooddelivery.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.ForeignKey
import androidx.room.Index

@Entity(
    tableName = "menu_items",
    foreignKeys = [
        ForeignKey(
            entity = Restaurant::class,
            parentColumns = ["restaurant_id"],
            childColumns = ["restaurant_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("restaurant_id")],
)
data class MenuItem(
    @PrimaryKey(autoGenerate = true)
    val item_id: Long = 0,
    val restaurant_id: Long,
    val name: String,
    val description: String,
    val price: Double,
    val category: String,
    val is_available: Boolean = true,
    val stock_count: Int = 20,
    val resource_version: Int = 1,
    val updated_at: Long = System.currentTimeMillis(),
    val image_role: String = "rice_bowl",
)
