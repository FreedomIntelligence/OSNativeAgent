package com.dynamicworld.healthmanager.domain

import com.dynamicworld.healthmanager.database.SyncState

object WearableNotificationPolicy {
    fun shouldNotify(before: SyncState, after: SyncState): Boolean =
        before.wearable_connected != after.wearable_connected ||
            before.last_sync_status != after.last_sync_status ||
            before.last_sync_error != after.last_sync_error ||
            before.pending_readings_count != after.pending_readings_count

    fun summary(state: SyncState): String =
        "Wearable ${if (state.wearable_connected) "connected" else "disconnected"} · " +
            "sync ${state.last_sync_status} · ${state.pending_readings_count} readings pending"
}
