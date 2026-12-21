package com.dynamicworld.fooddelivery.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dynamicworld.fooddelivery.data.FoodAddressStore
import com.dynamicworld.designsystem.WorldAppHeader
import com.dynamicworld.designsystem.WorldEmptyState
import com.dynamicworld.designsystem.WorldNoticeCard
import com.dynamicworld.designsystem.WorldSectionHeader
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard
@Composable
fun FoodAddressPickerScreen(
    viewModel: FoodDeliveryViewModel,
    onRequestLocationPermission: () -> Unit,
    onBack: () -> Unit,
    onSelected: () -> Unit,
) {
    DisposableEffect(viewModel) { onDispose { viewModel.cancelAddressLookup() } }
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsState()
    val systemState by viewModel.systemState.collectAsState()
    val store = remember(context) { FoodAddressStore(context) }
    var saved by remember { mutableStateOf(store.list()) }
    var showAdd by remember { mutableStateOf(false) }
    var validationError by remember { mutableStateOf("") }
    val recent = uiState.orders.map { it.delivery_address.trim() }.filter { it.isNotBlank() }.distinct()
        .filterNot { candidate -> saved.any { it.address.equals(candidate, true) } }.take(3)
    val selectAddress: (String) -> Unit = { address ->
        viewModel.updateCheckoutDeliveryAddress(address)
        store.select(address)
        onSelected()
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("screen_food_address_picker"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.testTag("btn_food_address_back")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
                WorldAppHeader(
                    eyebrow = "Delivery location",
                    title = "Choose an address",
                    subtitle = "Saved on this phone.",
                    modifier = Modifier.weight(1f),
                )
            }
        }
        item {
            WorldSurfaceCard(
                Modifier.fillMaxWidth().clickable {
                    if (systemState.locationPermission.granted && systemState.locationAvailable) {
                        viewModel.useCurrentLocationForCheckout { address ->
                            store.select(address)
                            onSelected()
                        }
                    } else if (!systemState.locationPermission.granted) {
                        onRequestLocationPermission()
                    } else {
                        viewModel.useCurrentLocationForCheckout()
                    }
                }.testTag("address_current_location"),
            ) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.LocationOn, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text("Current location", fontWeight = FontWeight.Bold)
                        Text(
                            when {
                                !systemState.locationEnabled -> "Location is turned off"
                                !systemState.locationPermission.granted -> "Android permission required"
                                !systemState.locationAvailable -> "Waiting for a location fix"
                                else -> viewModel.currentLocationLabel() + " · tap to look up address"
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (uiState.addressLookupMessage.isNotBlank()) {
            item { Text(uiState.addressLookupMessage, modifier = Modifier.testTag("address_lookup_message")) }
        }
        item { WorldSectionHeader("Saved") }
        if (saved.isEmpty()) {
            item {
                WorldEmptyState(
                    symbol = "+",
                    title = "No saved addresses",
                    body = "Add a named address for repeat checkout.",
                    actionLabel = "Add address",
                    onAction = { showAdd = true },
                    modifier = Modifier.testTag("empty_saved_addresses"),
                )
            }
        } else {
            items(saved, key = { it.id }) { item ->
                WorldSurfaceCard(
                    Modifier.fillMaxWidth().clickable { selectAddress(item.address) }.testTag("saved_address_${item.id}"),
                ) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(item.label, style = MaterialTheme.typography.titleMedium)
                            Text(item.address, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (item.notes.isNotBlank()) Text(item.notes, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(
                            onClick = {
                                store.delete(item.id)
                                saved = store.list()
                            },
                            modifier = Modifier.testTag("btn_delete_saved_address_${item.id}"),
                        ) { Icon(Icons.Default.Delete, contentDescription = "Delete ${item.label}") }
                    }
                }
            }
        }
        item {
            OutlinedButton(
                onClick = { showAdd = true },
                modifier = Modifier.fillMaxWidth().testTag("btn_add_saved_address"),
            ) {
                Icon(Icons.Default.Add, contentDescription = null)
                Text("Add saved address", modifier = Modifier.padding(start = 8.dp))
            }
        }
        if (recent.isNotEmpty()) {
            item { WorldSectionHeader("Recent orders") }
            items(recent) { address ->
                WorldSurfaceCard(
                    Modifier.fillMaxWidth().clickable { selectAddress(address) }.testTag("recent_address_${address.hashCode().toUInt()}"),
                ) {
                    Text(address, modifier = Modifier.padding(16.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (store.lastSelected().isNotBlank()) {
            item {
                WorldNoticeCard(
                    title = "Last used",
                    body = store.lastSelected(),
                    tone = WorldStatusTone.NEUTRAL,
                    modifier = Modifier.fillMaxWidth().testTag("address_last_selected"),
                )
            }
        }
    }

    if (showAdd) {
        var label by remember { mutableStateOf("") }
        var address by remember { mutableStateOf("") }
        var notes by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAdd = false; validationError = "" },
            modifier = Modifier.testTag("dialog_add_saved_address"),
            title = { Text("Add saved address") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(label = { Text("Label") }, value = label, onValueChange = { label = it; validationError = "" }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("input_saved_address_label"))
                    OutlinedTextField(label = { Text("Street address") }, value = address, onValueChange = { address = it; validationError = "" }, minLines = 2, modifier = Modifier.fillMaxWidth().testTag("input_saved_address_value"))
                    OutlinedTextField(label = { Text("Drop-off notes (optional)") }, value = notes, onValueChange = { notes = it }, modifier = Modifier.fillMaxWidth().testTag("input_saved_address_notes"))
                    if (validationError.isNotBlank()) Text(validationError, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("saved_address_validation_error"))
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        validationError = when {
                            label.trim().length < 2 -> "Add a recognizable label."
                            address.trim().length < 5 -> "Enter a complete delivery address."
                            else -> ""
                        }
                        if (validationError.isBlank()) {
                            store.save(label, address, notes)
                            saved = store.list()
                            showAdd = false
                        }
                    },
                    modifier = Modifier.testTag("btn_save_new_address"),
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showAdd = false; validationError = "" }) { Text("Cancel") } },
        )
    }
}
