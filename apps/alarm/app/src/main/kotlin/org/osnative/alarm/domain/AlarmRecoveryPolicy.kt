package org.osnative.alarm.domain

import org.osnative.alarm.data.AlarmRecord

/** Recovery uses the user's configured ringing window, never an arbitrary global grace period. */
object AlarmRecoveryPolicy {
    fun recover(record: AlarmRecord, now: Long): AlarmRecord {
        if (record.alarmState != 1) return record
        val due = record.nextTriggerAt ?: record.alarmTime
        if (due > now) return record
        val ringingWindow = (record.alarmRingDuration * 60_000.0).toLong().coerceAtLeast(0L)
        // A committed one-shot/snooze interrupted briefly keeps its exact
        // deadline and version, so the eventual callback has the same identity.
        if ((record.daysOfWakeType == 0 || record.nextTriggerIsSnooze) &&
            now - due < ringingWindow) return record
        if (record.daysOfWakeType != 0) {
            val next = requireNotNull(AlarmSchedulePolicy.nextTrigger(
                record.alarmTime, record.daysOfWakeType, record.daysOfWeek.toSet(), now,
            )) { "repeating alarm has no future occurrence" }
            return record.copy(nextTriggerAt = next, nextTriggerIsSnooze = false, alarmSnoozeUsed = 0,
                resourceVersion = record.resourceVersion + 1, updatedAt = now,
                deliveryOutcome = "missed_occurrence", deliveryReason = "Previous occurrence missed; the next repeat is scheduled")
        }
        return record.copy(alarmState = 0, nextTriggerAt = null, nextTriggerIsSnooze = false,
            resourceVersion = record.resourceVersion + 1, updatedAt = now,
            deliveryOutcome = "missed", deliveryReason = "Missed alarm: its configured ringing window has ended")
    }
}
