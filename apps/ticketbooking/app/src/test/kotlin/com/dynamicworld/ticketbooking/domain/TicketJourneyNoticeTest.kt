package com.dynamicworld.ticketbooking.domain

import com.dynamicworld.ticketbooking.database.entities.Trip
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TicketJourneyNoticeTest {
    private val trip = Trip(
        trip_id = "MU5501", mode = "flight", carrier = "Eastline Air",
        origin = "Shanghai", destination = "Beijing",
        depart_ts = 1_000_000L, arrive_ts = 8_200_000L, duration_min = 120,
        cabin_class = "economy", price = 180.0, terminal = "T3", arrival_terminal = "T2",
        delay_min = 90, last_updated_at = 1_000_000L, fare_options_json = "",
    )

    @Test
    fun `arrival terminal update remains distinguishable during an unchanged delay`() {
        val before = TicketJourneyNotice.summary(trip, "2027-07-11")
        val after = TicketJourneyNotice.summary(trip.copy(arrival_terminal = "T1"), "2027-07-11")
        assertNotEquals(before, after)
        assertTrue(after.contains("MU5501 is delayed 90 minutes"))
        assertTrue(after.contains("Departure terminal T3"))
        assertTrue(after.contains("Arrival terminal T1"))
        assertFalse(after.contains("Arrival terminal T2"))
    }

    @Test
    fun `terminal fields do not replace cancellation or boarding state`() {
        val cancelled = TicketJourneyNotice.summary(trip.copy(service_status = "cancelled", status_reason = "Weather"), "2027-07-11")
        assertTrue(cancelled.contains("was cancelled: Weather"))
        assertFalse(cancelled.contains("is delayed"))
        val boarding = TicketJourneyNotice.summary(trip.copy(service_status = "boarding"), "2027-07-11")
        assertTrue(boarding.contains("is boarding"))
        assertTrue(boarding.contains("Departure terminal T3"))
    }

    @Test
    fun `unknown terminal is omitted and train platforms are not called airport terminals`() {
        val unknown = TicketJourneyNotice.summary(trip.copy(terminal = "", arrival_terminal = " "), "2027-07-11")
        assertFalse(unknown.contains("terminal"))
        val train = TicketJourneyNotice.summary(trip.copy(mode = "train", terminal = "4", arrival_terminal = "2"), "2027-07-11")
        assertTrue(train.contains("Departure platform 4"))
        assertTrue(train.contains("Arrival platform 2"))
        assertFalse(train.contains("terminal"))
    }
}
