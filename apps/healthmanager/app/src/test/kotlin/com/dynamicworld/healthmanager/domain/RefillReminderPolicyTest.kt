package com.dynamicworld.healthmanager.domain

import com.dynamicworld.healthmanager.database.Medication
import com.dynamicworld.healthmanager.database.MedicationEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RefillReminderPolicyTest {
    private val medication = Medication(handle = "amlodipine", name = "Amlodipine", dose = "5mg", schedule = "21:00", remaining_count = 2)

    @Test
    fun refillReminderIsDistinctFromTakingMedicationOrChangingStock() {
        val before = medication.copy()
        val (event, created) = RefillReminderPolicy.select(medication, emptyList(), "refill", 1000)
        assertTrue(created)
        assertEquals("refill_reminder", event.operation)
        assertEquals("refill_reminder_created", event.event_type)
        assertEquals("normal", event.notification_policy)
        assertEquals("scheduled", event.status)
        assertEquals(before, medication)
    }

    @Test
    fun existingDoseReminderDoesNotSuppressRefillAndRefillRetryIsIdempotent() {
        val doseReminder = MedicationEvent(handle = "dose", medication_handle = medication.handle,
            event_type = "reminder_created", operation = "reminder_only", status = "scheduled")
        val (refill, created) = RefillReminderPolicy.select(medication, listOf(doseReminder), "refill", 1000)
        assertTrue(created)
        val (retry, createdAgain) = RefillReminderPolicy.select(medication, listOf(doseReminder, refill), "retry", 2000)
        assertFalse(createdAgain)
        assertEquals(refill, retry)
    }

    @Test
    fun otherMedicationAndStoppedMedicationCannotBeConfused() {
        val other = MedicationEvent(handle = "other", medication_handle = "vitamin_d",
            event_type = "refill_reminder_created", operation = "refill_reminder", status = "scheduled")
        assertTrue(RefillReminderPolicy.select(medication, listOf(other), "refill", 1000).second)
        assertThrows(IllegalArgumentException::class.java) {
            RefillReminderPolicy.select(medication.copy(active = false), emptyList(), "refill", 1000)
        }
    }
}
