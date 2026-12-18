package com.dynamicworld.fooddelivery.database.entities

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "food_support_requests", foreignKeys = [ForeignKey(entity = Order::class, parentColumns = ["order_id"], childColumns = ["order_id"], onDelete = ForeignKey.CASCADE)], indices = [Index("order_id")])
data class FoodSupportRequest(
    @PrimaryKey val support_id: String,
    val order_id: Long,
    val topic: String,
    val message: String,
    val status: String = "open",
    val created_at: Long,
    val updated_at: Long,
)
