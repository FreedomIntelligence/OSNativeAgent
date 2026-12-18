package com.dynamicworld.payment.domain

/** Business time for deterministic benchmark state; never falls back to wall time. */
internal object PaymentLogicalClock {
    const val STATE_KEY = "logical_time_ms"

    fun requireCurrent(raw: String?): Long = raw
        ?.toLongOrNull()
        ?.takeIf { it > 0L }
        ?: throw IllegalStateException("logical_world_time_unavailable")

    fun advance(currentRaw: String?, observedTimeMs: Long): Long {
        val current = requireCurrent(currentRaw)
        require(observedTimeMs > 0L) { "scenario_time_must_be_positive" }
        require(observedTimeMs >= current) { "scenario_time_cannot_move_backwards" }
        return observedTimeMs
    }

    fun isExpired(expiresAt: Long, logicalNowMs: Long): Boolean =
        expiresAt > 0L && logicalNowMs >= expiresAt
}
