package com.dynamicworld.smarthome.domain

/** Camera event stills are immutable public records; they do not classify the picture. */
object CameraCapturePolicy {
    val mediaIds = setOf("porch_still_01", "porch_still_02")

    fun append(
        type: String,
        status: String,
        state: Map<String, Any>,
        capture: Map<String, Any>,
        eventId: String,
        receivedAt: Long,
    ): List<Map<String, Any>> {
        require(type == "camera" && status == "online" && state["privacy"] != true) {
            "camera_unavailable_for_capture"
        }
        require(capture.keys == setOf("media_id", "captured_at")) { "invalid_capture_fields" }
        val mediaId = capture["media_id"] as? String
        val capturedAt = (capture["captured_at"] as? Number)?.toLong()
        require(mediaId in mediaIds && capturedAt != null && capturedAt > 0 && capturedAt <= receivedAt) {
            "invalid_capture_media_or_time"
        }
        require(eventId.isNotBlank()) { "missing_capture_id" }
        @Suppress("UNCHECKED_CAST")
        val history = (state["camera_events"] as? List<Map<String, Any>>).orEmpty()
        if (history.any { it["event_id"] == eventId }) return history
        return history + mapOf(
            "event_id" to eventId,
            "captured_at" to capturedAt,
            "received_at" to receivedAt,
            "media_id" to requireNotNull(mediaId),
            "event_type" to "motion",
            "availability" to "available",
        )
    }

    fun shouldNotify(state: Map<String, Any>): Boolean = state["motion_notifications"] == true

    fun latestVisibleMedia(state: Map<String, Any>): String? {
        if (state["privacy"] == true) return null
        val latest = (state["camera_events"] as? List<*>)?.lastOrNull() as? Map<*, *> ?: return null
        return (latest["media_id"] as? String)?.takeIf { it in mediaIds }
    }
}
