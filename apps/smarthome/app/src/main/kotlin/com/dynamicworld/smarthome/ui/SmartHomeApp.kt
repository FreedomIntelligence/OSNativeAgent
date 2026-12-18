package com.dynamicworld.smarthome.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.dynamicworld.smarthome.database.SmartHomeDatabase
import com.dynamicworld.designsystem.WorldSurfaceCard
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme

/**
 * SmartHomeApp - main navigation container
 * Spec: doc/app_design_SMARTHOME.md § 6.1
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun SmartHomeApp(launchIntent: android.content.Intent? = null) {
    val context = LocalContext.current
    val application = context.applicationContext as android.app.Application
    val database = remember { SmartHomeDatabase.getDatabase(context) }
    val navController = rememberNavController()
    androidx.compose.runtime.LaunchedEffect(launchIntent) {
        val launchUri = launchIntent?.data
        if (launchUri?.scheme == "smarthome" && launchUri.host == "device") {
            launchUri.pathSegments.singleOrNull()?.let { id ->
                val event = launchUri.getQueryParameter("event").orEmpty()
                navController.navigate("device_detail/${android.net.Uri.encode(id)}?event=${android.net.Uri.encode(event)}") {
                    launchSingleTop = true
                }
            }
        }
    }

    val viewModel: SmartHomeViewModel = viewModel(
        factory = SmartHomeViewModelFactory(application, database)
    )

    val networkAvailable by viewModel.networkAvailable.collectAsState()

    Box(modifier = Modifier.fillMaxSize()) {
        NavHost(
            navController = navController,
            startDestination = "device_list",
            modifier = Modifier
                .padding(top = if (networkAvailable) 0.dp else 88.dp)
                .semantics { testTagsAsResourceId = true }
        ) {
            composable("device_list") {
                DeviceListScreen(
                    viewModel = viewModel,
                    onNavigateToDiscovery = { navController.navigate("device_discovery") },
                    onNavigateToDetail = { deviceId ->
                        navController.navigate("device_detail/$deviceId")
                    },
                    onNavigateToRoom = { room ->
                        navController.navigate("room/${android.net.Uri.encode(room)}")
                    },
                    onNavigateToActivity = { navController.navigate("activity") },
                    onNavigateToAutomations = { navController.navigate("automations") },
                    onNavigateToHousehold = { navController.navigate("household_settings") },
                )
            }

            composable("household_settings") {
                HouseholdSettingsScreen(
                    viewModel = viewModel,
                    onNavigateBack = { navController.popBackStack() },
                    onOpenActivity = { navController.navigate("activity") },
                )
            }

            composable("room/{roomName}") { backStackEntry ->
                val roomName = android.net.Uri.decode(backStackEntry.arguments?.getString("roomName").orEmpty())
                RoomScreen(
                    viewModel = viewModel,
                    roomName = roomName,
                    onNavigateBack = { navController.popBackStack() },
                    onNavigateToDetail = { deviceId -> navController.navigate("device_detail/$deviceId") },
                )
            }

            composable("activity") {
                ActivityScreen(viewModel = viewModel, onNavigateBack = { navController.popBackStack() })
            }

            composable("automations") {
                AutomationScreen(
                    viewModel = viewModel,
                    onNavigateBack = { navController.popBackStack() },
                    onOpenActivity = { navController.navigate("activity") },
                )
            }

            composable("device_discovery") {
                DeviceDiscoveryScreen(
                    viewModel = viewModel,
                    onNavigateBack = { navController.popBackStack() },
                    onNavigateToSetup = { deviceHandle ->
                        navController.navigate("device_setup/$deviceHandle")
                    },
                )
            }

            composable("device_setup/{deviceHandle}") { backStackEntry ->
                val deviceHandle = backStackEntry.arguments?.getString("deviceHandle") ?: ""
                DeviceSetupScreen(
                    viewModel = viewModel,
                    deviceHandle = deviceHandle,
                    onNavigateBack = { navController.popBackStack() },
                    onDeviceSaved = {
                        navController.popBackStack("device_list", inclusive = false)
                    }
                )
            }

            composable("device_detail/{deviceId}?event={event}", arguments = listOf(
                androidx.navigation.navArgument("event") { defaultValue = "" },
            )) { backStackEntry ->
                val deviceId = backStackEntry.arguments?.getString("deviceId") ?: ""
                DeviceDetailScreen(
                    viewModel = viewModel,
                    deviceId = deviceId,
                    initialCameraEventId = backStackEntry.arguments?.getString("event"),
                    onNavigateBack = { navController.popBackStack() }
                )
            }

        }

        // ── Global No-Network overlay ────────────────────────────────────────
        AnimatedVisibility(
            visible = !networkAvailable,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .testTag("overlay_no_network")
        ) {
            NoNetworkOverlay()
        }
    }
}

@Composable
private fun NoNetworkOverlay() {
    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("overlay_no_network")) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(Icons.Default.WifiOff, contentDescription = null, modifier = Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
            Column {
                Text("Home hub is offline", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = "Last-known device state and safety alerts remain visible. Controls wait for a network.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
