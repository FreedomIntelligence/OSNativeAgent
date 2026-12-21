package com.dynamicworld.ticketbooking.domain

import com.dynamicworld.ticketbooking.database.entities.Trip
import org.junit.Assert.*
import org.junit.Test

class FlightFarePolicyTest {
    private fun trip(price: Double = 100.0) = Trip("T1", "flight", "Test Air", "A", "B", 1000, 2000, 60, "economy", price, last_updated_at = 1)
    @Test fun `two travelers pay their own extra bags and optional insurance`() {
        val q = FlightFarePolicy.quote(trip(), "basic", listOf("included", "checked_20"), "delay")
        assertEquals(20000, q.fareTotalMinor)
        assertEquals(3000, q.baggageTotalMinor)
        assertEquals(1200, q.insuranceTotalMinor)
        assertEquals(24200, q.totalMinor)
        assertEquals(listOf(0, 20), q.baggage.map { it.checkedKg })
    }
    @Test fun `included baggage is not charged twice and upgrades only charge difference`() {
        val q = FlightFarePolicy.quote(trip(), "standard", listOf("included", "checked_30"), "none")
        assertEquals(25000, q.fareTotalMinor)
        assertEquals(1500, q.baggageTotalMinor)
        assertEquals(0, q.insuranceTotalMinor)
        assertNull(q.insurance)
        assertEquals(26500, q.totalMinor)
        assertEquals(listOf(20, 30), q.baggage.map { it.checkedKg })
    }
    @Test fun `unselected insurance never adds a premium`() {
        val q = FlightFarePolicy.quote(trip(176.0), "flex", listOf("included"), "none")
        assertEquals(23100, q.totalMinor)
        assertNull(q.insurance)
        assertEquals(30, q.baggage.single().checkedKg)
    }
    @Test fun `quote tokens detect current price configuration inventory and selection changes`() {
        val t = trip();val q = FlightFarePolicy.quote(t, "basic", listOf("included"), "none")
        listOf(t.copy(price = 101.0), t.copy(resource_version = 2), t.copy(fare_options_json = t.fare_options_json.replace("3000", "3100"))).forEach {
            assertNotEquals(q.token, FlightFarePolicy.quote(it, "basic", listOf("included"), "none").token)
        }
        assertNotEquals(q.token, FlightFarePolicy.quote(t, "basic", listOf("checked_20"), "none").token)
    }
    @Test fun `deleted or invalid catalog never recreates offers during a read`() {
        assertNull(FlightFarePolicy.catalog(trip().copy(fare_options_json = "")))
        assertNull(FlightFarePolicy.catalog(trip().copy(fare_options_json = "{\"fares\":[]}")))
        assertThrows(IllegalArgumentException::class.java) { FlightFarePolicy.quote(trip(), "deleted", listOf("included"), "none") }
        assertThrows(IllegalArgumentException::class.java) { FlightFarePolicy.quote(trip(), "basic", listOf("invalid"), "none") }
        assertThrows(IllegalArgumentException::class.java) { FlightFarePolicy.quote(trip(), "basic", listOf("included"), "removed_insurance") }
    }
    @Test fun `saved quote preserves paid price rules and cover after inventory changes`() {
        val q = FlightFarePolicy.quote(trip(), "basic", listOf("checked_30"), "travel")
        val saved = FlightFarePolicy.saved(FlightFarePolicy.json(q))!!
        assertEquals(q, saved)
        assertFalse(saved.fare.refundable)
        assertTrue(FlightFarePolicy.quote(trip(), "standard", listOf("included"), "none").fare.refundable)
        assertEquals(15900, saved.totalMinor)
    }
    @Test fun `money uses integer cents and empty passenger list is rejected`() {
        assertEquals(101, FlightFarePolicy.minor(1.005))
        assertThrows(IllegalArgumentException::class.java) { FlightFarePolicy.quote(trip(), "basic", emptyList(), "none") }
    }
}
