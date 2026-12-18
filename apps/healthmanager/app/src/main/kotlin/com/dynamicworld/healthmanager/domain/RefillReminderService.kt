package com.dynamicworld.healthmanager.domain

import androidx.room.withTransaction
import com.dynamicworld.healthmanager.database.AuditEvent
import com.dynamicworld.healthmanager.database.HealthDatabase
import com.dynamicworld.healthmanager.database.ScopedHandle
import java.util.UUID

object RefillReminderService {
    suspend fun create(database: HealthDatabase, medicationHandle: String, occurredAt: Long, source: String): Pair<String, Boolean> =
        database.withTransaction {
            val medication = requireNotNull(database.medicationDao().getByHandle(medicationHandle)) { "Medication not found" }
            val (event, created) = RefillReminderPolicy.select(
                medication, database.medicationEventDao().getAll(),
                "medication_event_handle_refill_${UUID.randomUUID()}", occurredAt,
            )
            if (created) {
                val identifier = database.medicationEventDao().insert(event)
                database.scopedHandleDao().insert(ScopedHandle(event.handle, "medication_event", identifier))
            }
            database.auditEventDao().insert(AuditEvent(
                event_type = if (created) "medication_refill_reminder" else "medication_refill_reminder_already_scheduled",
                details = "Refill reminder for $medicationHandle via $source; no dose or inventory change",
                authority = "health.medications.write",
                object_handle = event.handle,
            ))
            event.handle to created
        }
}
