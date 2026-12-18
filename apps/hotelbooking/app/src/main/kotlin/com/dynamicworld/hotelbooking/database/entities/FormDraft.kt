package com.dynamicworld.hotelbooking.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "form_drafts")
data class FormDraft(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val hotel_id: Long?,
    val room_id: String? = null,
    val check_in_date: String? = null,
    val check_out_date: String? = null,
    val num_guests: Int? = null,
    val num_rooms: Int? = null,
    val guest_name: String?,
    val guest_phone: String?,
    val guest_email: String?,
    val passport_number: String?,
    val customer_dob: String?,
    val occupation: String?,
    val loyalty_id: String?,
    val special_requests: String?,
    val source: String = "gui",
    val updated_at: Long = System.currentTimeMillis()
)
