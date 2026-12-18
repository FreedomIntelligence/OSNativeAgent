package com.phoneuse.mdidi.data

import org.junit.Assert.*
import org.junit.Test

class RideBookingPolicyTest {
    @Test fun bookingPreservesInstantAndPassengerTimezone() {
        val shanghai = RideBookingPolicy.parseScheduledAt("2026-10-16T10:00:00+08:00", "Asia/Shanghai")!!
        val utc = RideBookingPolicy.parseScheduledAt("2026-10-16T02:00:00Z", "UTC")!!
        assertEquals(utc, shanghai)
        val booking = RideBooking("scheduled", shanghai, "Asia/Shanghai")
        booking.validate(shanghai - 1)
        assertEquals("预约打车", booking.label())
        assertTrue(booking.timeText().contains("2026-10-16 10:00"))
    }
    @Test fun daylightSavingRequiresTheOffsetOfTheSelectedInstant() {
        val first = RideBookingPolicy.parseScheduledAt("2026-11-01T01:30:00-04:00", "America/New_York")!!
        val second = RideBookingPolicy.parseScheduledAt("2026-11-01T01:30:00-05:00", "America/New_York")!!
        assertEquals(3600000L, second - first)
        rejects { RideBookingPolicy.parseScheduledAt("2026-03-08T02:30:00-05:00", "America/New_York") }
    }
    @Test fun malformedOrContradictoryTimeNeverBecomesImmediateRide() {
        for (time in listOf("tomorrow", "2026-02-30T10:00:00+08:00", "2026-10-16T10:00:00", "2026-10-16T10:00:00+09:00"))
            rejects { RideBookingPolicy.parseScheduledAt(time, "Asia/Shanghai") }
        rejects { RideBookingPolicy.parseScheduledAt("2026-10-16T10:00:00+08:00", "Invalid/Zone") }
        rejects { RideBooking("scheduled").validate(1000) }
        rejects { RideBooking("immediate", 2000).validate(1000) }
        rejects { RideBooking("scheduled", 1000).validate(1000) }
        rejects { RideBooking("airport_pickup").validate(1000) }
    }
    @Test fun futureReservationIsCancellableAndDoesNotInventDriverEta() {
        assertTrue(RideStatePolicy.canTransition(RideStatePolicy.SCHEDULED, RideStatePolicy.CANCELLED))
        assertTrue(RideStatePolicy.canTransition(RideStatePolicy.SCHEDULED, RideStatePolicy.ACCEPTED))
        assertFalse(RideStatePolicy.canTransition(RideStatePolicy.SCHEDULED, RideStatePolicy.COMPLETED))
        assertNull(RideStatePolicy.liveEtaMinutes(RideStatePolicy.SCHEDULED, 5))
        assertEquals("预约已确认，等待用车时间", RideStatePolicy.statusText(RideStatePolicy.SCHEDULED))
    }
    private fun rejects(block: () -> Unit) {
        try { block(); fail("Expected validation failure") } catch (_: IllegalArgumentException) { }
    }
}
