package com.dynamicworld.calendar.domain

import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Calendar stores absolute epoch timestamps and projects them through an
 * explicit event timezone or, for device-level views, Android's system
 * timezone. DynamicWorld sets the system timezone before App reset, keeping the
 * projection deterministic without making UTC leak into ordinary UI.
 */
object CalendarEditorPolicy {
    private const val MINUTE_MS = 60_000L
    private const val DEFAULT_SLOT_MS = 30L * MINUTE_MS

    fun defaultTimeZoneId(): String = TimeZone.getDefault().id.ifBlank { "UTC" }

    private fun zoneId(timeZoneId: String): ZoneId =
        runCatching { ZoneId.of(timeZoneId.ifBlank(::defaultTimeZoneId)) }
            .getOrElse { ZoneId.systemDefault() }

    private fun timeZone(timeZoneId: String): TimeZone = TimeZone.getTimeZone(zoneId(timeZoneId))

    fun defaultStart(now: Long): Long =
        ((now + DEFAULT_SLOT_MS - 1L) / DEFAULT_SLOT_MS) * DEFAULT_SLOT_MS

    fun moveStartPreservingDuration(start: Long, end: Long, newStart: Long): Pair<Long, Long> {
        val duration = (end - start).coerceAtLeast(1L)
        return newStart to (newStart + duration)
    }

    fun withDuration(start: Long, minutes: Int): Pair<Long, Long> =
        start to (start + minutes.coerceAtLeast(1) * MINUTE_MS)

    fun parse(
        date: String,
        time: String,
        timeZoneId: String = defaultTimeZoneId(),
    ): Long? {
        if (!Regex("\\d{4}-\\d{2}-\\d{2}").matches(date)) return null
        if (!Regex("\\d{2}:\\d{2}").matches(time)) return null
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply {
            this.timeZone = timeZone(timeZoneId)
            isLenient = false
        }.runCatching { parse("$date $time")?.time }.getOrNull()
    }

    fun dateInput(timestamp: Long, timeZoneId: String = defaultTimeZoneId()): String =
        format("yyyy-MM-dd", timestamp, timeZoneId)

    fun timeInput(timestamp: Long, timeZoneId: String = defaultTimeZoneId()): String =
        format("HH:mm", timestamp, timeZoneId)

    fun dateHeader(timestamp: Long, timeZoneId: String = defaultTimeZoneId()): String =
        format("EEE, MMM dd, yyyy", timestamp, timeZoneId)

    fun dateSection(timestamp: Long, timeZoneId: String = defaultTimeZoneId()): String =
        format("EEEE, MMMM d, yyyy", timestamp, timeZoneId)

    fun dateTime(timestamp: Long, timeZoneId: String = defaultTimeZoneId()): String =
        "${format("EEE, MMM d, yyyy · HH:mm", timestamp, timeZoneId)} ${zoneLabel(timestamp, timeZoneId)}"

    fun timeRange(start: Long, end: Long, timeZoneId: String = defaultTimeZoneId()): String {
        val startDay = dayKey(start, timeZoneId)
        val endDay = dayKey(end, timeZoneId)
        val startLabel = "${format("EEE, MMM d", start, timeZoneId)} · ${format("HH:mm", start, timeZoneId)}"
        val endLabel = if (startDay == endDay) {
            format("HH:mm", end, timeZoneId)
        } else {
            "${format("EEE, MMM d", end, timeZoneId)} · ${format("HH:mm", end, timeZoneId)}"
        }
        return "$startLabel–$endLabel ${zoneLabel(start, timeZoneId)}"
    }

    fun dayKey(timestamp: Long, timeZoneId: String = defaultTimeZoneId()): String =
        format("yyyy-MM-dd", timestamp, timeZoneId)

    /** Material DatePicker represents a civil date as midnight UTC. */
    fun datePickerSelection(timestamp: Long, timeZoneId: String = defaultTimeZoneId()): Long {
        val localDate = Instant.ofEpochMilli(timestamp).atZone(zoneId(timeZoneId)).toLocalDate()
        return localDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    }

    fun replaceDate(
        timestamp: Long,
        selectedDatePickerMillis: Long,
        timeZoneId: String = defaultTimeZoneId(),
    ): Long {
        val zone = zoneId(timeZoneId)
        val localTime = Instant.ofEpochMilli(timestamp).atZone(zone).toLocalTime()
        val selectedDate = Instant.ofEpochMilli(selectedDatePickerMillis)
            .atZone(ZoneOffset.UTC)
            .toLocalDate()
        return ZonedDateTime.of(selectedDate, localTime, zone).toInstant().toEpochMilli()
    }

    fun replaceTime(
        timestamp: Long,
        hour: Int,
        minute: Int,
        timeZoneId: String = defaultTimeZoneId(),
    ): Long? {
        if (hour !in 0..23 || minute !in 0..59) return null
        val zone = zoneId(timeZoneId)
        val localDate = Instant.ofEpochMilli(timestamp).atZone(zone).toLocalDate()
        return localDate.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
    }

    fun plusLocalDays(
        timestamp: Long,
        days: Long,
        timeZoneId: String = defaultTimeZoneId(),
    ): Long = Instant.ofEpochMilli(timestamp)
        .atZone(zoneId(timeZoneId))
        .plusDays(days)
        .toInstant()
        .toEpochMilli()

    fun dayStart(timestamp: Long, timeZoneId: String): Long = Instant.ofEpochMilli(timestamp)
        .atZone(zoneId(timeZoneId)).toLocalDate().atStartOfDay(zoneId(timeZoneId)).toInstant().toEpochMilli()

    /** A civil day can last 23 or 25 hours at a daylight-saving transition. */
    fun dayEnd(timestamp: Long, timeZoneId: String): Long = Instant.ofEpochMilli(timestamp)
        .atZone(zoneId(timeZoneId)).toLocalDate().plusDays(1).atStartOfDay(zoneId(timeZoneId)).toInstant().toEpochMilli()

    /** Canonical business timestamps always use an exclusive end. */
    fun allDayExclusiveEnd(start: Long, end: Long, timeZoneId: String): Long {
        val first = dayStart(start, timeZoneId)
        val boundary = dayStart(end, timeZoneId)
        return if (end == boundary && boundary > first) boundary
            else maxOf(dayEnd(end, timeZoneId), dayEnd(first, timeZoneId))
    }

    /** A date picker edits the last included date rather than the stored exclusive end. */
    fun allDayLastDate(exclusiveEnd: Long, timeZoneId: String): Long = dayStart(exclusiveEnd - 1L, timeZoneId)

    /** Frozen AppFunctions v1 accepts the final included day; normalize only supplied input. */
    fun v1AllDayEnd(suppliedEnd: Long?, currentExclusiveEnd: Long, timeZoneId: String): Long =
        suppliedEnd?.let { dayEnd(it, timeZoneId) } ?: currentExclusiveEnd

    private fun zoneLabel(timestamp: Long, timeZoneId: String): String {
        val zoned = Instant.ofEpochMilli(timestamp).atZone(zoneId(timeZoneId))
        return if (zoned.offset == ZoneOffset.UTC) "UTC" else "GMT${zoned.offset.id}"
    }

    private fun format(pattern: String, timestamp: Long, timeZoneId: String): String =
        SimpleDateFormat(pattern, Locale.US).apply {
            this.timeZone = timeZone(timeZoneId)
        }.format(Date(timestamp))
}
