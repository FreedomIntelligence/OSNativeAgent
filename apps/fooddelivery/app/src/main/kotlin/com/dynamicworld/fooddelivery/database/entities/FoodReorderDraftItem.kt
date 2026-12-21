package com.dynamicworld.fooddelivery.database.entities

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "food_reorder_draft_items",
    foreignKeys = [ForeignKey(entity = FoodReorderDraft::class, parentColumns = ["draft_id"], childColumns = ["draft_id"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("draft_id"), Index("menu_item_id")],
)
data class FoodReorderDraftItem(
    @PrimaryKey val draft_item_id: String,
    val draft_id: String,
    val menu_item_id: Long,
    val quantity: Int,
    val original_unit_price: Double,
    val current_unit_price: Double,
    val special_instructions: String = "",
    val availability: String,
)
