package com.dynamicworld.fooddelivery.database.entities

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "food_reorder_drafts",
    foreignKeys = [ForeignKey(entity = Order::class, parentColumns = ["order_id"], childColumns = ["source_order_id"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["source_order_id"], unique = true), Index("restaurant_id")],
)
data class FoodReorderDraft(
    @PrimaryKey val draft_id: String,
    val source_order_id: Long,
    val restaurant_id: Long,
    val delivery_address: String,
    val status: String,
    val conflict_summary: String = "",
    val current_subtotal: Double,
    val created_at: Long,
    val updated_at: Long,
)
