package com.dynamicworld.sms.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageSendPolicyTest {
    @Test
    fun offlineAttemptIsVisibleAndRetryable() {
        val result = MessageSendPolicy.attempt(networkAvailable = false)
        assertEquals(MessageSendPolicy.FAILED, result.status)
        assertEquals(MessageSendPolicy.NO_NETWORK, result.failureReason)
        assertTrue(MessageSendPolicy.canRetry("sent", result.status))
    }

    @Test
    fun onlineAttemptIsSentButNotAReadReceipt() {
        val result = MessageSendPolicy.attempt(networkAvailable = true)
        assertEquals(MessageSendPolicy.SENT, result.status)
        assertEquals("", result.failureReason)
        assertFalse(MessageSendPolicy.canRetry("sent", result.status))
    }
}
