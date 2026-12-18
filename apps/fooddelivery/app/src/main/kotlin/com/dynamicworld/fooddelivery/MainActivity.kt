package com.dynamicworld.fooddelivery

import android.Manifest
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.dynamicworld.fooddelivery.database.FoodDeliveryDatabase
import com.dynamicworld.fooddelivery.ui.*
import com.dynamicworld.designsystem.WorldAppKind
import com.dynamicworld.designsystem.WorldTheme

class MainActivity : ComponentActivity() {
    @OptIn(ExperimentalComposeUiApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            WorldTheme(WorldAppKind.COMMERCE) {
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .semantics { testTagsAsResourceId = true },
                    color = MaterialTheme.colorScheme.background
                ) {
                    FoodDeliveryApp()
                }
            }
        }
    }
}

@Composable
fun FoodDeliveryApp() {
    val context = LocalContext.current
    val application = context.applicationContext as android.app.Application
    val database = remember { FoodDeliveryDatabase.getDatabase(context) }
    val viewModel: FoodDeliveryViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
        factory = object : androidx.lifecycle.ViewModelProvider.Factory {
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                @Suppress("UNCHECKED_CAST")
                return FoodDeliveryViewModel(application, database) as T
            }
        },
    )
    val navController = rememberNavController()
    val systemState by viewModel.systemState.collectAsState()
    val locationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { viewModel.refreshLocationPermission() }
    val requestLocationPermission = {
        locationPermissionLauncher.launch(
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        NavHost(
            navController = navController,
            startDestination = "restaurant_list",
            modifier = Modifier.padding(top = if (systemState.networkAvailable) 0.dp else 88.dp),
        ) {
            composable("restaurant_list") {
                RestaurantListScreen(
                    viewModel = viewModel,
                    onRequestLocationPermission = requestLocationPermission,
                    onRestaurantClick = { restaurantId ->
                        val restaurant = viewModel.uiState.value.restaurants.find { it.restaurant_id == restaurantId }
                        if (restaurant != null) {
                            viewModel.selectRestaurant(restaurant)
                            navController.navigate("menu")
                        }
                    },
                    onOrdersClick = {
                        viewModel.loadOrders()
                        navController.navigate("order_list")
                    },
                    onAccountClick = {
                        viewModel.loadOrders()
                        navController.navigate("food_account")
                    },
                )
            }

            composable("menu") {
                MenuScreen(
                    viewModel = viewModel,
                    onBack = {
                        viewModel.backToRestaurantList()
                        navController.popBackStack()
                    },
                    onCheckout = {
                        navController.navigate("checkout")
                    },
                    onOpenItem = { itemId -> navController.navigate("menu_item/$itemId") },
                )
            }

            composable("menu_item/{itemId}") { backStackEntry ->
                val itemId = backStackEntry.arguments?.getString("itemId")?.toLongOrNull()
                val item = viewModel.uiState.collectAsState().value.menuItems.firstOrNull { it.item_id == itemId }
                if (item != null) {
                    MenuItemDetailScreen(
                        item = item,
                        onBack = { navController.popBackStack() },
                        onAdd = { quantity, instructions ->
                            viewModel.addToCart(item, quantity, instructions)
                        },
                        onViewCart = { navController.navigate("checkout") },
                    )
                }
            }

            composable("checkout") {
                CheckoutScreen(
                    viewModel = viewModel,
                    onRequestLocationPermission = requestLocationPermission,
                    onOpenAddressPicker = { navController.navigate("food_address_picker") },
                    onBack = {
                        if (!navController.popBackStack("menu", inclusive = false)) {
                            navController.navigate("menu") { popUpTo("checkout") { inclusive = true } }
                        }
                    },
                    onOrderPlaced = {
                        viewModel.loadOrders()
                        navController.navigate("order_list") {
                            popUpTo("restaurant_list")
                        }
                        val handle = viewModel.uiState.value.lastPlacedOrderHandle
                        if (handle.isNotBlank()) {
                            context.startActivity(android.content.Intent().setComponent(android.content.ComponentName(
                                "com.dynamicworld.payment", "com.dynamicworld.payment.MainActivity"
                            )).putExtra("order_handle", handle))
                        }
                    }
                )
            }

            composable("order_list") {
                OrderListScreen(
                    viewModel = viewModel,
                    onBack = {
                        navController.popBackStack()
                    },
                    onAccount = {
                        navController.navigate("food_account")
                    },
                    onOrderClick = { order ->
                        viewModel.selectOrder(order)
                        navController.navigate("order_tracking")
                    }
                )
            }

            composable("food_address_picker") {
                FoodAddressPickerScreen(
                    viewModel = viewModel,
                    onRequestLocationPermission = requestLocationPermission,
                    onBack = { navController.popBackStack() },
                    onSelected = { navController.popBackStack() },
                )
            }

            composable("order_tracking") {
                OrderTrackingScreen(
                    viewModel = viewModel,
                    onBack = {
                        navController.popBackStack()
                    },
                    onReorderReady = { navController.navigate("checkout") },
                )
            }

            composable("food_account") {
                FoodAccountScreen(
                    viewModel = viewModel,
                    onBack = { navController.popBackStack() },
                    onBrowse = { navController.navigate("restaurant_list") { popUpTo("restaurant_list") { inclusive = true } } },
                    onOrders = {
                        viewModel.loadOrders()
                        navController.navigate("order_list")
                    },
                    onManageAddresses = { navController.navigate("food_address_picker") },
                )
            }
        }

        AnimatedVisibility(
            visible = !systemState.networkAvailable,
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
    Surface(
        modifier = Modifier
            .fillMaxWidth(),
        color = MaterialTheme.colorScheme.errorContainer,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
        shadowElevation = 4.dp,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text("Food delivery is offline", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(
                "Saved restaurants and orders remain available. New orders and live tracking need a network.",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
        }
    }
}
