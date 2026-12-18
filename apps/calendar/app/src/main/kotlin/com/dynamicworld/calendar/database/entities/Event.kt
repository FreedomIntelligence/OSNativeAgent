package com.dynamicworld.calendar.database.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.util.TimeZone

@Entity(tableName = "events", indices = [Index(value = ["event_id"], unique = true)])
data class Event(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val event_id: String,              // evt_20260504_001
    val title: String,
    val start_time: Long,              // Unix timestamp (ms)
    val end_time: Long,
    val location: String = "",
    /** Optional geo coordinates exposed alongside the location text. */
    val location_longitude: Double? = null,
    val location_latitude: Double? = null,
    val description: String = "",
    val recurrence_rule: String = "",  // RRULE format (e.g., "FREQ=WEEKLY;BYDAY=MO")
    /** Canonical comma-separated instance start times (ms) excluded from expansion. */
    val excluded_dates: String = "",
    /** All-day interval: local start midnight, exclusive midnight after its last included date. */
    val is_all_day: Boolean = false,
    /** Writer-supplied stable external key; unique across events when set. */
    val identifier: String = "",
    /** NORMAL | IMPORTANT (HarmonyOS EventType alignment). */
    val event_type: String = "NORMAL",
    /** Stable recurrence identity shared by a series master and its exceptions. */
    val series_id: String = "",
    /** standalone | master | exception. */
    val series_role: String = "standalone",
    /** Original start of the occurrence represented by an exception, if any. */
    val original_instance_start: Long? = null,
    val time_zone: String = TimeZone.getDefault().id.ifBlank { "UTC" },
    val calendar_name: String = "Personal",
    val attendees: String = "",        // Canonical comma-separated email addresses
    val conference_url: String = "",
    val rsvp_status: String = "none",  // none|accepted|tentative|declined
    val reminders: String = "10",      // Canonical comma-separated minutes before start
    val source_app: String = "",       // "sms", "manual", "email"
    val source_reference: String = "", // SMS ID or email ID
    val status: String = "confirmed",
    val temporal_state: String = "upcoming", // upcoming|in_progress|completed|cancelled
    val sync_state: String = "synced",       // synced|pending|failed
    val status_reason: String = "",
    val resource_version: Int = 1,
    val created_at: Long,
    val updated_at: Long,
)
