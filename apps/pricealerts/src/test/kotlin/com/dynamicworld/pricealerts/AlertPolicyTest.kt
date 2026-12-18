package com.dynamicworld.pricealerts

import org.junit.Assert.*
import org.junit.Test

class AlertPolicyTest {
    @Test fun thresholdUsesTotalMinorUnitsAndAvailability() {
        val old = OfferSnapshot(22000, true)
        assertTrue(AlertPolicy.shouldNotify("below_price", 20000, old, OfferSnapshot(19000, true)))
        assertFalse(AlertPolicy.shouldNotify("below_price", 20000, old, OfferSnapshot(20000, true)))
        assertTrue(AlertPolicy.shouldNotify("at_or_below_price", 20000, old, OfferSnapshot(20000, true)))
        assertFalse(AlertPolicy.shouldNotify("below_price", 20000, old, OfferSnapshot(19000, false)))
        assertFalse(AlertPolicy.shouldNotify("below_price", 20000, old, OfferSnapshot(null, false)))
    }
    @Test fun repeatsStaySilentAndReopeningIsANewMatch() {
        val match = OfferSnapshot(19000, true, "stock 1")
        assertTrue(AlertPolicy.shouldNotify("below_price", 20000, null, match))
        assertFalse(AlertPolicy.shouldNotify("below_price", 20000, match, match))
        assertFalse(AlertPolicy.shouldNotify("below_price", 20000, match, match.copy(detail = "stock 2")))
        assertTrue(AlertPolicy.shouldNotify("below_price", 20000, match.copy(available = false), match))
    }
    @Test fun anyChangeIncludesJourneyAndStockButNotRegistrationOrRepeats() {
        val before = OfferSnapshot(20000, true, "gate A")
        assertFalse(AlertPolicy.shouldNotify("any_change", null, null, before))
        assertFalse(AlertPolicy.shouldNotify("any_change", null, before, before))
        assertTrue(AlertPolicy.shouldNotify("any_change", null, before, before.copy(detail = "gate B")))
        assertTrue(AlertPolicy.shouldNotify("any_change", null, before, before.copy(available = false)))
        assertTrue(AlertPolicy.shouldNotify("any_change", null, before, before.copy(priceMinor = 22000)))
    }
    @Test(expected = IllegalArgumentException::class) fun invalidThresholdIsRejected() {
        AlertPolicy.shouldNotify("below_price", null, null, OfferSnapshot(100, true))
    }
}
