package com.dynamicworld.calendar.domain

import com.dynamicworld.calendar.database.entities.Event
import java.text.SimpleDateFormat
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Expands an RRULE master into concrete instance start times inside a time
 * window. Excluded dates and exception instances remove occurrences by exact
 * instance-start match, mirroring CalendarContract EXDATE semantics. The rule
 * subset matches what the app can store: FREQ (DAILY/WEEKLY/MONTHLY/YEARLY),
 * INTERVAL, COUNT, UNTIL and BYDAY for WEEKLY rules.
 */
object RecurrenceExpander {
    private const val MAX_OCCURRENCES = 1_000
    private const val MAX_SCAN_STEPS = 1_000_000
    private const val DAY_MS = 86_400_000L

    private val WEEKDAYS = mapOf(
        "MO" to java.util.Calendar.MONDAY,
        "TU" to java.util.Calendar.TUESDAY,
        "WE" to java.util.Calendar.WEDNESDAY,
        "TH" to java.util.Calendar.THURSDAY,
        "FR" to java.util.Calendar.FRIDAY,
        "SA" to java.util.Calendar.SATURDAY,
        "SU" to java.util.Calendar.SUNDAY,
    )

    fun parseExcludedDates(raw: String): Set<Long> = raw
        .split(',')
        .mapNotNull { it.trim().toLongOrNull() }
        .toSet()

    /**
     * Returns the instance start times of [event] that overlap
     * [rangeStart, rangeEnd). [replacedInstanceStarts] carries the
     * original_instance_start values of exception rows in the same series.
     */
    fun expand(
        event: Event,
        rangeStart: Long,
        rangeEnd: Long,
        replacedInstanceStarts: Set<Long> = emptySet(),
    ): List<Long> {
        if (rangeEnd <= rangeStart) return emptyList()
        val excluded = parseExcludedDates(event.excluded_dates) + replacedInstanceStarts
        val rule = parseRule(event.recurrence_rule)
            ?: return listOf(event.start_time).filter {
                it !in excluded && it < rangeEnd && instanceEnd(event, it) > rangeStart
            }
        val zone = runCatching { java.time.ZoneId.of(event.time_zone) }.getOrElse { java.time.ZoneId.systemDefault() }
        val anchor = Instant.ofEpochMilli(event.start_time).atZone(zone)
        val anchorDate = anchor.toLocalDate()
        val anchorTime = anchor.toLocalTime()
        val endDate = Instant.ofEpochMilli(rangeEnd - 1).atZone(zone).toLocalDate()
        val duration = (event.end_time - event.start_time).coerceAtLeast(0L)
        val lowerDate = Instant.ofEpochMilli(rangeStart - duration).atZone(zone).toLocalDate().minusDays(2)
        val occurrences = ArrayList<Long>()
        var generated = 0L
        var scanned = 0

        fun candidate(date: java.time.LocalDate): Long? {
            if (date == anchorDate) return event.start_time
            if (event.is_all_day) return date.atStartOfDay(zone).takeIf { it.toLocalDate() == date }?.toInstant()?.toEpochMilli()
            val local = date.atTime(anchorTime)
            // RFC 5545: invalid dates and nonexistent local times are skipped and
            // do not consume COUNT. An overlap uses its first occurrence.
            val offset = zone.rules.getValidOffsets(local).firstOrNull() ?: return null
            return java.time.ZonedDateTime.ofLocal(local, zone, offset).toInstant().toEpochMilli()
        }
        fun emit(date: java.time.LocalDate): Boolean {
            require(++scanned <= MAX_SCAN_STEPS) { "recurrence range is too large to expand" }
            if (date > endDate || rule.untilDate?.let { date > it } == true) return false
            val value = candidate(date) ?: return true
            if (rule.until != null && value > rule.until) return false
            if (rule.count != null && generated >= rule.count) return false
            if (value >= rangeEnd) return false
            generated += 1
            if (value !in excluded && instanceEnd(event, value) > rangeStart) {
                occurrences += value
                require(occurrences.size <= MAX_OCCURRENCES) {
                    "recurrence window contains more than $MAX_OCCURRENCES instances; request a smaller window"
                }
            }
            return true
        }
        // COUNT requires the exact number of valid historical candidates. Unbounded
        // rules can seek by period, independently of any previously clamped date.
        fun seek(periods: Long): Long = if (rule.count == null) (periods / rule.interval - 1).coerceAtLeast(0) else 0
        if (rule.freq == "WEEKLY" && rule.byDays.isNotEmpty()) {
            val startOfWeek = anchorDate.minusDays(((anchorDate.dayOfWeek.value % 7 + 1 - rule.weekStart + 7) % 7).toLong())
            var index = seek(ChronoUnit.WEEKS.between(startOfWeek, lowerDate))
            val days = rule.byDays.distinct().map { (it - rule.weekStart + 7) % 7 }.sorted()
            while (true) {
                val week = startOfWeek.plusWeeks(Math.multiplyExact(index, rule.interval.toLong()))
                if (week > endDate) break
                for (offset in days) {
                    val date = week.plusDays(offset.toLong())
                    if (date < anchorDate) continue
                    if (!emit(date)) return occurrences.sorted()
                }
                index += 1
            }
        } else {
            var index = seek(when (rule.freq) {
                "DAILY" -> ChronoUnit.DAYS.between(anchorDate, lowerDate)
                "WEEKLY" -> ChronoUnit.WEEKS.between(anchorDate, lowerDate)
                "MONTHLY" -> ChronoUnit.MONTHS.between(java.time.YearMonth.from(anchorDate), java.time.YearMonth.from(lowerDate))
                "YEARLY" -> (lowerDate.year - anchorDate.year).toLong()
                else -> return emptyList()
            })
            while (true) {
                require(++scanned <= MAX_SCAN_STEPS) { "recurrence range is too large to expand" }
                val step = Math.multiplyExact(index, rule.interval.toLong())
                val date = when (rule.freq) {
                    "DAILY" -> anchorDate.plusDays(step)
                    "WEEKLY" -> anchorDate.plusWeeks(step)
                    "MONTHLY" -> java.time.YearMonth.from(anchorDate).plusMonths(step).let { month ->
                        if (anchorDate.dayOfMonth <= month.lengthOfMonth()) month.atDay(anchorDate.dayOfMonth) else null
                    }
                    "YEARLY" -> {
                        val year = Math.toIntExact(anchorDate.year.toLong() + step)
                        val month = java.time.YearMonth.of(year, anchorDate.month)
                        if (anchorDate.dayOfMonth <= month.lengthOfMonth()) month.atDay(anchorDate.dayOfMonth) else null
                    }
                    else -> null
                }
                if (date != null && !emit(date)) break
                // Invalid month dates cannot make an unbounded loop past the window.
                if (date == null && when (rule.freq) {
                    "MONTHLY" -> java.time.YearMonth.from(anchorDate).plusMonths(step) > java.time.YearMonth.from(endDate)
                    "YEARLY" -> anchorDate.year.toLong() + step > endDate.year
                    else -> false
                }) break
                index += 1
            }
        }
        return occurrences.sorted()
    }

    /** Recurring all-day instances preserve a civil-day span across DST. */
    fun instanceEnd(event: Event, instanceStart: Long): Long {
        if (!event.is_all_day) return instanceStart + (event.end_time - event.start_time).coerceAtLeast(0L)
        val zone = runCatching { java.time.ZoneId.of(event.time_zone) }.getOrElse { java.time.ZoneId.systemDefault() }
        val span = ChronoUnit.DAYS.between(Instant.ofEpochMilli(event.start_time).atZone(zone).toLocalDate(),
            Instant.ofEpochMilli(event.end_time).atZone(zone).toLocalDate()).coerceAtLeast(1L)
        return Instant.ofEpochMilli(instanceStart).atZone(zone).toLocalDate().plusDays(span)
            .atStartOfDay(zone).toInstant().toEpochMilli()
    }

    private val WEEKDAY_NAMES = mapOf(
        java.util.Calendar.MONDAY to "Mon",
        java.util.Calendar.TUESDAY to "Tue",
        java.util.Calendar.WEDNESDAY to "Wed",
        java.util.Calendar.THURSDAY to "Thu",
        java.util.Calendar.FRIDAY to "Fri",
        java.util.Calendar.SATURDAY to "Sat",
        java.util.Calendar.SUNDAY to "Sun",
    )

    private val WEEKDAYS_ONLY = listOf(
        java.util.Calendar.MONDAY,
        java.util.Calendar.TUESDAY,
        java.util.Calendar.WEDNESDAY,
        java.util.Calendar.THURSDAY,
        java.util.Calendar.FRIDAY,
    )

    /**
     * Natural-language summary of an RRULE for the detail/editor surfaces,
     * e.g. "Every 2 weeks on Mon, Wed · until Dec 31, 2026 · 12 times".
     */
    fun describe(rawRule: String, timeZoneId: String = ""): String {
        if (rawRule.isBlank()) return "Doesn't repeat"
        val rule = parseRule(rawRule) ?: return "Custom schedule"
        val base = when (rule.freq) {
            "DAILY" -> if (rule.interval == 1) "Every day" else "Every ${rule.interval} days"
            "WEEKLY" -> when {
                rule.interval == 1 && rule.byDays == WEEKDAYS_ONLY -> "Every weekday"
                rule.interval == 1 -> "Every week"
                else -> "Every ${rule.interval} weeks"
            }
            "MONTHLY" -> if (rule.interval == 1) "Every month" else "Every ${rule.interval} months"
            "YEARLY" -> if (rule.interval == 1) "Every year" else "Every ${rule.interval} years"
            else -> "Custom schedule"
        }
        val onDays = if (rule.freq == "WEEKLY" && rule.byDays.isNotEmpty() && rule.byDays != WEEKDAYS_ONLY) {
            rule.byDays.joinToString(prefix = " on ") { WEEKDAY_NAMES[it] ?: "" }
        } else ""
        val until = rule.untilDate?.let { " · until ${it.format(java.time.format.DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US))}" } ?: rule.until?.let {
            val zone = try {
                TimeZone.getTimeZone(timeZoneId.ifBlank { "UTC" })
            } catch (_: Exception) {
                TimeZone.getTimeZone("UTC")
            }
            val date = SimpleDateFormat("MMM d, yyyy", Locale.US).apply { timeZone = zone }.format(it)
            " · until $date"
        }.orEmpty()
        val count = rule.count?.let { " · $it times" }.orEmpty()
        return base + onDays + until + count
    }

    private data class Rule(
        val freq: String,
        val interval: Int,
        val count: Int?,
        val until: Long?,
        val byDays: List<Int>,
        val untilDate: java.time.LocalDate?,
        val weekStart: Int,
    )

    private fun parseRule(raw: String): Rule? {
        val parts = raw.removePrefix("RRULE:").trim()
            .split(';')
            .mapNotNull {
                val key = it.substringBefore('=', "").trim().uppercase(Locale.US)
                val value = it.substringAfter('=', "").trim()
                if (key.isBlank() || value.isBlank()) null else key to value
            }
            .toMap()
        val freq = parts["FREQ"]?.uppercase(Locale.US) ?: return null
        if (freq !in setOf("DAILY", "WEEKLY", "MONTHLY", "YEARLY")) return null
        return Rule(
            freq = freq,
            interval = parts["INTERVAL"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
            count = parts["COUNT"]?.toIntOrNull()?.coerceAtLeast(1),
            until = parts["UNTIL"]?.takeUnless { it.matches(Regex("[0-9]{8}")) }?.let(::parseUntil),
            untilDate = parts["UNTIL"]?.takeIf { it.matches(Regex("[0-9]{8}")) }?.let {
                runCatching { java.time.LocalDate.parse(it, java.time.format.DateTimeFormatter.BASIC_ISO_DATE) }.getOrNull()
            },
            weekStart = parts["WKST"]?.let { WEEKDAYS[it.uppercase(Locale.US)] } ?: java.util.Calendar.MONDAY,
            byDays = parts["BYDAY"].orEmpty()
                .split(',')
                .mapNotNull { WEEKDAYS[it.trim().uppercase(Locale.US)] },
        )
    }

    private fun parseUntil(raw: String): Long? {
        val value = raw.trim()
        val digits = value.filter { it.isDigit() }
        val pattern = when {
            value.endsWith("Z") && digits.length == 14 -> "yyyyMMdd'T'HHmmss'Z'"
            digits.length == 14 -> "yyyyMMdd'T'HHmmss"
            digits.length == 8 -> "yyyyMMdd"
            else -> return null
        }
        return try {
            SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
                isLenient = false
            }.parse(value)?.time
        } catch (_: Exception) {
            null
        }
    }
}
