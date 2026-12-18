package org.osnative.agent.broker

import kotlin.math.max

/** Android-free freshness rules for a LocationManager fix. */
internal object LocationFixPolicy {
    data class Sample(
        val wallTimeMillis: Long,
        val elapsedRealtimeNanos: Long,
    )

    /** Prefer monotonic age so Android wall-clock changes cannot age a fix incorrectly. */
    fun ageMillis(
        sample: Sample,
        nowWallMillis: Long,
        nowElapsedRealtimeNanos: Long,
    ): Long {
        if (sample.elapsedRealtimeNanos > 0L && nowElapsedRealtimeNanos >= sample.elapsedRealtimeNanos) {
            return (nowElapsedRealtimeNanos - sample.elapsedRealtimeNanos) / 1_000_000L
        }
        return max(0L, nowWallMillis - sample.wallTimeMillis)
    }

    fun isFresh(
        sample: Sample,
        maxAgeMillis: Long,
        nowWallMillis: Long,
        nowElapsedRealtimeNanos: Long,
    ): Boolean = ageMillis(sample, nowWallMillis, nowElapsedRealtimeNanos) <= maxAgeMillis

    /** A zero max age means "ask Android now", never "accept a zero-age cache entry". */
    fun acceptsLastKnown(
        sample: Sample,
        maxAgeMillis: Long,
        nowWallMillis: Long,
        nowElapsedRealtimeNanos: Long,
    ): Boolean = maxAgeMillis > 0L &&
        isFresh(sample, maxAgeMillis, nowWallMillis, nowElapsedRealtimeNanos)

    /** Android's non-null getCurrentLocation callback is authoritative for a zero-age request. */
    fun acceptsCurrentCallback(
        sample: Sample,
        maxAgeMillis: Long,
        nowWallMillis: Long,
        nowElapsedRealtimeNanos: Long,
    ): Boolean = maxAgeMillis == 0L ||
        isFresh(sample, maxAgeMillis, nowWallMillis, nowElapsedRealtimeNanos)
}
