package org.osnative.alarm.domain

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

data class AlarmTimeSelection(
    val period: Int,
    val hour: Int,
    val minute: Int,
)

/** Pure 12-hour wheel conversion and next-occurrence policy used by the Alarm UI. */
object AlarmEditorTimePolicy {
    const val AM = 0
    const val PM = 1

    fun from24Hour(hour: Int, minute: Int): AlarmTimeSelection {
        require(hour in 0..23) { "hour must be 0..23" }
        require(minute in 0..59) { "minute must be 0..59" }
        return AlarmTimeSelection(
            period = if (hour < 12) AM else PM,
            hour = when (val normalized = hour % 12) { 0 -> 12; else -> normalized },
            minute = minute,
        )
    }

    fun to24Hour(selection: AlarmTimeSelection): Int {
        require(selection.period == AM || selection.period == PM) { "period must be AM or PM" }
        require(selection.hour in 1..12) { "hour must be 1..12" }
        require(selection.minute in 0..59) { "minute must be 0..59" }
        val base = selection.hour % 12
        return if (selection.period == PM) base + 12 else base
    }

    fun nextOccurrence(
        selection: AlarmTimeSelection,
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long {
        val now = Instant.ofEpochMilli(nowMillis).atZone(zone)
        var candidate = ZonedDateTime.of(
            now.toLocalDate(),
            java.time.LocalTime.of(to24Hour(selection), selection.minute),
            zone,
        )
        if (!candidate.toInstant().isAfter(now.toInstant())) candidate = candidate.plusDays(1)
        return candidate.toInstant().toEpochMilli()
    }

    fun resolveForSave(
        existingAlarmTime: Long?,
        preserveExistingSingle: Boolean,
        selection: AlarmTimeSelection,
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long {
        if (preserveExistingSingle && existingAlarmTime != null && existingAlarmTime > nowMillis) {
            val existing = Instant.ofEpochMilli(existingAlarmTime).atZone(zone)
            val existingSelection = from24Hour(existing.hour, existing.minute)
            if (existingSelection == selection) return existingAlarmTime
        }
        return nextOccurrence(selection, nowMillis, zone)
    }
}
