package com.dynamicworld.healthmanager.domain

import com.dynamicworld.healthmanager.database.HealthSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class HealthSummarySnapshotTest {
    @Test
    fun sharingUsesPersistedBodyVerbatimInsteadOfReconstructingFromLiveRecords() {
        val summary = HealthSummary(handle = "snapshot", fields_json = "[\"active_medications\"]",
            date_range = "last_7d", created_at = 1000, body_text = "Saved medication 5mg at 21:00\n")
        assertEquals(summary.body_text, HealthSummarySnapshotService.bodyForSharing(summary))
    }

    @Test
    fun legacyMetadataCannotBeMisrepresentedAsAnOriginalSnapshot() {
        val summary = HealthSummary(handle = "legacy", fields_json = "[\"active_medications\"]", date_range = "last_7d")
        assertThrows(IllegalArgumentException::class.java) {
            HealthSummarySnapshotService.bodyForSharing(summary)
        }
    }
}
