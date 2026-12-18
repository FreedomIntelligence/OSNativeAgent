package com.dynamicworld.systemstate

/** Product time follows Android's clock, including its simulated benchmark date.
 * Persisted event/operation time is a lower bound, not a stopped second clock.
 */
object AppClock {
    fun now(persisted: Long?, androidNow: Long = System.currentTimeMillis()): Long =
        maxOf(androidNow, persisted ?: 0L)

    fun next(persisted: Long?, androidNow: Long = System.currentTimeMillis()): Long =
        maxOf(androidNow, (persisted ?: 0L) + 1L)
}
