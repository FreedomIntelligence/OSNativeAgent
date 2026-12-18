package com.dynamicworld.calendar.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Canonical calendar/source presentation state.  Visibility is deliberately
 * not a Compose preference: agenda, search, day and month views all consume
 * this same Room row and the Provider exposes it for structured readback.
 */
@Entity(tableName = "calendar_sources")
data class CalendarSource(
    @PrimaryKey val source_id: String,
    val display_name: String,
    /** Human-readable account/connector owner shown in Calendar settings. */
    val account_name: String,
    /** LOCAL | EMAIL | BIRTHDAY | CALDAV | SUBSCRIBED (presentation only). */
    val source_type: String = "LOCAL",
    val color_argb: Int,
    /** Master reminder switch for every event under this calendar. */
    val enable_reminder: Boolean = true,
    val visible: Boolean = true,
    val resource_version: Int = 1,
    val updated_at: Long,
)

object CalendarSourceCatalog {
    fun idFor(raw: String): String = when (raw.trim().ifBlank { "manual" }.lowercase()) {
        "gui", "personal", "seed" -> "manual"
        "messages" -> "sms"
        "travel", "ticket" -> "ticketbooking"
        else -> raw.trim().ifBlank { "manual" }.lowercase()
    }

    fun defaultFor(raw: String, now: Long): CalendarSource {
        val id = idFor(raw)
        val name = when (id) {
            "sms", "messages" -> "Messages"
            "ticketbooking", "travel" -> "Travel"
            "manual", "gui" -> "Personal"
            "email" -> "Email"
            else -> id.replace('_', ' ').replaceFirstChar { it.uppercase() }
        }
        val color = when (id) {
            "sms", "messages" -> 0xFF1E8E5A.toInt()
            "ticketbooking", "travel" -> 0xFFD56A10.toInt()
            "manual", "gui" -> 0xFF315DAD.toInt()
            "email" -> 0xFF8E4EC6.toInt()
            else -> 0xFF6B7280.toInt()
        }
        val account = when (id) {
            "manual" -> "On this device"
            "sms", "ticketbooking" -> "Connected apps"
            "email" -> "alex.chen@dynamicworld.example"
            else -> "DynamicWorld"
        }
        return CalendarSource(
            source_id = id,
            display_name = name,
            account_name = account,
            source_type = if (id == "email") "EMAIL" else "LOCAL",
            color_argb = color,
            visible = true,
            resource_version = 1,
            updated_at = now,
        )
    }
}
