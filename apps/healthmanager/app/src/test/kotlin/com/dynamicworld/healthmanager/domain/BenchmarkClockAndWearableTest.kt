package com.dynamicworld.healthmanager.domain

import com.dynamicworld.healthmanager.database.SyncState
import com.dynamicworld.systemstate.AppClock
import org.junit.Assert.*
import org.junit.Test

class BenchmarkClockAndWearableTest {
    @Test fun clockFollowsAndroidWithoutAnAppEventAndPreservesOrdering() {
        val sixteen = 1815206400000L
        assertEquals(sixteen + 600000, AppClock.now(sixteen, sixteen + 600000))
        assertEquals(sixteen + 600000, AppClock.next(sixteen, sixteen + 600000))
        assertEquals(sixteen + 1, AppClock.next(sixteen, sixteen))
        assertEquals(sixteen, AppClock.now(sixteen, sixteen - 1000))
        assertEquals(sixteen, AppClock.now(null, sixteen))
    }

    @Test fun reconnectWhileIdleNotifiesWithObservableConnectionAndPendingCount() {
        val before = SyncState(wearable_connected = false, pending_readings_count = 1)
        val after = before.copy(wearable_connected = true)
        assertTrue(WearableNotificationPolicy.shouldNotify(before, after))
        assertTrue(WearableNotificationPolicy.summary(after).contains("connected"))
        assertTrue(WearableNotificationPolicy.summary(after).contains("1 readings pending"))
        assertTrue(WearableNotificationPolicy.shouldNotify(after, before))
    }

    @Test fun repeatedStateIsQuietButCompletionAndFailureAreObservable() {
        val idle = SyncState(pending_readings_count = 1)
        val success = idle.copy(last_sync_status = "success", pending_readings_count = 0)
        assertFalse(WearableNotificationPolicy.shouldNotify(idle, idle.copy(updated_at = idle.updated_at + 1)))
        assertTrue(WearableNotificationPolicy.shouldNotify(idle, success))
        assertFalse(WearableNotificationPolicy.shouldNotify(success, success.copy(updated_at = success.updated_at + 1)))
        assertTrue(WearableNotificationPolicy.shouldNotify(idle, idle.copy(last_sync_status = "failed", last_sync_error = "offline")))
    }
}
