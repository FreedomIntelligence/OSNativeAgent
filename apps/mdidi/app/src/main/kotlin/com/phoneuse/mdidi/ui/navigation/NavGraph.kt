package com.phoneuse.mdidi.ui.navigation

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.phoneuse.mdidi.app.RideLaunchTarget
import com.phoneuse.mdidi.ui.components.DidiBottomTab
import com.phoneuse.mdidi.ui.components.TAB_ROUTES
import com.phoneuse.mdidi.ui.screens.*

@Composable
fun AppNavGraph(launchTarget: RideLaunchTarget = RideLaunchTarget.Home) {
    val navController = rememberNavController()
    LaunchedEffect(launchTarget.route) {
        if (launchTarget.route != "home") {
            navController.navigate(launchTarget.route) { launchSingleTop = true }
        }
    }

    Scaffold(
        bottomBar = {
            val currentRoute = navController.currentBackStackEntryAsState().value?.destination?.route
            if (currentRoute in TAB_ROUTES) {
                DidiBottomTab(currentRoute = currentRoute ?: "home") { route ->
                    navController.navigate(route) {
                        popUpTo("home") { inclusive = false }
                        launchSingleTop = true
                    }
                }
            }
        }
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = "home",
            modifier = Modifier.padding(padding)
        ) {
            // Tab screens
            composable("home") { HomeScreen(navController) }
            composable("driver_tab") { DriverTabScreen(navController) }
            composable("tickets_tab") { TicketsTabScreen(navController) }
            composable("delivery_tab") { DeliveryTabScreen(navController) }
            composable("profile") { ProfileScreen(navController) }
            composable("ride_link") {
                val request = launchTarget.rideRequest
                if (request == null) HomeScreen(navController)
                else RideAppLinkScreen(navController, request)
            }

            // Location search
            composable(
                "location_search/{mode}",
                arguments = listOf(navArgument("mode") { type = NavType.StringType })
            ) { entry ->
                LocationSearchScreen(navController, entry.arguments?.getString("mode") ?: "to")
            }

            // Vehicle selection
            composable(
                "vehicle_selection/{toLocationId}",
                arguments = listOf(navArgument("toLocationId") { type = NavType.IntType })
            ) { entry ->
                VehicleSelectionScreen(navController, entry.arguments?.getInt("toLocationId") ?: 1)
            }

            composable(
                "vehicle_booking/{fromId}/{toId}/{kind}?scheduled_at={scheduled_at}&timezone={timezone}",
                arguments = listOf(
                    navArgument("fromId") { type = NavType.IntType }, navArgument("toId") { type = NavType.IntType },
                    navArgument("kind") { type = NavType.StringType },
                    navArgument("scheduled_at") { type = NavType.LongType; defaultValue = 0L },
                    navArgument("timezone") { type = NavType.StringType; defaultValue = "Asia/Shanghai" },
                ),
            ) { entry ->
                val context = androidx.compose.ui.platform.LocalContext.current
                val originId = entry.arguments!!.getInt("fromId")
                val destinationId = entry.arguments!!.getInt("toId")
                val kind = entry.arguments!!.getString("kind")!!
                val airportId = if (kind == "airport_pickup") originId else destinationId
                val terminal = if (kind.startsWith("airport_")) com.phoneuse.mdidi.data.SeedLoader.getLocation(context, airportId)?.name.orEmpty() else ""
                VehicleSelectionScreen(navController, destinationId, originId,
                    com.phoneuse.mdidi.data.RideBooking(kind, entry.arguments!!.getLong("scheduled_at").takeIf { it != 0L },
                        entry.arguments!!.getString("timezone")!!, terminal))
            }

            // Help call for others
            composable("help_call") { HelpCallScreen(navController) }

            // Orders (with optional status filter)
            composable(
                "order_list?filter={filter}",
                arguments = listOf(navArgument("filter") { type = NavType.StringType; defaultValue = "全部" })
            ) { entry ->
                OrderListScreen(navController, initialFilter = entry.arguments?.getString("filter") ?: "全部")
            }
            composable("order_list") { OrderListScreen(navController) }
            composable(
                "order_detail/{orderId}",
                arguments = listOf(navArgument("orderId") { type = NavType.IntType })
            ) { entry ->
                OrderDetailScreen(navController, entry.arguments?.getInt("orderId") ?: 1)
            }

            // Ride in progress
            composable(
                "ride_in_progress/{orderId}",
                arguments = listOf(navArgument("orderId") { type = NavType.IntType })
            ) { entry ->
                RideInProgressScreen(
                    navController,
                    orderId = entry.arguments?.getInt("orderId") ?: 0
                )
            }

            // Features
            composable("coupons") { CouponsScreen(navController) }
            composable("settings") { SettingsScreen(navController) }
            composable(
                "booking?tab={tab}",
                arguments = listOf(navArgument("tab") { type = NavType.IntType; defaultValue = 0 })
            ) { entry ->
                BookingScreen(navController, initialTab = entry.arguments?.getInt("tab") ?: 0)
            }
            composable("booking") { BookingScreen(navController) }
            composable("messages") { MessagesScreen(navController) }
            composable("favorites") { FavoritesScreen(navController) }
            composable("city_selector") { CitySelectorScreen(navController) }
            composable("travel_report") { TravelReportScreen(navController) }
            composable("wallet") { WalletScreen(navController) }
            composable("bus_routes") { BusRoutesScreen(navController) }

            // Address setting
            composable(
                "address_setting/{type}",
                arguments = listOf(navArgument("type") { type = NavType.StringType })
            ) { entry ->
                AddressSettingScreen(navController, entry.arguments?.getString("type") ?: "家")
            }

            // Text content (user agreement, privacy policy)
            composable(
                "text_content/{key}",
                arguments = listOf(navArgument("key") { type = NavType.StringType })
            ) { entry ->
                TextContentScreen(navController, entry.arguments?.getString("key") ?: "")
            }

            // Service placeholder
            composable(
                "service_placeholder/{name}",
                arguments = listOf(navArgument("name") { type = NavType.StringType })
            ) { entry ->
                ServicePlaceholderScreen(navController, entry.arguments?.getString("name") ?: "服务")
            }
        }
    }
}
