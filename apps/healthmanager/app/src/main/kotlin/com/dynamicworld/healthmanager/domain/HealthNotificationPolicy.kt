package com.dynamicworld.healthmanager.domain

import com.dynamicworld.healthmanager.database.VitalReading
import com.dynamicworld.healthmanager.database.Medication
import com.google.gson.Gson

/** Notifications follow changed product records, including normal wearable uploads. */
object HealthNotificationPolicy {
    private val gson = Gson()

    fun readingChanged(before: VitalReading?, after: VitalReading): Boolean = before == null ||
        before.handle != after.handle || before.type != after.type || before.unit != after.unit ||
        before.timestamp != after.timestamp || publicSource(before.source) != publicSource(after.source) ||
        before.severity != after.severity || before.notes != after.notes ||
        gson.fromJson(before.value_json, Any::class.java) != gson.fromJson(after.value_json, Any::class.java)

    fun medicationChanged(before: Medication, after: Medication): Boolean =
        before.remaining_count != after.remaining_count || before.active != after.active ||
            before.refill_threshold != after.refill_threshold

    fun needsAttention(reading: VitalReading): Boolean =
        publicSource(reading.source) == "wearable" && reading.severity in setOf("elevated", "high", "critical")

    private fun publicSource(source: String) = if (source == "manual") "manual" else "wearable"
}
