package com.dynamicworld.smarthome.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartHomeDevicePolicyTest {
    @Test
    fun ovenPowerOffClearsSafetyAlert() {
        val result = SmartHomeDevicePolicy.evaluate(
            deviceType = "oven",
            deviceStatus = "online",
            networkAvailable = true,
            action = "power_off",
            currentState = mapOf("power" to "on", "temperature_c" to 220, "safety_alert" to true),
            parameters = mapOf("power" to "off"),
        )

        assertTrue(result.allowed)
        assertEquals("off", result.nextState["power"])
        assertEquals(false, result.nextState["safety_alert"])
        assertEquals(220, result.nextState["temperature_c"])
    }

    @Test
    fun lockRejectsPowerLanguageAndUsesLockSemantics() {
        val rejected = SmartHomeDevicePolicy.evaluate(
            "lock", "online", true, "power_off", mapOf("locked" to true), emptyMap()
        )
        val unlocked = SmartHomeDevicePolicy.evaluate(
            "lock", "online", true, "unlock", mapOf("locked" to true), emptyMap()
        )

        assertFalse(rejected.allowed)
        assertEquals("unsupported_action_for_type", rejected.reason)
        assertTrue(unlocked.allowed)
        assertEquals(false, unlocked.nextState["locked"])
    }

    @Test
    fun offlineDeviceCannotBeControlled() {
        val result = SmartHomeDevicePolicy.evaluate(
            "thermostat", "offline", true, "set_target_temperature",
            mapOf("target_c" to 23), mapOf("target_c" to 24)
        )

        assertFalse(result.allowed)
        assertEquals("device_offline", result.reason)
        assertEquals(23, result.nextState["target_c"])
    }

    @Test
    fun sensorIsReadOnly() {
        val result = SmartHomeDevicePolicy.evaluate(
            "air_quality_sensor", "online", true, "power_off",
            mapOf("air_quality" to "good"), emptyMap()
        )

        assertFalse(result.allowed)
        assertEquals("unsupported_action_for_type", result.reason)
    }

    @Test
    fun cameraPrivacyStopsLiveViewAndCanBeReleased() {
        val private = SmartHomeDevicePolicy.evaluate(
            "camera", "online", true, "camera_privacy_on",
            mapOf("live" to true, "privacy" to false), emptyMap()
        )
        assertTrue(private.allowed)
        assertEquals(true, private.nextState["privacy"])
        assertEquals(false, private.nextState["live"])

        val released = SmartHomeDevicePolicy.evaluate(
            "camera", "online", true, "camera_privacy_off", private.nextState, emptyMap()
        )
        assertTrue(released.allowed)
        assertEquals(false, released.nextState["privacy"])
    }

    @Test
    fun mediaVolumeAndNextTrackAreBoundedCanonicalActions() {
        val volume = SmartHomeDevicePolicy.evaluate(
            "speaker", "online", true, "set_volume",
            mapOf("volume" to 35), mapOf("volume" to 64)
        )
        assertTrue(volume.allowed)
        assertEquals(64, volume.nextState["volume"])
        assertFalse(
            SmartHomeDevicePolicy.evaluate(
                "speaker", "online", true, "set_volume", volume.nextState, mapOf("volume" to 101)
            ).allowed
        )
        val next = SmartHomeDevicePolicy.evaluate(
            "speaker", "online", true, "media_next",
            mapOf("next_title" to "Night Drive", "next_artist" to "Mira", "progress_percent" to 72),
            emptyMap(),
        )
        assertTrue(next.allowed)
        assertEquals("Night Drive", next.nextState["title"])
        assertEquals(0, next.nextState["progress_percent"])
    }

    @Test
    fun energyBudgetIsWritableButReadingsRemainWorldOwned() {
        val budget = SmartHomeDevicePolicy.evaluate(
            "energy_monitor", "online", true, "set_energy_budget",
            mapOf("today_kwh" to 8.4, "budget_kwh" to 280), mapOf("budget_kwh" to 300)
        )
        assertTrue(budget.allowed)
        assertEquals(300, budget.nextState["budget_kwh"])
        assertEquals(8.4, budget.nextState["today_kwh"])
        val forgedReading = SmartHomeDevicePolicy.evaluate(
            "energy_monitor", "online", true, "set_power_w",
            budget.nextState, mapOf("power_w" to 0)
        )
        assertFalse(forgedReading.allowed)
        assertEquals("unknown_action", forgedReading.reason)
    }
}
