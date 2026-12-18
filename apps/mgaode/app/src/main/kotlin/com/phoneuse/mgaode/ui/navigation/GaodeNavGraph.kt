package com.phoneuse.mgaode.ui.navigation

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
import com.phoneuse.mgaode.app.GeoLaunchRequest
import com.phoneuse.mgaode.app.GeoLaunchTarget
import com.phoneuse.mgaode.data.GeoPoint
import com.phoneuse.mgaode.ui.components.GaodeBottomTab
import com.phoneuse.mgaode.ui.screens.*
import java.net.URLDecoder
import java.net.URLEncoder

private val TAB_ROUTES = setOf("home", "explore", "taxi", "profile")

@Composable
fun GaodeNavGraph(
    geoLaunchRequest: GeoLaunchRequest? = null,
    onGeoLaunchConsumed: (Long) -> Unit = {},
) {
    val navController = rememberNavController()

    LaunchedEffect(geoLaunchRequest?.token) {
        val request = geoLaunchRequest ?: return@LaunchedEffect
        when (val target = request.target) {
            is GeoLaunchTarget.Search -> {
                val query = URLEncoder.encode(target.query, "UTF-8")
                val center = target.center
                val suffix = if (center == null) "" else
                    "?latitude=${center.latitude}&longitude=${center.longitude}"
                navController.navigate("search_results/$query$suffix") { launchSingleTop = true }
            }
            is GeoLaunchTarget.Route -> {
                val destination = URLEncoder.encode(target.destinationLabel, "UTF-8")
                navController.navigate(
                    "route_plan?start=&end=$destination&" +
                        "destinationLatitude=${target.destination.latitude}&" +
                        "destinationLongitude=${target.destination.longitude}",
                ) { launchSingleTop = true }
            }
        }
        onGeoLaunchConsumed(request.token)
    }

    Scaffold(
        bottomBar = {
            val currentRoute = navController.currentBackStackEntryAsState().value?.destination?.route
            if (currentRoute in TAB_ROUTES) {
                GaodeBottomTab(currentRoute = currentRoute ?: "home") { route ->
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
            // Bottom tabs
            composable("home") { HomeScreen(navController) }
            composable("explore") { ExploreScreen(navController) }
            composable("taxi") { TaxiScreen(navController) }
            composable("profile") { ProfileScreen(navController) }

            // Search
            composable("search") { SearchScreen(navController) }
            composable(
                "search_results/{query}?latitude={latitude}&longitude={longitude}",
                arguments = listOf(
                    navArgument("query") { type = NavType.StringType },
                    navArgument("latitude") { type = NavType.StringType; defaultValue = "" },
                    navArgument("longitude") { type = NavType.StringType; defaultValue = "" },
                ),
            ) { entry ->
                val query = URLDecoder.decode(entry.arguments?.getString("query") ?: "", "UTF-8")
                val latitude = entry.arguments?.getString("latitude")?.toDoubleOrNull()
                val longitude = entry.arguments?.getString("longitude")?.toDoubleOrNull()
                val center = if (latitude == null || longitude == null) null else {
                    runCatching { GeoPoint(latitude, longitude) }.getOrNull()
                }
                SearchResultsScreen(navController, query, center)
            }

            // POI detail
            composable(
                "poi/{id}",
                arguments = listOf(navArgument("id") { type = NavType.IntType })
            ) { entry ->
                POIDetailScreen(navController, entry.arguments?.getInt("id") ?: 0)
            }

            // Route planning (single route with optional query params)
            composable(
                "route_plan?start={start}&end={end}&mode={mode}&" +
                    "destinationLatitude={destinationLatitude}&destinationLongitude={destinationLongitude}",
                arguments = listOf(
                    navArgument("start") { type = NavType.StringType; defaultValue = "" },
                    navArgument("end") { type = NavType.StringType; defaultValue = "" },
                    navArgument("mode") { type = NavType.StringType; defaultValue = "" },
                    navArgument("destinationLatitude") { type = NavType.StringType; defaultValue = "" },
                    navArgument("destinationLongitude") { type = NavType.StringType; defaultValue = "" },
                )
            ) { entry ->
                val start = URLDecoder.decode(entry.arguments?.getString("start") ?: "", "UTF-8")
                val end = URLDecoder.decode(entry.arguments?.getString("end") ?: "", "UTF-8")
                val mode = URLDecoder.decode(entry.arguments?.getString("mode") ?: "", "UTF-8")
                val destinationLatitude = entry.arguments?.getString("destinationLatitude")?.toDoubleOrNull()
                val destinationLongitude = entry.arguments?.getString("destinationLongitude")?.toDoubleOrNull()
                val destination = if (destinationLatitude == null || destinationLongitude == null) null else {
                    runCatching { GeoPoint(destinationLatitude, destinationLongitude) }.getOrNull()
                }
                RoutePlanningScreen(
                    navController,
                    initialStart = start,
                    initialEnd = end,
                    initialMode = mode,
                    initialDestination = destination,
                )
            }

            // Navigation
            composable(
                "navigation/{routeId}?start={start}&end={end}&mode={mode}",
                arguments = listOf(
                    navArgument("routeId") { type = NavType.IntType },
                    navArgument("start") { type = NavType.StringType; defaultValue = "" },
                    navArgument("end") { type = NavType.StringType; defaultValue = "" },
                    navArgument("mode") { type = NavType.StringType; defaultValue = "驾车" }
                )
            ) { entry ->
                val startName = URLDecoder.decode(entry.arguments?.getString("start") ?: "", "UTF-8")
                val endName = URLDecoder.decode(entry.arguments?.getString("end") ?: "", "UTF-8")
                val mode = URLDecoder.decode(entry.arguments?.getString("mode") ?: "驾车", "UTF-8")
                NavigationScreen(navController, entry.arguments?.getInt("routeId") ?: 0, startName, endName, mode)
            }

            // Hotels
            composable("hotel_list") { HotelListScreen(navController) }
            composable(
                "hotel_list?city={city}",
                arguments = listOf(navArgument("city") { type = NavType.StringType; defaultValue = "" })
            ) { entry ->
                HotelListScreen(navController, entry.arguments?.getString("city") ?: "")
            }

            // Favorites
            composable("favorites") { FavoritesScreen(navController) }

            // Settings
            composable("settings") { SettingsScreen(navController) }

            // Nearby by category
            composable(
                "nearby/{category}",
                arguments = listOf(navArgument("category") { type = NavType.StringType })
            ) { entry ->
                NearbyScreen(navController, entry.arguments?.getString("category") ?: "")
            }

            // Follows/Fans
            composable(
                "follows?tab={tab}",
                arguments = listOf(navArgument("tab") { type = NavType.IntType; defaultValue = 0 })
            ) { entry ->
                FollowsScreen(navController, entry.arguments?.getInt("tab") ?: 0)
            }

            // Achievements
            composable("achievements") { AchievementsScreen(navController) }

            // My reviews
            composable("my_reviews") { MyReviewsScreen(navController) }

            // Browse history
            composable("browse_history") { BrowseHistoryScreen(navController) }

            // Messages
            composable("messages") { MessagesScreen(navController) }

            // Text content (user agreement, privacy policy, etc.)
            composable(
                "text_content/{key}",
                arguments = listOf(navArgument("key") { type = NavType.StringType })
            ) { entry ->
                TextContentScreen(navController, entry.arguments?.getString("key") ?: "")
            }
        }
    }
}
