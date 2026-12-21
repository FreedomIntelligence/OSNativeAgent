package com.dynamicworld.hotelbooking.domain

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-local half of Hotel's RESET write barrier.
 *
 * The evaluator force-stops the package before RESET in the normal path, but
 * ordinary UI and Provider coroutines can still overlap a manual/replayed
 * RESET inside one process. A generation captured before RESET must never be
 * allowed to extend canonical nightly inventory after the new episode is
 * published.
 */
object HotelResetGate {
    private val generation = AtomicLong(0L)
    private val resetting = AtomicBoolean(false)

    fun beginReset(generationToken: Long): Long {
        resetting.set(true)
        generation.set(generationToken)
        return generationToken
    }

    fun completeReset(generationToken: Long) {
        check(generation.get() == generationToken) { "hotel_reset_generation_changed" }
        resetting.set(false)
    }

    fun captureWriteGeneration(): Long? = generation.get().takeUnless { resetting.get() }

    fun mayCommit(generationToken: Long): Boolean =
        !resetting.get() && generation.get() == generationToken
}
