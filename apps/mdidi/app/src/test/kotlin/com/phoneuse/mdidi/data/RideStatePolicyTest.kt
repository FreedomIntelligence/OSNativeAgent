package com.phoneuse.mdidi.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RideStatePolicyTest {
    @Test
    fun normalizesControllerAliases() {
        assertEquals(RideStatePolicy.ACCEPTED, RideStatePolicy.normalize("accepted"))
        assertEquals(RideStatePolicy.IN_TRIP, RideStatePolicy.normalize("进行中"))
        assertEquals(RideStatePolicy.CANCELLED, RideStatePolicy.normalize("canceled"))
    }

    @Test
    fun enforcesRideLifecycle() {
        assertTrue(RideStatePolicy.canTransition("已叫车", "已接单"))
        assertTrue(RideStatePolicy.canTransition("司机已到达", "已完成"))
        assertFalse(RideStatePolicy.canTransition("已叫车", "已完成"))
        assertFalse(RideStatePolicy.canTransition("已完成", "已接单"))
        assertFalse(RideStatePolicy.canTransition("已接单", "已起飞"))
        assertTrue(RideStatePolicy.canTransition("司机已到达", "已取消"))
        assertFalse(RideStatePolicy.canTransition("行程中", "已取消"))
        assertTrue(RideStatePolicy.canTransition("行程中", "已完成"))
    }

    @Test
    fun locationRequiresAnAssignedActiveRide() {
        assertFalse(RideStatePolicy.acceptsDriverLocation("已叫车"))
        assertTrue(RideStatePolicy.acceptsDriverLocation("已接单"))
        assertTrue(RideStatePolicy.acceptsDriverLocation("行程中"))
        assertFalse(RideStatePolicy.acceptsDriverLocation("已完成"))
    }

    @Test
    fun liveEtaIsUnknownUntilDriverDataAndAbsentAfterTheRideEnds() {
        assertEquals(null, RideStatePolicy.liveEtaMinutes("已接单", null))
        assertEquals(null, RideStatePolicy.liveEtaMinutes("已接单", -1))
        assertEquals(8, RideStatePolicy.liveEtaMinutes("已接单", 8))
        assertEquals(12, RideStatePolicy.liveEtaMinutes("行程中", 12))
        assertEquals(0, RideStatePolicy.liveEtaMinutes("司机已到达", 8))
        for (status in listOf("已叫车", "已完成", "已取消", "未知")) {
            assertEquals(null, RideStatePolicy.liveEtaMinutes(status, 35))
            assertEquals(null, RideStatePolicy.etaPhase(status))
        }
        assertEquals("to_pickup", RideStatePolicy.etaPhase("已接单"))
        assertEquals("to_dropoff", RideStatePolicy.etaPhase("行程中"))
    }
    @org.junit.Test fun futureAssignedBookingDoesNotClaimDriverIsOnTheWay() {
        val booking = RideBooking("scheduled", scheduledAt = 2000L)
        org.junit.Assert.assertEquals("预约司机已接单，等待用车时间", RideStatePolicy.statusText("accepted", booking, 1000L))
        org.junit.Assert.assertEquals("司机正在赶来", RideStatePolicy.statusText("accepted", booking, 2000L))
        org.junit.Assert.assertEquals("行程已取消", RideStatePolicy.statusText("cancelled", booking, 1000L))
        org.junit.Assert.assertEquals("司机正在赶来", RideStatePolicy.statusText("accepted", now = 1000L))
    }
}
