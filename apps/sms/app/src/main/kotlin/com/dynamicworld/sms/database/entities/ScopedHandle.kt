package com.dynamicworld.sms.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "scoped_handles")
data class ScopedHandle(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val handle: String,                // sms_thread_<phone>, sms_handle_1
    val raw_id: String,                // thread_id or message_id
    val handle_type: String,           // "thread", "message"
    val created_at: Long = System.currentTimeMillis()
)
