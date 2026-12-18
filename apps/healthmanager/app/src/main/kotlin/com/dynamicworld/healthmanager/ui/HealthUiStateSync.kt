package com.dynamicworld.healthmanager.ui

import androidx.room.InvalidationTracker
import com.dynamicworld.healthmanager.database.HealthDatabase
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate

internal val HEALTH_UI_STATE_TABLES = arrayOf(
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
)

/** Emits once immediately and again whenever Room invalidates UI-visible state. */
internal fun HealthDatabase.observeHealthUiStateChanges(): Flow<Set<String>> = callbackFlow {
    val observer = object : InvalidationTracker.Observer(HEALTH_UI_STATE_TABLES) {
        override fun onInvalidated(tables: Set<String>) {
            trySend(tables)
        }
    }
    invalidationTracker.addObserver(observer)
    trySend(HEALTH_UI_STATE_TABLES.toSet())
    awaitClose { invalidationTracker.removeObserver(observer) }
}.conflate()

internal suspend fun collectHealthUiStateChanges(
    changes: Flow<*>,
    refresh: suspend () -> Unit,
) {
    changes.collectLatest { refresh() }
}
