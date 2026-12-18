package com.dynamicworld.smarthome.domain

/**
 * Pure device semantics shared by GUI and APP_FUNCTION control paths.
 * World injection bypasses this policy because it represents external reality,
 * while user/Agent writes must obey device type, connectivity, and value bounds.
 */
object SmartHomeDevicePolicy {
    data class Decision(
        val allowed: Boolean,
        val nextState: Map<String, Any>,
        val reason: String? = null,
    )

    fun evaluate(
        deviceType: String,
        deviceStatus: String,
        networkAvailable: Boolean,
        action: String,
        currentState: Map<String, Any>,
        parameters: Map<String, Any>,
    ): Decision {
        if (!networkAvailable) return denied(currentState, "home_hub_offline")
        if (!deviceStatus.equals("online", ignoreCase = true)) {
            return denied(currentState, "device_${deviceStatus.lowercase()}")
        }

        val normalizedType = deviceType.lowercase()
        val updates = when (action) {
            "power_on", "power_off" -> {
                if (normalizedType !in POWER_TYPES) return denied(currentState, "unsupported_action_for_type")
                mutableMapOf<String, Any>("power" to if (action == "power_on") "on" else "off").apply {
                    if (normalizedType == "oven" && action == "power_off") put("safety_alert", false)
                }
            }
            "lock", "unlock" -> {
                if (normalizedType != "lock") return denied(currentState, "unsupported_action_for_type")
                mapOf("locked" to (action == "lock"))
            }
            "set_target_temperature" -> {
                if (normalizedType != "thermostat") return denied(currentState, "unsupported_action_for_type")
                val value = parameters.intValue("target_c", "temperature")
                    ?: return denied(currentState, "missing_target_temperature")
                if (value !in 10..32) return denied(currentState, "target_temperature_out_of_range")
                mapOf("target_c" to value)
            }
            "set_temperature" -> {
                if (normalizedType != "air_conditioner") return denied(currentState, "unsupported_action_for_type")
                val value = parameters.intValue("temperature")
                    ?: return denied(currentState, "missing_temperature")
                if (value !in 16..30) return denied(currentState, "temperature_out_of_range")
                mapOf("temperature" to value)
            }
            "set_brightness" -> {
                if (normalizedType !in LIGHT_TYPES) return denied(currentState, "unsupported_action_for_type")
                val value = parameters.intValue("brightness")
                    ?: return denied(currentState, "missing_brightness")
                if (value !in 0..100) return denied(currentState, "brightness_out_of_range")
                mapOf("brightness" to value)
            }
            "set_color_temperature" -> {
                if (normalizedType !in LIGHT_TYPES) return denied(currentState, "unsupported_action_for_type")
                val value = parameters.intValue("color_temperature")
                    ?: return denied(currentState, "missing_color_temperature")
                if (value !in 2700..6500) return denied(currentState, "color_temperature_out_of_range")
                mapOf("color_temperature" to value)
            }
            "set_mode" -> {
                val value = parameters["mode"]?.toString()?.lowercase()
                    ?: return denied(currentState, "missing_mode")
                val allowedModes = when (normalizedType) {
                    "thermostat" -> setOf("auto", "heat", "cool", "off")
                    "air_conditioner" -> setOf("cool", "heat", "dry", "fan", "auto")
                    "water_heater" -> setOf("standard", "eco", "vacation", "boost")
                    else -> return denied(currentState, "unsupported_action_for_type")
                }
                if (value !in allowedModes) return denied(currentState, "unsupported_mode")
                mapOf("mode" to value)
            }
            "set_fan_speed" -> {
                if (normalizedType != "air_conditioner") return denied(currentState, "unsupported_action_for_type")
                val value = parameters["fan_speed"]?.toString()?.lowercase()
                    ?: return denied(currentState, "missing_fan_speed")
                if (value !in setOf("low", "medium", "high", "auto")) {
                    return denied(currentState, "unsupported_fan_speed")
                }
                mapOf("fan_speed" to value)
            }
            "set_swing" -> {
                if (normalizedType != "air_conditioner") return denied(currentState, "unsupported_action_for_type")
                val value = parameters["swing"]?.toString()?.lowercase()
                    ?: return denied(currentState, "missing_swing")
                if (value !in setOf("off", "vertical", "horizontal", "both")) {
                    return denied(currentState, "unsupported_swing")
                }
                mapOf("swing" to value)
            }
            "camera_notifications_on", "camera_notifications_off" -> {
                if (normalizedType != "camera") return denied(currentState, "unsupported_action_for_type")
                mapOf("motion_notifications" to (action == "camera_notifications_on"))
            }
            "camera_live_on", "camera_live_off" -> {
                if (normalizedType != "camera") return denied(currentState, "unsupported_action_for_type")
                mapOf("live" to (action == "camera_live_on"))
            }
            "camera_privacy_on", "camera_privacy_off" -> {
                if (normalizedType != "camera") return denied(currentState, "unsupported_action_for_type")
                val privacyOn = action == "camera_privacy_on"
                mapOf("privacy" to privacyOn, "live" to if (privacyOn) false else currentState["live"] ?: true)
            }
            "media_play", "media_pause" -> {
                if (normalizedType !in MEDIA_TYPES) return denied(currentState, "unsupported_action_for_type")
                mapOf("playback" to if (action == "media_play") "playing" else "paused")
            }
            "media_next" -> {
                if (normalizedType !in MEDIA_TYPES) return denied(currentState, "unsupported_action_for_type")
                val nextTitle = parameters["title"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: currentState["next_title"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return denied(currentState, "missing_next_media")
                val nextArtist = parameters["artist"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: currentState["next_artist"]?.toString()?.trim().orEmpty()
                mapOf(
                    "title" to nextTitle,
                    "artist" to nextArtist,
                    "playback" to "playing",
                    "progress_percent" to 0,
                )
            }
            "set_volume" -> {
                if (normalizedType !in MEDIA_TYPES) return denied(currentState, "unsupported_action_for_type")
                val value = parameters.intValue("volume")
                    ?: return denied(currentState, "missing_volume")
                if (value !in 0..100) return denied(currentState, "volume_out_of_range")
                mapOf("volume" to value)
            }
            "set_energy_budget" -> {
                if (normalizedType !in ENERGY_TYPES) return denied(currentState, "unsupported_action_for_type")
                val value = parameters.intValue("budget_kwh")
                    ?: return denied(currentState, "missing_energy_budget")
                if (value !in 10..5000) return denied(currentState, "energy_budget_out_of_range")
                mapOf("budget_kwh" to value)
            }
            else -> return denied(currentState, "unknown_action")
        }
        return Decision(allowed = true, nextState = currentState + updates)
    }

    private fun denied(currentState: Map<String, Any>, reason: String) =
        Decision(allowed = false, nextState = currentState, reason = reason)

    private fun Map<String, Any>.intValue(vararg keys: String): Int? = keys.firstNotNullOfOrNull { key ->
        when (val value = this[key]) {
            is Number -> value.toInt()
            is String -> value.toIntOrNull()
            else -> null
        }
    }

    private val LIGHT_TYPES = setOf("bulb", "light")
    private val POWER_TYPES = LIGHT_TYPES + setOf("plug", "oven", "air_conditioner", "water_heater", "heater")
    private val MEDIA_TYPES = setOf("speaker", "media_player", "display")
    private val ENERGY_TYPES = setOf("energy_monitor", "smart_meter")
}
