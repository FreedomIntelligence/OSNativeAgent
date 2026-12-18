package org.osnative.agent.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StateClockPolicyTest {
    @Test
    fun ordinaryElapsedTimeAndSmallReadLatencyKeepTheEpoch() {
        assertFalse(StateClockPolicy.hasDiscontinuity(1_000L, 10_000L, 26_750L, 35_000L))
        assertFalse(StateClockPolicy.hasDiscontinuity(1_000L, 10_000L, 6_000L, 10_000L))
        assertFalse(StateClockPolicy.hasDiscontinuity(0L, 0L, 50_000L, 10_000L))
    }

    @Test
    fun forwardAndBackwardWallClockJumpsInvalidateTheEpoch() {
        assertTrue(StateClockPolicy.hasDiscontinuity(1_000L, 10_000L, 50_000L, 11_000L))
        assertTrue(StateClockPolicy.hasDiscontinuity(50_000L, 10_000L, 1_000L, 11_000L))
        assertTrue(StateClockPolicy.hasDiscontinuity(50_000L, 10_000L, 50_000L, 9_000L))
    }

    @Test
    fun callbacksAndLastKnownFixesFromBeforeResetAreRejected() {
        assertFalse(StateClockPolicy.acceptsLocation(1_000L, 10_000_000_000L, 11_000_000_000L,
            3_000L, 12_000_000_000L))
        assertFalse(StateClockPolicy.acceptsLocation(1_000L, 10_000_000_000L, 0L,
            500_000L, 12_000_000_000L))
        assertFalse(StateClockPolicy.acceptsLocation(500_000L, 10_000_000_000L, 0L,
            3_000L, 12_000_000_000L))
    }

    @Test
    fun aNewFixKeepsItsActualWallTimestampAndMonotonicAge() {
        assertTrue(StateClockPolicy.acceptsLocation(2_000L, 11_000_000_000L, 11_000_000_000L,
            3_000L, 12_000_000_000L))
        assertFalse(StateClockPolicy.acceptsLocation(3_000L, 0L, 0L,
            3_000L, 12_000_000_000L))
        assertFalse(StateClockPolicy.acceptsLocation(3_000L, 13_000_000_000L, 0L,
            3_000L, 12_000_000_000L))
    }
}
