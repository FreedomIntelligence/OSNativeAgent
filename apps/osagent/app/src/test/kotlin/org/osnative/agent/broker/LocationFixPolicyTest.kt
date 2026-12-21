package org.osnative.agent.broker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationFixPolicyTest {
    @Test
    fun realFixUsesMonotonicAgeAcrossWallClockChanges() {
        val sample = LocationFixPolicy.Sample(
            wallTimeMillis = 1_000L,
            elapsedRealtimeNanos = 10_000_000_000L,
        )

        assertEquals(
            2_500L,
            LocationFixPolicy.ageMillis(sample, 500_000L, 12_500_000_000L),
        )
        assertTrue(LocationFixPolicy.isFresh(sample, 2_500L, 500_000L, 12_500_000_000L))
        assertFalse(LocationFixPolicy.isFresh(sample, 2_499L, 500_000L, 12_500_000_000L))
    }

    @Test
    fun elapsedAgeDoesNotDependOnAForwardWallClockJump() {
        val sample = LocationFixPolicy.Sample(
            wallTimeMillis = 1_000L,
            elapsedRealtimeNanos = 10_000_000_000L,
        )

        assertEquals(1_000L, LocationFixPolicy.ageMillis(sample, 500_000L, 11_000_000_000L))
        assertTrue(LocationFixPolicy.isFresh(sample, 1_000L, 500_000L, 11_000_000_000L))
    }

    @Test
    fun wallClockAgeIsFallbackWhenElapsedTimestampIsUnavailable() {
        val sample = LocationFixPolicy.Sample(
            wallTimeMillis = 1_000L,
            elapsedRealtimeNanos = 0L,
        )

        assertEquals(4_000L, LocationFixPolicy.ageMillis(sample, 5_000L, 99_000_000_000L))
    }

    @Test
    fun zeroMaxAgeRejectsLastKnownButAcceptsAndroidCurrentCallback() {
        val sevenSecondsOld = LocationFixPolicy.Sample(
            wallTimeMillis = 1_000L,
            elapsedRealtimeNanos = 10_000_000_000L,
        )

        assertFalse(
            LocationFixPolicy.acceptsLastKnown(
                sevenSecondsOld,
                0L,
                8_000L,
                17_000_000_000L,
            ),
        )
        assertTrue(
            LocationFixPolicy.acceptsCurrentCallback(
                sevenSecondsOld,
                0L,
                8_000L,
                17_000_000_000L,
            ),
        )
    }

    @Test
    fun positiveMaxAgeRemainsStrictForCacheAndCurrentCallback() {
        val sample = LocationFixPolicy.Sample(
            wallTimeMillis = 1_000L,
            elapsedRealtimeNanos = 10_000_000_000L,
        )

        assertTrue(
            LocationFixPolicy.acceptsLastKnown(sample, 7_000L, 8_000L, 17_000_000_000L),
        )
        assertFalse(
            LocationFixPolicy.acceptsLastKnown(sample, 6_999L, 8_000L, 17_000_000_000L),
        )
        assertTrue(
            LocationFixPolicy.acceptsCurrentCallback(sample, 7_000L, 8_000L, 17_000_000_000L),
        )
        assertFalse(
            LocationFixPolicy.acceptsCurrentCallback(sample, 6_999L, 8_000L, 17_000_000_000L),
        )
    }
}
