package com.dynamicworld.smarthome.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.History
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.dp
import com.dynamicworld.designsystem.WorldEmptyState
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard
import com.dynamicworld.smarthome.database.entities.Action
import com.dynamicworld.smarthome.database.entities.Device
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActivityScreen(viewModel: SmartHomeViewModel, onNavigateBack: () -> Unit) {
    val actions by viewModel.actionHistory.collectAsState()
    val devices by viewModel.addedDevices.collectAsState()
    val deviceNames = devices.associateBy(Device::device_id)
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Activity") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("btn_back_activity")) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).testTag("activity_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text("Home activity", style = MaterialTheme.typography.headlineMedium)
                Text(
                    "Commands sent from this app appear here. Passive sensor updates stay with each device.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 5.dp),
                )
            }
            if (actions.isEmpty()) {
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("empty_activity")) {
                        WorldEmptyState(
                            symbol = "✓",
                            title = "No device actions yet",
                            body = "No one used this app to control a device in the current home session.",
                        )
                    }
                }
            } else {
                items(actions, key = { it.id }) { action ->
                    ActionRow(action, deviceNames[action.device_id]?.name ?: action.device_id)
                }
            }
        }
    }
}

@Composable
private fun ActionRow(action: Action, deviceName: String) {
    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("activity_${action.id}")) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.History, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(deviceName, style = MaterialTheme.typography.titleMedium)
                Text(
                    action.action_type.replace('_', ' ').replaceFirstChar { it.uppercase() },
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(DateFormat.getDateTimeInstance().format(Date(action.timestamp)), style = MaterialTheme.typography.bodySmall)
            }
            WorldStatusPill(
                if (action.success == 1) "Completed" else "Failed",
                if (action.success == 1) WorldStatusTone.SUCCESS else WorldStatusTone.CRITICAL,
            )
        }
    }
}
