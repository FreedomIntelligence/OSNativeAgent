package com.dynamicworld.fooddelivery.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.ForeignKey
import androidx.room.Index

@Entity(
    tableName = "order_items",
    foreignKeys = [
        ForeignKey(
            entity = Order::class,
            parentColumns = ["order_id"],
            childColumns = ["order_id"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = MenuItem::class,
            parentColumns = ["item_id"],
            childColumns = ["menu_item_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("order_id"), Index("menu_item_id")],
)
data class OrderItem(
    @PrimaryKey(autoGenerate = true)
    val item_id: Long = 0,
    val order_id: Long,
    val menu_item_id: Long,
    val quantity: Int,
    val unit_price: Double,
    val special_instructions: String = ""
)
