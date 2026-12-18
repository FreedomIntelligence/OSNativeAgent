package com.dynamicworld.ticketbooking.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "scoped_handles")
data class ScopedHandle(
    @PrimaryKey val handle: String,
    val entity_type: String,
    val entity_id: Long,
    val created_at: Long,
)
