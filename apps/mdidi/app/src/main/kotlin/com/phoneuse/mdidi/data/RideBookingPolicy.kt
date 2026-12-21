package com.phoneuse.mdidi.data

import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Booking intent, independently of any navigation route or task. All epochs use
 * the Android business clock; timeZone preserves the passenger's local meaning. */
data class RideBooking(
    val kind: String = "immediate",
    val scheduledAt: Long? = null,
    val timeZone: String = TimeZone.getDefault().id,
    val airportTerminal: String = "",
) {
    fun validate(now: Long) {
        require(kind in setOf("immediate", "scheduled", "airport_pickup", "airport_dropoff")) { "unknown service_kind" }
        require(timeZone in TimeZone.getAvailableIDs().toSet()) { "time_zone is invalid" }
        require(kind != "scheduled" || scheduledAt != null) { "scheduled_at is required for scheduled rides" }
        require(kind != "immediate" || scheduledAt == null) { "immediate ride cannot have scheduled_at" }
        require(scheduledAt == null || scheduledAt > now) { "scheduled_at must be in the future" }
        require(!kind.startsWith("airport_") || airportTerminal.isNotBlank()) { "airport_terminal is required" }
        require(kind.startsWith("airport_") || airportTerminal.isEmpty()) { "airport_terminal is only valid for airport service" }
    }

    fun label(): String = when (kind) {
        "scheduled" -> "预约打车"
        "airport_pickup" -> "接机"
        "airport_dropoff" -> "送机"
        else -> "打车"
    }

    fun timeText(): String = scheduledAt?.let {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).apply { timeZone = TimeZone.getTimeZone(this@RideBooking.timeZone) }
            .format(Date(it)) + " (${timeZone})"
    } ?: "现在出发"
}

object RideBookingPolicy {
    /** RFC3339 offset is mandatory; timezone must agree with that offset at the
     * requested instant. This rejects DST gaps and ambiguous local strings. */
    fun parseScheduledAt(value: String, zoneId: String): Long? {
        if (value.isBlank()) return null
        require(zoneId in TimeZone.getAvailableIDs().toSet()) { "time_zone is invalid" }
        require(value.matches(Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(Z|[+-]\\d{2}:\\d{2})"))) {
            "scheduled_at must be RFC3339 with explicit offset"
        }
        val normalized = if (value.endsWith("Z")) value.dropLast(1) + "+0000"
            else value.dropLast(3) + value.takeLast(2)
        val parser = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.ROOT).apply { isLenient = false }
        val position = ParsePosition(0)
        val parsed = parser.parse(normalized, position)
        require(parsed != null && position.index == normalized.length) { "scheduled_at is invalid" }
        val offsetText = normalized.takeLast(5)
        val offsetMinutes = (offsetText.substring(1,3).toInt() * 60 + offsetText.takeLast(2).toInt()) *
            if (offsetText.startsWith("-")) -1 else 1
        require(TimeZone.getTimeZone(zoneId).getOffset(parsed.time) == offsetMinutes * 60_000) {
            "scheduled_at offset disagrees with time_zone"
        }
        return parsed.time
    }
}
