package com.dynamicworld.fooddelivery.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.LocalOffer
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Restaurant
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.ShoppingBag
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dynamicworld.designsystem.WorldEmptyState
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.fooddelivery.database.entities.Restaurant
import com.dynamicworld.fooddelivery.database.entities.MerchantReview
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private val FoodInk = Color(0xFF181A19)
private val FoodGreen = Color(0xFF0E7C59)
private val FoodOrange = Color(0xFFFFB85C)
private val FoodCanvas = Color(0xFFF8F8F6)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RestaurantListScreen(
    viewModel: FoodDeliveryViewModel,
    onRequestLocationPermission: () -> Unit,
    onRestaurantClick: (Long) -> Unit,
    onOrdersClick: () -> Unit,
    onAccountClick: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsState()
    LaunchedEffect(Unit) {
        while (isActive) {
            viewModel.refreshCanonicalState()
            delay(1000)
        }
    }
    val systemState by viewModel.systemState.collectAsState()
    var query by remember { mutableStateOf("") }
    var selectedCuisine by remember { mutableStateOf("All") }
    val cuisines = listOf("All") + uiState.restaurants.map { it.cuisine_type }.distinct()
    val visible = uiState.restaurants.filter { restaurant ->
        (selectedCuisine == "All" || restaurant.cuisine_type == selectedCuisine) &&
            restaurant.matchesRestaurantSearch(query, uiState.searchMenuItems)
    }.sortedWith(
        compareByDescending<Restaurant> {
            merchantReviewSummary(it, uiState.merchantReviews).average ?: -1.0
        }.thenByDescending {
            merchantReviewSummary(it, uiState.merchantReviews).count
        }.thenBy { it.name }
    )

    androidx.compose.material3.Scaffold(
        containerColor = FoodCanvas,
        bottomBar = {
            NavigationBar(containerColor = Color.White, tonalElevation = 3.dp) {
                NavigationBarItem(
                    selected = true,
                    onClick = {},
                    icon = { Icon(Icons.Default.Restaurant, contentDescription = null) },
                    label = { Text("Browse") },
                    modifier = Modifier.testTag("nav_restaurants"),
                )
                NavigationBarItem(
                    selected = false,
                    onClick = onOrdersClick,
                    icon = { Icon(Icons.Default.ShoppingBag, contentDescription = null) },
                    label = { Text("Orders") },
                    modifier = Modifier.testTag("nav_orders"),
                )
                NavigationBarItem(
                    selected = false,
                    onClick = onAccountClick,
                    icon = { Icon(Icons.Default.Person, contentDescription = null) },
                    label = { Text("Account") },
                    modifier = Modifier.testTag("nav_food_account"),
                )
            }
        },
    ) { scaffoldPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(scaffoldPadding).testTag("restaurant_list"),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Column(
                    modifier = Modifier.fillMaxWidth().background(Color.White)
                        .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 16.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(
                            modifier = Modifier.weight(1f).clickable {
                                if (!systemState.locationPermission.granted) onRequestLocationPermission()
                                else viewModel.loadNearbyRestaurants()
                            }.testTag("delivery_location"),
                        ) {
                            Text("DELIVER NOW", fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp, color = FoodGreen)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    when {
                                        !systemState.locationEnabled -> "Location is off"
                                        !systemState.locationPermission.granted -> "Choose a delivery address"
                                        systemState.locationAvailable -> viewModel.currentLocationLabel().ifBlank { "Outside delivery area" }
                                        else -> "Choose a delivery address"
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = FoodInk,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.testTag("txt_location_status"),
                                )
                                Icon(Icons.Default.KeyboardArrowDown, contentDescription = null, modifier = Modifier.size(20.dp))
                            }
                        }
                        Surface(
                            shape = CircleShape,
                            color = Color(0xFFE8F5EF),
                            modifier = Modifier.size(42.dp).clickable(onClick = onAccountClick).testTag("btn_food_account"),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Default.Person, contentDescription = "Account", tint = FoodGreen)
                            }
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = Color(0xFFF0F1EF),
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Default.Search, contentDescription = null, tint = Color(0xFF676C69))
                            Spacer(Modifier.width(10.dp))
                            androidx.compose.foundation.text.BasicTextField(
                                value = query,
                                onValueChange = { query = it },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyLarge.copy(color = FoodInk),
                                decorationBox = { field ->
                                    if (query.isBlank()) Text("Search dishes, restaurants or cuisines", color = Color(0xFF737875))
                                    field()
                                },
                                modifier = Modifier.weight(1f).testTag("input_restaurant_search"),
                            )
                        }
                    }
                }
            }

            item {
                Column(Modifier.padding(horizontal = 16.dp)) {
                    Text("What are you craving?", style = MaterialTheme.typography.titleLarge, color = FoodInk)
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        cuisines.take(6).forEach { cuisine ->
                            FilterChip(
                                selected = selectedCuisine == cuisine && (cuisine != "All" || !uiState.nearbyOnly),
                                onClick = {
                                    selectedCuisine = cuisine
                                    if (cuisine == "All") viewModel.loadRestaurants()
                                },
                                label = { Text(cuisine) },
                                leadingIcon = if (cuisine == "All") {{ Text("🍽") }} else null,
                                modifier = if (cuisine == "All") Modifier.testTag("btn_all_restaurants") else Modifier,
                            )
                        }
                        FilterChip(
                            selected = uiState.nearbyOnly,
                            onClick = {
                                if (systemState.locationPermission.granted) viewModel.loadNearbyRestaurants()
                                else onRequestLocationPermission()
                            },
                            enabled = systemState.locationEnabled,
                            label = { Text("Nearby") },
                            modifier = Modifier.testTag("btn_find_nearby_restaurants"),
                        )
                    }
                }
            }

            if (uiState.restaurants.isNotEmpty() && query.isBlank() && selectedCuisine == "All") {
                item {
                    Surface(
                        color = Color(0xFF172E28),
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    ) {
                        Row(Modifier.padding(17.dp), verticalAlignment = Alignment.CenterVertically) {
                            Surface(shape = CircleShape, color = FoodOrange, modifier = Modifier.size(43.dp)) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(Icons.Default.LocalOffer, contentDescription = null, tint = Color(0xFF402600))
                                }
                            }
                            Spacer(Modifier.width(13.dp))
                            Column(Modifier.weight(1f)) {
                                Text("Dinner without the delivery fee", color = Color.White, style = MaterialTheme.typography.titleMedium)
                                Text("Look for restaurants marked No delivery fee", color = Color(0xFFC8D5D0), style = MaterialTheme.typography.bodyMedium)
                            }
                            Icon(Icons.Default.KeyboardArrowRight, contentDescription = null, tint = Color.White)
                        }
                    }
                }
            }

            item {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Column {
                        Text(if (query.isBlank()) "Recommended near you" else "Search results", style = MaterialTheme.typography.titleLarge, color = FoodInk)
                        if (uiState.restaurants.isNotEmpty()) {
                            Text("${visible.size} places · sorted by rating", style = MaterialTheme.typography.bodyMedium, color = Color(0xFF686E6A))
                        } else {
                            Text("Restaurants appear after your delivery area loads", style = MaterialTheme.typography.bodyMedium, color = Color(0xFF686E6A))
                        }
                    }
                    if (uiState.restaurants.isNotEmpty()) {
                        Text("Live availability", style = MaterialTheme.typography.labelMedium, color = FoodGreen)
                    }
                }
            }

            if (visible.isEmpty()) {
                item {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = Color.White,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    ) {
                        WorldEmptyState(
                            symbol = "⌕",
                            title = if (uiState.restaurants.isEmpty()) "No kitchens to show" else "No matching restaurants",
                            body = if (uiState.nearbyOnly && uiState.restaurants.isEmpty()) {
                                "Nearby uses your phone location, not your saved delivery address. Try All restaurants; confirm delivery availability at checkout."
                            } else if (uiState.restaurants.isEmpty()) {
                                "No open restaurants are available. Check your connection or try again later."
                            } else "Try another dish, restaurant, or cuisine.",
                        )
                    }
                }
            } else {
                items(visible, key = { it.restaurant_id }) { restaurant ->
                    RestaurantCard(
                        restaurant = restaurant,
                        merchantReviews = uiState.merchantReviews,
                        onClick = { onRestaurantClick(restaurant.restaurant_id) },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }
        }
    }
}

@Composable
fun RestaurantCard(
    restaurant: Restaurant,
    merchantReviews: List<MerchantReview>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reviewSummary = merchantReviewSummary(restaurant, merchantReviews)
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = Color.White,
        shadowElevation = 1.dp,
        modifier = modifier.fillMaxWidth().clickable(onClick = onClick).testTag("restaurant_${restaurant.restaurant_id}"),
    ) {
        Column {
            Box(Modifier.fillMaxWidth().height(160.dp)) {
                FoodPhoto(
                    resource = restaurantArtwork(restaurant),
                    name = restaurant.name,
                    modifier = Modifier.fillMaxSize(),
                    showCaption = true,
                )
                Box(
                    Modifier.fillMaxWidth().height(72.dp).align(Alignment.BottomCenter)
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.42f)))),
                )
                restaurantOffer(restaurant, reviewSummary)?.let { offer ->
                    Surface(
                        shape = RoundedCornerShape(bottomEnd = 12.dp),
                        color = if (offer == "No delivery fee") Color(0xFF0D7A56) else Color(0xFFFFE6BE),
                        modifier = Modifier.align(Alignment.TopStart),
                    ) {
                        Text(
                            offer,
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                            color = if (offer == "No delivery fee") Color.White else Color(0xFF5D3700),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
                if (!restaurant.is_open) {
                    WorldStatusPill("Closed", WorldStatusTone.CRITICAL, Modifier.align(Alignment.TopEnd).padding(10.dp))
                }
            }
            Column(Modifier.padding(horizontal = 14.dp, vertical = 13.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        Text(restaurant.name, style = MaterialTheme.typography.titleLarge, color = FoodInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${restaurant.cuisine_type}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFF686E6A),
                        )
                    }
                    reviewSummary.average?.let { average ->
                        Surface(shape = RoundedCornerShape(12.dp), color = Color(0xFFE8F5EF)) {
                            Text(
                                "★ ${"%.1f".format(average)}",
                                modifier = Modifier
                                    .padding(horizontal = 9.dp, vertical = 6.dp)
                                    .testTag("merchant_review_rating_${restaurant.restaurant_id}"),
                                color = Color(0xFF075D43),
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(9.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.AccessTime, contentDescription = null, modifier = Modifier.size(17.dp), tint = FoodGreen)
                    Spacer(Modifier.width(5.dp))
                    Text(deliveryOfferText(restaurant), style = MaterialTheme.typography.labelLarge)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (restaurant.delivery_fee == 0.0) "No delivery fee" else "$${"%.2f".format(restaurant.delivery_fee)} fee",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(
                        if (reviewSummary.count == 0) "  ·  New · no ratings yet"
                        else "  ·  ${reviewSummary.count} ${if (reviewSummary.count == 1) "rating" else "ratings"}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFF737875),
                        modifier = Modifier.testTag("merchant_review_count_${restaurant.restaurant_id}"),
                    )
                }
                if (restaurant.min_order > 0) {
                    Text(
                        "$${"%.2f".format(restaurant.min_order)} minimum",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFF737875),
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
    }
}
