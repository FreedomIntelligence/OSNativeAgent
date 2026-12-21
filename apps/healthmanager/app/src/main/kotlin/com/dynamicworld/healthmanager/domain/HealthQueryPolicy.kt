package com.dynamicworld.healthmanager.domain

import com.dynamicworld.healthmanager.database.VitalReading
import com.google.gson.JsonParser

/** Bounded rolling window, using the same measurement timestamps as the visible readings. */
object HealthQueryPolicy {
    val metrics = mapOf("get_heart_rate" to "heart_rate", "get_blood_pressure" to "blood_pressure",
        "get_sleep" to "sleep", "get_activity_data" to "steps", "get_weight" to "weight")

    fun select(readings: List<VitalReading>, function: String, days: Long, source: String, now: Long): List<VitalReading> {
        require(days in 1..30) { "last_days must be 1..30" }
        require(source in setOf("", "manual", "wearable")) { "source must be manual or wearable; omit for all sources" }
        require(function == "get_health_overview" || function in metrics) { "unsupported health metric" }
        val from = now - days * 86_400_000L
        return readings.filter {
            it.type in metrics.values && (function == "get_health_overview" || it.type == metrics[function]) &&
                it.timestamp in from..now && (source.isEmpty() || publicSource(it.source) == source)
        }.sortedWith(compareByDescending<VitalReading> { it.timestamp }.thenBy { it.handle })
    }

    /** Import provenance remains in storage; product queries expose the recording source. */
    fun publicSource(source: String): String = if (source == "wearable_sync") "wearable" else source

    fun publicValueJson(valueJson: String): String {
        val value = runCatching { JsonParser.parseString(valueJson) }.getOrNull() ?: return valueJson
        if (!value.isJsonObject) return valueJson
        // These fields belong to the import process, not to the measured value.
        value.asJsonObject.remove("source")
        value.asJsonObject.remove("index")
        return value.toString()
    }
}
