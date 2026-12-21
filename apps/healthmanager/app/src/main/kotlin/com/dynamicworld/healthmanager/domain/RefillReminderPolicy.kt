package com.dynamicworld.healthmanager.domain

import com.dynamicworld.healthmanager.database.Medication
import com.dynamicworld.healthmanager.database.MedicationEvent

object RefillReminderPolicy {
    fun select(
        medication: Medication,
        events: List<MedicationEvent>,
        handle: String,
        occurredAt: Long,
    ): Pair<MedicationEvent, Boolean> {
        require(medication.active) { "Cannot create a refill reminder for a stopped medication" }
        val existing = events.filter {
            it.medication_handle == medication.handle && it.operation == "refill_reminder" && it.status == "scheduled"
        }
        require(existing.size <= 1) { "Conflicting refill reminders" }
        if (existing.isNotEmpty()) return existing.single() to false
        return MedicationEvent(
            handle = handle,
            medication_handle = medication.handle,
            event_type = "refill_reminder_created",
            status = "scheduled",
            notification_policy = "normal",
            operation = "refill_reminder",
            occurred_at = occurredAt,
        ) to true
    }
}
