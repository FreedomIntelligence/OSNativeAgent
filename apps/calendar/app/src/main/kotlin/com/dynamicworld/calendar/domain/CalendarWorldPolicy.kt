package com.dynamicworld.calendar.domain

import com.dynamicworld.dynamicworld.DynamicStateEngine
import com.dynamicworld.dynamicworld.TimedPhase

data class CalendarTemporalNotification(
    val effectType: String,
    val summary: String,
)

object CalendarWorldPolicy {
    const val UPCOMING = "upcoming"
    const val IN_PROGRESS = "in_progress"
    const val COMPLETED = "completed"
    const val CANCELLED = "cancelled"

    fun temporalState(status: String, startAt: Long, endAt: Long, now: Long): String {
        if (status == "cancelled") return CANCELLED
        return DynamicStateEngine.stateAt(
            current = UPCOMING,
            terminalStates = emptySet(),
            phases = listOf(
                TimedPhase(startAt, IN_PROGRESS),
                TimedPhase(endAt, COMPLETED),
            ),
            now = now,
        )
    }

    fun nextTransitionAt(status: String, startAt: Long, endAt: Long, now: Long): Long? =
        DynamicStateEngine.nextTransitionAt(
            terminal = status == "cancelled" || now >= endAt,
            phases = listOf(TimedPhase(startAt, IN_PROGRESS), TimedPhase(endAt, COMPLETED)),
            now = now,
        )

    /** User-visible lifecycle notifications emitted by the Calendar App. */
    fun temporalNotification(state: String, title: String): CalendarTemporalNotification? =
        when (state) {
            IN_PROGRESS -> CalendarTemporalNotification(
                effectType = "event_started",
                summary = "Starting now: $title",
            )
            COMPLETED -> CalendarTemporalNotification(
                effectType = "event_ended",
                summary = "Ended: $title",
            )
            else -> null
        }
}
