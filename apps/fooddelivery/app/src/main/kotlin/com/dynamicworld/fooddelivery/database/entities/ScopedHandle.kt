package com.dynamicworld.fooddelivery.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "scoped_handles")
data class ScopedHandle(
    @PrimaryKey
    val handle: String,
    val entity_type: String, // restaurant, menu_item, order
    val entity_id: Long,
    val created_at: Long = System.currentTimeMillis()
)
