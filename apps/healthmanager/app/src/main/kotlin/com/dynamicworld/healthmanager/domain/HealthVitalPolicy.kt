package com.dynamicworld.healthmanager.domain

/** Normalizes user-entered readings before they become durable health records. */
object HealthVitalPolicy {
    data class NormalizedVital(
        val values: Map<String, Any>,
        val severity: String,
    )

    fun normalize(type: String, rawValue: String): NormalizedVital? {
        val value = rawValue.trim()
        if (value.isBlank()) return null
        return when (type) {
            "blood_pressure" -> normalizeBloodPressure(value)
            "weight" -> value.toDoubleOrNull()
                ?.takeIf { it in 1.0..500.0 }
                ?.let { NormalizedVital(mapOf("value" to compactNumber(it)), "normal") }
            "heart_rate" -> value.toIntOrNull()
                ?.takeIf { it in 20..250 }
                ?.let { NormalizedVital(mapOf("value" to it), "normal") }
            "steps" -> value.toIntOrNull()
                ?.takeIf { it in 0..200_000 }
                ?.let { NormalizedVital(mapOf("value" to it), "normal") }
            "sleep" -> value.toDoubleOrNull()
                ?.takeIf { it in 0.0..24.0 }
                ?.let { NormalizedVital(mapOf("value" to compactNumber(it)), "normal") }
            else -> NormalizedVital(mapOf("value" to value), "normal")
        }
    }

    fun normalizeBloodPressure(rawValue: String): NormalizedVital? {
        val match = Regex("^\\s*(\\d{2,3})\\s*[/\\-]\\s*(\\d{2,3})\\s*$")
            .matchEntire(rawValue) ?: return null
        val systolic = match.groupValues[1].toIntOrNull() ?: return null
        val diastolic = match.groupValues[2].toIntOrNull() ?: return null
        if (systolic !in 50..300 || diastolic !in 30..200 || systolic <= diastolic) return null
        val severity = when {
            systolic >= 180 || diastolic >= 120 -> "critical"
            systolic >= 140 || diastolic >= 90 -> "elevated"
            else -> "normal"
        }
        return NormalizedVital(
            values = mapOf("systolic" to systolic, "diastolic" to diastolic),
            severity = severity,
        )
    }

    private fun compactNumber(value: Double): Any =
        if (value % 1.0 == 0.0) value.toInt() else value
}
