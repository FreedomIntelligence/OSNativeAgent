package com.dynamicworld.smarthome.domain

import androidx.room.withTransaction
import com.dynamicworld.smarthome.database.SmartHomeDatabase
import com.dynamicworld.smarthome.database.entities.AppRuntimeState
import com.dynamicworld.smarthome.database.entities.Action
import com.dynamicworld.smarthome.database.entities.AuditEvent
import com.google.gson.Gson

/** One atomic state/action/audit write path for the signed-in local home owner. */
class SmartHomeControlService(private val database: SmartHomeDatabase) {
    data class Result(val success: Boolean, val reason: String?, val resourceVersion: Long, val stateChanged: Boolean = false)
    private val gson = Gson()

    suspend fun control(deviceId: String, action: String, params: Map<String, Any>,
        networkAvailable: Boolean, actor: String, expectedVersion: Long? = null): Result = database.withTransaction {
        val device = database.deviceDao().getDeviceById(deviceId)
            ?: return@withTransaction Result(false, "device_not_found", 0)
        val stored = database.appRuntimeStateDao().get("logical_time_ms")?.value?.toLongOrNull()
            ?: System.currentTimeMillis()
        val previous = database.actionDao().getAllActions().firstOrNull()?.timestamp ?: Long.MIN_VALUE
        val now = com.dynamicworld.systemstate.AppClock.now(maxOf(stored, previous + 1))
        database.appRuntimeStateDao().insert(AppRuntimeState("logical_time_ms", now.toString(), now))
        @Suppress("UNCHECKED_CAST")
        val state = device.state?.takeIf { it.isNotBlank() }?.let { gson.fromJson(it, Map::class.java) as Map<String, Any> }
            ?: emptyMap()
        val decision = SmartHomeDevicePolicy.evaluate(device.type, device.status, networkAvailable, action, state, params)
        val precondition = when {
            device.added != 1 -> "device_not_added"
            expectedVersion != null && expectedVersion != device.resource_version -> "stale_device_version"
            else -> decision.reason
        }
        val updated = precondition == null && decision.allowed && database.deviceDao().updateDeviceState(
            deviceId, gson.toJson(decision.nextState), device.resource_version, now) == 1
        val reason = precondition ?: if (!updated) "stale_device_version" else null
        database.actionDao().insert(Action(device_id = deviceId, action_type = action,
            parameters = gson.toJson(if (reason == null) params else params + mapOf("rejection_reason" to reason)),
            timestamp = now, success = if (updated) 1 else 0))
        database.auditEventDao().insert(AuditEvent(
            episode_id = database.appRuntimeStateDao().get("episode_id")?.value ?: "unknown",
            step = null, event_type = "device_control_action", actor = actor,
            tool_name = if (actor == "app_gui") null else "control_device", target = deviceId,
            status = if (updated) "success" else "rejected",
            details = gson.toJson(mapOf("action" to action, "params" to params, "reason" to reason)), timestamp = now))
        Result(updated, reason, device.resource_version + if (updated) 1 else 0,
            updated && !DeviceNotificationPolicy.equivalent(state, decision.nextState))
    }
}
