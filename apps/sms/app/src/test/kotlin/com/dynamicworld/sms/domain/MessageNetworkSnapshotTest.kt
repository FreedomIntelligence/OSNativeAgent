package com.dynamicworld.sms.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageNetworkSnapshotTest {
    @Test
    fun validationDoesNotDetermineSimulatedSmsAvailability() {
        val online = MessageNetworkSnapshot(1L, 1L, "100", true, true, false, listOf("wifi"))
        assertTrue(online.available)
        assertTrue(online.copy(validated = true).available)
        assertFalse(online.copy(activeNetwork = null).available)
        assertFalse(online.copy(internet = false).available)
        assertFalse(online.copy(notSuspended = false).available)
    }
}
