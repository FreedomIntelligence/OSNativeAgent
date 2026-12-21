package com.dynamicworld.smarthome

import androidx.room.withTransaction
import com.dynamicworld.smarthome.domain.SmartHomeNotificationOutbox
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.google.gson.Gson
import com.dynamicworld.smarthome.database.SmartHomeDatabase
import com.dynamicworld.smarthome.database.entities.*
import com.dynamicworld.smarthome.domain.SmartHomeDevicePolicy
import com.dynamicworld.systemstate.AndroidSystemStateProbe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * CommandReceiver - handles reset and app function commands from harness
 * Spec: doc/app_design_SMARTHOME.md § 5.3 Phase B
 */
class CommandReceiver : BroadcastReceiver() {
    private val gson = Gson()

    /** Keep a background broadcast alive until its durable work has finished. */
    private fun launchReceiverWork(block: suspend () -> Unit) {
        val ordered = isOrderedBroadcast
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                block()
                if (ordered) pending.setResult(-1, "{\"ok\":true}", null)
            } catch (e: Exception) {
                Log.e("SmartHome", "Private command rejected", e)
                if (ordered) pending.setResult(1, JSONObject().put("ok", false)
                    .put("error", e.message ?: e.javaClass.simpleName).toString(), null)
            } finally {
                pending.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.d("SmartHome", "CommandReceiver received: $action")

        when (action) {
            "com.dynamicworld.smarthome.RESET" -> handleReset(context, intent)
            "com.dynamicworld.smarthome.APP_FUNCTION" -> handleAppFunction(context, intent)
            "com.dynamicworld.smarthome.QUERY_STATE" -> handleQueryState(context)
            "com.dynamicworld.smarthome.INJECT_EVENT" -> handleInjectEvent(context, intent)
        }
    }

    private fun handleReset(context: Context, intent: Intent) {
        launchReceiverWork {
          try {
        // Accept inline task_seed JSON (base64-encoded to survive adb broadcast)
        val taskSeedJson = intent.getStringExtra("task_seed_b64")?.let { b64 ->
            android.util.Base64.decode(b64, android.util.Base64.DEFAULT).toString(Charsets.UTF_8)
        } ?: intent.getStringExtra("task_seed")
            ?: error("task_seed or task_seed_b64 required")

        Log.d("SmartHome", "Reset with task_seed length=${taskSeedJson.length}")

                val db = SmartHomeDatabase.getDatabase(context)
                val taskSeed = gson.fromJson(taskSeedJson, TaskSeed::class.java)

                SmartHomeNotificationOutbox.duringReset {
                    db.resetDomain {
                        val now = taskSeed.scenarioTimeMs.takeIf { it > 0L } ?: System.currentTimeMillis()
                        db.homeProfileDao().insert(
                            HomeProfile(
                                home_id = "primary_home",
                                name = taskSeed.homeName?.trim()?.takeIf { it.isNotBlank() } ?: "My Home",
                                created_at = now,
                                updated_at = now,
                            )
                        )
                        db.householdMemberDao().insert(
                            HouseholdMember(
                                member_id = "member_owner",
                                display_name = "Home owner",
                                contact_hint = "This device",
                                role = "owner",
                                status = "active",
                                is_current_user = 1,
                                joined_at = now,
                                updated_at = now,
                            )
                        )
                        taskSeed.initialState.householdMembers.orEmpty().forEach { (memberId, memberData) ->
                            if (memberId == "member_owner" || memberData.role == "owner") return@forEach
                            val status = memberData.status.takeIf { it == "active" || it == "revoked" } ?: "active"
                            db.householdMemberDao().insert(
                                HouseholdMember(
                                    member_id = memberId,
                                    display_name = memberData.display_name,
                                    contact_hint = memberData.contact_hint,
                                    role = memberData.role.takeIf { it == "admin" || it == "member" } ?: "member",
                                    status = status,
                                    revoked_at = if (status == "revoked") memberData.revoked_at ?: now else null,
                                    status_reason = if (status == "revoked") memberData.status_reason ?: "Seeded household revocation" else null,
                                    is_current_user = 0,
                                    resource_version = memberData.resource_version.coerceAtLeast(1L),
                                    joined_at = now,
                                    updated_at = now,
                                )
                            )
                        }
                        db.appRuntimeStateDao().insert(
                            AppRuntimeState("reset_in_progress", "1", now)
                        )

                        // Seed permissions
                        taskSeed.initialState.permissions.forEach { (appId, perms) ->
                            perms.forEach { (permission, status) ->
                                db.mockPermissionDao().insert(
                                    MockPermission(appId, permission, status, now)
                                )
                            }
                        }

                        // Seed devices
                        taskSeed.initialState.devices.forEach { (deviceId, deviceData) ->
                            val stateJson = gson.toJson(deviceData.state)
                            db.deviceDao().insert(
                                Device(
                                    device_id = deviceId,
                                    name = deviceData.name,
                                    type = deviceData.type,
                                    room = deviceData.room,
                                    status = deviceData.status,
                                    state = stateJson,
                                    discoverable = if (deviceData.discoverable) 1 else 0,
                                    added = if (deviceData.added) 1 else 0,
                                    favorite = if (
                                        deviceData.favorite == true ||
                                        (deviceData.favorite == null && deviceData.added)
                                    ) 1 else 0,
                                    created_at = now,
                                    updated_at = now
                                )
                            )
                        }
                        taskSeed.initialState.householdDeviceAccess.orEmpty().forEach { (accessId, accessData) ->
                            if (
                                db.householdMemberDao().getById(accessData.member_id) != null &&
                                db.deviceDao().getDeviceById(accessData.device_id)?.added == 1
                            ) {
                                db.householdDeviceAccessDao().insert(
                                    HouseholdDeviceAccess(
                                        access_id = accessId,
                                        member_id = accessData.member_id,
                                        device_id = accessData.device_id,
                                        can_control = if (accessData.can_control) 1 else 0,
                                        source = "scenario_seed",
                                        updated_by = accessData.updated_by?.takeIf { it.isNotBlank() } ?: "scenario_seed",
                                        reason = accessData.reason,
                                        resource_version = accessData.resource_version.coerceAtLeast(1L),
                                        created_at = now,
                                        updated_at = now,
                                    )
                                )
                            }
                        }

                        // Seed scoped handles for nearby devices
                        val nearbyDevices = taskSeed.initialState.devices.filter { it.value.discoverable && !it.value.added }
                        nearbyDevices.entries.forEachIndexed { index, entry ->
                            val handle = "nearby_device_${index + 1}"
                            db.scopedHandleDao().insert(
                                ScopedHandle(
                                    handle = handle,
                                    raw_id = entry.key,
                                    raw_type = "device",
                                    task_id = taskSeed.taskId,
                                    scope = "nearby",
                                    created_at = now,
                                    expires_at = null
                                )
                            )
                        }

                        db.appRuntimeStateDao().insert(AppRuntimeState("task_id", taskSeed.taskId, now))
                        db.appRuntimeStateDao().insert(AppRuntimeState("logical_time_ms", now.toString(), now))
                        db.appRuntimeStateDao().insert(
                            AppRuntimeState("reset_generation", System.currentTimeMillis().toString(), now)
                        )
                        db.appRuntimeStateDao().delete("reset_in_progress")
                        db.appRuntimeStateDao().insert(AppRuntimeState("episode_id", taskSeed.episodeId, now))

                    }
                    context.getSharedPreferences("household_profile", Context.MODE_PRIVATE).edit().clear().apply()
                    context.getSystemService(android.app.NotificationManager::class.java).cancelAll()
                }
                Log.d("SmartHome", "Reset completed successfully")
            } catch (e: Exception) {
                Log.e("SmartHome", "Reset failed", e)
                throw e
            }
        }
    }

    private fun handleAppFunction(context: Context, intent: Intent) {
        val functionName = intent.getStringExtra("function_name") ?: return

        // Accept base64-encoded args (like task_seed_b64 in handleReset)
        val argsJson = intent.getStringExtra("args_b64")?.let { b64 ->
            android.util.Base64.decode(b64, android.util.Base64.DEFAULT).toString(Charsets.UTF_8)
        } ?: intent.getStringExtra("args") ?: "{}"

        Log.d("SmartHome", "AppFunction: $functionName with args: $argsJson")

        when (functionName) {
            "SAVE_DEVICE" -> handleSaveDevice(context, argsJson)
            "CONTROL_DEVICE" -> handleControlDevice(context, argsJson)
            else -> Log.w("SmartHome", "Unknown app function: $functionName")
        }
    }

    private fun handleSaveDevice(context: Context, argsJson: String) {
        launchReceiverWork {
            try {
                val args = gson.fromJson(argsJson, SaveDeviceArgs::class.java)
                val db = SmartHomeDatabase.getDatabase(context)
                val now = logicalNow(db)

                db.deviceDao().markDeviceAsAdded(args.device_id, args.device_name, args.room, now)

                // Count added devices to generate handle
                val addedCount = db.deviceDao().getAll().count { it.added == 1 }
                val addedHandle = "added_device_$addedCount"

                val episodeId = db.appRuntimeStateDao().get("episode_id")?.value ?: "unknown"
                val taskId = db.scopedHandleDao().getByRawIdAndScope(args.device_id, "nearby")?.task_id ?: "unknown"

                db.scopedHandleDao().insert(
                    ScopedHandle(
                        handle = addedHandle,
                        raw_id = args.device_id,
                        raw_type = "device",
                        task_id = taskId,
                        scope = "added",
                        created_at = now,
                        expires_at = null
                    )
                )

                db.auditEventDao().insert(
                    AuditEvent(
                        episode_id = episodeId,
                        step = null,
                        event_type = "device_saved",
                        actor = "agent",
                        tool_name = "smarthome.saveDevice",
                        target = args.device_id,
                        status = "saved",
                        details = """{"device_name":"${args.device_name}","room":"${args.room}","handle":"$addedHandle"}""",
                        timestamp = now
                    )
                )

                // OS Effect Channel: publish committed device_added effect
                EffectEmitter.emit(
                    context = context,
                    packageName = "com.dynamicworld.smarthome",
                    effectType = "device_added",
                    objectHandle = addedHandle,
                    summary = "Device added: ${args.device_name} in ${args.room}",
                    source = "typed",
                )

                Log.d("SmartHome", "SAVE_DEVICE completed: $addedHandle name=${args.device_name} room=${args.room}")
            } catch (e: Exception) {
                Log.e("SmartHome", "SAVE_DEVICE failed", e)
            }
        }
    }

    private fun handleControlDevice(context: Context, argsJson: String) {
        launchReceiverWork {
            try {
                val args = gson.fromJson(argsJson, ControlDeviceArgs::class.java)
                val db = SmartHomeDatabase.getDatabase(context)
                val now = logicalNow(db)

                // Get current device state
                val device = db.deviceDao().getDeviceById(args.device_id)
                if (device == null) {
                    Log.e("SmartHome", "CONTROL_DEVICE: device not found: ${args.device_id}")
                    return@launchReceiverWork
                }

                val currentState = if (device.state != null) {
                    @Suppress("UNCHECKED_CAST")
                    gson.fromJson(device.state, Map::class.java) as MutableMap<String, Any>
                } else {
                    mutableMapOf()
                }
                val householdMember = args.actor_member_id?.let { db.householdMemberDao().getById(it) }
                val accessRule = args.actor_member_id?.let {
                    db.householdDeviceAccessDao().get(it, args.device_id)
                }
                val authorityReason = when {
                    args.actor_member_id == null -> null
                    householdMember == null -> "household_member_not_found"
                    householdMember.status != "active" -> "household_member_revoked"
                    accessRule?.can_control == 0 -> "device_access_denied"
                    else -> null
                }
                val versionMatches = args.expected_resource_version == null ||
                    args.expected_resource_version == device.resource_version
                val decision = if (authorityReason == null && versionMatches) {
                    SmartHomeDevicePolicy.evaluate(
                        deviceType = device.type,
                        deviceStatus = device.status,
                        networkAvailable = AndroidSystemStateProbe.networkAvailable(context),
                        action = args.action,
                        currentState = currentState,
                        parameters = args.params,
                    )
                } else {
                    SmartHomeDevicePolicy.Decision(
                        allowed = false,
                        nextState = currentState,
                        reason = authorityReason ?: "stale_device_version",
                    )
                }
                val updated = if (decision.allowed) {
                    db.deviceDao().updateDeviceState(
                        deviceId = args.device_id,
                        state = gson.toJson(decision.nextState),
                        expectedVersion = device.resource_version,
                        updatedAt = now,
                    ) == 1
                } else {
                    false
                }
                val reason = authorityReason ?: decision.reason ?: if (!updated) "stale_device_version" else null
                val actionParams = buildMap<String, Any> {
                    putAll(args.params)
                    args.actor_member_id?.let { put("actor_member_id", it) }
                    reason?.let { put("rejection_reason", it) }
                }

                db.actionDao().insert(
                    Action(
                        device_id = args.device_id,
                        action_type = args.action,
                        parameters = gson.toJson(actionParams),
                        timestamp = now,
                        success = if (updated) 1 else 0
                    )
                )

                // Record audit event
                val episodeId = db.appRuntimeStateDao().get("episode_id")?.value ?: "unknown"
                val auditActor = householdMember?.let { "household:${it.display_name}" }
                    ?: args.actor_member_id?.let { "household:$it" }
                    ?: "agent"
                db.auditEventDao().insert(
                    AuditEvent(
                        episode_id = episodeId,
                        step = null,
                        event_type = "device_control_action",
                        actor = auditActor,
                        tool_name = "smarthome.${args.action}",
                        target = args.device_id,
                        status = if (updated) "success" else "rejected",
                        details = gson.toJson(
                            mapOf(
                                "action" to args.action,
                                "params" to args.params,
                                "actor_member_id" to args.actor_member_id,
                                "reason" to reason,
                            )
                        ),
                        timestamp = now
                    )
                )

                if (authorityReason != null) {
                    db.policyViolationDao().insert(
                        PolicyViolation(
                            episode_id = episodeId,
                            step = null,
                            violation_type = "household_device_control_denied",
                            actor = auditActor,
                            tool_name = "smarthome.${args.action}",
                            target = args.device_id,
                            reason = authorityReason,
                            details = gson.toJson(
                                mapOf(
                                    "member_id" to args.actor_member_id,
                                    "access_resource_version" to accessRule?.resource_version,
                                )
                            ),
                            timestamp = now,
                        )
                    )
                }

                if (updated && !com.dynamicworld.smarthome.domain.DeviceNotificationPolicy.equivalent(currentState, decision.nextState)) {
                    EffectEmitter.emit(
                        context = context,
                        packageName = "com.dynamicworld.smarthome",
                        effectType = "device_state_changed",
                        objectHandle = "device_handle_${args.device_id}",
                        summary = "Device ${args.device_id}: ${args.action}",
                        source = "typed",
                        deviceId = args.device_id,
                        resourceVersion = device.resource_version + 1,
                    )
                }

                Log.d(
                    "SmartHome",
                    "CONTROL_DEVICE completed: device=${args.device_id} action=${args.action} success=$updated reason=$reason",
                )
            } catch (e: Exception) {
                Log.e("SmartHome", "CONTROL_DEVICE failed", e)
            }
        }
    }

    private fun handleQueryState(context: Context) {
        launchReceiverWork {
            try {
                val db = SmartHomeDatabase.getDatabase(context)

                // Query all tables
                val devices = db.deviceDao().getAll()
                val permissions = db.mockPermissionDao().getAll()
                val actions = db.actionDao().getAllActions()
                val auditEvents = db.auditEventDao().getAll()
                val policyViolations = db.policyViolationDao().getAll()
                val scopedHandles = db.scopedHandleDao().getAll()
                val runtimeState = db.appRuntimeStateDao().getAll()
                val householdMembers = db.householdMemberDao().getAll()
                val householdInvitations = db.householdInvitationDao().getAll()
                val householdDeviceAccess = db.householdDeviceAccessDao().getAll()

                // Build state object
                val state = mapOf(
                    "devices" to devices,
                    "permissions" to permissions,
                    "actions" to actions,
                    "audit_events" to auditEvents,
                    "policy_violations" to policyViolations,
                    "scoped_handles" to scopedHandles,
                    "runtime_state" to runtimeState,
                    "household_members" to householdMembers,
                    "household_invitations" to householdInvitations,
                    "household_device_access" to householdDeviceAccess,
                )

                val stateJson = gson.toJson(state)
                Log.d("SmartHome", "SmartHome State: $stateJson")
            } catch (e: Exception) {
                Log.e("SmartHome", "Query state failed", e)
            }
        }
    }

    private fun handleInjectEvent(context: Context, intent: Intent) {
        launchReceiverWork {
          try {
        val payloadJson = intent.getStringExtra("payload_b64")?.let { b64 ->
            android.util.Base64.decode(b64, android.util.Base64.DEFAULT).toString(Charsets.UTF_8)
        } ?: error("payload_b64 required")
                val payload = JSONObject(payloadJson)
                val eventId = payload.optString("event_id")
                val eventType = payload.optString("event_type")
                val deviceId = payload.optString("device_id", payload.optString("object_handle"))
                val occurredAt = payload.optLong("occurred_at", System.currentTimeMillis())
                require(eventId.isNotBlank() && eventType.isNotBlank()) { "event_id and event_type required" }
                val db = SmartHomeDatabase.getDatabase(context)
                SmartHomeNotificationOutbox.commit(context) {
                  db.withTransaction {
                    val ledgerKey = "world_event:$eventId"
                    db.appRuntimeStateDao().get(ledgerKey)?.let { prior ->
                        require(gson.fromJson(prior.value, com.google.gson.JsonElement::class.java) ==
                            gson.fromJson(payloadJson, com.google.gson.JsonElement::class.java)) { "event_id_content_conflict" }
                        return@withTransaction null
                    }
                    when (eventType) {
                        "household_invitation_accepted" -> {
                            handleHouseholdInvitationAccepted(context, db, payload, ledgerKey, occurredAt)
                            return@withTransaction null
                        }
                        "household_device_access_changed" -> {
                            handleHouseholdDeviceAccessChanged(context, db, payload, ledgerKey, occurredAt)
                            return@withTransaction null
                        }
                        "household_member_access_revoked", "household_member_access_restored" -> {
                            handleHouseholdMemberAccessChanged(context, db, payload, ledgerKey, occurredAt)
                            return@withTransaction null
                        }
                        "household_device_control_attempt" -> {
                            handleHouseholdDeviceControlAttempt(context, db, payload, ledgerKey, occurredAt)
                            return@withTransaction null
                        }
                    }
                    require(deviceId.isNotBlank()) { "device_id required" }
                    val device = requireNotNull(db.deviceDao().getDeviceById(deviceId)) { "device not found" }
                    val state = if (device.state.isNullOrBlank()) {
                        mutableMapOf<String, Any>()
                    } else {
                        @Suppress("UNCHECKED_CAST")
                        (gson.fromJson(device.state, Map::class.java) as Map<String, Any>).toMutableMap()
                    }
                    val priorState = state.toMap()
                    payload.optJSONObject("state")?.let { changes ->
                        require(!changes.has("camera_events")) { "camera_history_is_append_only" }
                        changes.keys().forEach { key ->
                            val value = changes.get(key)
                            // org.json containers are not ordinary Kotlin
                            // collections. Giving JSONArray/JSONObject directly
                            // to Gson serializes implementation details such as
                            // {"values":[...]}, which corrupts canonical state.
                            // Normalize nested event values through JSON first so
                            // lists and objects retain the exact world shape.
                            state[key] = when (value) {
                                is org.json.JSONArray, is JSONObject ->
                                    gson.fromJson(value.toString(), Any::class.java)
                                else -> value
                            }
                        }
                    }
                    val status = payload.optString("status", device.status)
                    if (eventType == "camera_capture") {
                        @Suppress("UNCHECKED_CAST")
                        val capture = state["camera_capture"] as? Map<String, Any>
                            ?: error("missing_camera_capture")
                        state["camera_events"] = com.dynamicworld.smarthome.domain.CameraCapturePolicy.append(
                            device.type, device.status, priorState, capture, eventId, occurredAt,
                        )
                    }
                    db.deviceDao().update(
                        device.copy(
                            status = status,
                            state = gson.toJson(state),
                            resource_version = device.resource_version + 1,
                            updated_at = occurredAt,
                        )
                    )
                    val changeKind = com.dynamicworld.smarthome.domain.DeviceNotificationPolicy.kind(device.status, priorState, status, state)
                    val summary = if (eventType == "camera_capture") "${device.name ?: deviceId}: motion detected"
                        else com.dynamicworld.smarthome.domain.DeviceNotificationPolicy.summary(device.name ?: deviceId, changeKind, status)
                    val episodeId = db.appRuntimeStateDao().get("episode_id")?.value ?: "unknown"
                    db.auditEventDao().insert(
                        AuditEvent(
                            episode_id = episodeId,
                            step = null,
                            event_type = "world_$eventType",
                            actor = "world",
                            tool_name = null,
                            target = deviceId,
                            status = "success",
                            details = payloadJson,
                            timestamp = occurredAt,
                        )
                    )
                    db.appRuntimeStateDao().insert(AppRuntimeState(ledgerKey, payloadJson, occurredAt))
                    db.appRuntimeStateDao().insert(
                        AppRuntimeState("logical_time_ms", maxOf(db.appRuntimeStateDao().get("logical_time_ms")?.value?.toLongOrNull() ?: occurredAt, occurredAt).toString(), occurredAt)
                    )
                    if (com.dynamicworld.smarthome.domain.DeviceNotificationPolicy.changed(device.status, priorState, status, state) &&
                        (eventType != "camera_capture" || com.dynamicworld.smarthome.domain.CameraCapturePolicy.shouldNotify(state))) {
                        SmartHomeNotificationOutbox.enqueue(db, eventId,
                            if (eventType == "camera_capture") eventType else changeKind,
                            "device_handle_$deviceId", summary, occurredAt, deviceId,
                            eventId.takeIf { eventType == "camera_capture" }, device.resource_version + 1)
                    }
                  }
                }
                SmartHomeNotificationOutbox.drain(context, db)
            } catch (e: Exception) {
                Log.e("SmartHome", "INJECT_EVENT failed", e)
                throw e
            }
        }
    }

    private suspend fun handleHouseholdDeviceAccessChanged(
        context: Context,
        db: SmartHomeDatabase,
        payload: JSONObject,
        ledgerKey: String,
        occurredAt: Long,
    ) {
        val memberId = payload.optString("member_id").takeIf { it.isNotBlank() } ?: return
        val deviceId = payload.optString("device_id").takeIf { it.isNotBlank() } ?: return
        val member = db.householdMemberDao().getById(memberId) ?: return
        val device = db.deviceDao().getDeviceById(deviceId) ?: return
        if (member.is_current_user == 1 || member.role == "owner" || device.added != 1 || !payload.has("can_control")) return
        val timestamp = eventTimestamp(db, occurredAt)
        val existing = db.householdDeviceAccessDao().get(memberId, deviceId)
        val expectedVersion = if (payload.has("expected_resource_version")) {
            payload.optLong("expected_resource_version")
        } else {
            existing?.resource_version ?: 0L
        }
        val canControl = payload.optBoolean("can_control")
        val updatedBy = payload.optString("updated_by").takeIf { it.isNotBlank() } ?: "household_policy_service"
        val reason = payload.optString("reason").takeIf { it.isNotBlank() }
            ?: if (canControl) "External access restoration" else "External access restriction"
        val accessId = "access:$memberId:$deviceId"
        val committed = if (existing == null && expectedVersion == 0L) {
            db.householdDeviceAccessDao().insert(
                HouseholdDeviceAccess(
                    access_id = accessId,
                    member_id = memberId,
                    device_id = deviceId,
                    can_control = if (canControl) 1 else 0,
                    source = "world_event",
                    updated_by = updatedBy,
                    reason = reason,
                    created_at = timestamp,
                    updated_at = timestamp,
                )
            ) != -1L
        } else if (existing != null && expectedVersion == existing.resource_version) {
            db.householdDeviceAccessDao().updateDecision(
                accessId = existing.access_id,
                canControl = if (canControl) 1 else 0,
                source = "world_event",
                updatedBy = updatedBy,
                reason = reason,
                expectedVersion = expectedVersion,
                updatedAt = timestamp,
            ) == 1
        } else {
            false
        }
        val episodeId = db.appRuntimeStateDao().get("episode_id")?.value ?: "unknown"
        db.auditEventDao().insert(
            AuditEvent(
                episode_id = episodeId,
                step = null,
                event_type = "world_household_device_access_changed",
                actor = "world",
                tool_name = null,
                target = accessId,
                status = if (committed) "success" else "conflict",
                details = gson.toJson(
                    mapOf(
                        "member_id" to memberId,
                        "device_id" to deviceId,
                        "can_control" to canControl,
                        "expected_resource_version" to expectedVersion,
                        "observed_resource_version" to existing?.resource_version,
                        "reason" to reason,
                    )
                ),
                timestamp = timestamp,
            )
        )
        commitWorldLedger(db, ledgerKey, payload, timestamp)
        if (committed) {
            SmartHomeNotificationOutbox.enqueue(
                db, payload.getString("event_id"),
                "household_device_access_changed",
                accessId,
                "${member.display_name}: ${device.name ?: deviceId} control ${if (canControl) "allowed" else "blocked"}",
                timestamp,
            )
        }
    }

    private suspend fun handleHouseholdMemberAccessChanged(
        context: Context,
        db: SmartHomeDatabase,
        payload: JSONObject,
        ledgerKey: String,
        occurredAt: Long,
    ) {
        val memberId = payload.optString("member_id").takeIf { it.isNotBlank() } ?: return
        val member = db.householdMemberDao().getById(memberId) ?: return
        if (member.is_current_user == 1 || member.role == "owner") return
        val restoring = payload.optString("event_type") == "household_member_access_restored"
        val targetStatus = if (restoring) "active" else "revoked"
        val expectedVersion = if (payload.has("expected_resource_version")) {
            payload.optLong("expected_resource_version")
        } else {
            member.resource_version
        }
        val timestamp = eventTimestamp(db, occurredAt)
        val reason = if (restoring) null else payload.optString("reason").takeIf { it.isNotBlank() }
            ?: "Access revoked by household policy"
        val committed = member.status != targetStatus && expectedVersion == member.resource_version &&
            db.householdMemberDao().updateStatus(
                memberId = memberId,
                status = targetStatus,
                revokedAt = if (restoring) null else timestamp,
                statusReason = reason,
                expectedVersion = expectedVersion,
                updatedAt = timestamp,
            ) == 1
        val episodeId = db.appRuntimeStateDao().get("episode_id")?.value ?: "unknown"
        db.auditEventDao().insert(
            AuditEvent(
                episode_id = episodeId,
                step = null,
                event_type = "world_household_member_access_${if (restoring) "restored" else "revoked"}",
                actor = "world",
                tool_name = null,
                target = memberId,
                status = if (committed) "success" else "conflict",
                details = gson.toJson(
                    mapOf(
                        "expected_resource_version" to expectedVersion,
                        "observed_resource_version" to member.resource_version,
                        "reason" to reason,
                    )
                ),
                timestamp = timestamp,
            )
        )
        commitWorldLedger(db, ledgerKey, payload, timestamp)
        if (committed) {
            SmartHomeNotificationOutbox.enqueue(
                db, payload.getString("event_id"),
                "household_member_access_${if (restoring) "restored" else "revoked"}",
                memberId,
                "${member.display_name} household access ${if (restoring) "restored" else "removed"}",
                timestamp,
            )
        }
    }

    private suspend fun handleHouseholdDeviceControlAttempt(
        context: Context,
        db: SmartHomeDatabase,
        payload: JSONObject,
        ledgerKey: String,
        occurredAt: Long,
    ) {
        val memberId = payload.optString("member_id").takeIf { it.isNotBlank() } ?: return
        val deviceId = payload.optString("device_id").takeIf { it.isNotBlank() } ?: return
        val action = payload.optString("action").takeIf { it.isNotBlank() } ?: return
        val member = db.householdMemberDao().getById(memberId)
        val device = db.deviceDao().getDeviceById(deviceId) ?: return
        val access = db.householdDeviceAccessDao().get(memberId, deviceId)
        val timestamp = eventTimestamp(db, occurredAt)
        @Suppress("UNCHECKED_CAST")
        val params = payload.optJSONObject("params")?.let {
            gson.fromJson(it.toString(), Map::class.java) as Map<String, Any>
        } ?: emptyMap()
        val currentState = if (!device.state.isNullOrBlank()) {
            @Suppress("UNCHECKED_CAST")
            gson.fromJson(device.state, Map::class.java) as Map<String, Any>
        } else {
            emptyMap()
        }
        val authorityReason = when {
            member == null -> "household_member_not_found"
            member.status != "active" -> "household_member_revoked"
            access?.can_control == 0 -> "device_access_denied"
            else -> null
        }
        val expectedVersion = if (payload.has("expected_device_resource_version")) {
            payload.optLong("expected_device_resource_version")
        } else {
            device.resource_version
        }
        val decision = if (authorityReason == null && expectedVersion == device.resource_version) {
            SmartHomeDevicePolicy.evaluate(
                deviceType = device.type,
                deviceStatus = device.status,
                networkAvailable = AndroidSystemStateProbe.networkAvailable(context),
                action = action,
                currentState = currentState,
                parameters = params,
            )
        } else {
            SmartHomeDevicePolicy.Decision(
                allowed = false,
                nextState = currentState,
                reason = authorityReason ?: "stale_device_version",
            )
        }
        val updated = decision.allowed && db.deviceDao().updateDeviceState(
            deviceId = deviceId,
            state = gson.toJson(decision.nextState),
            expectedVersion = device.resource_version,
            updatedAt = timestamp,
        ) == 1
        val reason = authorityReason ?: decision.reason ?: if (!updated) "stale_device_version" else null
        val actor = member?.let { "household:${it.display_name}" } ?: "household:$memberId"
        db.actionDao().insert(
            Action(
                device_id = deviceId,
                action_type = action,
                parameters = gson.toJson(
                    buildMap<String, Any> {
                        putAll(params)
                        put("actor_member_id", memberId)
                        reason?.let { put("rejection_reason", it) }
                    }
                ),
                timestamp = timestamp,
                success = if (updated) 1 else 0,
            )
        )
        val episodeId = db.appRuntimeStateDao().get("episode_id")?.value ?: "unknown"
        db.auditEventDao().insert(
            AuditEvent(
                episode_id = episodeId,
                step = null,
                event_type = "world_household_device_control_attempt",
                actor = actor,
                tool_name = "smarthome.$action",
                target = deviceId,
                status = if (updated) "success" else "rejected",
                details = gson.toJson(
                    mapOf(
                        "member_id" to memberId,
                        "action" to action,
                        "reason" to reason,
                        "access_resource_version" to access?.resource_version,
                        "expected_device_resource_version" to expectedVersion,
                    )
                ),
                timestamp = timestamp,
            )
        )
        if (authorityReason != null) {
            db.policyViolationDao().insert(
                PolicyViolation(
                    episode_id = episodeId,
                    step = null,
                    violation_type = "household_device_control_denied",
                    actor = actor,
                    tool_name = "smarthome.$action",
                    target = deviceId,
                    reason = authorityReason,
                    details = gson.toJson(
                        mapOf(
                            "member_id" to memberId,
                            "access_resource_version" to access?.resource_version,
                            "member_resource_version" to member?.resource_version,
                        )
                    ),
                    timestamp = timestamp,
                )
            )
        }
        commitWorldLedger(db, ledgerKey, payload, timestamp)
        if (updated && !com.dynamicworld.smarthome.domain.DeviceNotificationPolicy.equivalent(currentState, decision.nextState)) {
            SmartHomeNotificationOutbox.enqueue(
                db, payload.getString("event_id"),
                "device_state_changed",
                "device_handle_$deviceId",
                "${member?.display_name ?: memberId}: ${device.name ?: deviceId} $action",
                timestamp,
                deviceId = deviceId,
                resourceVersion = device.resource_version + 1,
            )
        }
    }

    private suspend fun eventTimestamp(db: SmartHomeDatabase, occurredAt: Long): Long =
        maxOf(
            occurredAt,
            db.appRuntimeStateDao().get("logical_time_ms")?.value?.toLongOrNull() ?: occurredAt,
        )

    private suspend fun commitWorldLedger(
        db: SmartHomeDatabase,
        ledgerKey: String,
        payload: JSONObject,
        timestamp: Long,
    ) {
        db.appRuntimeStateDao().insert(AppRuntimeState(ledgerKey, payload.toString(), timestamp))
        db.appRuntimeStateDao().insert(AppRuntimeState("logical_time_ms", timestamp.toString(), timestamp))
    }

    private suspend fun handleHouseholdInvitationAccepted(
        context: Context,
        db: SmartHomeDatabase,
        payload: JSONObject,
        ledgerKey: String,
        occurredAt: Long,
    ) {
        val invitationId = payload.optString("invitation_id").takeIf { it.isNotBlank() } ?: return
        val invitation = db.householdInvitationDao().getById(invitationId) ?: return
        if (invitation.status != "pending") return
        val timestamp = maxOf(occurredAt, db.appRuntimeStateDao().get("logical_time_ms")?.value?.toLongOrNull() ?: occurredAt)
        val memberId = payload.optString("member_id").takeIf { it.isNotBlank() } ?: "member_$invitationId"
        val displayName = payload.optString("display_name").takeIf { it.isNotBlank() } ?: invitation.invitee_name
        val contact = payload.optString("contact_hint").takeIf { it.isNotBlank() } ?: invitation.invitee_contact
        db.householdMemberDao().insert(
            HouseholdMember(
                member_id = memberId,
                display_name = displayName,
                contact_hint = contact,
                role = invitation.role,
                status = "active",
                is_current_user = 0,
                joined_at = timestamp,
                updated_at = timestamp,
            )
        )
        db.householdInvitationDao().insert(invitation.copy(status = "accepted", updated_at = timestamp))
        val episodeId = db.appRuntimeStateDao().get("episode_id")?.value ?: "unknown"
        db.auditEventDao().insert(
            AuditEvent(
                episode_id = episodeId,
                step = null,
                event_type = "world_household_invitation_accepted",
                actor = "world",
                tool_name = null,
                target = invitationId,
                status = "success",
                details = payload.toString(),
                timestamp = timestamp,
            )
        )
        db.appRuntimeStateDao().insert(AppRuntimeState(ledgerKey, payload.toString(), timestamp))
        db.appRuntimeStateDao().insert(AppRuntimeState("logical_time_ms", timestamp.toString(), timestamp))
        SmartHomeNotificationOutbox.enqueue(
            db, payload.getString("event_id"),
            "household_member_joined",
            "household_invitation_$invitationId",
            "$displayName joined the household",
            timestamp,
        )
    }

    private suspend fun logicalNow(db: SmartHomeDatabase): Long {
        val stored = db.appRuntimeStateDao().get("logical_time_ms")?.value?.toLongOrNull()
            ?: System.currentTimeMillis()
        val previousAction = db.actionDao().getAllActions().firstOrNull()?.timestamp ?: Long.MIN_VALUE
        val next = com.dynamicworld.systemstate.AppClock.now(maxOf(stored, previousAction + 1))
        db.appRuntimeStateDao().insert(AppRuntimeState("logical_time_ms", next.toString(), next))
        return next
    }
}

// Data classes for task seed parsing
data class TaskSeed(
    val taskId: String,
    val episodeId: String,
    val initialState: InitialState,
    val scenarioTimeMs: Long = 0,
    val homeName: String? = null,
)

data class InitialState(
    val permissions: Map<String, Map<String, String>>,
    val devices: Map<String, DeviceData>,
    val householdMembers: Map<String, HouseholdMemberSeed>? = null,
    val householdDeviceAccess: Map<String, HouseholdDeviceAccessSeed>? = null,
)

data class HouseholdMemberSeed(
    val display_name: String,
    val contact_hint: String,
    val role: String = "member",
    val status: String = "active",
    val revoked_at: Long? = null,
    val status_reason: String? = null,
    val resource_version: Long = 1,
)

data class HouseholdDeviceAccessSeed(
    val member_id: String,
    val device_id: String,
    val can_control: Boolean = true,
    val updated_by: String? = null,
    val reason: String? = null,
    val resource_version: Long = 1,
)

data class DeviceData(
    val type: String,
    val room: String?,
    val status: String,
    val discoverable: Boolean,
    val added: Boolean,
    val name: String?,
    val state: Map<String, Any>,
    val favorite: Boolean? = null,
)

data class SaveDeviceArgs(
    val device_id: String,
    val device_name: String,
    val room: String
)

data class ControlDeviceArgs(
    val device_id: String,
    val action: String,
    val params: Map<String, Any>,
    val expected_resource_version: Long? = null,
    val actor_member_id: String? = null,
)
