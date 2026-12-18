package org.osnative.agent.monitor

import java.time.Instant
import kotlin.math.floor

/** Android-free normalization for the time/deadline_reached monitor filter. */
internal object DeadlineFilterPolicy {
    enum class Reconciliation {
        FIRE,
        SCHEDULE,
        IGNORE,
    }

    fun canonicalize(filter: Map<String, Any?>, nowMillis: Long): Map<String, Any?> {
        val rawDeadline = when {
            filter[DEADLINE_AT] != null -> filter[DEADLINE_AT]
            filter[DEADLINE_ALIAS] != null -> filter[DEADLINE_ALIAS]
            else -> throw IllegalArgumentException("deadline_at is required")
        }
        val deadlineAt = parseDeadline(rawDeadline)
        require(deadlineAt > nowMillis) { "deadline_at must be in the future" }
        return LinkedHashMap<String, Any?>().apply {
            filter.forEach { (key, value) ->
                if (key != DEADLINE_AT && key != DEADLINE_ALIAS) put(key, value)
            }
            put(DEADLINE_AT, deadlineAt)
        }
    }

    /**
     * Decide what a persisted one-time deadline needs after Android's wall
     * clock changes. RTC alarms normally follow wall-clock changes, but an
     * emulator SET_TIME can leave delivery to the platform's inexact alarm
     * window. The Agent therefore catches up an unobserved deadline as soon as
     * TIME_SET makes it due, and re-arms deadlines that are still in the future.
     */
    fun reconcile(deadlineAt: Long, lastHitAt: Long?, nowMillis: Long): Reconciliation = when {
        lastHitAt != null -> Reconciliation.IGNORE
        deadlineAt <= nowMillis -> Reconciliation.FIRE
        else -> Reconciliation.SCHEDULE
    }

    /** A deadline alarm is scoped to exactly the monitor encoded in its PendingIntent. */
    fun matchesMonitor(recordId: String, payloadMonitorId: String?, lastHitAt: Long? = null): Boolean =
        lastHitAt == null && !payloadMonitorId.isNullOrBlank() && recordId == payloadMonitorId

    private fun parseDeadline(value: Any?): Long = when (value) {
        is Byte, is Short, is Int, is Long -> (value as Number).toLong()
        is Number -> parseFloatingPoint(value.toDouble())
        is String -> parseString(value)
        else -> throw IllegalArgumentException("deadline_at must be epoch milliseconds or ISO-8601")
    }

    private fun parseFloatingPoint(value: Double): Long {
        require(value.isFinite() && floor(value) == value && value >= Long.MIN_VALUE && value < Long.MAX_VALUE) {
            "deadline_at epoch milliseconds must be a finite integer"
        }
        return value.toLong()
    }

    private fun parseString(value: String): Long {
        val normalized = value.trim()
        require(normalized.isNotEmpty()) { "deadline_at is malformed" }
        normalized.toLongOrNull()?.let { return it }
        return try {
            Instant.parse(normalized).toEpochMilli()
        } catch (_: Exception) {
            throw IllegalArgumentException("deadline_at must be epoch milliseconds or ISO-8601")
        }
    }

    private const val DEADLINE_AT = "deadline_at"
    private const val DEADLINE_ALIAS = "deadline"
}
