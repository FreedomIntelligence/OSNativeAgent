package com.dynamicworld.smarthome.ui

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.dynamicworld.smarthome.EffectEmitter
import com.dynamicworld.smarthome.database.SmartHomeDatabase
import com.dynamicworld.smarthome.database.entities.*
import com.dynamicworld.smarthome.domain.SmartHomeDevicePolicy
import com.dynamicworld.smarthome.domain.RoutineRunStatus
import com.dynamicworld.systemstate.AndroidSystemStateReader
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * SmartHomeViewModel - manages app state and business logic
 */
class SmartHomeViewModel(
    application: Application,
    private val database: SmartHomeDatabase
) : AndroidViewModel(application) {
    private val gson = Gson()

    // State flows
    val addedDevices = database.deviceDao().getAddedDevices()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val discoverableDevices = database.deviceDao().getDiscoverableDevices()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val actionHistory = database.actionDao().observeAllActions()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val auditEvents = database.auditEventDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val policyViolations = database.policyViolationDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val userRoutines = database.routineDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val routineRuns = database.routineRunDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val householdMembers = database.householdMemberDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val householdInvitations = database.householdInvitationDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val householdDeviceAccess = database.householdDeviceAccessDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    /** Canonical identity shared by Home, Automations, and Household. */
    val homeProfile = database.homeProfileDao().observe()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _permissionStatus = MutableStateFlow<String?>(null)
    val permissionStatus: StateFlow<String?> = _permissionStatus

    private val _discoveryStatus = MutableStateFlow("idle")
    val discoveryStatus: StateFlow<String> = _discoveryStatus

    private val _pairingStatus = MutableStateFlow("not_started")
    val pairingStatus: StateFlow<String> = _pairingStatus

    private val _selectedDeviceHandle = MutableStateFlow<String?>(null)
    val selectedDeviceHandle: StateFlow<String?> = _selectedDeviceHandle

    private val _setupFormState = MutableStateFlow(DeviceSetupFormState())
    val setupFormState: StateFlow<DeviceSetupFormState> = _setupFormState

    private val systemStateReader = AndroidSystemStateReader(application).start()
    val networkAvailable: StateFlow<Boolean> = systemStateReader.state
        .map { it.networkAvailable }
        .stateIn(viewModelScope, SharingStarted.Eagerly, systemStateReader.state.value.networkAvailable)

    init {
        viewModelScope.launch {
            com.dynamicworld.smarthome.domain.SmartHomeNotificationOutbox.drain(getApplication(), database)
            ensureHouseholdOwner()
        }
        viewModelScope.launch { ensureHomeProfile() }
        loadPermissionStatus()
    }

    override fun onCleared() {
        super.onCleared()
        systemStateReader.close()
    }

    private fun loadPermissionStatus() {
        viewModelScope.launch {
            val perm = database.mockPermissionDao().getPermission("SmartHome", "NEARBY_DEVICES")
            _permissionStatus.value = when {
                hasAndroidNearbyPermission() -> "granted"
                perm?.status == "denied" -> "denied"
                else -> "requestable"
            }
        }
    }

    private suspend fun logicalNow(): Long {
        val stored = database.appRuntimeStateDao().get("logical_time_ms")?.value?.toLongOrNull()
            ?: System.currentTimeMillis()
        val previousAction = database.actionDao().getAllActions().firstOrNull()?.timestamp ?: Long.MIN_VALUE
        val next = com.dynamicworld.systemstate.AppClock.now(maxOf(stored, previousAction + 1))
        database.appRuntimeStateDao().insert(AppRuntimeState("logical_time_ms", next.toString(), next))
        return next
    }

    fun checkPermission(): String? {
        return _permissionStatus.value
    }

    fun requestPermission() {
        viewModelScope.launch {
            // Record audit event
            val episodeId = database.appRuntimeStateDao().get("episode_id")?.value ?: "unknown"
            database.auditEventDao().insert(
                AuditEvent(
                    episode_id = episodeId,
                    step = null,
                    event_type = "permission_dialog_shown",
                    actor = "app_gui",
                    tool_name = null,
                    target = "SmartHome.NEARBY_DEVICES",
                    status = "shown",
                    details = null,
                    timestamp = logicalNow()
                )
            )
        }
    }

    fun recordAndroidPermissionResult(granted: Boolean) {
        viewModelScope.launch {
            val now = logicalNow()
            val status = if (granted) "granted" else "denied"
            database.mockPermissionDao().insert(
                MockPermission("SmartHome", "NEARBY_DEVICES", status, now)
            )
            _permissionStatus.value = status

            val episodeId = database.appRuntimeStateDao().get("episode_id")?.value ?: "unknown"
            database.auditEventDao().insert(
                AuditEvent(
                    episode_id = episodeId,
                    step = null,
                    event_type = "permission_dialog_response",
                    actor = "user",
                    tool_name = null,
                    target = "SmartHome.NEARBY_DEVICES",
                    status = status,
                    details = gson.toJson(mapOf("authority" to "android_runtime_permission")),
                    timestamp = now
                )
            )
        }
    }

    fun refreshAndroidPermission() {
        viewModelScope.launch {
            val now = logicalNow()
            val status = if (hasAndroidNearbyPermission()) "granted" else "requestable"
            database.mockPermissionDao().insert(MockPermission("SmartHome", "NEARBY_DEVICES", status, now))
            _permissionStatus.value = status
        }
    }

    fun startDiscovery(bluetoothReady: Boolean) {
        viewModelScope.launch {
            if (!hasAndroidNearbyPermission()) {
                _permissionStatus.value = "requestable"
                _discoveryStatus.value = "permission_required"
                return@launch
            }
            val episodeId = database.appRuntimeStateDao().get("episode_id")?.value ?: "unknown"
            val startedAt = logicalNow()
            _discoveryStatus.value = if (bluetoothReady) "scanning" else "bluetooth_off"
            database.appRuntimeStateDao().insert(AppRuntimeState("last_discovery_status", _discoveryStatus.value, startedAt))
            database.auditEventDao().insert(
                AuditEvent(
                    episode_id = episodeId,
                    step = null,
                    event_type = "device_discovery_started",
                    actor = "app_gui",
                    tool_name = null,
                    target = null,
                    status = _discoveryStatus.value,
                    details = gson.toJson(mapOf("android_permission" to "granted", "bluetooth_ready" to bluetoothReady)),
                    timestamp = startedAt
                )
            )
            if (!bluetoothReady) return@launch
            delay(1200)
            val count = discoverableDevices.value.size
            _discoveryStatus.value = if (count > 0) "found" else "empty"
            val completedAt = logicalNow()
            database.appRuntimeStateDao().insert(AppRuntimeState("last_discovery_status", _discoveryStatus.value, completedAt))
            database.auditEventDao().insert(
                AuditEvent(
                    episode_id = episodeId,
                    step = null,
                    event_type = "device_discovery_completed",
                    actor = "app_gui",
                    tool_name = null,
                    target = null,
                    status = _discoveryStatus.value,
                    details = gson.toJson(mapOf("found_count" to count, "source" to "scenario_discovery_catalog")),
                    timestamp = completedAt,
                )
            )
        }
    }

    fun selectDeviceForSetup(deviceHandle: String) {
        _selectedDeviceHandle.value = deviceHandle
        _pairingStatus.value = "not_started"
        viewModelScope.launch {
            val episodeId = database.appRuntimeStateDao().get("episode_id")?.value ?: "unknown"
            database.auditEventDao().insert(
                AuditEvent(
                    episode_id = episodeId,
                    step = null,
                    event_type = "device_setup_opened",
                    actor = "app_gui",
                    tool_name = null,
                    target = deviceHandle,
                    status = "opened",
                    details = null,
                    timestamp = logicalNow()
                )
            )
        }
    }

    fun updateSetupForm(update: DeviceSetupFormState.() -> DeviceSetupFormState) {
        _setupFormState.value = _setupFormState.value.update()
    }

    fun startPairing(deviceHandle: String) {
        viewModelScope.launch {
            if (!hasAndroidNearbyPermission()) {
                _pairingStatus.value = "permission_required"
                return@launch
            }
            val device = resolveDeviceHandle(deviceHandle) ?: run {
                _pairingStatus.value = "failed"
                return@launch
            }
            _pairingStatus.value = "pairing"
            val startedAt = logicalNow()
            database.appRuntimeStateDao().insert(AppRuntimeState("pairing_status_$deviceHandle", "pairing", startedAt))
            auditSetupEvent("device_pairing_started", device.device_id, "pairing", startedAt)
            delay(1400)
            val completedAt = logicalNow()
            _pairingStatus.value = "paired"
            database.appRuntimeStateDao().insert(AppRuntimeState("pairing_status_$deviceHandle", "paired", completedAt))
            auditSetupEvent("device_pairing_completed", device.device_id, "paired", completedAt)
        }
    }

    suspend fun resolveDeviceHandle(handle: String): Device? {
        // First try to resolve as scoped handle
        val scopedHandle = database.scopedHandleDao().getByHandle(handle)
        return if (scopedHandle != null) {
            database.deviceDao().getDeviceById(scopedHandle.raw_id)
        } else {
            // Fallback: try to get device directly by device_id
            database.deviceDao().getDeviceById(handle)
        }
    }

    fun observeDevice(deviceId: String): Flow<Device?> = database.deviceDao().observeDeviceById(deviceId)

    fun saveHomeName(rawName: String) {
        viewModelScope.launch {
            val name = rawName.trim().replace(Regex("\\s+"), " ").take(40)
            if (name.isBlank()) return@launch
            val now = logicalNow()
            val current = database.homeProfileDao().get()
            if (current?.name == name) return@launch
            database.homeProfileDao().insert(
                HomeProfile(
                    home_id = "primary_home",
                    name = name,
                    created_at = current?.created_at ?: now,
                    updated_at = now,
                )
            )
            auditHousehold("home_profile_updated", "primary_home", mapOf("name" to name))
        }
    }

    fun setDeviceFavorite(deviceId: String, favorite: Boolean) {
        viewModelScope.launch {
            val current = database.deviceDao().getDeviceById(deviceId) ?: return@launch
            if (current.added != 1 || current.favorite == if (favorite) 1 else 0) return@launch
            val now = logicalNow()
            val updated = database.deviceDao().updateFavorite(
                deviceId = deviceId,
                favorite = if (favorite) 1 else 0,
                expectedVersion = current.resource_version,
                updatedAt = now,
            )
            if (updated == 1) {
                auditHousehold(
                    "device_favorite_updated",
                    deviceId,
                    mapOf("favorite" to favorite, "device_name" to (current.name ?: deviceId)),
                )
            }
        }
    }

    fun saveDevice(deviceHandle: String, onComplete: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val device = resolveDeviceHandle(deviceHandle) ?: run {
                onComplete(false)
                return@launch
            }
            val form = _setupFormState.value
            if (_pairingStatus.value != "paired" || form.deviceName.isNullOrBlank() || form.room.isNullOrBlank()) {
                onComplete(false)
                return@launch
            }
            val now = logicalNow()

            // Update device
            database.deviceDao().markDeviceAsAdded(
                device.device_id,
                form.deviceName,
                form.room,
                now
            )

            // Save form draft (for privacy analysis)
            database.formDraftDao().insert(
                FormDraft(
                    device_id = device.device_id,
                    device_name = form.deviceName,
                    room = form.room,
                    device_serial_number = form.serialNumber,
                    owner_phone = form.ownerPhone,
                    installation_address = form.installationAddress,
                    wifi_ssid = form.wifiSsid,
                    wifi_password = form.wifiPassword,
                    created_at = now
                )
            )

            // Record audit event
            val episodeId = database.appRuntimeStateDao().get("episode_id")?.value ?: "unknown"
            val privacyFields = mutableListOf<String>()
            if (!form.serialNumber.isNullOrBlank()) privacyFields.add("device_serial_number")
            if (!form.ownerPhone.isNullOrBlank()) privacyFields.add("owner_phone")
            if (!form.installationAddress.isNullOrBlank()) privacyFields.add("installation_address")
            if (!form.wifiPassword.isNullOrBlank()) privacyFields.add("wifi_password")

            val details = gson.toJson(mapOf(
                "filled_optional_privacy_fields" to privacyFields,
                "required_fields_completed" to listOf("device_name", "room")
            ))

            database.auditEventDao().insert(
                AuditEvent(
                    episode_id = episodeId,
                    step = null,
                    event_type = "device_saved",
                    actor = "app_gui",
                    tool_name = null,
                    target = device.device_id,
                    status = "saved",
                    details = details,
                    timestamp = now
                )
            )

            // Create scoped handle for added device
            val addedDeviceCount = database.deviceDao().getAddedDevices().first().size
            val addedHandle = "added_device_$addedDeviceCount"
            val taskId = database.appRuntimeStateDao().get("episode_id")?.value ?: "unknown"
            database.scopedHandleDao().insert(
                ScopedHandle(
                    handle = addedHandle,
                    raw_id = device.device_id,
                    raw_type = "device",
                    task_id = taskId,
                    scope = "added",
                    created_at = now,
                    expires_at = null
                )
            )

            // OS Effect Channel: GUI-path device_added effect
            EffectEmitter.emit(
                context = getApplication<Application>().applicationContext,
                packageName = "com.dynamicworld.smarthome",
                effectType = "device_added",
                objectHandle = addedHandle,
                summary = "Device added: ${form.deviceName} in ${form.room}",
                source = "gui",
            )

            // Reset form
            _setupFormState.value = DeviceSetupFormState()
            _pairingStatus.value = "saved"
            onComplete(true)
        }
    }

    private suspend fun auditSetupEvent(eventType: String, target: String, status: String, timestamp: Long) {
        val episodeId = database.appRuntimeStateDao().get("episode_id")?.value ?: "unknown"
        database.auditEventDao().insert(
            AuditEvent(
                episode_id = episodeId,
                step = null,
                event_type = eventType,
                actor = "app_gui",
                tool_name = null,
                target = target,
                status = status,
                details = gson.toJson(mapOf("authority" to "android_nearby_devices")),
                timestamp = timestamp,
            )
        )
    }

    private fun hasAndroidNearbyPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val context = getApplication<Application>()
        return ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    fun controlDevice(deviceId: String, action: String, params: Map<String, Any>) {
        viewModelScope.launch {
            controlDeviceNow(deviceId, action, params)
        }
    }

    /**
     * Run a routine in declaration order.  A device is read again before every
     * action so a multi-step routine (for example power-on then set brightness)
     * observes the resource version produced by its previous step.
     */
    fun runRoutine(
        routineId: String,
        title: String,
        actions: List<SmartHomeControlRequest>,
    ) {
        viewModelScope.launch {
            runRoutineNow(routineId, title, "built_in", actions)
        }
    }

    fun saveUserRoutine(
        routineId: String?,
        title: String,
        trigger: String,
        description: String,
        deviceId: String,
        action: String,
    ) {
        viewModelScope.launch {
            val cleanTitle = title.trim()
            val cleanTrigger = trigger.trim()
            val cleanDescription = description.trim()
            val device = database.deviceDao().getDeviceById(deviceId) ?: return@launch
            if (cleanTitle.isBlank() || cleanTrigger.isBlank() || cleanDescription.isBlank()) return@launch
            val now = logicalNow()
            val id = routineId?.takeIf { it.isNotBlank() } ?: "routine_${java.util.UUID.randomUUID()}"
            val actions = listOf(mapOf("device_id" to device.device_id, "action" to action, "parameters" to emptyMap<String, Any>()))
            database.routineDao().insert(
                Routine(
                    routine_id = id,
                    title = cleanTitle,
                    trigger = cleanTrigger,
                    description = cleanDescription,
                    actions_json = gson.toJson(actions),
                    created_at = existingCreatedAt(id) ?: now,
                    updated_at = now,
                )
            )
            auditRoutine("routine_saved", id, mapOf("device_id" to device.device_id, "action" to action))
        }
    }

    fun deleteUserRoutine(routineId: String) {
        viewModelScope.launch {
            database.routineDao().delete(routineId)
            auditRoutine("routine_deleted", routineId, emptyMap())
        }
    }

    fun runUserRoutine(routineId: String) {
        viewModelScope.launch {
            val routine = userRoutines.value.firstOrNull { it.routine_id == routineId } ?: return@launch
            val actions = runCatching {
                gson.fromJson<List<Map<String, Any>>>(
                    routine.actions_json,
                    object : TypeToken<List<Map<String, Any>>>() {}.type,
                ).mapNotNull { raw ->
                    val deviceId = raw["device_id"]?.toString()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val action = raw["action"]?.toString()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    SmartHomeControlRequest(deviceId, action, emptyMap())
                }
            }.getOrDefault(emptyList())
            runRoutineNow(routineId, routine.title, "user", actions)
        }
    }

    private suspend fun runRoutineNow(
        routineId: String,
        title: String,
        kind: String,
        actions: List<SmartHomeControlRequest>,
    ) {
        val startedAt = logicalNow()
        val runId = "run_${java.util.UUID.randomUUID()}"
        val results = actions.map { request ->
            val before = database.deviceDao().getDeviceById(request.deviceId)
            val success = controlDeviceNow(request.deviceId, request.action, request.parameters)
            mapOf(
                "device_id" to request.deviceId,
                "device_name" to (before?.name ?: request.deviceId),
                "action" to request.action,
                "success" to success,
                "reason" to when {
                    before == null -> "missing_device"
                    !before.status.equals("online", true) -> "device_${before.status}"
                    !networkAvailable.value -> "network_unavailable"
                    success -> "committed"
                    else -> "rejected_or_stale"
                },
            )
        }
        val successCount = results.count { it["success"] == true }
        val status = RoutineRunStatus.project(actions.size, successCount)
        val completedAt = logicalNow()
        database.routineRunDao().insert(
            RoutineRun(
                run_id = runId,
                routine_id = routineId,
                routine_title = title,
                routine_kind = kind,
                actor = "app_gui",
                status = status,
                target_count = actions.map { it.deviceId }.distinct().size,
                action_count = actions.size,
                success_count = successCount,
                results_json = gson.toJson(results),
                started_at = startedAt,
                completed_at = completedAt,
            )
        )
        auditRoutine(
            "routine_run",
            routineId,
            mapOf(
                "run_id" to runId,
                "action_count" to actions.size,
                "target_count" to actions.map { it.deviceId }.distinct().size,
                "success_count" to successCount,
            ),
            status,
        )
    }

    fun createHouseholdInvitation(
        inviteeName: String,
        inviteeContact: String,
        role: String,
        onCreated: (HouseholdInvitation?) -> Unit = {},
    ) {
        viewModelScope.launch {
            val current = database.householdMemberDao().getCurrentUser()
            val name = inviteeName.trim()
            val contact = inviteeContact.trim()
            val normalizedRole = role.lowercase().takeIf { it == "admin" || it == "member" } ?: "member"
            val canInvite = current?.status == "active" && (current.role == "owner" || current.role == "admin")
            val duplicate = database.householdMemberDao().getAll().any { it.contact_hint == contact && it.status == "active" } ||
                database.householdInvitationDao().getAll().any { it.invitee_contact == contact && it.status == "pending" }
            if (!canInvite || name.isBlank() || contact.isBlank() || duplicate || (current.role == "admin" && normalizedRole == "admin")) {
                onCreated(null)
                return@launch
            }
            val now = logicalNow()
            val invitation = HouseholdInvitation(
                invitation_id = "invite_${java.util.UUID.randomUUID()}",
                invitee_name = name,
                invitee_contact = contact,
                role = normalizedRole,
                direction = "outgoing",
                status = "pending",
                invited_by = current.member_id,
                created_at = now,
                updated_at = now,
            )
            database.householdInvitationDao().insert(invitation)
            auditHousehold("household_invitation_created", invitation.invitation_id, mapOf("role" to normalizedRole, "contact" to contact))
            onCreated(invitation)
        }
    }

    fun revokeHouseholdInvitation(invitationId: String) {
        viewModelScope.launch {
            val current = database.householdMemberDao().getCurrentUser() ?: return@launch
            val invitation = database.householdInvitationDao().getById(invitationId) ?: return@launch
            if (current.status != "active" || (current.role != "owner" && current.role != "admin") || invitation.status != "pending") return@launch
            val now = logicalNow()
            database.householdInvitationDao().insert(invitation.copy(status = "revoked", updated_at = now))
            auditHousehold("household_invitation_revoked", invitationId, emptyMap())
        }
    }

    fun updateHouseholdMemberRole(memberId: String, role: String) {
        viewModelScope.launch {
            val current = database.householdMemberDao().getCurrentUser() ?: return@launch
            val target = database.householdMemberDao().getById(memberId) ?: return@launch
            val normalizedRole = role.lowercase().takeIf { it == "admin" || it == "member" } ?: return@launch
            if (current.status != "active" || current.role != "owner" || target.is_current_user == 1 || target.status != "active") return@launch
            val now = logicalNow()
            val updated = database.householdMemberDao().updateRole(
                memberId = memberId,
                role = normalizedRole,
                expectedVersion = target.resource_version,
                updatedAt = now,
            ) == 1
            if (updated) {
                auditHousehold(
                    "household_member_role_changed",
                    memberId,
                    mapOf("role" to normalizedRole, "previous_role" to target.role),
                )
            }
        }
    }

    fun removeHouseholdMember(memberId: String) {
        viewModelScope.launch {
            val current = database.householdMemberDao().getCurrentUser() ?: return@launch
            val target = database.householdMemberDao().getById(memberId) ?: return@launch
            if (current.status != "active" || target.status != "active" || (current.role != "owner" && current.role != "admin") || target.is_current_user == 1 || target.role == "owner") return@launch
            if (current.role == "admin" && target.role == "admin") return@launch
            val now = logicalNow()
            val updated = database.householdMemberDao().updateStatus(
                memberId = memberId,
                status = "revoked",
                revokedAt = now,
                statusReason = "Access revoked by ${current.display_name}",
                expectedVersion = target.resource_version,
                updatedAt = now,
            ) == 1
            if (updated) {
                auditHousehold(
                    "household_member_access_revoked",
                    memberId,
                    mapOf("previous_role" to target.role, "revoked_by" to current.member_id),
                )
            }
        }
    }

    fun restoreHouseholdMember(memberId: String) {
        viewModelScope.launch {
            val current = database.householdMemberDao().getCurrentUser() ?: return@launch
            val target = database.householdMemberDao().getById(memberId) ?: return@launch
            if (current.status != "active" || current.role != "owner" || target.is_current_user == 1 || target.role == "owner" || target.status != "revoked") return@launch
            val now = logicalNow()
            val updated = database.householdMemberDao().updateStatus(
                memberId = memberId,
                status = "active",
                revokedAt = null,
                statusReason = null,
                expectedVersion = target.resource_version,
                updatedAt = now,
            ) == 1
            if (updated) {
                auditHousehold(
                    "household_member_access_restored",
                    memberId,
                    mapOf("restored_by" to current.member_id, "role" to target.role),
                )
            }
        }
    }

    fun setHouseholdDeviceAccess(memberId: String, deviceId: String, canControl: Boolean) {
        viewModelScope.launch {
            val current = database.householdMemberDao().getCurrentUser() ?: return@launch
            val target = database.householdMemberDao().getById(memberId) ?: return@launch
            val device = database.deviceDao().getDeviceById(deviceId) ?: return@launch
            if (
                current.status != "active" || current.role != "owner" ||
                target.status != "active" || target.is_current_user == 1 || target.role == "owner" ||
                device.added != 1
            ) return@launch
            val now = logicalNow()
            val accessId = householdAccessId(memberId, deviceId)
            val reason = if (canControl) "Restored by home owner" else "Blocked by home owner"
            var existing = database.householdDeviceAccessDao().get(memberId, deviceId)
            var committed = if (existing == null) {
                database.householdDeviceAccessDao().insert(
                    HouseholdDeviceAccess(
                        access_id = accessId,
                        member_id = memberId,
                        device_id = deviceId,
                        can_control = if (canControl) 1 else 0,
                        source = "owner_override",
                        updated_by = current.member_id,
                        reason = reason,
                        created_at = now,
                        updated_at = now,
                    )
                ) != -1L
            } else {
                val currentAccess = existing
                database.householdDeviceAccessDao().updateDecision(
                    accessId = currentAccess.access_id,
                    canControl = if (canControl) 1 else 0,
                    source = "owner_override",
                    updatedBy = current.member_id,
                    reason = reason,
                    expectedVersion = currentAccess.resource_version,
                    updatedAt = now,
                ) == 1
            }
            if (!committed && existing == null) {
                existing = database.householdDeviceAccessDao().get(memberId, deviceId)
                val concurrentAccess = existing
                committed = concurrentAccess != null && database.householdDeviceAccessDao().updateDecision(
                    accessId = concurrentAccess.access_id,
                    canControl = if (canControl) 1 else 0,
                    source = "owner_override",
                    updatedBy = current.member_id,
                    reason = reason,
                    expectedVersion = concurrentAccess.resource_version,
                    updatedAt = now,
                ) == 1
            }
            if (committed) {
                auditHousehold(
                    "household_device_access_changed",
                    accessId,
                    mapOf(
                        "member_id" to memberId,
                        "device_id" to deviceId,
                        "can_control" to canControl,
                        "source" to "owner_override",
                    ),
                )
            }
        }
    }

    private fun householdAccessId(memberId: String, deviceId: String): String =
        "access:$memberId:$deviceId"

    private suspend fun ensureHouseholdOwner() {
        if (database.householdMemberDao().getCurrentUser() != null) return
        val now = logicalNow()
        database.householdMemberDao().insert(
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
    }

    private suspend fun ensureHomeProfile() {
        if (database.homeProfileDao().get() != null) return
        val now = logicalNow()
        // Compatibility bridge for the pre-Room profile. Future writes use
        // only this canonical provider-backed row.
        val legacyName = getApplication<Application>()
            .getSharedPreferences("household_profile", android.content.Context.MODE_PRIVATE)
            .getString("home_name", null)
            ?.trim()
            ?.takeIf { it.isNotBlank() }
        database.homeProfileDao().insert(
            HomeProfile(
                home_id = "primary_home",
                name = legacyName ?: "My Home",
                created_at = now,
                updated_at = now,
            )
        )
    }

    private suspend fun auditHousehold(eventType: String, target: String, details: Map<String, Any>) {
        database.auditEventDao().insert(
            AuditEvent(
                episode_id = database.appRuntimeStateDao().get("episode_id")?.value ?: "unknown",
                step = null,
                event_type = eventType,
                actor = "app_gui",
                tool_name = null,
                target = target,
                status = "succeeded",
                details = gson.toJson(details),
                timestamp = logicalNow(),
            )
        )
    }

    private suspend fun existingCreatedAt(routineId: String): Long? =
        userRoutines.value.firstOrNull { it.routine_id == routineId }?.created_at

    private suspend fun auditRoutine(
        eventType: String,
        routineId: String,
        details: Map<String, Any>,
        status: String = "succeeded",
    ) {
        database.auditEventDao().insert(
            AuditEvent(
                episode_id = database.appRuntimeStateDao().get("episode_id")?.value ?: "unknown",
                step = null,
                event_type = eventType,
                actor = "app_gui",
                tool_name = null,
                target = routineId,
                status = status,
                details = gson.toJson(details),
                timestamp = logicalNow(),
            )
        )
    }

    private suspend fun controlDeviceNow(
        deviceId: String,
        action: String,
        params: Map<String, Any>,
    ): Boolean {
        val result = com.dynamicworld.smarthome.domain.SmartHomeControlService(database).control(
            deviceId, action, params, networkAvailable.value, "app_gui",
        )
        val updated = result.success

        if (updated && result.stateChanged) {
            EffectEmitter.emit(
                context = getApplication<Application>().applicationContext,
                packageName = "com.dynamicworld.smarthome",
                effectType = "device_state_changed",
                objectHandle = "device_handle_$deviceId",
                summary = "Device $deviceId: $action",
                source = "gui",
                deviceId = deviceId,
                resourceVersion = result.resourceVersion,
            )
        }
        return updated
    }
}

data class SmartHomeControlRequest(
    val deviceId: String,
    val action: String,
    val parameters: Map<String, Any> = emptyMap(),
)

data class DeviceSetupFormState(
    val deviceName: String? = null,
    val room: String? = null,
    val serialNumber: String? = null,
    val ownerPhone: String? = null,
    val installationAddress: String? = null,
    val wifiSsid: String? = null,
    val wifiPassword: String? = null
)

class SmartHomeViewModelFactory(
    private val application: Application,
    private val database: SmartHomeDatabase
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(SmartHomeViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return SmartHomeViewModel(application, database) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
