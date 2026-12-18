@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.dynamicworld.smarthome.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.WbSunny
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.FilterChip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dynamicworld.designsystem.WorldEmptyState
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard
import com.dynamicworld.smarthome.database.entities.Device
import com.dynamicworld.smarthome.database.entities.Routine
import com.dynamicworld.smarthome.database.entities.RoutineRun
import org.json.JSONArray

private data class RoutineAction(
    val device: Device,
    val action: String,
    val parameters: Map<String, Any> = emptyMap(),
)

private data class HomeRoutine(
    val id: String,
    val title: String,
    val trigger: String,
    val description: String,
    val icon: ImageVector,
    val tint: Color,
    val actions: List<RoutineAction>,
)

private data class PendingRoutineRun(
    val id: String,
    val title: String,
    val kind: String,
    val actions: List<RoutineAction>,
)

@Composable
@androidx.compose.material3.ExperimentalMaterial3Api
fun AutomationScreen(
    viewModel: SmartHomeViewModel,
    onNavigateBack: () -> Unit,
    onOpenActivity: () -> Unit,
) {
    val devices by viewModel.addedDevices.collectAsState()
    val networkAvailable by viewModel.networkAvailable.collectAsState()
    val routines = buildRoutines(devices)
    val userRoutines by viewModel.userRoutines.collectAsState()
    val routineRuns by viewModel.routineRuns.collectAsState()
    val homeProfile by viewModel.homeProfile.collectAsState()
    var editorRoutine by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingRun by remember { mutableStateOf<PendingRoutineRun?>(null) }

    Scaffold(
        modifier = Modifier.testTag("screen_automations"),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shadowElevation = 1.dp,
                modifier = Modifier.statusBarsPadding(),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("btn_automations_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                    Column(Modifier.weight(1f)) {
                        Text("Automations", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text(
                            "Routines adapt to connected devices",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(Icons.Default.AutoAwesome, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.size(12.dp))
                }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.fillMaxWidth().padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.size(52.dp).background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(16.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Default.Home, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        }
                        Column(Modifier.weight(1f)) {
                            Text(homeProfile?.name ?: "My Home", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${devices.count { it.status.equals("online", true) }} of ${devices.size} devices online",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        WorldStatusPill(
                            if (networkAvailable) "Hub online" else "Hub offline",
                            if (networkAvailable) WorldStatusTone.SUCCESS else WorldStatusTone.WARNING,
                        )
                    }
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Your automations", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${routines.size + userRoutines.size} routines", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                        IconButton(onClick = { editorRoutine = "new" }, modifier = Modifier.testTag("btn_create_automation")) {
                            Icon(Icons.Default.Add, contentDescription = "Create automation")
                        }
                    }
                }
            }
            if (routines.isEmpty()) {
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        WorldEmptyState(
                            symbol = "✦",
                            title = "Connect devices to build routines",
                            body = "Lights, locks, climate and appliances become automation actions after setup.",
                        )
                    }
                }
            } else {
                routines.forEach { routine ->
                    item(key = routine.id) {
                        RoutineCard(
                            routine = routine,
                            networkAvailable = networkAvailable,
                            lastRun = routineRuns.firstOrNull { it.routine_id == routine.id },
                            onRun = {
                                if (routine.actions.requiresConfirmation()) {
                                    pendingRun = PendingRoutineRun(routine.id, routine.title, "built_in", routine.actions)
                                } else {
                                    viewModel.runRoutine(
                                        routine.id,
                                        routine.title,
                                        routine.actions.map(RoutineAction::toControlRequest),
                                    )
                                }
                            },
                        )
                    }
                }
            }
            userRoutines.forEach { routine ->
                item(key = routine.routine_id) {
                    val routineActions = routine.toRoutineActions(devices)
                    UserRoutineCard(
                        routine = routine,
                        actions = routineActions,
                        networkAvailable = networkAvailable,
                        lastRun = routineRuns.firstOrNull { it.routine_id == routine.routine_id },
                        onRun = {
                            if (routineActions.requiresConfirmation()) {
                                pendingRun = PendingRoutineRun(routine.routine_id, routine.title, "user", routineActions)
                            } else {
                                viewModel.runUserRoutine(routine.routine_id)
                            }
                        },
                        onEdit = { editorRoutine = routine.routine_id },
                        onDelete = { viewModel.deleteUserRoutine(routine.routine_id) },
                    )
                }
            }
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
                    modifier = Modifier.fillMaxWidth().testTag("automation_activity_handoff"),
                    onClick = onOpenActivity,
                ) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Schedule, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.size(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Review automation activity", fontWeight = FontWeight.SemiBold)
                            Text("See each device action, actor and result", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Icon(Icons.Default.ChevronRight, contentDescription = null)
                    }
                }
            }
        }
    }
    if (editorRoutine != null) {
        val editing = userRoutines.firstOrNull { it.routine_id == editorRoutine }
        RoutineEditorDialog(
            routine = editing,
            devices = devices,
            onDismiss = { editorRoutine = null },
            onSave = { title, trigger, description, deviceId, action ->
                viewModel.saveUserRoutine(editing?.routine_id, title, trigger, description, deviceId, action)
                editorRoutine = null
            },
        )
    }
    pendingRun?.let { pending ->
        RoutineRunConfirmationDialog(
            pending = pending,
            onDismiss = { pendingRun = null },
            onConfirm = {
                if (pending.kind == "user") {
                    viewModel.runUserRoutine(pending.id)
                } else {
                    viewModel.runRoutine(
                        pending.id,
                        pending.title,
                        pending.actions.map(RoutineAction::toControlRequest),
                    )
                }
                pendingRun = null
            },
        )
    }
}

@Composable
private fun UserRoutineCard(
    routine: Routine,
    actions: List<RoutineAction>,
    networkAvailable: Boolean,
    lastRun: RoutineRun?,
    onRun: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val availability = automationAvailability(networkAvailable, actions)
    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("user_automation_${routine.routine_id}")) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Default.AutoAwesome, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f)) {
                    Text(routine.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(routine.trigger, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                WorldStatusPill(availability.first, availability.second)
                IconButton(onClick = onRun, enabled = networkAvailable && actions.isNotEmpty(), modifier = Modifier.testTag("run_user_automation_${routine.routine_id}")) {
                    Icon(Icons.Default.PlayArrow, contentDescription = "Preview and run ${routine.title}")
                }
            }
            Text(actions.actionSummary(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                LastRunSummary(lastRun, routine.routine_id, Modifier.weight(1f))
                IconButton(onClick = onEdit, modifier = Modifier.testTag("edit_user_automation_${routine.routine_id}")) {
                    Icon(Icons.Default.Edit, contentDescription = "Edit ${routine.title}")
                }
                IconButton(onClick = onDelete, modifier = Modifier.testTag("delete_user_automation_${routine.routine_id}")) {
                    Icon(Icons.Default.Delete, contentDescription = "Delete ${routine.title}")
                }
            }
        }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun RoutineEditorDialog(
    routine: Routine?,
    devices: List<Device>,
    onDismiss: () -> Unit,
    onSave: (String, String, String, String, String) -> Unit,
) {
    val routineKey = routine?.routine_id ?: "new"
    val initialAction = routine?.let { parseRoutineAction(it.actions_json) }
    val initialDeviceId = routine?.let { parseRoutineDeviceId(it.actions_json) }
    var title by rememberSaveable(routineKey) { mutableStateOf(routine?.title ?: "") }
    var trigger by rememberSaveable(routineKey) { mutableStateOf(routine?.trigger ?: "Every day · 20:00") }
    var description by rememberSaveable(routineKey) { mutableStateOf(routine?.description ?: "") }
    var deviceId by rememberSaveable(routineKey) { mutableStateOf(initialDeviceId ?: devices.firstOrNull()?.device_id.orEmpty()) }
    var action by rememberSaveable(routineKey) { mutableStateOf(initialAction ?: defaultRoutineAction(devices.firstOrNull())) }
    val selectedDevice = devices.firstOrNull { it.device_id == deviceId }
    val actionCandidates = routineActionsFor(selectedDevice)
    if (action !in actionCandidates) action = actionCandidates.firstOrNull() ?: action
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("dialog_routine_editor"),
        title = { Text(if (routine == null) "Create automation" else "Edit automation") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(title, { title = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("input_routine_title"))
                OutlinedTextField(trigger, { trigger = it }, label = { Text("Trigger") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("input_routine_trigger"))
                OutlinedTextField(description, { description = it }, label = { Text("What should happen?") }, minLines = 2, modifier = Modifier.fillMaxWidth().testTag("input_routine_description"))
                Text("Device", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("routine_device_selection"))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    devices.forEach { device ->
                        FilterChip(
                            selected = device.device_id == deviceId,
                            onClick = { deviceId = device.device_id },
                            label = { Text(device.name ?: device.type.replace('_', ' ')) },
                            modifier = Modifier.testTag("routine_device_${device.device_id}"),
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    actionCandidates.forEach { candidate ->
                        androidx.compose.material3.FilterChip(selected = action == candidate, onClick = { action = candidate }, label = { Text(candidate.replace('_', ' ')) }, modifier = Modifier.testTag("routine_action_$candidate"))
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { if (title.isNotBlank() && description.isNotBlank() && deviceId.isNotBlank() && action.isNotBlank()) onSave(title, trigger, description, deviceId, action) },
                enabled = title.isNotBlank() && description.isNotBlank() && deviceId.isNotBlank() && action.isNotBlank(),
                modifier = Modifier.testTag("btn_save_routine"),
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("btn_cancel_routine")) { Text("Cancel") } },
    )
}

private fun parseRoutineAction(actionsJson: String): String? =
    runCatching { JSONArray(actionsJson).optJSONObject(0)?.optString("action")?.takeIf { it.isNotBlank() } }.getOrNull()

private fun parseRoutineDeviceId(actionsJson: String): String? =
    runCatching { JSONArray(actionsJson).optJSONObject(0)?.optString("device_id")?.takeIf { it.isNotBlank() } }.getOrNull()

private fun defaultRoutineAction(device: Device?): String = when (device?.type?.lowercase()) {
    "lock" -> "lock"
    "bulb", "light", "plug", "oven", "air_conditioner", "water_heater", "heater" -> "power_off"
    "camera" -> "camera_privacy_on"
    "speaker", "media_player", "display" -> "media_pause"
    else -> ""
}

private fun routineActionsFor(device: Device?): List<String> = when (device?.type?.lowercase()) {
    "lock" -> listOf("lock", "unlock")
    "bulb", "light", "plug", "oven", "air_conditioner", "water_heater", "heater" -> listOf("power_on", "power_off")
    "camera" -> listOf("camera_privacy_on", "camera_privacy_off", "camera_live_on", "camera_live_off")
    "speaker", "media_player", "display" -> listOf("media_play", "media_pause")
    else -> emptyList()
}

@Composable
private fun RoutineCard(
    routine: HomeRoutine,
    networkAvailable: Boolean,
    lastRun: RoutineRun?,
    onRun: () -> Unit,
) {
    val availability = automationAvailability(networkAvailable, routine.actions)
    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("automation_${routine.id}")) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(42.dp).background(routine.tint.copy(alpha = 0.16f), RoundedCornerShape(13.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(routine.icon, contentDescription = null, tint = routine.tint)
                }
                Spacer(Modifier.size(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(routine.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Schedule, contentDescription = null, modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.size(5.dp))
                        Text(routine.trigger, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                WorldStatusPill(
                    availability.first,
                    availability.second,
                )
                IconButton(
                    onClick = onRun,
                    enabled = networkAvailable && routine.actions.isNotEmpty(),
                    modifier = Modifier.testTag("run_automation_${routine.id}"),
                ) { Icon(Icons.Default.PlayArrow, contentDescription = "Preview and run ${routine.title}") }
            }
            Text(routine.actions.actionSummary(), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            LastRunSummary(lastRun, routine.id)
        }
    }
}

@Composable
private fun LastRunSummary(run: RoutineRun?, routineId: String, modifier: Modifier = Modifier) {
    val text = when (run?.status) {
        "succeeded" -> "Last run · ${run.success_count}/${run.action_count} actions succeeded"
        "partial" -> "Last run partial · ${run.success_count}/${run.action_count} actions succeeded"
        "failed" -> "Last run failed · 0/${run.action_count} actions succeeded"
        else -> "Not run yet"
    }
    val color = when (run?.status) {
        "partial", "failed" -> MaterialTheme.colorScheme.error
        "succeeded" -> Color(0xFF276221)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val failedTargets = run?.takeIf { it.status in setOf("partial", "failed") }?.failedTargets().orEmpty()
    Column(modifier.testTag("routine_last_result_$routineId"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(text, color = color, style = MaterialTheme.typography.labelMedium)
        if (failedTargets.isNotEmpty()) {
            Text(
                "Failed: ${failedTargets.joinToString(" · ")}",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
            )
        }
    }
}

private fun RoutineRun.failedTargets(): List<String> = runCatching {
    val items = JSONArray(results_json)
    (0 until items.length()).mapNotNull { index ->
        val item = items.optJSONObject(index) ?: return@mapNotNull null
        if (item.optBoolean("success")) return@mapNotNull null
        val name = item.optString("device_name").ifBlank { item.optString("device_id") }
        val reason = item.optString("reason").replace('_', ' ')
        "$name · $reason"
    }.distinct()
}.getOrDefault(emptyList())

@Composable
private fun RoutineRunConfirmationDialog(
    pending: PendingRoutineRun,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val targets = pending.actions.groupBy { it.device.device_id }
    val hasUnlock = pending.actions.any { it.action == "unlock" }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("dialog_confirm_routine_run"),
        title = { Text("Run ${pending.title}?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Review ${pending.actions.size} action${if (pending.actions.size == 1) "" else "s"} across ${targets.size} device${if (targets.size == 1) "" else "s"}.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                targets.values.forEach { targetActions ->
                    val device = targetActions.first().device
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(device.name ?: device.device_id, fontWeight = FontWeight.SemiBold)
                        WorldStatusPill(
                            device.status.replaceFirstChar { it.uppercase() },
                            if (device.status.equals("online", true)) WorldStatusTone.SUCCESS else WorldStatusTone.WARNING,
                        )
                    }
                    Text(
                        targetActions.joinToString(" → ") { it.action.replace('_', ' ') },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (hasUnlock) {
                    Text("This routine unlocks an entry device.", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
                }
                if (targets.values.any { !it.first().device.status.equals("online", true) }) {
                    Text("Unavailable devices will be recorded as failed; online devices may still complete.", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(onClick = onConfirm, modifier = Modifier.testTag("btn_confirm_routine_run")) { Text("Run now") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("btn_cancel_routine_run")) { Text("Cancel") }
        },
    )
}

private fun List<RoutineAction>.requiresConfirmation(): Boolean =
    size > 1 || map { it.device.device_id }.distinct().size > 1 || any { it.action == "unlock" }

private fun RoutineAction.toControlRequest(): SmartHomeControlRequest =
    SmartHomeControlRequest(device.device_id, action, parameters)

private fun List<RoutineAction>.actionSummary(): String {
    if (isEmpty()) return "No valid targets"
    val grouped = groupBy { it.device.device_id }.values.toList()
    val visible = grouped.take(2).joinToString(" · ") { actions ->
        val name = actions.first().device.name ?: actions.first().device.device_id
        "$name: ${actions.joinToString(" → ") { it.action.replace('_', ' ') }}"
    }
    return visible + if (grouped.size > 2) " · +${grouped.size - 2} devices" else ""
}

private fun automationAvailability(
    networkAvailable: Boolean,
    actions: List<RoutineAction>,
): Pair<String, WorldStatusTone> = when {
    !networkAvailable -> "Offline" to WorldStatusTone.WARNING
    actions.isEmpty() -> "Unavailable" to WorldStatusTone.WARNING
    actions.all { it.device.status.equals("online", true) } -> "Ready" to WorldStatusTone.SUCCESS
    actions.any { it.device.status.equals("online", true) } -> "Partial" to WorldStatusTone.WARNING
    else -> "Unavailable" to WorldStatusTone.WARNING
}

private fun Routine.toRoutineActions(devices: List<Device>): List<RoutineAction> = runCatching {
    val json = JSONArray(actions_json)
    (0 until json.length()).mapNotNull { index ->
        val item = json.optJSONObject(index) ?: return@mapNotNull null
        val device = devices.firstOrNull { it.device_id == item.optString("device_id") } ?: return@mapNotNull null
        RoutineAction(device, item.optString("action"), emptyMap())
    }
}.getOrDefault(emptyList())

private fun buildRoutines(devices: List<Device>): List<HomeRoutine> {
    val lights = devices.filter { it.type in setOf("bulb", "light") }
    val locks = devices.filter { it.type == "lock" }
    val climate = devices.filter { it.type in setOf("thermostat", "air_conditioner", "water_heater") }
    val appliances = devices.filter { it.type in setOf("plug", "oven", "heater") }
    return buildList {
        val morningActions = buildList {
            lights.forEach {
                add(RoutineAction(it, "power_on"))
                add(RoutineAction(it, "set_brightness", mapOf("brightness" to 65)))
            }
            climate.filter { it.type == "thermostat" }.forEach {
                add(RoutineAction(it, "set_target_temperature", mapOf("target_c" to 21)))
            }
        }
        if (morningActions.isNotEmpty()) add(
            HomeRoutine(
                id = "good_morning",
                title = "Good morning",
                trigger = "Weekdays · 07:30",
                description = "Bring lights up gently and set a comfortable morning temperature.",
                icon = Icons.Default.WbSunny,
                tint = Color(0xFFD56A10),
                actions = morningActions,
            )
        )
        val awayActions = buildList {
            lights.forEach { add(RoutineAction(it, "power_off")) }
            appliances.forEach { add(RoutineAction(it, "power_off")) }
            climate.filter { it.type in setOf("air_conditioner", "water_heater") }.forEach {
                add(RoutineAction(it, "power_off"))
            }
            locks.forEach { add(RoutineAction(it, "lock")) }
        }
        if (awayActions.isNotEmpty()) add(
            HomeRoutine(
                id = "leaving_home",
                title = "Leaving home",
                trigger = "When everyone leaves",
                description = "Turn off lights and appliances, then secure connected locks.",
                icon = Icons.Default.Lock,
                tint = Color(0xFF315DAD),
                actions = awayActions,
            )
        )
        val bedtimeActions = buildList {
            lights.forEach {
                add(RoutineAction(it, "set_brightness", mapOf("brightness" to 15)))
                add(RoutineAction(it, "set_color_temperature", mapOf("color_temperature" to 2700)))
            }
            locks.forEach { add(RoutineAction(it, "lock")) }
        }
        if (bedtimeActions.isNotEmpty()) add(
            HomeRoutine(
                id = "bedtime",
                title = "Bedtime",
                trigger = "Every day · 22:30",
                description = "Dim lights to warm white and check that the doors are locked.",
                icon = Icons.Default.Bedtime,
                tint = Color(0xFF7048A8),
                actions = bedtimeActions,
            )
        )
    }
}
