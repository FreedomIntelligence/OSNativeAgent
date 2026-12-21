package com.dynamicworld.healthmanager.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HealthVitalPolicyTest {
    @Test
    fun bloodPressureIsStructuredAndClassified() {
        val result = HealthVitalPolicy.normalize("blood_pressure", "166/103")!!

        assertEquals(mapOf("systolic" to 166, "diastolic" to 103), result.values)
        assertEquals("elevated", result.severity)
    }

    @Test
    fun criticalBloodPressureIsVisibleAsCritical() {
        assertEquals(
            "critical",
            HealthVitalPolicy.normalize("blood_pressure", "182/121")?.severity,
        )
    }

    @Test
    fun invalidBloodPressureIsRejected() {
        assertNull(HealthVitalPolicy.normalize("blood_pressure", "120"))
        assertNull(HealthVitalPolicy.normalize("blood_pressure", "80/120"))
    }

    @Test
    fun numericVitalRangesAreBounded() {
        assertEquals(72, HealthVitalPolicy.normalize("heart_rate", "72")?.values?.get("value"))
        assertNull(HealthVitalPolicy.normalize("sleep", "28"))
        assertNull(HealthVitalPolicy.normalize("weight", "0"))
    }
}
