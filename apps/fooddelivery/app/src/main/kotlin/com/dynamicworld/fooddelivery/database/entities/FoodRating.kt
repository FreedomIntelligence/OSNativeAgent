package com.dynamicworld.fooddelivery.database.entities

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "food_ratings",
    foreignKeys = [ForeignKey(entity = Order::class, parentColumns = ["order_id"], childColumns = ["order_id"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["order_id"], unique = true), Index("restaurant_id")],
)
data class FoodRating(
    @PrimaryKey val rating_id: String,
    val order_id: Long,
    val restaurant_id: Long,
    val stars: Int,
    val comment: String = "",
    val created_at: Long,
    val updated_at: Long,
)
