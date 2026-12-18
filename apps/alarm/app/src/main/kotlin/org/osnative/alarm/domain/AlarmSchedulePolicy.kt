package org.osnative.alarm.domain

import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/** Pure next-occurrence policy shared by device scheduling and unit tests. */
object AlarmSchedulePolicy {
    fun nextTrigger(
        alarmTime: Long,
        wakeType: Int,
        daysOfWeek: Set<Int>,
        now: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        val base = Instant.ofEpochMilli(alarmTime).atZone(zone)
        return when (wakeType) {
            0 -> alarmTime.takeIf { it > now }
            2 -> nextAtTime(base, null, now, zone)
            3 -> {
                require(daysOfWeek.isNotEmpty()) { "daysOfWeek is required for a custom repeating alarm" }
                val allowed = daysOfWeek.map {
                    require(it in 1..7) { "daysOfWeek values must use ISO 1..7" }
                    DayOfWeek.of(it)
                }.toSet()
                nextAtTime(base, allowed, now, zone)
            }
            1, 4 -> throw AlarmCapabilityException(
                AlarmContractError.UNAVAILABLE,
                "HOLIDAY_CALENDAR_UNAVAILABLE",
                "Legal-holiday/workday alarms require an Android holiday calendar provider",
            )
            else -> throw IllegalArgumentException("daysOfWakeType must be 0..4")
        }
    }

    private fun nextAtTime(
        base: ZonedDateTime,
        allowedDays: Set<DayOfWeek>?,
        nowMillis: Long,
        zone: ZoneId,
    ): Long? {
        val now = Instant.ofEpochMilli(nowMillis).atZone(zone)
        for (offset in 0..8) {
            val date = now.toLocalDate().plusDays(offset.toLong())
            if (allowedDays != null && date.dayOfWeek !in allowedDays) continue
            val candidate = ZonedDateTime.of(date, base.toLocalTime(), zone).toInstant().toEpochMilli()
            if (candidate > nowMillis) return candidate
        }
        return null
    }
}

enum class AlarmContractError { FAILED, UNAVAILABLE, USER_ACTION_REQUIRED }

class AlarmCapabilityException(
    val kind: AlarmContractError,
    val code: String,
    override val message: String,
) : RuntimeException(message)
