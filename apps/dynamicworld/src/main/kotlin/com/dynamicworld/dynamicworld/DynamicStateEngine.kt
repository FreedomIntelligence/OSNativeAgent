package com.dynamicworld.dynamicworld

/** A phase becomes active at [startsAt]. Phases must be supplied in time order. */
data class TimedPhase<S>(val startsAt: Long, val state: S)

/**
 * Shared deterministic state engine for the synthetic mobile world.
 *
 * It deliberately knows nothing about tickets, calendars, Room, or an agent.
 * Apps keep their own business rules and database, while sharing the semantics
 * for monotonic time progression and out-of-order external events.
 */
object DynamicStateEngine {
    fun <S> stateAt(
        current: S,
        terminalStates: Set<S>,
        phases: List<TimedPhase<S>>,
        now: Long,
    ): S {
        if (current in terminalStates) return current
        return phases.lastOrNull { now >= it.startsAt }?.state ?: current
    }

    fun <S> nextTransitionAt(
        terminal: Boolean,
        phases: List<TimedPhase<S>>,
        now: Long,
    ): Long? = if (terminal) null else phases.firstOrNull { it.startsAt > now }?.startsAt

    fun <S> canAdvance(
        from: S,
        to: S,
        orderedStates: List<S>,
        terminalStates: Set<S> = emptySet(),
        explicitRecovery: Set<Pair<S, S>> = emptySet(),
    ): Boolean {
        if (from == to || (from to to) in explicitRecovery) return true
        if (from in terminalStates) return false
        val fromIndex = orderedStates.indexOf(from)
        val toIndex = orderedStates.indexOf(to)
        return fromIndex >= 0 && toIndex >= fromIndex
    }
}
