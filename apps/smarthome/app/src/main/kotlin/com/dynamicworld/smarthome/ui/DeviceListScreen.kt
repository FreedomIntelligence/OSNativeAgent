package com.dynamicworld.smarthome.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.ElectricBolt
import androidx.compose.material.icons.filled.Kitchen
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dynamicworld.designsystem.WorldAppHeader
import com.dynamicworld.designsystem.WorldEmptyState
import com.dynamicworld.designsystem.WorldNoticeCard
import com.dynamicworld.designsystem.WorldSectionHeader
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard
import com.dynamicworld.smarthome.database.entities.Device
import com.google.gson.Gson

@Composable
fun DeviceListScreen(
    viewModel: SmartHomeViewModel,
    onNavigateToDiscovery: () -> Unit,
    onNavigateToDetail: (String) -> Unit,
    onNavigateToRoom: (String) -> Unit,
    onNavigateToActivity: () -> Unit,
    onNavigateToAutomations: () -> Unit,
    onNavigateToHousehold: () -> Unit,
) {
    val addedDevices by viewModel.addedDevices.collectAsState()
    val homeProfile by viewModel.homeProfile.collectAsState()
    val attentionDevices = addedDevices.filter { it.needsAttention() }
    val onlineCount = addedDevices.count { it.status.equals("online", ignoreCase = true) }
    val rooms = addedDevices.groupBy { it.room?.takeIf(String::isNotBlank) ?: "No room" }.toSortedMap()
    val favorites = addedDevices.filter { it.favorite == 1 }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = true,
                    onClick = { },
                    icon = { Icon(Icons.Default.Home, contentDescription = "Home") },
                    label = { Text("Home") },
                    modifier = Modifier.testTag("nav_home"),
                )
                NavigationBarItem(
                    selected = false,
                    onClick = onNavigateToActivity,
                    icon = { Icon(Icons.Default.History, contentDescription = "Activity") },
                    label = { Text("Activity") },
                    modifier = Modifier.testTag("btn_open_activity"),
                )
                NavigationBarItem(
                    selected = false,
                    onClick = onNavigateToAutomations,
                    icon = { Icon(Icons.Default.AutoAwesome, contentDescription = "Automations") },
                    label = { Text("Automations") },
                    modifier = Modifier.testTag("btn_open_automations"),
                )
            }
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = onNavigateToDiscovery,
                modifier = Modifier.testTag("btn_add_device"),
            ) { Icon(Icons.Default.Add, contentDescription = "Add device") }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).testTag("screen_home_favorites"),
            contentPadding = PaddingValues(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                WorldAppHeader(
                    eyebrow = "Residence",
                    title = homeProfile?.name ?: "My Home",
                    subtitle = when {
                        addedDevices.isEmpty() -> "Your private home hub is ready"
                        attentionDevices.isNotEmpty() -> "${attentionDevices.size} need attention · $onlineCount of ${addedDevices.size} online"
                        else -> "Everything looks good · $onlineCount of ${addedDevices.size} online"
                    },
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = onNavigateToHousehold,
                                modifier = Modifier.testTag("btn_household_settings"),
                            ) { Icon(Icons.Default.Settings, contentDescription = "Home settings") }
                            Box(
                                modifier = Modifier.size(46.dp).clip(RoundedCornerShape(15.dp))
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center,
                            ) { Icon(Icons.Default.Home, contentDescription = null, tint = MaterialTheme.colorScheme.primary) }
                        }
                    },
                )
            }
            if (addedDevices.isEmpty()) {
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        WorldEmptyState(
                            symbol = "⌁",
                            title = "No devices connected",
                            body = "Discover a nearby device to build this home's rooms, controls, and live safety state.",
                            actionLabel = "Discover devices",
                            onAction = onNavigateToDiscovery,
                        )
                    }
                }
            } else {
                if (attentionDevices.isNotEmpty()) {
                    val first = attentionDevices.first()
                    item {
                        WorldNoticeCard(
                            title = "${first.name ?: "A device"} needs attention",
                            body = if (attentionDevices.size == 1) {
                                deviceAttentionSummary(first)
                            } else {
                                "${deviceAttentionSummary(first)} · ${attentionDevices.size - 1} more in this home."
                            },
                            tone = WorldStatusTone.WARNING,
                            modifier = Modifier.clickable { onNavigateToDetail(first.device_id) }
                                .testTag("home_attention_${first.device_id}"),
                        )
                    }
                }

                item {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        WorldSectionHeader("Favorites")
                        Text("At-a-glance controls for this home", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (favorites.isEmpty()) {
                    item {
                        WorldSurfaceCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("Pin the controls you use most", fontWeight = FontWeight.SemiBold)
                                Text(
                                    "Open a device and add it to Favorites. Rooms below still contain every connected device.",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                } else {
                    favorites.filter { it.type == "camera" }.forEach { device ->
                        item(key = "favorite_camera_${device.device_id}") {
                            DeviceCapabilityTile(
                                device = device,
                                onOpen = { onNavigateToDetail(device.device_id) },
                                onControl = { action, params -> viewModel.controlDevice(device.device_id, action, params) },
                                modifier = Modifier.fillMaxWidth().testTag("device_${device.device_id}"),
                            )
                        }
                    }
                    favorites.filterNot { it.type == "camera" }.chunked(2).forEach { pair ->
                        item(key = "favorites_${pair.joinToString("_") { it.device_id }}") {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                pair.forEach { device ->
                                    DeviceCapabilityTile(
                                        device = device,
                                        onOpen = { onNavigateToDetail(device.device_id) },
                                        onControl = { action, params -> viewModel.controlDevice(device.device_id, action, params) },
                                        modifier = Modifier.weight(1f).testTag("device_${device.device_id}"),
                                    )
                                }
                                if (pair.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }

                item {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        WorldSectionHeader("Rooms")
                        Text("All connected devices by space", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                }
                rooms.entries.chunked(2).forEach { pair ->
                    item(key = "rooms_${pair.joinToString("_") { it.key }}") {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            pair.forEach { (room, devices) ->
                                RoomTile(
                                    room = room,
                                    devices = devices,
                                    onClick = { onNavigateToRoom(room) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

/** Compact capability-aware tile shared by Home favorites and room canvases. */
@Composable
fun DeviceCapabilityTile(
    device: Device,
    onOpen: () -> Unit,
    onControl: (String, Map<String, Any>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val state = device.stateMap()
    val online = device.status.equals("online", true)
    val binary = device.binaryControl(state)
    val deviceSummary = buildString {
        append(device.name ?: "Unnamed device")
        append(" in ")
        append(device.room ?: "No room")
        append(if (online) ", online" else ", offline")
        append("; ")
        append(devicePrimaryState(device, state))
        binary?.let {
            append(if (it.checked) "; control on" else "; control off")
            if (!online) append("; controls unavailable while offline")
        }
    }
    WorldSurfaceCard(
        modifier.semantics { contentDescription = deviceSummary }.heightIn(min = 150.dp),
        onClick = onOpen,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (device.type == "camera") {
                CameraFavoritePreview(device, state)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(39.dp).background(deviceTileColor(device.type), RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(deviceIcon(device.type), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                }
                Spacer(Modifier.weight(1f))
                if (binary != null) {
                    Switch(
                        checked = binary.checked,
                        onCheckedChange = { if (online) onControl(if (it) binary.onAction else binary.offAction, emptyMap()) },
                        enabled = online,
                        modifier = Modifier.testTag("quick_${device.device_id}"),
                    )
                } else {
                    WorldStatusPill(
                        if (online) "Online" else "Offline",
                        if (online) WorldStatusTone.SUCCESS else WorldStatusTone.WARNING,
                    )
                }
            }
            Text(
                device.name ?: "Unnamed device",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                devicePrimaryState(device, state),
                style = if (device.type in setOf("thermostat", "air_quality_sensor")) MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodyMedium,
                color = if (device.needsAttention()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                device.room ?: "No room",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            if (state["last_actor"] != null && state["power"] == "off" && state["safety_alert"] == false) {
                Text(
                    "Resolved by ${state["last_actor"]} · No action needed",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF276221),
                    maxLines = 2,
                    modifier = Modifier.testTag("device_resolution_${device.device_id}"),
                )
            }
        }
    }
}

@Composable
private fun CameraFavoritePreview(device: Device, state: Map<String, Any>) {
    val privacy = state["privacy"] == true
    val media = com.dynamicworld.smarthome.domain.CameraCapturePolicy.latestVisibleMedia(state)
    Box(
        Modifier.fillMaxWidth().height(118.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (privacy) Color(0xFF242B38) else Color(0xFFB9CBD2))
            .testTag("camera_tile_preview_${device.device_id}"),
    ) {
        if (media != null) {
            CameraCaptureImage(media, Modifier.fillMaxSize())
        } else if (!privacy && !state.containsKey("camera_events")) {
            PorchCameraScene(
                lastEvent = state["last_event"]?.toString(),
                modifier = Modifier.fillMaxSize(),
            )
        }
        Text(
            if (privacy) "Privacy on" else if (state.containsKey("camera_events")) {
                if (media == null) "No saved captures" else "Latest saved capture"
            } else if (state["live"] == true) "● LIVE" else "Camera idle",
            modifier = Modifier.align(Alignment.TopStart).padding(10.dp),
            color = Color.White,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
        )
        if (!privacy && !state.containsKey("camera_events") && state["last_event"] != null) {
            Text(
                "${state["last_event"]} · ${state["event_time"] ?: "recently"}",
                modifier = Modifier.align(Alignment.BottomStart).padding(10.dp),
                color = Color.White,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@Composable
private fun RoomTile(room: String, devices: List<Device>, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val online = devices.count { it.status.equals("online", true) }
    val attention = devices.count { it.needsAttention() }
    val sensor = devices.firstOrNull { it.type == "air_quality_sensor" }?.stateMap()
    WorldSurfaceCard(
        modifier = modifier.testTag("room_${room.lowercase().replace(' ', '_')}"),
        onClick = onClick,
    ) {
        Column(Modifier.fillMaxWidth().padding(15.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Home, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.weight(1f))
                Text("$online/${devices.size}", style = MaterialTheme.typography.labelLarge)
            }
            Text(room, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                when {
                    attention > 0 -> "$attention need attention"
                    sensor != null -> "Air ${sensor["air_quality"] ?: "unknown"} · PM2.5 ${sensor["pm25_bucket"] ?: "—"}"
                    else -> "${devices.size} device${if (devices.size == 1) "" else "s"} · All good"
                },
                color = if (attention > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
            )
        }
    }
}

private data class BinaryControl(val checked: Boolean, val onAction: String, val offAction: String)

private fun Device.binaryControl(state: Map<String, Any>): BinaryControl? = when (type) {
    "lock" -> BinaryControl(state["locked"] == true, "lock", "unlock")
    "oven", "plug", "heater", "bulb", "light", "air_conditioner", "water_heater" ->
        BinaryControl(state["power"] == "on", "power_on", "power_off")
    else -> null
}

fun Device.stateMap(): Map<String, Any> = runCatching {
    @Suppress("UNCHECKED_CAST")
    Gson().fromJson(state ?: "{}", Map::class.java) as Map<String, Any>
}.getOrDefault(emptyMap())

fun Device.needsAttention(): Boolean {
    val values = stateMap()
    val battery = (values["battery_percent"] as? Number)?.toInt()
    val activeHandoff = values["handoff_due"] == true && values["power"] == "on"
    return !status.equals("online", ignoreCase = true) ||
        values["safety_alert"] == true || values["attention_required"] == true ||
        activeHandoff || (battery != null && battery <= 15)
}

private fun deviceAttentionSummary(device: Device): String {
    val state = device.stateMap()
    return when {
        device.status.equals("offline", true) -> "${device.room ?: "Unknown room"} · Device is offline"
        state["safety_alert"] == true -> "${device.room ?: "Unknown room"} · Safety alert is active"
        state["handoff_due"] == true -> "${device.room ?: "Unknown room"} · A household handoff is due"
        (state["battery_percent"] as? Number)?.toInt()?.let { it <= 15 } == true -> "${device.room ?: "Unknown room"} · Battery is low"
        else -> "${device.room ?: "Unknown room"} · Review current state"
    }
}

private fun devicePrimaryState(device: Device, state: Map<String, Any>): String = when (device.type) {
    "lock" -> if (state["locked"] == true) "Locked · ${(state["battery_percent"] as? Number)?.toInt() ?: "—"}%" else "Unlocked"
    "oven" -> "Power ${state["power"] ?: "unknown"} · ${(state["temperature_c"] as? Number)?.toInt() ?: "—"}°C"
    "thermostat" -> "${(state["target_c"] as? Number)?.toInt() ?: "—"}°C · ${state["mode"] ?: "Auto"}"
    "bulb", "light" -> if (state["power"] == "on") "On · ${(state["brightness"] as? Number)?.toInt() ?: "—"}%" else "Off"
    "air_conditioner" -> "${if (state["power"] == "on") "On" else "Off"} · ${(state["temperature"] as? Number)?.toInt() ?: "—"}°C"
    "water_heater" -> "${if (state["power"] == "on") "On" else "Off"} · ${state["mode"] ?: "Standard"}"
    "air_quality_sensor" -> "${state["air_quality"]?.toString()?.replaceFirstChar { it.uppercase() } ?: "Unknown"} · PM2.5 ${state["pm25_bucket"] ?: "—"}"
    "camera" -> when {
        state["privacy"] == true -> "Privacy on"
        state.containsKey("camera_events") -> "${(state["camera_events"] as? List<*>)?.size ?: 0} saved captures"
        state["live"] == true -> "Live · ${state["last_event"] ?: "No recent event"}"
        else -> "Idle · ${state["last_event"] ?: "No recent event"}"
    }
    "speaker", "media_player", "display" ->
        "${state["playback"]?.toString()?.replaceFirstChar { it.uppercase() } ?: "Idle"} · ${state["title"] ?: "Nothing playing"}"
    "energy_monitor", "smart_meter" ->
        "${(state["power_w"] as? Number)?.toInt() ?: "—"} W · ${state["today_kwh"] ?: "—"} kWh today"
    else -> state.entries.take(2).joinToString(" · ") { "${it.key.replace('_', ' ')} ${it.value}" }.ifBlank { "Ready" }
}

private fun deviceIcon(type: String): ImageVector = when (type) {
    "lock" -> Icons.Default.Lock
    "oven" -> Icons.Default.Kitchen
    "thermostat", "heater", "air_conditioner" -> Icons.Default.Thermostat
    "router" -> Icons.Default.Router
    "bulb", "light" -> Icons.Default.Lightbulb
    "camera" -> Icons.Default.Videocam
    "speaker", "media_player", "display" -> Icons.Default.Speaker
    "energy_monitor", "smart_meter" -> Icons.Default.ElectricBolt
    else -> Icons.Default.Sensors
}

private fun deviceTileColor(type: String): Color = when (type) {
    "lock" -> Color(0xFFE5E8F5)
    "oven" -> Color(0xFFFFE4C7)
    "thermostat", "heater", "air_conditioner" -> Color(0xFFDCEEFF)
    "bulb", "light" -> Color(0xFFFFF0B8)
    "camera" -> Color(0xFFD9E8EC)
    "speaker", "media_player", "display" -> Color(0xFFE9DEF8)
    "energy_monitor", "smart_meter" -> Color(0xFFDDF1D8)
    else -> Color(0xFFE1F0D2)
}
