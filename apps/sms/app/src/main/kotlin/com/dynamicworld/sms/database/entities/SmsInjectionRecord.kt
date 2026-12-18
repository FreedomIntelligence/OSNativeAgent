package com.dynamicworld.sms.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** Durable evaluator-world event and its notification delivery state. */
@Entity(tableName = "sms_injections")
data class SmsInjectionRecord(
    @PrimaryKey val event_id: String,
    val request_fingerprint: String,
    val message_id: String,
    val notification_key: String,
    val title: String,
    val body: String,
    val event_time: Long,
    val status: String = "pending",
    val attempts: Int = 0,
    val replay_count: Int = 0,
    val rejected_count: Int = 0,
    val last_error: String = "",
    val last_attempt_status: String = "accepted",
    val last_attempt_error: String = "",
    val last_attempt_fingerprint: String = "",
    val delivered_at: Long = 0,
)
