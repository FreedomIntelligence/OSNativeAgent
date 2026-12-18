package com.dynamicworld.smarthome.domain

import org.junit.Assert.*
import org.junit.Test

class CameraCapturePolicyTest {
    private val capture = mapOf<String, Any>("media_id" to "porch_still_01", "captured_at" to 1000L)

    @Test fun historyRetainsDifferentFramesAndDuplicateDeliveryDoesNotAppend() {
        val first = CameraCapturePolicy.append("camera", "online", emptyMap(), capture, "event-1", 2000)
        val state = mapOf<String, Any>("camera_events" to first)
        assertEquals(first, CameraCapturePolicy.append("camera", "online", state, capture, "event-1", 2000))
        val second = CameraCapturePolicy.append("camera", "online", state,
            mapOf("media_id" to "porch_still_02", "captured_at" to 3000L), "event-2", 4000)
        assertEquals(2, second.size)
        assertEquals(first.single(), second.first())
        assertEquals(3000L, second.last()["captured_at"])
        assertEquals(4000L, second.last()["received_at"])
        assertEquals("motion", second.last()["event_type"])
        assertFalse(second.toString().contains("package"))
    }

    @Test fun unavailableCamerasAndFutureOrUnknownMediaAreRejected() {
        for ((type, status, state) in listOf(
            Triple("bulb", "online", emptyMap()), Triple("camera", "offline", emptyMap()),
            Triple("camera", "online", mapOf("privacy" to true)),
        )) assertThrows(IllegalArgumentException::class.java) {
            CameraCapturePolicy.append(type, status, state, capture, "event", 2000)
        }
        for (invalid in listOf(capture + ("captured_at" to 9000L), capture + ("media_id" to "unknown"), capture + ("answer" to "package"))) {
            assertThrows(IllegalArgumentException::class.java) {
                CameraCapturePolicy.append("camera", "online", emptyMap(), invalid, "event", 2000)
            }
        }
    }

    @Test fun notificationsRequireAnExplicitEnabledSetting() {
        assertFalse(CameraCapturePolicy.shouldNotify(emptyMap()))
        assertFalse(CameraCapturePolicy.shouldNotify(mapOf("motion_notifications" to false)))
        assertTrue(CameraCapturePolicy.shouldNotify(mapOf("motion_notifications" to true)))
    }

    @Test fun emptyHistoryAndPrivacyNeverFallBackToAnUncapturedStockPicture() {
        assertNull(CameraCapturePolicy.latestVisibleMedia(mapOf("camera_events" to emptyList<Any>(), "last_event" to "Package delivered")))
        val recorded = mapOf<String, Any>("camera_events" to listOf(mapOf("media_id" to "porch_still_02")))
        assertEquals("porch_still_02", CameraCapturePolicy.latestVisibleMedia(recorded))
        assertNull(CameraCapturePolicy.latestVisibleMedia(recorded + ("privacy" to true)))
    }
}
