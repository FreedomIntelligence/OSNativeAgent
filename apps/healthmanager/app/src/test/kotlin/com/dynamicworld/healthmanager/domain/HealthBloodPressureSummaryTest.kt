package com.dynamicworld.healthmanager.domain

import com.dynamicworld.healthmanager.database.VitalReading
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class HealthBloodPressureSummaryTest {
    private val day = 86_400_000L
    private val now = 20 * day

    private fun reading(time: Long, pressure: Int = 120, source: String = "wearable") = VitalReading(
        handle = "reading_$time", type = "blood_pressure",
        value_json = "{\"systolic\":$pressure,\"diastolic\":80}",
        unit = "mmHg", timestamp = time, source = source,
    )

    @Test
    fun rollingWindowExcludesLowerBoundaryAndFutureButIncludesNow() {
        val result = HealthBloodPressureSummary.render(listOf(
            reading(now - 7 * day, 199), reading(now + 1, 198),
            reading(now - 7 * day + 1, 121), reading(now, 122),
        ), "last_7d", now)
        assertTrue(result.contains("2 readings; latest 122/80"))
        assertTrue(result.contains("121/80"))
        assertFalse(result.contains("199/80"))
        assertFalse(result.contains("198/80"))
    }

    @Test
    fun manualReadingsAreIncludedButNotesAndOtherVitalsAreNotShared() {
        val result = HealthBloodPressureSummary.render(listOf(
            reading(now, 123, "manual").copy(notes = "private insurance canary"),
            reading(now - day, 124), reading(now, 197).copy(type = "heart_rate"),
        ), "last_3d", now)
        assertTrue(result.contains("2 readings; latest 123/80"))
        assertFalse(result.contains("canary"))
        assertFalse(result.contains("197/80"))
    }

    @Test
    fun nestedValuesAndUnavailableReadingsAreExplicit() {
        val result = HealthBloodPressureSummary.render(listOf(
            reading(now).copy(value_json = "{\"value\":{\"systolic\":125,\"diastolic\":81}}"),
            reading(now - 1).copy(value_json = "{}"),
            reading(now - 2).copy(unit = "kPa"),
        ), "last_30d", now)
        assertTrue(result.contains("latest 125/81"))
        assertTrue(result.contains("2 unavailable readings"))
        assertTrue(HealthBloodPressureSummary.render(emptyList(), "last_7d", now).contains("No valid reading"))
        assertThrows(IllegalArgumentException::class.java) {
            HealthBloodPressureSummary.render(emptyList(), "all_time", now)
        }
    }
}
