package com.dynamicworld.fooddelivery.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Place
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.dynamicworld.designsystem.WorldAppHeader
import com.dynamicworld.designsystem.WorldSectionHeader
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard

private val FoodPreferences = listOf("Vegetarian", "Vegan", "Gluten-free", "No peanuts")

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun FoodAccountScreen(
    viewModel: FoodDeliveryViewModel,
    onBack: () -> Unit,
    onBrowse: () -> Unit,
    onOrders: () -> Unit,
    onManageAddresses: () -> Unit,
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsState()
    val systemState by viewModel.systemState.collectAsState()
    val preferences = remember { context.getSharedPreferences("food_profile", 0) }
    var selectedPreferences by remember {
        mutableStateOf(FoodPreferences.filter { preferences.getBoolean(it, false) }.toSet())
    }
    var promotionUpdates by remember { mutableStateOf(preferences.getBoolean("promotion_updates", true)) }
    val recentOrder = state.orders.maxByOrNull { it.created_at }
    val restaurantById = state.restaurantDirectory.associateBy { it.restaurant_id }
    val favoriteCuisine = state.orders.groupingBy { restaurantById[it.restaurant_id]?.cuisine_type ?: "Other" }
        .eachCount().maxByOrNull { it.value }?.key
    val notificationsGranted = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("screen_food_account"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth()) {
                IconButton(onClick = onBack, modifier = Modifier.testTag("btn_food_account_back")) {
                    Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                }
                WorldAppHeader(
                    eyebrow = "Delivery profile",
                    title = "Your food account",
                    subtitle = "Preferences, delivery context, and order history in one place.",
                    modifier = Modifier.weight(1f),
                )
            }
        }
        item {
            WorldSurfaceCard(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                    FoodMetric("Orders", state.orders.size.toString())
                    FoodMetric("Top cuisine", favoriteCuisine ?: "—")
                    FoodMetric("Active", state.orders.count { it.status !in setOf("delivered", "cancelled") }.toString())
                }
            }
        }
        item { WorldSectionHeader("Dietary preferences") }
        item {
            WorldSurfaceCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Saved dietary notes", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "These choices persist on this device. Menu items are not automatically certified; review item details before ordering.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FoodPreferences.chunked(2).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { label ->
                                FilterChip(
                                    selected = label in selectedPreferences,
                                    onClick = {
                                        selectedPreferences = if (label in selectedPreferences) selectedPreferences - label else selectedPreferences + label
                                        preferences.edit().putBoolean(label, label in selectedPreferences).apply()
                                    },
                                    label = { Text(label) },
                                    modifier = Modifier.testTag("pref_${label.lowercase().replace('-', '_').replace(' ', '_')}")
                                )
                            }
                        }
                    }
                }
            }
        }
        item { WorldSectionHeader("Delivery details") }
        item {
            WorldSurfaceCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Default.Place, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Column {
                            Text("Last delivery address", style = MaterialTheme.typography.labelLarge)
                            Text(
                                recentOrder?.delivery_address?.ifBlank { "No address saved in an order" } ?: "No completed checkout yet",
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    WorldStatusPill(
                        if (systemState.locationPermission.granted) "Location allowed" else "Location not allowed",
                        if (systemState.locationPermission.granted) WorldStatusTone.SUCCESS else WorldStatusTone.WARNING,
                    )
                }
            }
        }
        item {
            WorldSurfaceCard(Modifier.fillMaxWidth().testTag("food_saved_address_summary")) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Saved addresses", style = MaterialTheme.typography.titleMedium)
                        Text("Choose Home, work, recent, or current location at checkout.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    OutlinedButton(onClick = onManageAddresses, modifier = Modifier.testTag("btn_manage_food_addresses")) { Text("Manage") }
                }
            }
        }
        item { WorldSectionHeader("Promotions") }
        item {
            WorldSurfaceCard(Modifier.fillMaxWidth().testTag("food_promotion_controls")) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Restaurant and delivery offers", style = MaterialTheme.typography.titleMedium)
                        Text("Offer availability and eligibility are set by each restaurant.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(
                        checked = promotionUpdates,
                        onCheckedChange = {
                            promotionUpdates = it
                            preferences.edit().putBoolean("promotion_updates", it).apply()
                        },
                        modifier = Modifier.testTag("switch_food_promotions"),
                    )
                }
            }
        }
        item { WorldSectionHeader("App settings") }
        item {
            WorldSurfaceCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Default.Notifications, contentDescription = null)
                        Text("Order notifications", style = MaterialTheme.typography.titleMedium)
                        WorldStatusPill(if (notificationsGranted) "On" else "Off", if (notificationsGranted) WorldStatusTone.SUCCESS else WorldStatusTone.WARNING)
                    }
                    OutlinedButton(
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                        },
                        modifier = Modifier.fillMaxWidth().testTag("btn_food_notification_settings"),
                    ) { Text("Manage notifications") }
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = onBrowse, modifier = Modifier.weight(1f)) { Text("Browse") }
                OutlinedButton(onClick = onOrders, modifier = Modifier.weight(1f)) { Text("Orders") }
            }
        }
    }
}

@Composable
private fun FoodMetric(label: String, value: String) {
    Column(Modifier.padding(horizontal = 4.dp)) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
