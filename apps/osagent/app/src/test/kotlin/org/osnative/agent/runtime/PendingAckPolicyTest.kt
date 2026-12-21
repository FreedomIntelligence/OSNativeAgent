package org.osnative.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class PendingAckPolicyTest {
    @Test
    fun retryableQueryRejectionKeepsTheDurableOutboxRow() {
        assertEquals(PendingAckAction.RETRY, PendingAckPolicy.queryRejected(retryable = true))
        assertEquals(PendingAckAction.ACKNOWLEDGE, PendingAckPolicy.queryRejected(retryable = false))
    }

    @Test
    fun eventIsRemovedOnlyAfterAcceptanceOrTerminalRejection() {
        assertEquals(
            PendingAckAction.ACKNOWLEDGE,
            PendingAckPolicy.sessionEvent(accepted = true, retryable = true),
        )
        assertEquals(
            PendingAckAction.ACKNOWLEDGE,
            PendingAckPolicy.sessionEvent(accepted = false, retryable = false),
        )
        assertEquals(
            PendingAckAction.RETRY,
            PendingAckPolicy.sessionEvent(accepted = false, retryable = true),
        )
    }
}
