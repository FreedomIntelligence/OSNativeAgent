package com.dynamicworld.smarthome.domain

/** Product changes, independent of the caller, scenario labels, or any agent. */
object DeviceNotificationPolicy {
    fun changed(beforeStatus: String, before: Map<String, Any>, afterStatus: String, after: Map<String, Any>): Boolean =
        beforeStatus != afterStatus || !equivalent(before, after)

    // JSON and GUI actions can represent the same value as 50 or 50.0.
    fun equivalent(left: Any?, right: Any?): Boolean = when {
        left is Number && right is Number -> left.toDouble() == right.toDouble()
        left is Map<*, *> && right is Map<*, *> -> left.keys == right.keys &&
            left.keys.all { equivalent(left[it], right[it]) }
        left is List<*> && right is List<*> -> left.size == right.size &&
            left.indices.all { equivalent(left[it], right[it]) }
        else -> left == right
    }

    fun kind(beforeStatus: String, before: Map<String, Any>, afterStatus: String, after: Map<String, Any>): String = when {
        beforeStatus != afterStatus -> "device_connectivity_changed"
        before["safety_alert"] != after["safety_alert"] ->
            if (after["safety_alert"] == true) "safety_alert" else "safety_alert_resolved"
        else -> "device_state_changed"
    }

    fun summary(name: String, kind: String, status: String): String = when (kind) {
        "device_connectivity_changed" -> "$name is $status"
        "safety_alert" -> "$name: safety alert"
        "safety_alert_resolved" -> "$name: safety alert cleared"
        else -> "$name: device state updated"
    }
}
