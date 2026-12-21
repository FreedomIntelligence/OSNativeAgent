package com.dynamicworld.fooddelivery.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeliveryTrackingPolicyTest {
    private fun validate(
        sequence: Int = 2,
        expectedSequence: Int = 2,
        progress: Double = 0.48,
        previousProgress: Double = 0.31,
        recordedAt: Long = 2_000L,
        previousRecordedAt: Long = 1_000L,
        etaAt: Long = 5_000L,
    ): String? = DeliveryTrackingPolicy.validationError(
        sequence = sequence,
        expectedSequence = expectedSequence,
        latitude = 37.7901,
        longitude = -122.4012,
        progress = progress,
        speedMps = 5.4,
        trafficLevel = "moderate",
        etaAt = etaAt,
        recordedAt = recordedAt,
        previousProgress = previousProgress,
        previousRecordedAt = previousRecordedAt,
    )

    @Test
    fun `valid next sample is accepted`() {
        assertNull(validate())
    }

    @Test
    fun `sequence gap and stale time are rejected`() {
        assertEquals(
            "delivery_sample_sequence_gap",
            validate(sequence = 3, expectedSequence = 2),
        )
        assertEquals(
            "stale_delivery_sample_time",
            validate(recordedAt = 1_000L, previousRecordedAt = 1_000L),
        )
    }

    @Test
    fun `progress regression and impossible eta are rejected`() {
        assertEquals(
            "delivery_progress_regression",
            validate(progress = 0.20, previousProgress = 0.31),
        )
        assertEquals(
            "invalid_delivery_eta",
            validate(recordedAt = 2_000L, etaAt = 1_999L),
        )
    }
}
