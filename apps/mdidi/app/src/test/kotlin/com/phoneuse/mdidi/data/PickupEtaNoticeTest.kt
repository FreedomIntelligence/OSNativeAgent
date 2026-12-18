package com.phoneuse.mdidi.data

import org.junit.Assert.*
import org.junit.Test

class PickupEtaNoticeTest {
    @Test fun publishesInitialEstimateAndIncreasesWithoutUserThreshold() {
        assertTrue(PickupEtaNotice.content(9, "accepted", null, 8)!!.contains("8分钟"))
        assertTrue(PickupEtaNotice.content(9, "已接单", 8, 12)!!.contains("12分钟"))
        assertNotNull(PickupEtaNotice.content(9, "accepted", 3, 4))
        assertNotNull(PickupEtaNotice.content(9, "accepted", 12, 14))
    }

    @Test fun suppressesUnchangedDecreasingAndInvalidEstimates() {
        assertNull(PickupEtaNotice.content(9, "accepted", 8, 8))
        assertNull(PickupEtaNotice.content(9, "accepted", 8, 6))
        assertNull(PickupEtaNotice.content(9, "accepted", null, -1))
    }

    @Test fun neverConfusesTripDurationWithPickupWaiting() {
        for (status in listOf("called", "arrived", "in_trip", "completed", "cancelled", "unknown")) {
            assertNull(PickupEtaNotice.content(9, status, 8, 12))
        }
    }
}
