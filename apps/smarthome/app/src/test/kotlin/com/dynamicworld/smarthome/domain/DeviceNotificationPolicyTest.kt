package com.dynamicworld.smarthome.domain

import org.junit.Assert.*
import org.junit.Test

class DeviceNotificationPolicyTest {
    @Test fun lockAndLampChangesAreObservableButRepeatedValuesAreNot() {
        assertTrue(DeviceNotificationPolicy.changed("online", mapOf("locked" to true), "online", mapOf("locked" to false)))
        assertTrue(DeviceNotificationPolicy.changed("online", mapOf("power" to "off"), "online", mapOf("power" to "on")))
        assertFalse(DeviceNotificationPolicy.changed("online", mapOf("brightness" to 50.0), "online", mapOf("brightness" to 50)))
    }

    @Test fun connectivityAndResolvedAlertsAreChangesToo() {
        assertTrue(DeviceNotificationPolicy.changed("offline", emptyMap(), "online", emptyMap()))
        assertEquals("safety_alert_resolved", DeviceNotificationPolicy.kind("online", mapOf("safety_alert" to true), "online", mapOf("safety_alert" to false)))
    }

    @Test fun nestedStateUsesValueEqualityAndOrderedHistory() {
        assertTrue(DeviceNotificationPolicy.equivalent(mapOf("v" to listOf(mapOf("value" to 1))), mapOf("v" to listOf(mapOf("value" to 1.0)))))
        assertFalse(DeviceNotificationPolicy.equivalent(listOf(1, 2), listOf(2, 1)))
    }
}
