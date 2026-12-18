package org.osnative.agent.storage

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingDeliveryPolicyTest {
    @Test fun offlineTaskWakeupSurvivesSeveralDaysUntilAcknowledged() {
        val day = 24 * 60 * 60_000L
        assertFalse(PendingDeliveryPolicy.shouldExpire("session.event", true, day, 5 * day))
        assertFalse(PendingDeliveryPolicy.shouldExpire("session.event", false, day, 5 * day))
        assertFalse(PendingDeliveryPolicy.shouldExpire("query", true, day, 5 * day))
        assertFalse(PendingDeliveryPolicy.shouldExpire("query", false, day, 5 * day))
    }

    @Test fun transientRequestsKeepTheirExistingExpiryAndRebootRules() {
        assertTrue(PendingDeliveryPolicy.shouldExpire("status", true, 100L, 100L))
        assertFalse(PendingDeliveryPolicy.shouldExpire("status", true, 101L, 100L))
        assertFalse(PendingDeliveryPolicy.shouldExpire("status", false, 10L, 100L))
        assertFalse(PendingDeliveryPolicy.shouldExpire("status", true, null, 100L))
    }
}
