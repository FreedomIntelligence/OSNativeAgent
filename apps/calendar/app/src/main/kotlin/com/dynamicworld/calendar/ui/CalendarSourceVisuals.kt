package com.dynamicworld.calendar.ui

import androidx.compose.ui.graphics.Color
import com.dynamicworld.calendar.database.entities.CalendarSourceCatalog

/** Resolves every event color from canonical CalendarSource rows first. */
internal fun calendarSourceColor(
    sourceApp: String,
    sourceColors: Map<String, Int>,
): Color = Color(calendarSourceArgb(sourceApp, sourceColors))

internal fun calendarSourceColorDescription(
    sourceApp: String,
    sourceColors: Map<String, Int>,
): String {
    val sourceId = CalendarSourceCatalog.idFor(sourceApp)
    val hex = calendarSourceArgb(sourceApp, sourceColors).toUInt().toString(16)
        .padStart(8, '0').uppercase()
    return "Calendar source $sourceId color #$hex"
}

internal fun calendarSourceDisplayName(
    sourceApp: String,
    eventCalendarName: String,
    sourceNames: Map<String, String>,
): String {
    val sourceId = CalendarSourceCatalog.idFor(sourceApp)
    val defaultName = CalendarSourceCatalog.defaultFor(sourceId, now = 0L).display_name
    val sourceName = sourceNames[sourceId]?.trim().orEmpty().ifBlank { defaultName }
    val eventName = eventCalendarName.trim()
    return when {
        eventName.isBlank() || eventName == defaultName || eventName == sourceName -> sourceName
        else -> "$eventName · $sourceName"
    }
}

private fun calendarSourceArgb(sourceApp: String, sourceColors: Map<String, Int>): Int {
    val sourceId = CalendarSourceCatalog.idFor(sourceApp)
    val fallback = when (sourceId) {
        "sms" -> 0xFF1E8E5A.toInt()
        "ticketbooking" -> 0xFFD56A10.toInt()
        "email" -> 0xFF8E4EC6.toInt()
        "manual" -> 0xFF315DAD.toInt()
        else -> 0xFF5C6BC0.toInt()
    }
    return sourceColors[sourceId] ?: fallback
}
