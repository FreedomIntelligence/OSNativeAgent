package com.dynamicworld.ticketbooking

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

data class DepartDateRange(val startMs: Long, val endMs: Long)

/**
 * Converts the date a person sees on the phone into an absolute search range.
 *
 * DynamicWorld initializes Android's system timezone before resetting Apps, so
 * the default is both deterministic for an episode and consistent with the
 * status bar, Calendar, and other App projections.  An explicit zone remains
 * available for pure tests and provider callers that need a fixed projection.
 */
fun departDateRange(
    year: Int?,
    month: Int?,
    day: Int?,
    zoneId: ZoneId = ZoneId.systemDefault(),
): DepartDateRange? {
    if (year == null || month == null || day == null) return null
    return try {
        val start = LocalDate.of(year, month, day)
            .atStartOfDay(zoneId)
            .toInstant()
            .toEpochMilli()
        val end = LocalDate.of(year, month, day)
            .plusDays(1)
            .atStartOfDay(zoneId)
            .toInstant()
            .toEpochMilli()
        DepartDateRange(start, end)
    } catch (_: DateTimeException) {
        null
    }
}

fun formatDepartDate(epochMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String =
    Instant.ofEpochMilli(epochMs).atZone(zoneId).toLocalDate().toString()
