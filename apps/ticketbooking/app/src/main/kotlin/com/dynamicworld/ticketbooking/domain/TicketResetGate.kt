package com.dynamicworld.ticketbooking.domain

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Process-local half of Ticket's canonical episode write barrier.
 *
 * Room's durable generation check protects work queued behind RESET. This
 * gate also prevents new work from being admitted while RESET is waiting for
 * the database writer, and invalidates coroutines that captured the previous
 * episode before the RESET broadcast arrived.
 */
object TicketResetGate {
    private val resetting = AtomicBoolean(false)
    private val generation = AtomicReference("")

    fun beginReset(generationToken: String) {
        resetting.set(true)
        generation.set(generationToken)
    }

    fun completeReset(generationToken: String) {
        check(generation.get() == generationToken) { "ticket_reset_generation_changed" }
        resetting.set(false)
    }

    fun abortReset(previousToken: String) {
        generation.set(previousToken)
        resetting.set(false)
    }

    fun captureWriteGeneration(databaseToken: String): String? {
        if (resetting.get()) return null
        generation.compareAndSet("", databaseToken)
        return databaseToken
    }

    fun mayCommit(generationToken: String): Boolean =
        !resetting.get() && generation.get() == generationToken
}
