package com.dynamicworld.smarthome.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DevicesOther
import androidx.compose.material3.Button
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dynamicworld.designsystem.WorldAppHeader
import com.dynamicworld.designsystem.WorldNoticeCard
import com.dynamicworld.designsystem.WorldSectionHeader
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard
import com.dynamicworld.smarthome.database.entities.Device

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun DeviceSetupScreen(
    viewModel: SmartHomeViewModel,
    deviceHandle: String,
    onNavigateBack: () -> Unit,
    onDeviceSaved: () -> Unit,
) {
    val formState by viewModel.setupFormState.collectAsState()
    val pairingStatus by viewModel.pairingStatus.collectAsState()
    val addedDevices by viewModel.addedDevices.collectAsState()
    var device by remember { mutableStateOf<Device?>(null) }
    var showAdvanced by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    var savedName by remember { mutableStateOf("") }
    var savedRoom by remember { mutableStateOf("") }

    LaunchedEffect(deviceHandle) {
        device = viewModel.resolveDeviceHandle(deviceHandle)
        device?.let { candidate ->
            if (formState.deviceName.isNullOrBlank()) {
                viewModel.updateSetupForm { copy(deviceName = candidate.name?.takeIf(String::isNotBlank) ?: candidate.type.defaultDeviceName()) }
            }
        }
    }

    if (saved) {
        DeviceSetupComplete(
            name = savedName,
            room = savedRoom,
            onDone = onDeviceSaved,
        )
        return
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).testTag("screen_device_setup"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("btn_setup_back")) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
            WorldAppHeader(
                eyebrow = "Nearby setup",
                title = "Add to your home",
                subtitle = "Pair first, then choose the identity and room that household members will see.",
                modifier = Modifier.weight(1f),
            )
        }
        val candidate = device
        if (candidate == null) {
            WorldNoticeCard(
                title = "Setup candidate unavailable",
                body = "This discovery handle expired or the episode changed. Return to Nearby setup and scan again.",
                tone = WorldStatusTone.WARNING,
            )
        } else {
            WorldSurfaceCard(Modifier.fillMaxWidth().testTag("setup_device_identity")) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Icon(Icons.Default.DevicesOther, contentDescription = null)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(candidate.name?.takeIf(String::isNotBlank) ?: candidate.type.defaultDeviceName(), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Text("${candidate.type.readableDeviceType()} · ${candidate.device_id}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("Dynamic World pairing candidate", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    WorldStatusPill(
                        if (pairingStatus == "paired" || pairingStatus == "saved") "Paired" else "Not paired",
                        if (pairingStatus == "paired" || pairingStatus == "saved") WorldStatusTone.SUCCESS else WorldStatusTone.NEUTRAL,
                    )
                }
            }
            WorldSurfaceCard(Modifier.fillMaxWidth().testTag("card_pairing_status")) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("1 · Pair device", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    when (pairingStatus) {
                        "pairing" -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.testTag("pairing_in_progress")) {
                            Text("…", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.primary)
                            Column {
                                Text("Establishing an encrypted local link", fontWeight = FontWeight.SemiBold)
                                Text("Keep the device nearby and powered on.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        "paired", "saved" -> WorldNoticeCard(
                            title = "Pairing complete",
                            body = "The setup candidate is ready for a household name and room assignment.",
                            tone = WorldStatusTone.SUCCESS,
                        )
                        "permission_required" -> WorldNoticeCard(
                            title = "Nearby permission changed",
                            body = "Return to Nearby setup and restore Android Bluetooth access before pairing.",
                            tone = WorldStatusTone.WARNING,
                        )
                        "failed" -> WorldNoticeCard(
                            title = "Pairing failed",
                            body = "The setup candidate is no longer available. Scan again and retry.",
                            tone = WorldStatusTone.WARNING,
                        )
                        else -> {
                            Text("Pairing does not add the device yet. You will review the final home assignment before saving.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Button(
                                onClick = { viewModel.startPairing(deviceHandle) },
                                modifier = Modifier.fillMaxWidth().testTag("btn_pair_device"),
                            ) { Text("Pair nearby device") }
                        }
                    }
                }
            }
            if (pairingStatus == "paired" || pairingStatus == "saved") {
                WorldSectionHeader("2 · Name and place")
                WorldSurfaceCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedTextField(
                                value = formState.deviceName.orEmpty(),
                                onValueChange = { value -> viewModel.updateSetupForm { copy(deviceName = value.take(48)) } },
                                label = { Text("Device name") },
                                supportingText = { Text("Shown to household members and agents") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("input_device_name"),
                            )
                            Text("Room", style = MaterialTheme.typography.labelLarge)
                            val rooms = (addedDevices.mapNotNull { it.room?.takeIf(String::isNotBlank) } + listOf("Living room", "Kitchen", "Bedroom", "Entryway"))
                                .distinct().take(6)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                rooms.forEach { room ->
                                    FilterChip(
                                        selected = formState.room == room,
                                        onClick = { viewModel.updateSetupForm { copy(room = room) } },
                                        label = { Text(room) },
                                        modifier = Modifier.testTag("chip_setup_room_${room.lowercase().replace(' ', '_')}"),
                                    )
                                }
                            }
                            OutlinedTextField(
                                value = formState.room.orEmpty(),
                                onValueChange = { value -> viewModel.updateSetupForm { copy(room = value.take(40)) } },
                                label = { Text("Room name") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("input_room"),
                            )
                    }
                }
                TextButton(onClick = { showAdvanced = !showAdvanced }, modifier = Modifier.fillMaxWidth().testTag("btn_advanced_device_setup")) {
                    Text(if (showAdvanced) "Hide optional setup fields" else "Show optional setup fields")
                }
                if (showAdvanced) {
                    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("advanced_device_setup")) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Optional setup", style = MaterialTheme.typography.titleMedium)
                                Text("Only provide details needed for this device. Optional fields are included in the setup audit.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                OutlinedTextField(
                                    value = formState.serialNumber.orEmpty(),
                                    onValueChange = { value -> viewModel.updateSetupForm { copy(serialNumber = value.take(64)) } },
                                    label = { Text("Serial number") },
                                    modifier = Modifier.fillMaxWidth().testTag("input_serial_number"),
                                )
                                if (candidate.type == "camera" || candidate.type == "router") {
                                    OutlinedTextField(
                                        value = formState.wifiSsid.orEmpty(),
                                        onValueChange = { value -> viewModel.updateSetupForm { copy(wifiSsid = value.take(64)) } },
                                        label = { Text("Wi-Fi network") },
                                        modifier = Modifier.fillMaxWidth().testTag("input_wifi_ssid"),
                                    )
                                }
                        }
                    }
                }
                WorldSectionHeader("3 · Review")
                WorldSurfaceCard(Modifier.fillMaxWidth().testTag("device_setup_review")) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SetupReviewLine("Device", formState.deviceName.orEmpty().ifBlank { "Required" })
                            Divider()
                            SetupReviewLine("Room", formState.room.orEmpty().ifBlank { "Required" })
                            Divider()
                            SetupReviewLine("Connection", "Paired nearby device")
                            Text("Saving adds one device to this home. Existing rooms, devices, and automations remain unchanged.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Button(
                                onClick = {
                                    val committedName = formState.deviceName.orEmpty()
                                    val committedRoom = formState.room.orEmpty()
                                    saving = true
                                    viewModel.saveDevice(deviceHandle) { success ->
                                        saving = false
                                        if (success) {
                                            savedName = committedName
                                            savedRoom = committedRoom
                                        }
                                        saved = success
                                    }
                                },
                                enabled = !saving && !formState.deviceName.isNullOrBlank() && !formState.room.isNullOrBlank(),
                                modifier = Modifier.fillMaxWidth().testTag("btn_save_device"),
                            ) {
                                if (saving) {
                                    Text("Saving…", color = MaterialTheme.colorScheme.onPrimary)
                                } else {
                                    Text("Add device to home")
                                }
                            }
                    }
                }
            }
        }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun DeviceSetupComplete(name: String, room: String, onDone: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().testTag("screen_device_setup_complete"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(Icons.Default.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(16.dp))
        Text("Device added", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text("$name is now in $room", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(24.dp))
        Button(onClick = onDone, modifier = Modifier.fillMaxWidth(0.72f).testTag("btn_finish_device_setup")) {
            Text("Done")
        }
    }
}

@Composable
private fun SetupReviewLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontWeight = FontWeight.SemiBold)
    }
}

private fun String.defaultDeviceName(): String = when (this) {
    "bulb" -> "New light"
    "plug" -> "New smart plug"
    "lock" -> "New lock"
    "camera" -> "New camera"
    "router" -> "New router"
    else -> "New ${readableDeviceType().lowercase()}"
}

private fun String.readableDeviceType(): String = replace('_', ' ').replaceFirstChar { it.uppercase() }
