package com.dynamicworld.smarthome.appfunctions

import androidx.room.withTransaction
import com.dynamicworld.smarthome.database.SmartHomeDatabase
import com.dynamicworld.smarthome.database.entities.Device
import com.dynamicworld.smarthome.domain.SmartHomeControlService
import com.dynamicworld.systemstate.AndroidSystemStateProbe
import org.osnative.appfunctions.LocalAppFunctionService
import org.json.JSONArray
import org.json.JSONObject

class SmartHomeAppFunctionService : LocalAppFunctionService() {
    override val metadataAsset = "smarthome_app_functions.xml"

    override suspend fun execute(function: String, args: JSONObject, caller: String): JSONObject {
        val db = SmartHomeDatabase.getDatabase(this)
        if (function == "control_device") {
            val raw = try { JSONObject(args.optString("parameters_json", "{}")) }
                catch (_: org.json.JSONException) { throw IllegalArgumentException("parameters_json must be a JSON object") }
            require(raw.length() <= 8) { "too many control parameters" }
            val params = raw.keys().asSequence().associateWith { key ->
                raw.get(key).also { require(it is String || it is Number || it is Boolean) { "control values must be scalar" } }
            }
            val version = args.getLong("expected_version")
            require(version > 0) { "expected_version must be positive" }
            val result = SmartHomeControlService(db).control(args.getString("device_id"), args.getString("action"),
                params, AndroidSystemStateProbe.read(this).networkAvailable, "appfunction:$caller", version)
            if (result.success && result.stateChanged) {
                val deviceId = args.getString("device_id")
                val device = db.deviceDao().getDeviceById(deviceId)
                com.dynamicworld.smarthome.EffectEmitter.emit(this, packageName, "device_state_changed",
                    "device_handle_$deviceId", "${device?.name ?: deviceId}: device state updated", "typed",
                    deviceId = deviceId, resourceVersion = result.resourceVersion)
            }
            return JSONObject().put("success", result.success).put("reason", result.reason ?: "")
                .put("resource_version", result.resourceVersion)
        }
        return db.withTransaction {
            val devices = db.deviceDao().getAll().filter { it.added == 1 }
            val deviceId = args.optString("device_id")
            val items = when (function) {
                "get_homes_info" -> listOfNotNull(db.homeProfileDao().get()?.let { home ->
                    JSONObject().put("homeId", home.home_id).put("homeName", home.name)
                        .put("deviceCount", devices.size).put("rooms", JSONArray(devices.mapNotNull { it.room }.distinctBy { it.lowercase() }.sorted()))
                })
                "get_devices_info" -> devices.filter {
                    (args.optString("device_type").isBlank() || it.type == args.getString("device_type")) &&
                    (args.optString("room").isBlank() || it.room.equals(args.getString("room"), ignoreCase = true))
                }.map(::device)
                "get_device_details" -> listOf(device(devices.find { it.device_id == deviceId }
                    ?: throw IllegalArgumentException("device not found in home")))
                "get_device_messages" -> devices.filter { deviceId.isBlank() || it.device_id == deviceId }
                    .filter { it.status != "online" || JSONObject(it.state ?: "{}").optBoolean("safety_alert", false) }
                    .map(::device)
                "get_control_records" -> {
                    val limit = args.optLong("limit", 50)
                    require(limit in 1..200) { "limit must be 1..200" }
                    db.actionDao().getAllActions().filter { deviceId.isBlank() || it.device_id == deviceId }
                        .take(limit.toInt()).map { JSONObject().put("deviceId", it.device_id).put("action", it.action_type)
                            .put("parameters_json", it.parameters ?: "{}").put("timestamp", it.timestamp).put("success", it.success == 1) }
                }
                else -> throw IllegalArgumentException("unknown function")
            }
            JSONObject().put("schema", "local_response_v1").put("count", items.size).put("items", JSONArray(items))
                .put("observation", if (function == "get_device_messages") "current_alerts_only" else "local_canonical_state")
        }
    }

    private fun device(value: Device) = JSONObject().put("deviceId", value.device_id).put("deviceName", value.name ?: "")
        .put("deviceType", value.type).put("roomName", value.room ?: "").put("homeId", "primary_home")
        .put("status", value.status).put("state_json", value.state ?: "{}").put("resource_version", value.resource_version)
        .put("updated_at", value.updated_at)
}
