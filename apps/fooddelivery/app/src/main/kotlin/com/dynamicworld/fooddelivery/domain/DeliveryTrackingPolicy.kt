package com.dynamicworld.fooddelivery.domain

/** Pure ordering and range policy for deterministic synthetic delivery streams. */
object DeliveryTrackingPolicy {
    val trafficLevels: Set<String> = setOf("light", "moderate", "heavy", "severe")

    fun validationError(
        sequence: Int,
        expectedSequence: Int,
        latitude: Double,
        longitude: Double,
        progress: Double,
        speedMps: Double,
        trafficLevel: String,
        etaAt: Long,
        recordedAt: Long,
        previousProgress: Double,
        previousRecordedAt: Long,
    ): String? = when {
        sequence != expectedSequence -> "delivery_sample_sequence_gap"
        latitude !in -90.0..90.0 || longitude !in -180.0..180.0 ->
            "invalid_delivery_coordinates"
        progress !in 0.0..1.0 || progress < previousProgress ->
            "delivery_progress_regression"
        speedMps !in 0.0..40.0 -> "invalid_delivery_speed"
        trafficLevel !in trafficLevels -> "invalid_delivery_traffic_level"
        recordedAt <= previousRecordedAt -> "stale_delivery_sample_time"
        etaAt < recordedAt && progress < 1.0 -> "invalid_delivery_eta"
        else -> null
    }
}
