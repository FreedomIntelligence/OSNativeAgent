package com.dynamicworld.smarthome.ui

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.DevicesOther
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.dynamicworld.designsystem.WorldAppHeader
import com.dynamicworld.designsystem.WorldNoticeCard
import com.dynamicworld.designsystem.WorldSectionHeader
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard
import com.dynamicworld.smarthome.database.entities.Device

@Composable
fun DeviceDiscoveryScreen(
    viewModel: SmartHomeViewModel,
    onNavigateBack: () -> Unit,
    onNavigateToSetup: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val discoverableDevices by viewModel.discoverableDevices.collectAsState()
    val discoveryStatus by viewModel.discoveryStatus.collectAsState()
    var nearbyGranted by remember { mutableStateOf(context.hasNearbyPermission()) }
    val bluetoothManager = remember { context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager }
    val bluetoothReady = nearbyGranted && runCatching { bluetoothManager?.adapter?.isEnabled == true }.getOrDefault(false)
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        nearbyGranted = result.values.all { it } && context.hasNearbyPermission()
        viewModel.recordAndroidPermissionResult(nearbyGranted)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                nearbyGranted = context.hasNearbyPermission()
                viewModel.refreshAndroidPermission()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).testTag("screen_device_discovery"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("btn_discovery_back")) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
            WorldAppHeader(
                eyebrow = "Add device",
                title = "Nearby setup",
                subtitle = "Grant Android access, scan this episode's pairing catalog, then review before adding.",
                modifier = Modifier.weight(1f),
            )
        }
        WorldSurfaceCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Default.Bluetooth, contentDescription = null)
                    Column(Modifier.weight(1f)) {
                        Text("Android Nearby devices", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (nearbyGranted) "Bluetooth scan and connection access allowed" else "Required before SmartHome can begin discovery",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    WorldStatusPill(
                        if (nearbyGranted) "Allowed" else "Required",
                        if (nearbyGranted) WorldStatusTone.SUCCESS else WorldStatusTone.WARNING,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    WorldStatusPill(
                        if (bluetoothReady) "Bluetooth on" else "Bluetooth unavailable",
                        if (bluetoothReady) WorldStatusTone.SUCCESS else WorldStatusTone.WARNING,
                    )
                    WorldStatusPill(discoveryStatus.readableDiscoveryStatus(), discoveryStatus.discoveryTone())
                }
                Button(
                    onClick = {
                        if (!nearbyGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            viewModel.requestPermission()
                            permissionLauncher.launch(arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT))
                        } else {
                            viewModel.startDiscovery(bluetoothReady)
                        }
                    },
                    enabled = discoveryStatus != "scanning",
                    modifier = Modifier.fillMaxWidth().testTag("btn_scan_nearby"),
                ) {
                    Text(
                        when {
                            discoveryStatus == "scanning" -> "Scanning…"
                            !nearbyGranted -> "Allow Nearby devices"
                            else -> "Scan for devices"
                        }
                    )
                }
                if (!nearbyGranted) {
                    OutlinedButton(
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                        },
                        modifier = Modifier.fillMaxWidth().testTag("btn_discovery_app_settings"),
                    ) { Text("Open Android app settings") }
                }
                if (nearbyGranted && !bluetoothReady) {
                    OutlinedButton(
                        onClick = { context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
                        modifier = Modifier.fillMaxWidth().testTag("btn_discovery_bluetooth_settings"),
                    ) { Text("Open Bluetooth settings") }
                }
            }
        }
        when (discoveryStatus) {
            "idle", "permission_required" -> WorldNoticeCard(
                title = "Nothing is added automatically",
                body = "Scanning only reveals setup candidates. You still choose a device, pair it, name it, select a room, and confirm the final add.",
                tone = WorldStatusTone.INFO,
            )
            "scanning" -> WorldSurfaceCard(Modifier.fillMaxWidth().testTag("discovery_scanning")) {
                Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text("…", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.primary)
                    Column {
                        Text("Looking for nearby devices", style = MaterialTheme.typography.titleMedium)
                        Text("Checking the current Dynamic World pairing catalog", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            "bluetooth_off" -> WorldNoticeCard(
                title = "Bluetooth is off",
                body = "Android granted access, but the Bluetooth radio is unavailable. Turn it on before scanning again.",
                tone = WorldStatusTone.WARNING,
            )
            "empty" -> WorldNoticeCard(
                title = "No setup candidates found",
                body = "No discoverable devices are present in this episode. Existing home devices were not changed.",
                tone = WorldStatusTone.NEUTRAL,
            )
        }
        if (discoveryStatus == "found") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                WorldSectionHeader("Available in this episode")
                Text(
                    "Fictional devices exposed by the Dynamic World state after a real Android permission check.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            discoverableDevices.forEachIndexed { index, device ->
                NearbyDeviceCard(
                    device = device,
                    index = index + 1,
                    onClick = {
                        val handle = "nearby_device_${index + 1}"
                        viewModel.selectDeviceForSetup(handle)
                        onNavigateToSetup(handle)
                    },
                )
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun NearbyDeviceCard(device: Device, index: Int, onClick: () -> Unit) {
    WorldSurfaceCard(
        Modifier.fillMaxWidth().testTag("device_row_nearby_$index").clickable(onClick = onClick),
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(Icons.Default.DevicesOther, contentDescription = null)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(device.name?.takeIf { it.isNotBlank() } ?: "Nearby ${device.type.readableDeviceType()}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("${device.type.readableDeviceType()} · Bluetooth LE", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Setup id ${device.device_id}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            WorldStatusPill("Ready", WorldStatusTone.SUCCESS)
        }
    }
}

private fun Context.hasNearbyPermission(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
    return ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
        ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
}

private fun String.readableDiscoveryStatus(): String = when (this) {
    "scanning" -> "Scanning"
    "found" -> "Devices found"
    "empty" -> "No devices"
    "bluetooth_off" -> "Bluetooth off"
    "permission_required" -> "Permission required"
    else -> "Ready"
}

private fun String.discoveryTone(): WorldStatusTone = when (this) {
    "found" -> WorldStatusTone.SUCCESS
    "bluetooth_off", "permission_required" -> WorldStatusTone.WARNING
    "scanning" -> WorldStatusTone.INFO
    else -> WorldStatusTone.NEUTRAL
}

private fun String.readableDeviceType(): String = replace('_', ' ').replaceFirstChar { it.uppercase() }
