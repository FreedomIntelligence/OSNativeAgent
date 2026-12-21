package org.osnative.agent.runtime

import kotlin.math.abs

/** Compare wall time with monotonic time before reusing a device-state cache. */
internal object StateClockPolicy {
    private const val MAX_CLOCK_SKEW_MS = 5_000L

    fun hasDiscontinuity(
        previousWallMs: Long,
        previousElapsedMs: Long,
        nowWallMs: Long,
        nowElapsedMs: Long,
    ): Boolean {
        if (previousWallMs <= 0L || previousElapsedMs <= 0L) return false
        return nowElapsedMs < previousElapsedMs ||
            abs((nowWallMs - previousWallMs) - (nowElapsedMs - previousElapsedMs)) > MAX_CLOCK_SKEW_MS
    }

    /** Last-known and pending fixes must belong to the current clock epoch. */
    fun acceptsLocation(
        sampleWallMs: Long,
        sampleElapsedNanos: Long,
        epochStartedElapsedNanos: Long,
        nowWallMs: Long,
        nowElapsedNanos: Long,
    ): Boolean {
        if (sampleWallMs <= 0L || sampleElapsedNanos <= 0L ||
            sampleElapsedNanos < epochStartedElapsedNanos || sampleElapsedNanos > nowElapsedNanos) return false
        val monotonicAgeMs = (nowElapsedNanos - sampleElapsedNanos) / 1_000_000L
        return abs((nowWallMs - sampleWallMs) - monotonicAgeMs) <= MAX_CLOCK_SKEW_MS
    }
}
