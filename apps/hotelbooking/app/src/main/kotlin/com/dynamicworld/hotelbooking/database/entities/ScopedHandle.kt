package com.dynamicworld.hotelbooking.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "scoped_handles")
data class ScopedHandle(
    @PrimaryKey
    val handle: String,
    val entity_type: String,
    val entity_id: Long
)
