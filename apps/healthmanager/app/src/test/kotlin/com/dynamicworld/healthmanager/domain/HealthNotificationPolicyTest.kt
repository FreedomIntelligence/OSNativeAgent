package com.dynamicworld.healthmanager.domain

import com.dynamicworld.healthmanager.database.VitalReading
import com.dynamicworld.healthmanager.database.Medication
import com.dynamicworld.healthmanager.database.SyncState
import org.junit.Assert.*
import org.junit.Test

class HealthNotificationPolicyTest {
    private val sleep = VitalReading(handle = "sleep-1", type = "sleep", value_json = "{\"value\":7}",
        unit = "hours", timestamp = 1000, source = "wearable")

    @Test fun normalUploadsAndCorrectionsNotifyButReplayDoesNot() {
        assertTrue(HealthNotificationPolicy.readingChanged(null, sleep))
        assertFalse(HealthNotificationPolicy.needsAttention(sleep))
        assertFalse(HealthNotificationPolicy.readingChanged(sleep, sleep.copy(reading_id = 25, value_json = "{\"value\":7.0}")))
        assertTrue(HealthNotificationPolicy.readingChanged(sleep, sleep.copy(value_json = "{\"value\":6}")))
        assertTrue(HealthNotificationPolicy.readingChanged(sleep, sleep.copy(handle = "sleep-2", timestamp = 2000)))
    }

    @Test fun refillsAndStopsAreObservableOutsideTheLowSupplyThreshold() {
        val med = Medication(handle = "med-1", name = "Medicine", dose = "1", schedule = "daily", remaining_count = 5)
        assertTrue(HealthNotificationPolicy.medicationChanged(med, med.copy(remaining_count = 20)))
        assertTrue(HealthNotificationPolicy.medicationChanged(med, med.copy(active = false)))
        assertFalse(HealthNotificationPolicy.medicationChanged(med, med.copy(last_taken_at = 1000)))
    }

    @Test fun pendingDataAndRecoveryAreObservableButTimestampAloneIsNot() {
        val state = SyncState(last_sync_status = "pending", pending_readings_count = 2)
        assertTrue(WearableNotificationPolicy.shouldNotify(state, state.copy(pending_readings_count = 3)))
        assertTrue(WearableNotificationPolicy.shouldNotify(state, state.copy(last_sync_status = "syncing")))
        assertFalse(WearableNotificationPolicy.shouldNotify(state, state.copy(updated_at = state.updated_at + 100)))
    }
}
