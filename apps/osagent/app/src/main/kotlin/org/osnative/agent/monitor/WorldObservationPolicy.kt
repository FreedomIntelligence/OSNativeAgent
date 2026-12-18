package org.osnative.agent.monitor

/**
 * Recent public observations, independent of whether any monitor matched them.
 * Sequence numbers are monotonic for the process lifetime so the runtime can
 * de-duplicate a reconnect replay against frames it already received live.
 */
internal class BoundedObservationBuffer<T : Any>(private val capacity: Int) {
    private val entries = ArrayDeque<Pair<Long, T>>()
    private var nextSequence = 1L

    init { require(capacity > 0) }

    @Synchronized
    fun add(value: T): Long {
        val sequence = nextSequence++
        entries.addLast(sequence to value)
        while (entries.size > capacity) entries.removeFirst()
        return sequence
    }

    @Synchronized
    fun snapshot(): List<Pair<Long, T>> = entries.toList()

    @Synchronized
    fun clear() = entries.clear()
}

internal object WorldObservationPolicy {
    /**
     * Content events are journaled for later task review. Removal and
     * action-availability callbacks repeat an already journaled post, and
     * device state changes travel through the separate state-delta channel.
     */
    fun journaled(source: String, eventType: String): Boolean = when (source) {
        "notification" -> eventType == "posted" || eventType == "updated"
        "app_event" -> true
        else -> false
    }

    /** Ambient location is coarse context: publish the first fix and real movement only. */
    fun publishesLocation(distanceFromPreviousM: Float?, accuracyM: Float): Boolean =
        distanceFromPreviousM == null ||
            distanceFromPreviousM >= maxOf(AMBIENT_LOCATION_MIN_MOVE_M, accuracyM.coerceIn(0f, AMBIENT_LOCATION_MAX_ACCURACY_M))

    const val AMBIENT_LOCATION_MIN_MOVE_M = 100f
    const val AMBIENT_LOCATION_MAX_ACCURACY_M = 500f
    const val AMBIENT_LOCATION_INTERVAL_MS = 60_000L
}
