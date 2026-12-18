package com.dynamicworld.healthmanager.ui

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class HealthUiStateSyncTest {
    @Test
    fun externalDatabaseMutationRefreshesUiObservedState() = runBlocking {
        val databaseRows = mutableListOf("initial_reading")
        val uiObservedSnapshots = mutableListOf<List<String>>()
        val invalidations = flow {
            emit(setOf("vital_readings"))
            databaseRows += "externally_injected_reading"
            emit(setOf("vital_readings"))
        }

        collectHealthUiStateChanges(invalidations) {
            uiObservedSnapshots += databaseRows.toList()
        }

        assertEquals(
            listOf(
                listOf("initial_reading"),
                listOf("initial_reading", "externally_injected_reading"),
            ),
            uiObservedSnapshots,
        )
    }

    @Test
    fun observedTablesCoverTheCompleteUiProjection() {
        assertEquals(
            setOf(
                "health_profiles",
                "vital_readings",
                "medications",
                "medication_events",
                "health_events",
                "health_summaries",
                "share_receipts",
                "care_contacts",
                "sync_state",
                "app_runtime_state",
                "audit_events",
            ),
            HEALTH_UI_STATE_TABLES.toSet(),
        )
    }
}
