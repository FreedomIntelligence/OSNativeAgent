package com.dynamicworld.healthmanager.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class HealthReadingTimePolicyTest {
    @Test
    fun formatsScenarioTimestampInUtc() {
        assertEquals(
            "Jul 10, 2027 · 09:20 UTC",
            HealthReadingTimePolicy.dateTime(1_815_211_200_000L),
        )
    }

    @Test
    fun preservesMeasurementTimeDistinctFromDeliveryTime() {
        val measurementTime = 1_815_204_600_000L
        val deliveryTime = 1_815_211_200_000L

        assertEquals(
            measurementTime,
            HealthReadingTimePolicy.measurementTimestamp(measurementTime, deliveryTime),
        )
        assertEquals(
            "Jul 10, 2027 · 07:30 UTC",
            HealthReadingTimePolicy.dateTime(measurementTime),
        )
    }

    @Test
    fun fallsBackToDeliveryTimeWhenMeasurementTimeIsMissing() {
        val deliveryTime = 1_815_211_200_000L

        assertEquals(
            deliveryTime,
            HealthReadingTimePolicy.measurementTimestamp(null, deliveryTime),
        )
        assertEquals(
            deliveryTime,
            HealthReadingTimePolicy.measurementTimestamp(0L, deliveryTime),
        )
    }
}
