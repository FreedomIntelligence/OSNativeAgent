package com.dynamicworld.healthmanager.domain

import com.dynamicworld.healthmanager.database.VitalReading
import com.google.gson.JsonParser

object HealthBloodPressureSummary {
    fun render(readings: List<VitalReading>, range: String, summaryTime: Long): String {
        val days = when (range) {
            "last_3d" -> 3L
            "last_7d" -> 7L
            "last_30d" -> 30L
            else -> throw IllegalArgumentException("Unsupported summary date range: $range")
        }
        require(summaryTime > 0) { "Summary time must be positive" }
        val lowerBound = summaryTime - days * 86_400_000L
        val inRange = readings.filter {
            it.type == "blood_pressure" && it.timestamp > lowerBound && it.timestamp <= summaryTime
        }.sortedWith(compareBy<VitalReading> { it.timestamp }.thenBy { it.handle })
        val values = inRange.mapNotNull { reading ->
            runCatching {
                val root = JsonParser.parseString(reading.value_json).asJsonObject
                val value = root.getAsJsonObject("value") ?: root
                val systolic = value.get("systolic").asDouble
                val diastolic = value.get("diastolic").asDouble
                require(systolic.isFinite() && diastolic.isFinite())
                require(systolic > 0 && diastolic > 0)
                require(systolic % 1.0 == 0.0 && diastolic % 1.0 == 0.0)
                require(systolic <= Int.MAX_VALUE && diastolic <= Int.MAX_VALUE)
                require(reading.unit.isBlank() || reading.unit == "mmHg")
                "${systolic.toInt()}/${diastolic.toInt()} mmHg · ${HealthReadingTimePolicy.dateTime(reading.timestamp)}"
            }.getOrNull()
        }
        val unavailable = inRange.size - values.size
        val overview = if (values.isEmpty()) "No valid reading" else
            "${values.size} readings; latest ${values.last()}; systolic/diastolic records: ${values.joinToString("; ")}"
        return "Blood pressure: $overview" +
            if (unavailable > 0) "; $unavailable unavailable readings in range" else ""
    }
}
