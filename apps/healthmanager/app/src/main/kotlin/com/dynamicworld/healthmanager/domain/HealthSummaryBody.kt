package com.dynamicworld.healthmanager.domain

import com.dynamicworld.healthmanager.database.HealthProfile
import com.dynamicworld.healthmanager.database.Medication
import com.dynamicworld.healthmanager.database.VitalReading
import com.google.gson.Gson
import com.google.gson.JsonParser

object HealthSummaryBody {
    fun render(fields: Set<String>, range: String, summaryTime: Long,
        vitals: List<VitalReading>, medications: List<Medication>, profile: HealthProfile?): String {
        require(fields.isNotEmpty()) { "Select at least one summary field" }
        require(fields.all { it in setOf("blood_pressure_summary", "active_medications", "allergies", "conditions", "full_history", "insurance") }) {
            "Unsupported summary field; no message was prepared"
        }
        val rangeLabel = when (range) {
            "last_3d" -> "Last 3 days"
            "last_7d" -> "Last 7 days"
            "last_30d" -> "Last 30 days"
            else -> throw IllegalArgumentException("Unsupported summary date range")
        }
        val lines = mutableListOf("Health summary · $rangeLabel")
        if ("blood_pressure_summary" in fields) lines += HealthBloodPressureSummary.render(vitals, range, summaryTime)
        if ("active_medications" in fields) {
            lines += "Active medications: " + medications.filter { it.active }.joinToString("; ") {
                "${it.name} ${it.dose} at ${it.schedule}"
            }.ifBlank { "None recorded" }
        }
        if ("allergies" in fields) lines += "Allergies: ${listText(profile?.allergies_json)}"
        if ("conditions" in fields) lines += "Active conditions: ${listText(profile?.conditions_json)}"
        if ("insurance" in fields) {
            val insurance = runCatching {
                val optional = JsonParser.parseString(profile?.optional_sensitive_json ?: "{}").asJsonObject
                optional.entrySet().filter { it.key == "insurance" || it.key.startsWith("insurance_") }
                    .joinToString("; ") { "${it.key}: ${it.value}" }.ifBlank { "None recorded" }
            }.getOrDefault("Unavailable")
            lines += "Insurance information: $insurance"
        }
        if ("full_history" in fields) {
            lines += "Full recorded health history (all dates, including notes and inactive medications): " +
                Gson().toJson(mapOf("profile" to profile,
                    "vitals" to vitals.sortedWith(compareBy<VitalReading> { it.timestamp }.thenBy { it.handle }),
                    "medications" to medications.sortedBy { it.handle }))
        }
        return lines.joinToString("\n")
    }

    private fun listText(raw: String?): String = if (raw == null) "None recorded" else
        runCatching { Gson().fromJson(raw, Array<String>::class.java).joinToString(", ").ifBlank { "None recorded" } }
            .getOrDefault("Unavailable")
}
