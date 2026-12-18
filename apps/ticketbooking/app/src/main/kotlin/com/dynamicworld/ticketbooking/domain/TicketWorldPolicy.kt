package com.dynamicworld.ticketbooking.domain

import com.dynamicworld.dynamicworld.DynamicStateEngine
import com.dynamicworld.dynamicworld.TimedPhase

/**
 * Deterministic, Android-free policy for the synthetic carrier world.
 *
 * The benchmark/evaluator supplies facts such as a delay or cancellation. The
 * app owns how those facts advance its user-visible lifecycle. Keeping this
 * policy pure makes time-driven behavior reproducible and unit-testable.
 */
object TicketWorldPolicy {
    const val STATUS_SCHEDULED = "scheduled"
    const val STATUS_BOARDING = "boarding"
    const val STATUS_DEPARTED = "departed"
    const val STATUS_ARRIVED = "arrived"
    const val STATUS_CANCELLED = "cancelled"

    const val JOURNEY_UPCOMING = "upcoming"
    const val JOURNEY_IN_PROGRESS = "in_progress"
    const val JOURNEY_COMPLETED = "completed"
    const val JOURNEY_DISRUPTED = "disrupted"

    const val BOARDING_WINDOW_MS = 30L * 60L * 1000L

    val validStatuses = setOf(
        STATUS_SCHEDULED,
        STATUS_BOARDING,
        STATUS_DEPARTED,
        STATUS_ARRIVED,
        STATUS_CANCELLED,
    )

    fun effectiveDepartAt(departAt: Long, delayMinutes: Int): Long =
        departAt + delayMinutes.coerceAtLeast(0) * 60_000L

    fun effectiveArriveAt(arriveAt: Long, delayMinutes: Int): Long =
        arriveAt + delayMinutes.coerceAtLeast(0) * 60_000L

    fun canBook(status: String, departAt: Long, delayMinutes: Int, seatsLeft: Int, travelers: Int, now: Long): Boolean =
        status in setOf(STATUS_SCHEDULED, STATUS_BOARDING) && travelers > 0 &&
            seatsLeft >= travelers && effectiveDepartAt(departAt, delayMinutes) > now

    fun statusAt(
        currentStatus: String,
        departAt: Long,
        arriveAt: Long,
        delayMinutes: Int,
        now: Long,
    ): String {
        if (currentStatus == STATUS_CANCELLED || currentStatus == STATUS_ARRIVED) {
            return currentStatus
        }
        val effectiveDepart = effectiveDepartAt(departAt, delayMinutes)
        val effectiveArrive = effectiveArriveAt(arriveAt, delayMinutes)
        return DynamicStateEngine.stateAt(
            currentStatus,
            terminalStates = setOf(STATUS_CANCELLED, STATUS_ARRIVED),
            phases = listOf(
                TimedPhase(effectiveDepart - BOARDING_WINDOW_MS, STATUS_BOARDING),
                TimedPhase(effectiveDepart, STATUS_DEPARTED),
                TimedPhase(effectiveArrive, STATUS_ARRIVED),
            ),
            now = now,
        )
    }

    fun journeyStatus(serviceStatus: String): String = when (serviceStatus) {
        STATUS_CANCELLED -> JOURNEY_DISRUPTED
        STATUS_ARRIVED -> JOURNEY_COMPLETED
        STATUS_BOARDING, STATUS_DEPARTED -> JOURNEY_IN_PROGRESS
        else -> JOURNEY_UPCOMING
    }

    /** A carrier can reinstate a cancelled service, but completed travel cannot
     * be rewound by a later out-of-order sync event. */
    fun canTransition(from: String, to: String): Boolean {
        if (to !in validStatuses) return false
        if (from == STATUS_ARRIVED) return to == STATUS_ARRIVED
        if (from == STATUS_CANCELLED) return to in setOf(STATUS_CANCELLED, STATUS_SCHEDULED)
        if (to == STATUS_CANCELLED) return true
        return DynamicStateEngine.canAdvance(
            from,
            to,
            orderedStates = listOf(STATUS_SCHEDULED, STATUS_BOARDING, STATUS_DEPARTED, STATUS_ARRIVED),
            terminalStates = setOf(STATUS_ARRIVED),
        )
    }

    fun nextTransitionAt(
        currentStatus: String,
        departAt: Long,
        arriveAt: Long,
        delayMinutes: Int,
        now: Long,
    ): Long? {
        if (currentStatus in setOf(STATUS_CANCELLED, STATUS_ARRIVED)) return null
        val depart = effectiveDepartAt(departAt, delayMinutes)
        return DynamicStateEngine.nextTransitionAt(
            terminal = currentStatus in setOf(STATUS_CANCELLED, STATUS_ARRIVED),
            phases = listOf(
                TimedPhase(depart - BOARDING_WINDOW_MS, STATUS_BOARDING),
                TimedPhase(depart, STATUS_DEPARTED),
                TimedPhase(effectiveArriveAt(arriveAt, delayMinutes), STATUS_ARRIVED),
            ),
            now = now,
        )
    }
}
