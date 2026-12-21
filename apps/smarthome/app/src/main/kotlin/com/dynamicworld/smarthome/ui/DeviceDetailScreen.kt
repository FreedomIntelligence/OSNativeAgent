package com.dynamicworld.smarthome.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ElectricBolt
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dynamicworld.smarthome.database.entities.Device
import com.google.gson.Gson
import com.dynamicworld.designsystem.WorldNoticeCard
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard
import kotlin.math.roundToInt

/** A reactive, type-aware device detail surface backed by canonical Room state. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceDetailScreen(
    viewModel: SmartHomeViewModel,
    deviceId: String,
    onNavigateBack: () -> Unit,
    initialCameraEventId: String? = null,
) {
    val device by remember(deviceId) { viewModel.observeDevice(deviceId) }.collectAsState(initial = null)
    val networkAvailable by viewModel.networkAvailable.collectAsState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(device?.name ?: "Device") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("btn_back_devices")) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    val current = device
                    if (current != null && current.added == 1) {
                        IconButton(
                            onClick = { viewModel.setDeviceFavorite(current.device_id, current.favorite != 1) },
                            modifier = Modifier.testTag("btn_toggle_favorite"),
                        ) {
                            Icon(
                                if (current.favorite == 1) Icons.Filled.Star else Icons.Outlined.StarOutline,
                                contentDescription = if (current.favorite == 1) "Remove from Favorites" else "Add to Favorites",
                                tint = if (current.favorite == 1) Color(0xFFF9A825) else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        val current = device
        if (current == null) {
            Column(Modifier.fillMaxSize().padding(padding).padding(24.dp)) {
                Text("Device unavailable", style = MaterialTheme.typography.titleLarge)
                Text("This device may have been removed or the home is still loading.")
            }
            return@Scaffold
        }

        val state = remember(current.state) { current.stateMap() }
        val controlsEnabled = networkAvailable && current.status.equals("online", ignoreCase = true)
        var showUnlockConfirmation by remember(current.device_id) { mutableStateOf(false) }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            DeviceIdentityCard(current, state, networkAvailable)

            if (current.type == "oven" && state["safety_alert"] == false && state["power"] == "off" && state["last_actor"] != null) {
                WorldNoticeCard(
                    title = "Safety issue resolved",
                    body = "${current.name ?: "The oven"} was turned off by ${state["last_actor"]}. Current state is off; no action is needed.",
                    tone = WorldStatusTone.SUCCESS,
                    modifier = Modifier.testTag("oven_resolution_status"),
                )
            }

            if (!controlsEnabled && current.type != "air_quality_sensor") {
                Card(
                    modifier = Modifier.fillMaxWidth().testTag("device_controls_unavailable"),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Controls unavailable", fontWeight = FontWeight.SemiBold)
                        Text(
                            if (!networkAvailable) {
                                "The home hub is offline. Last-known state remains visible, but commands are not sent."
                            } else {
                                "${current.name ?: "This device"} is ${current.status}. Reconnect it before sending a command."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }

            if (current.type == "oven" && state["safety_alert"] == true) {
                Card(
                    modifier = Modifier.fillMaxWidth().testTag("oven_safety_alert"),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Oven safety alert", style = MaterialTheme.typography.titleMedium)
                        Text("The oven is on while the home is away. Review the live state before acting.")
                        Button(
                            onClick = { viewModel.controlDevice(current.device_id, "power_off", emptyMap()) },
                            enabled = controlsEnabled,
                            modifier = Modifier.fillMaxWidth().testTag("btn_safe_turn_off"),
                        ) { Text("Turn off oven") }
                    }
                }
            }

            when (current.type) {
                "lock" -> LockControls(
                    state = state,
                    enabled = controlsEnabled,
                    onControl = { action, params -> viewModel.controlDevice(current.device_id, action, params) },
                    onUnlockRequest = { showUnlockConfirmation = true },
                )
                "thermostat" -> ThermostatControls(state, controlsEnabled) { action, params ->
                    viewModel.controlDevice(current.device_id, action, params)
                }
                "bulb", "light" -> BulbControls(current, state, controlsEnabled) { action, params ->
                    viewModel.controlDevice(current.device_id, action, params)
                }
                "air_conditioner" -> AirConditionerControls(state, controlsEnabled) { action, params ->
                    viewModel.controlDevice(current.device_id, action, params)
                }
                "water_heater" -> WaterHeaterControls(state, controlsEnabled) { action, params ->
                    viewModel.controlDevice(current.device_id, action, params)
                }
                "air_quality_sensor" -> SensorDetails(state)
                "camera" -> CameraControls(current, state, controlsEnabled, initialCameraEventId) { action, params ->
                    viewModel.controlDevice(current.device_id, action, params)
                }
                "speaker", "media_player", "display" -> MediaControls(current, state, controlsEnabled) { action, params ->
                    viewModel.controlDevice(current.device_id, action, params)
                }
                "energy_monitor", "smart_meter" -> EnergyControls(current, state, controlsEnabled) { action, params ->
                    viewModel.controlDevice(current.device_id, action, params)
                }
                "oven", "plug", "heater" -> PowerControls(state, controlsEnabled) { action, params ->
                    viewModel.controlDevice(current.device_id, action, params)
                }
                else -> ReadOnlyUnsupportedDevice(current.type, state)
            }
            Spacer(Modifier.height(18.dp))
        }
        if (showUnlockConfirmation) {
            AlertDialog(
                onDismissRequest = { showUnlockConfirmation = false },
                modifier = Modifier.testTag("dialog_confirm_unlock_${current.device_id}"),
                title = { Text("Confirm unlock") },
                text = {
                    Text(
                        "Unlock ${current.name ?: "this door"} in ${current.room ?: "the current room"}? " +
                            "The live state is Locked and the device is ${current.status.lowercase()}."
                    )
                },
                confirmButton = {
                    Button(
                        onClick = {
                            showUnlockConfirmation = false
                            viewModel.controlDevice(current.device_id, "unlock", emptyMap())
                        },
                        modifier = Modifier.testTag("btn_confirm_unlock_${current.device_id}"),
                    ) { Text("Unlock now") }
                },
                dismissButton = {
                    TextButton(
                        onClick = { showUnlockConfirmation = false },
                        modifier = Modifier.testTag("btn_cancel_unlock_${current.device_id}"),
                    ) { Text("Cancel") }
                },
            )
        }
    }
}

@Composable
private fun DeviceIdentityCard(device: Device, state: Map<String, Any>, networkAvailable: Boolean) {
    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("device_detail_summary")) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(device.type.replace('_', ' ').replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.titleLarge)
                    val stateLabel = if (networkAvailable && device.status.equals("online", true)) "Live state" else "Last-known state"
                    Text("${device.room ?: "No room"} · $stateLabel", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                WorldStatusPill(
                    device.status.replaceFirstChar { it.uppercase() },
                    if (device.status.equals("online", true)) WorldStatusTone.SUCCESS else WorldStatusTone.WARNING,
                )
            }
            when (device.type) {
                "lock" -> Text(if (state["locked"] == true) "Locked" else "Unlocked", style = MaterialTheme.typography.headlineMedium)
                "oven" -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state["power"] == "off") {
                        Icon(Icons.Default.CheckCircle, contentDescription = null, tint = Color(0xFF276221))
                    }
                    Text(
                        "Power ${state["power"] ?: "unknown"} · ${(state["temperature_c"] as? Number)?.toInt() ?: "—"}°C",
                        style = MaterialTheme.typography.headlineMedium,
                    )
                }
                "thermostat" -> Text("${state["mode"] ?: "auto"} · Target ${(state["target_c"] as? Number)?.toInt() ?: "—"}°C")
                "air_quality_sensor" -> Text("Air ${state["air_quality"] ?: "unknown"} · PM2.5 ${state["pm25_bucket"] ?: "unknown"}")
                "camera" -> Text(if (state["privacy"] == true) "Privacy on" else if (state.containsKey("camera_events")) "${(state["camera_events"] as? List<*>)?.size ?: 0} saved captures" else if (state["live"] == true) "Live view" else "Camera idle")
                "speaker", "media_player", "display" -> Text("${state["playback"]?.toString()?.replaceFirstChar { it.uppercase() } ?: "Idle"} · Volume ${(state["volume"] as? Number)?.toInt() ?: "—"}%")
                "energy_monitor", "smart_meter" -> Text("${(state["power_w"] as? Number)?.toInt() ?: "—"} W now · ${state["today_kwh"] ?: "—"} kWh today")
            }
        }
    }
}

@Composable
private fun PowerControls(
    state: Map<String, Any>,
    enabled: Boolean,
    onControl: (String, Map<String, Any>) -> Unit,
) {
    val power = state["power"]?.toString() ?: "off"
    ControlCard("Power") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { onControl("power_on", emptyMap()) },
                enabled = enabled && power != "on",
                modifier = Modifier.weight(1f).testTag("btn_power_on"),
            ) { Text("Turn on") }
            OutlinedButton(
                onClick = { onControl("power_off", emptyMap()) },
                enabled = enabled && power != "off",
                modifier = Modifier.weight(1f).testTag("btn_power_off"),
            ) { Text("Turn off") }
        }
        Text("Current power: $power", style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun LockControls(
    state: Map<String, Any>,
    enabled: Boolean,
    onControl: (String, Map<String, Any>) -> Unit,
    onUnlockRequest: () -> Unit,
) {
    val locked = state["locked"] == true
    ControlCard("Door lock") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { onControl("lock", emptyMap()) },
                enabled = enabled && !locked,
                modifier = Modifier.weight(1f).testTag("btn_lock"),
            ) { Text("Lock") }
            OutlinedButton(
                onClick = onUnlockRequest,
                enabled = enabled && locked,
                modifier = Modifier.weight(1f).testTag("btn_unlock"),
            ) { Text("Unlock") }
        }
        Text("Battery ${(state["battery_percent"] as? Number)?.toInt() ?: "—"}%")
    }
}

@Composable
private fun ThermostatControls(
    state: Map<String, Any>,
    enabled: Boolean,
    onControl: (String, Map<String, Any>) -> Unit,
) {
    val target = (state["target_c"] as? Number)?.toInt() ?: 23
    ControlCard("Climate") {
        Text("Target temperature: $target°C")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { onControl("set_target_temperature", mapOf("target_c" to target - 1)) },
                enabled = enabled && target > 10,
                modifier = Modifier.weight(1f).testTag("btn_thermostat_temp_down"),
            ) { Text("− 1°C") }
            Button(
                onClick = { onControl("set_target_temperature", mapOf("target_c" to target + 1)) },
                enabled = enabled && target < 32,
                modifier = Modifier.weight(1f).testTag("btn_thermostat_temp_up"),
            ) { Text("+ 1°C") }
        }
        OptionChips(
            values = listOf("auto", "heat", "cool", "off"),
            selected = state["mode"]?.toString() ?: "auto",
            enabled = enabled,
            tagPrefix = "chip_thermostat_mode",
        ) { onControl("set_mode", mapOf("mode" to it)) }
    }
}

@Composable
private fun BulbControls(
    device: Device,
    state: Map<String, Any>,
    enabled: Boolean,
    onControl: (String, Map<String, Any>) -> Unit,
) {
    PowerControls(state, enabled, onControl)
    var brightness by remember(device.device_id, state["brightness"]) {
        mutableFloatStateOf((state["brightness"] as? Number)?.toFloat() ?: 50f)
    }
    var colorTemperature by remember(device.device_id, state["color_temperature"]) {
        mutableFloatStateOf((state["color_temperature"] as? Number)?.toFloat() ?: 4000f)
    }
    ControlCard("Light appearance") {
        Text("Brightness: ${brightness.roundToInt()}%")
        Slider(
            value = brightness,
            onValueChange = { brightness = it },
            onValueChangeFinished = { onControl("set_brightness", mapOf("brightness" to brightness.roundToInt())) },
            valueRange = 0f..100f,
            enabled = enabled,
            modifier = Modifier.testTag("slider_brightness"),
        )
        Text("Color temperature: ${colorTemperature.roundToInt()}K")
        Slider(
            value = colorTemperature,
            onValueChange = { colorTemperature = it },
            onValueChangeFinished = {
                onControl("set_color_temperature", mapOf("color_temperature" to colorTemperature.roundToInt()))
            },
            valueRange = 2700f..6500f,
            enabled = enabled,
            modifier = Modifier.testTag("slider_color_temperature"),
        )
    }
}

@Composable
private fun AirConditionerControls(
    state: Map<String, Any>,
    enabled: Boolean,
    onControl: (String, Map<String, Any>) -> Unit,
) {
    PowerControls(state, enabled, onControl)
    val temperature = (state["temperature"] as? Number)?.toInt() ?: 24
    ControlCard("Air conditioning") {
        Text("Temperature: $temperature°C")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { onControl("set_temperature", mapOf("temperature" to temperature - 1)) },
                enabled = enabled && temperature > 16,
                modifier = Modifier.weight(1f).testTag("btn_ac_temp_down"),
            ) { Text("Temp −") }
            Button(
                onClick = { onControl("set_temperature", mapOf("temperature" to temperature + 1)) },
                enabled = enabled && temperature < 30,
                modifier = Modifier.weight(1f).testTag("btn_ac_temp_up"),
            ) { Text("Temp +") }
        }
        Text("Mode")
        OptionChips(
            listOf("cool", "heat", "dry", "fan", "auto"),
            state["mode"]?.toString() ?: "auto",
            enabled,
            "chip_ac_mode",
        ) { onControl("set_mode", mapOf("mode" to it)) }
        Text("Fan speed")
        OptionChips(
            listOf("low", "medium", "high", "auto"),
            state["fan_speed"]?.toString() ?: "auto",
            enabled,
            "chip_fan_speed",
        ) { onControl("set_fan_speed", mapOf("fan_speed" to it)) }
        Text("Swing")
        OptionChips(
            listOf("off", "vertical", "horizontal", "both"),
            state["swing"]?.toString() ?: "off",
            enabled,
            "chip_swing",
        ) { onControl("set_swing", mapOf("swing" to it)) }
    }
}

@Composable
private fun WaterHeaterControls(
    state: Map<String, Any>,
    enabled: Boolean,
    onControl: (String, Map<String, Any>) -> Unit,
) {
    PowerControls(state, enabled, onControl)
    ControlCard("Water heating mode") {
        OptionChips(
            listOf("standard", "eco", "vacation", "boost"),
            state["mode"]?.toString() ?: "standard",
            enabled,
            "chip_water_heater_mode",
        ) { onControl("set_mode", mapOf("mode" to it)) }
    }
}

@Composable
private fun SensorDetails(state: Map<String, Any>) {
    ControlCard("Air quality readings") {
        Text("Air quality: ${state["air_quality"] ?: "unknown"}")
        Text("PM2.5: ${state["pm25_bucket"] ?: "unknown"}")
        Text("Recommended action: ${state["recommended_action"] ?: "none"}")
        Text("Last updated: ${state["last_updated"] ?: "unknown"}")
        Text("This sensor is read-only.", style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun CameraControls(
    device: Device,
    state: Map<String, Any>,
    enabled: Boolean,
    initialCameraEventId: String?,
    onControl: (String, Map<String, Any>) -> Unit,
) {
    val privacy = state["privacy"] == true
    val live = state["live"] == true && !privacy
    @Suppress("UNCHECKED_CAST")
    val events = (state["camera_events"] as? List<Map<String, Any>>).orEmpty()
    var selectedEventId by remember(device.device_id, initialCameraEventId) { mutableStateOf(initialCameraEventId) }
    val selected = events.firstOrNull { it["event_id"] == selectedEventId }
    if (selectedEventId?.isNotBlank() == true) {
        CameraCaptureDialog(selected, device.name ?: "Camera") { selectedEventId = null }
    }
    ControlCard("Camera") {
        Box(
            Modifier.fillMaxWidth().height(218.dp).clip(RoundedCornerShape(16.dp))
                .background(if (privacy) Color(0xFF202735) else Color(0xFFB5C8D0))
                .testTag("camera_live_preview"),
        ) {
            if (!privacy && events.isNotEmpty()) {
                CameraCaptureImage(com.dynamicworld.smarthome.domain.CameraCapturePolicy.latestVisibleMedia(state), Modifier.fillMaxSize())
            } else if (!privacy && !state.containsKey("camera_events")) {
                PorchCameraScene(
                    lastEvent = state["last_event"]?.toString(),
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Row(
                Modifier.align(Alignment.TopStart).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Icon(if (privacy) Icons.Default.Shield else Icons.Default.Videocam, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                Text(
                    if (privacy) "Privacy on" else if (state.containsKey("camera_events")) "Latest saved capture" else if (live) "● LIVE" else "Camera idle",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                )
            }
            if (!privacy) {
                Text(
                    "${device.room ?: "Home"} · ${if (state.containsKey("camera_events")) cameraCaptureTime(events.lastOrNull()?.get("captured_at")) else state["event_time"] ?: "Now"}",
                    color = Color.White,
                    modifier = Modifier.align(Alignment.BottomStart).padding(12.dp),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Privacy", fontWeight = FontWeight.SemiBold)
                Text("Stops new captures and live video; saved history remains available", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(
                checked = privacy,
                onCheckedChange = { onControl(if (it) "camera_privacy_on" else "camera_privacy_off", emptyMap()) },
                enabled = enabled,
                modifier = Modifier.testTag("switch_camera_privacy").semantics { contentDescription = "Camera privacy" },
            )
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Motion notifications", modifier = Modifier.weight(1f))
            Switch(
                checked = state["motion_notifications"] == true,
                onCheckedChange = { onControl(if (it) "camera_notifications_on" else "camera_notifications_off", emptyMap()) },
                enabled = enabled,
                modifier = Modifier.testTag("switch_camera_notifications").semantics { contentDescription = "Motion notifications" },
            )
        }
        if (!state.containsKey("camera_events")) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { onControl("camera_live_on", emptyMap()) },
                enabled = enabled && !privacy && !live,
                modifier = Modifier.weight(1f).testTag("btn_camera_live_on"),
            ) { Text("Start live") }
            OutlinedButton(
                onClick = { onControl("camera_live_off", emptyMap()) },
                enabled = enabled && live,
                modifier = Modifier.weight(1f).testTag("btn_camera_live_off"),
            ) { Text("Stop live") }
        }
    }
    ControlCard("Recent camera activity") {
        if (state.containsKey("camera_events")) {
            if (events.isEmpty()) Text("No saved captures")
            events.asReversed().forEach { event ->
                OutlinedButton(onClick = { selectedEventId = event["event_id"]?.toString() }, modifier = Modifier.fillMaxWidth()) {
                    Text("Motion · ${cameraCaptureTime(event["captured_at"])} · View capture")
                }
            }
            Text("Saved event stills · No continuous recording", style = MaterialTheme.typography.labelSmall)
        } else {
            CameraEventRow(state["last_event"]?.toString() ?: "No recent event", state["event_time"]?.toString() ?: "—", "Latest")
            state["previous_event"]?.toString()?.takeIf { it.isNotBlank() }?.let {
                CameraEventRow(it, state["previous_event_time"]?.toString() ?: "Earlier", "Earlier")
            }
            Text("Event summaries only · Video recordings aren't available.", style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun CameraEventRow(event: String, time: String, label: String) {
    Row(Modifier.fillMaxWidth().testTag("camera_event_${label.lowercase()}"), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(38.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Videocam, contentDescription = null, modifier = Modifier.size(19.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Column(Modifier.padding(start = 10.dp).weight(1f)) {
            Text(event.replaceFirstChar { it.uppercase() }, fontWeight = FontWeight.SemiBold)
            Text(time, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun MediaControls(
    device: Device,
    state: Map<String, Any>,
    enabled: Boolean,
    onControl: (String, Map<String, Any>) -> Unit,
) {
    val playing = state["playback"] == "playing"
    val volume = (state["volume"] as? Number)?.toInt() ?: 35
    val progress = ((state["progress_percent"] as? Number)?.toFloat() ?: 0f).coerceIn(0f, 100f)
    var draftVolume by remember(device.device_id, volume) { mutableFloatStateOf(volume.toFloat()) }
    ControlCard("Now playing") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(72.dp).background(Color(0xFFE6DDF7), RoundedCornerShape(18.dp)), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.VolumeUp, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(34.dp))
            }
            Column(Modifier.padding(start = 14.dp).weight(1f)) {
                Text(state["title"]?.toString() ?: "Nothing playing", style = MaterialTheme.typography.titleLarge, maxLines = 1)
                Text(state["artist"]?.toString() ?: "Choose media", color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                Text(state["output"]?.toString() ?: device.name.orEmpty(), style = MaterialTheme.typography.labelMedium)
            }
        }
        LinearProgressIndicator(progress = progress / 100f, modifier = Modifier.fillMaxWidth().testTag("media_progress"))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = { onControl(if (playing) "media_pause" else "media_play", emptyMap()) },
                enabled = enabled,
                modifier = Modifier.size(64.dp).testTag("btn_media_play_pause"),
            ) { Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, contentDescription = if (playing) "Pause" else "Play", modifier = Modifier.size(36.dp)) }
            IconButton(
                onClick = { onControl("media_next", emptyMap()) },
                enabled = enabled && state["next_title"] != null,
                modifier = Modifier.size(64.dp).testTag("btn_media_next"),
            ) { Icon(Icons.Default.SkipNext, contentDescription = "Next item", modifier = Modifier.size(32.dp)) }
        }
        Text("Volume ${draftVolume.roundToInt()}%")
        Slider(
            value = draftVolume,
            onValueChange = { draftVolume = it },
            onValueChangeFinished = { onControl("set_volume", mapOf("volume" to draftVolume.roundToInt())) },
            valueRange = 0f..100f,
            enabled = enabled,
            modifier = Modifier.testTag("slider_media_volume"),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(
                onClick = {
                    val target = (draftVolume.roundToInt() - 5).coerceAtLeast(0)
                    draftVolume = target.toFloat()
                    onControl("set_volume", mapOf("volume" to target))
                },
                enabled = enabled && draftVolume > 0f,
                modifier = Modifier.weight(1f).testTag("btn_media_volume_down"),
            ) { Text("− 5") }
            Button(
                onClick = {
                    val target = (draftVolume.roundToInt() + 5).coerceAtMost(100)
                    draftVolume = target.toFloat()
                    onControl("set_volume", mapOf("volume" to target))
                },
                enabled = enabled && draftVolume < 100f,
                modifier = Modifier.weight(1f).testTag("btn_media_volume_up"),
            ) { Text("+ 5") }
        }
    }
}

@Composable
private fun EnergyControls(
    device: Device,
    state: Map<String, Any>,
    enabled: Boolean,
    onControl: (String, Map<String, Any>) -> Unit,
) {
    val history = (state["history_kwh"] as? List<*>)?.mapNotNull { (it as? Number)?.toFloat() }.orEmpty()
    val budget = (state["budget_kwh"] as? Number)?.toInt() ?: 300
    var draftBudget by remember(device.device_id, budget) { mutableIntStateOf(budget) }
    ControlCard("Home energy") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
            Column {
                Text("Right now", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("${(state["power_w"] as? Number)?.toInt() ?: "—"} W", style = MaterialTheme.typography.headlineLarge)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("Today", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("${state["today_kwh"] ?: "—"} kWh", style = MaterialTheme.typography.titleLarge)
            }
        }
        EnergyBars(history, state["history_labels"] as? List<*>)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Yesterday ${state["yesterday_kwh"] ?: "—"} kWh")
            Text("Month ${state["month_kwh"] ?: "—"} kWh")
        }
        Text("Estimated cost ${state["currency"] ?: "$"}${state["month_cost"] ?: "—"}", color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    ControlCard("Monthly budget") {
        Text("$draftBudget kWh", style = MaterialTheme.typography.titleLarge)
        Slider(
            value = draftBudget.toFloat(),
            onValueChange = { draftBudget = it.roundToInt() },
            onValueChangeFinished = { onControl("set_energy_budget", mapOf("budget_kwh" to draftBudget)) },
            valueRange = 100f..600f,
            steps = 9,
            enabled = enabled,
            modifier = Modifier.testTag("slider_energy_budget"),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(
                onClick = {
                    val target = (draftBudget - 10).coerceAtLeast(100)
                    draftBudget = target
                    onControl("set_energy_budget", mapOf("budget_kwh" to target))
                },
                enabled = enabled && draftBudget > 100,
                modifier = Modifier.weight(1f).testTag("btn_energy_budget_down"),
            ) { Text("− 10 kWh") }
            Button(
                onClick = {
                    val target = (draftBudget + 10).coerceAtMost(600)
                    draftBudget = target
                    onControl("set_energy_budget", mapOf("budget_kwh" to target))
                },
                enabled = enabled && draftBudget < 600,
                modifier = Modifier.weight(1f).testTag("btn_energy_budget_up"),
            ) { Text("+ 10 kWh") }
        }
        Text("Used ${state["month_kwh"] ?: "—"} of ${(state["budget_kwh"] as? Number)?.toInt() ?: budget} kWh", style = MaterialTheme.typography.bodyMedium)
        Text("Readings update automatically. Changing the budget does not alter usage history.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun EnergyBars(values: List<Float>, labels: List<*>?) {
    val safeValues = values.takeLast(7).ifEmpty { listOf(0f) }
    val max = safeValues.maxOrNull()?.coerceAtLeast(0.1f) ?: 1f
    Row(
        Modifier.fillMaxWidth().height(128.dp).testTag("energy_week_chart"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        safeValues.forEachIndexed { index, value ->
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier.fillMaxWidth().height((24 + 72 * (value / max)).dp)
                        .clip(RoundedCornerShape(topStart = 7.dp, topEnd = 7.dp))
                        .background(if (index == safeValues.lastIndex) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.primaryContainer),
                )
                Text(labels?.getOrNull(index)?.toString() ?: "${index + 1}", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun ReadOnlyUnsupportedDevice(type: String, state: Map<String, Any>) {
    ControlCard("Device state") {
        Text("No direct controls are defined for ${type.replace('_', ' ')}.")
        state.entries.sortedBy { it.key }.forEach { (key, value) ->
            Text("${key.replace('_', ' ')}: $value")
        }
    }
}

@Composable
private fun ControlCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun OptionChips(
    values: List<String>,
    selected: String,
    enabled: Boolean,
    tagPrefix: String,
    onSelect: (String) -> Unit,
) {
    LazyRow(
        contentPadding = PaddingValues(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(values) { value ->
            FilterChip(
                selected = selected == value,
                onClick = { onSelect(value) },
                enabled = enabled,
                label = { Text(value.replaceFirstChar { it.uppercase() }) },
                modifier = Modifier.testTag("${tagPrefix}_$value"),
            )
        }
    }
}
