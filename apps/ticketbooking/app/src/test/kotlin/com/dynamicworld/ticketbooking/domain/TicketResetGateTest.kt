package com.dynamicworld.ticketbooking.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TicketResetGateTest {
    @Test
    fun reset_invalidates_previous_episode_and_blocks_new_writes_until_complete() {
        val oldToken = "episode-old"
        TicketResetGate.beginReset(oldToken)
        TicketResetGate.completeReset(oldToken)
        assertEquals(oldToken, TicketResetGate.captureWriteGeneration(oldToken))
        assertTrue(TicketResetGate.mayCommit(oldToken))

        val newToken = "episode-new"
        TicketResetGate.beginReset(newToken)
        assertNull(TicketResetGate.captureWriteGeneration(newToken))
        assertFalse(TicketResetGate.mayCommit(oldToken))
        assertFalse(TicketResetGate.mayCommit(newToken))

        TicketResetGate.completeReset(newToken)
        assertFalse(TicketResetGate.mayCommit(oldToken))
        assertTrue(TicketResetGate.mayCommit(newToken))
        assertEquals(newToken, TicketResetGate.captureWriteGeneration(newToken))
    }

    @Test
    fun aborted_reset_restores_previous_episode_token() {
        val currentToken = "episode-current"
        TicketResetGate.beginReset(currentToken)
        TicketResetGate.completeReset(currentToken)
        assertEquals(currentToken, TicketResetGate.captureWriteGeneration(currentToken))
        TicketResetGate.beginReset("episode-failed")
        TicketResetGate.abortReset(currentToken)
        assertTrue(TicketResetGate.mayCommit(currentToken))
        assertFalse(TicketResetGate.mayCommit("episode-failed"))
    }
}
