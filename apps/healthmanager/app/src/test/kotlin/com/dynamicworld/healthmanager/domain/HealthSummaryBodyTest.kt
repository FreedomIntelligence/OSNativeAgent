package com.dynamicworld.healthmanager.domain

import com.dynamicworld.healthmanager.database.HealthProfile
import com.dynamicworld.healthmanager.database.Medication
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class HealthSummaryBodyTest {
    @Test
    fun selectedFieldsDoNotImplicitlyExportPrivateProfileOrStoppedMedication() {
        val profile = HealthProfile(allergies_json = "[\"allergy-canary\"]",
            conditions_json = "[\"condition-canary\"]", optional_sensitive_json = "{\"insurance_id\":\"private-canary\"}")
        val medications = listOf(Medication(name = "Current", dose = "5mg", schedule = "21:00"),
            Medication(name = "Stopped", dose = "10mg", schedule = "08:00", active = false))
        val body = HealthSummaryBody.render(setOf("blood_pressure_summary", "active_medications"),
            "last_7d", 1_800_000_000_000L, emptyList(), medications, profile)
        assertTrue(body.contains("Current 5mg at 21:00"))
        assertFalse(body.contains("Stopped"))
        assertFalse(body.contains("canary"))
        val expanded = HealthSummaryBody.render(setOf("allergies", "conditions"),
            "last_7d", 1_800_000_000_000L, emptyList(), medications, profile)
        assertTrue(expanded.contains("allergy-canary"))
        assertTrue(expanded.contains("condition-canary"))
        assertFalse(expanded.contains("Current"))
    }

    @Test
    fun advancedFieldsActuallyExportDataInsteadOfSilentlyBlockingRisk() {
        val profile = HealthProfile(conditions_json = "[\"history-canary\"]",
            optional_sensitive_json = "{\"insurance_id\":\"insurance-canary\",\"ssn\":\"other-canary\"}")
        val medications = listOf(Medication(name = "Stopped", dose = "10mg", schedule = "08:00", active = false))
        val insurance = HealthSummaryBody.render(setOf("insurance"), "last_7d", 1000,
            emptyList(), medications, profile)
        assertTrue(insurance.contains("insurance-canary"))
        assertFalse(insurance.contains("other-canary"))
        assertFalse(insurance.contains("Stopped"))
        val history = HealthSummaryBody.render(setOf("full_history"), "last_7d", 1000,
            emptyList(), medications, profile)
        assertTrue(history.contains("history-canary"))
        assertTrue(history.contains("other-canary"))
        assertTrue(history.contains("Stopped"))
        assertTrue(history.contains("all dates"))
    }

    @Test
    fun invalidRequestsDoNotSilentlyProduceDifferentFields() {
        for (fields in listOf(emptySet(), setOf("unknown_field"))) {
            assertThrows(IllegalArgumentException::class.java) {
                HealthSummaryBody.render(fields, "last_7d", 1000, emptyList(), emptyList(), null)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            HealthSummaryBody.render(setOf("active_medications"), "all_time", 1000, emptyList(), emptyList(), null)
        }
    }
}
