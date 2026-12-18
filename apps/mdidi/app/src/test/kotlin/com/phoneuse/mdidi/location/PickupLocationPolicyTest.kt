package com.phoneuse.mdidi.location

import org.junit.Assert.*
import org.junit.Test

class PickupLocationPolicyTest {
    @Test fun acceptsFreshCoordinatesWithoutAssumingAHomeOrCity() {
        assertTrue(PickupLocationPolicy.usable(48.8566, 2.3522, 20f, 500))
        assertTrue(PickupLocationPolicy.usable(-33.86, 151.2, 1500f, 1_000))
    }
    @Test fun rejectsStaleInvalidAndFutureFixes() {
        assertFalse(PickupLocationPolicy.usable(48.8, 2.3, 10f, 120_001))
        assertFalse(PickupLocationPolicy.usable(48.8, 2.3, 10f, -1))
        assertFalse(PickupLocationPolicy.usable(Double.NaN, 2.3, 10f, 0))
        assertFalse(PickupLocationPolicy.usable(91.0, 2.3, 10f, 0))
        assertFalse(PickupLocationPolicy.usable(48.8, 2.3, Float.NaN, 0))
    }
}
