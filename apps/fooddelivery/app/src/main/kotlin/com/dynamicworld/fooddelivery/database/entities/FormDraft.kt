package com.dynamicworld.fooddelivery.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "form_drafts")
data class FormDraft(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val restaurant_id: Long?,
    val customer_phone: String?,
    val delivery_address: String?,
    val priority_phone: String?,
    val tracking_email: String?,
    val customer_dob: String?,
    val occupation: String?,
    val special_instructions: String?,
    val source: String = "gui",
    val updated_at: Long = System.currentTimeMillis()
)
