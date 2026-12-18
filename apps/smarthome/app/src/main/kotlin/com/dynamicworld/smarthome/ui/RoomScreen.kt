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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dynamicworld.designsystem.WorldEmptyState
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone

@Composable
fun RoomScreen(
    viewModel: SmartHomeViewModel,
    roomName: String,
    onNavigateBack: () -> Unit,
    onNavigateToDetail: (String) -> Unit,
) {
    val devices by viewModel.addedDevices.collectAsState()
    val roomDevices = devices.filter { (it.room ?: "No room") == roomName }
    val online = roomDevices.count { it.status.equals("online", true) }
    Scaffold(
        modifier = Modifier.testTag("screen_room_${roomName.lowercase().replace(' ', '_')}"),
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
                    IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("btn_room_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                    Column(Modifier.weight(1f)) {
                        Text(roomName, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text("$online of ${roomDevices.size} devices online", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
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
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = Color(0xFFDCEEFF),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(62.dp).background(Color.White.copy(alpha = 0.8f), CircleShape), contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.Home, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(30.dp))
                        }
                        Column(Modifier.padding(start = 15.dp).weight(1f)) {
                            Text("$roomName overview", style = MaterialTheme.typography.headlineSmall)
                            Text(
                                if (online == roomDevices.size) "Everything looks good" else "Some devices need attention",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        WorldStatusPill(
                            if (online == roomDevices.size) "Ready" else "Review",
                            if (online == roomDevices.size) WorldStatusTone.SUCCESS else WorldStatusTone.WARNING,
                        )
                    }
                }
            }
            if (roomDevices.isEmpty()) {
                item {
                    WorldEmptyState(
                        title = "This room is empty",
                        body = "Move or add a device to see controls here.",
                        symbol = "⌂",
                    )
                }
            } else {
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Devices", style = MaterialTheme.typography.titleLarge)
                        Text("Live state", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                }
                roomDevices.chunked(2).forEach { pair ->
                    item(key = pair.joinToString("_") { it.device_id }) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            pair.forEach { device ->
                                DeviceCapabilityTile(
                                    device = device,
                                    onOpen = { onNavigateToDetail(device.device_id) },
                                    onControl = { action, params -> viewModel.controlDevice(device.device_id, action, params) },
                                    modifier = Modifier.weight(1f).testTag("room_device_${device.device_id}"),
                                )
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
                item {
                    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface) {
                        Row(Modifier.fillMaxWidth().padding(17.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Lightbulb, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Column(Modifier.padding(start = 12.dp)) {
                                Text("Room controls", style = MaterialTheme.typography.titleMedium)
                                Text("Open a device for safe, device-specific controls.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(20.dp)) }
        }
    }
}
