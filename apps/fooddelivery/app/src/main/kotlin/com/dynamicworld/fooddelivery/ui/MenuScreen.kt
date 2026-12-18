package com.dynamicworld.fooddelivery.ui

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.imePadding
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ShoppingBag
import androidx.compose.material3.Button
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dynamicworld.designsystem.WorldNoticeCard
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard
import com.dynamicworld.fooddelivery.database.entities.MenuItem
import com.dynamicworld.fooddelivery.database.entities.MerchantReview
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun MenuScreen(
    viewModel: FoodDeliveryViewModel,
    onBack: () -> Unit,
    onCheckout: () -> Unit,
    onOpenItem: (Long) -> Unit,
) {
    val uiState by viewModel.uiState.collectAsState()
    LaunchedEffect(Unit) {
        while (isActive) {
            viewModel.refreshCanonicalState()
            delay(1000)
        }
    }
    val restaurant = uiState.selectedRestaurant ?: return
    val deliveryOffer = deliveryOfferText(restaurant)
    val reviews = uiState.merchantReviews.filter { it.restaurant_id == restaurant.restaurant_id }
    val reviewSummary = merchantReviewSummary(restaurant, reviews)
    val context = LocalContext.current
    val savedRestaurants = remember(context) { context.getSharedPreferences("food_saved_restaurants", 0) }
    var restaurantSaved by remember(restaurant.restaurant_id) {
        mutableStateOf(savedRestaurants.getBoolean("restaurant_${restaurant.restaurant_id}", false))
    }
    val itemCount = uiState.cart.sumOf { it.second }
    val subtotal = uiState.cart.sumOf { (item, quantity) -> item.price * quantity }
    val hasSafetyClaims = uiState.menuItems.any(::hasAllergySafetyClaim)
    val menuSections = uiState.menuItems.groupBy { it.category.ifBlank { "Menu" } }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            if (uiState.cart.isNotEmpty()) {
                Surface(shadowElevation = 12.dp, color = MaterialTheme.colorScheme.surface) {
                    Button(
                        onClick = onCheckout,
                        modifier = Modifier.fillMaxWidth().padding(16.dp).height(54.dp).testTag("btn_checkout"),
                        shape = RoundedCornerShape(17.dp),
                    ) {
                        Icon(Icons.Default.ShoppingBag, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("View cart · $itemCount ${if (itemCount == 1) "item" else "items"}")
                        Spacer(Modifier.weight(1f))
                        Text("$${"%.2f".format(subtotal)}")
                    }
                }
            }
        },
    ) { scaffoldPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(scaffoldPadding).imePadding(),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Box(
                    modifier = Modifier.fillMaxWidth().height(214.dp),
                ) {
                    FoodPhoto(
                    resource = restaurantArtwork(restaurant),
                    name = restaurant.name,
                    modifier = Modifier.fillMaxSize(),
                    showCaption = true,
                )
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.align(Alignment.TopStart).padding(10.dp).background(Color.White.copy(alpha = 0.9f), CircleShape).testTag("btn_back_to_restaurants"),
                    ) { Icon(Icons.Default.ArrowBack, contentDescription = "Back to restaurants") }
                    Row(
                        modifier = Modifier.align(Alignment.TopEnd).padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        IconButton(
                            onClick = {
                                val share = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_SUBJECT, restaurant.name)
                                    putExtra(
                                        Intent.EXTRA_TEXT,
                                        "${restaurant.name} · ${restaurant.cuisine_type} · $deliveryOffer",
                                    )
                                }
                                context.startActivity(Intent.createChooser(share, "Share restaurant"))
                            },
                            modifier = Modifier.background(Color.White.copy(alpha = 0.94f), CircleShape).testTag("btn_share_restaurant"),
                        ) {
                            Icon(Icons.Default.Share, contentDescription = "Share restaurant")
                        }
                        IconButton(
                            onClick = {
                                restaurantSaved = !restaurantSaved
                                savedRestaurants.edit().putBoolean("restaurant_${restaurant.restaurant_id}", restaurantSaved).apply()
                            },
                            modifier = Modifier.background(Color.White.copy(alpha = 0.94f), CircleShape).testTag("btn_save_restaurant"),
                        ) {
                            Icon(
                                if (restaurantSaved) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                contentDescription = if (restaurantSaved) "Remove saved restaurant" else "Save restaurant",
                                tint = if (restaurantSaved) Color(0xFFD13C4B) else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
            item {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 2.dp)) {
                    Text(restaurant.name, style = MaterialTheme.typography.headlineLarge)
                    Spacer(Modifier.height(3.dp))
                    Text(
                        if (reviewSummary.count == 0) {
                            "${restaurant.cuisine_type} · New · no ratings yet"
                        } else {
                            "${restaurant.cuisine_type} · ${reviewSummary.count} ${if (reviewSummary.count == 1) "rating" else "ratings"}"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(11.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        reviewSummary.average?.let { average ->
                            Text("★ ${"%.1f".format(average)}", style = MaterialTheme.typography.labelLarge, color = Color(0xFF8A5700))
                            Text("  ·  ", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Icon(Icons.Default.AccessTime, contentDescription = null, modifier = Modifier.size(17.dp), tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(4.dp))
                        Text(deliveryOffer, style = MaterialTheme.typography.labelLarge)
                        Text("  ·  $${"%.2f".format(restaurant.delivery_fee)} delivery", style = MaterialTheme.typography.labelLarge)
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        RestaurantFact("$${"%.2f".format(restaurant.min_order)} minimum")
                        RestaurantFact(if (restaurant.is_open) "Open now" else "Closed")
                        RestaurantFact("Delivery only")
                    }
                }
            }
            if (hasSafetyClaims) {
                item {
                    WorldNoticeCard(
                        title = "Allergy information",
                        body = "Safety claims shown below are supplied by each kitchen. Review them before ordering and contact the restaurant for individual medical needs.",
                        tone = WorldStatusTone.INFO,
                        modifier = Modifier.padding(horizontal = 16.dp).testTag("card_allergy_information"),
                    )
                }
            }
            menuSections.forEach { (section, sectionItems) ->
                item(key = "section_$section") {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Text(section, style = MaterialTheme.typography.titleLarge)
                        Text(
                            if (section.equals("Main", true)) "Most ordered this week" else "Prepared to order",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(sectionItems, key = { it.item_id }) { item ->
                    MenuItemCard(
                        item = item,
                        quantity = uiState.cart.find { it.first.item_id == item.item_id }?.second ?: 0,
                        onAdd = { viewModel.addToCart(item) },
                        onRemove = { viewModel.removeFromCart(item) },
                        onOpen = { onOpenItem(item.item_id) },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }
            item(key = "merchant_reviews") {
                MerchantReviewsSection(
                    restaurantName = restaurant.name,
                    reviews = reviews,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }
    }
}

@Composable
private fun MerchantReviewsSection(
    restaurantName: String,
    reviews: List<MerchantReview>,
    modifier: Modifier = Modifier,
) {
    val average = reviews.takeIf { it.isNotEmpty() }?.map(MerchantReview::stars)?.average()
    WorldSurfaceCard(
        modifier = modifier.fillMaxWidth().testTag("merchant_reviews_section"),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Ratings & reviews", style = MaterialTheme.typography.titleLarge)
                    Text(
                        if (reviews.isEmpty()) "No customer reviews yet"
                        else "${"%.1f".format(average)} average · ${reviews.size} ${if (reviews.size == 1) "rating" else "ratings"}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("merchant_review_summary"),
                    )
                }
                average?.let {
                    Text("★ ${"%.1f".format(it)}", color = Color(0xFF8A5700), style = MaterialTheme.typography.titleMedium)
                }
            }
            if (reviews.isEmpty()) {
                Text(
                    "$restaurantName has no customer reviews yet.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                reviews.take(3).forEachIndexed { index, review ->
                    if (index > 0) Divider()
                    MerchantReviewRow(review)
                }
            }
        }
    }
}

@Composable
private fun MerchantReviewRow(review: MerchantReview) {
    Column(
        verticalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = buildString {
                    append("${review.author_name}, ${review.stars} out of 5 stars. ")
                    if (review.verified_order) append("Verified order. ")
                    append(review.comment)
                }
            }
            .testTag("merchant_review_${review.review_id}"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(review.author_name, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Text("★".repeat(review.stars) + "☆".repeat(5 - review.stars), color = Color(0xFF8A5700))
        }
        Text(review.comment, style = MaterialTheme.typography.bodyMedium)
        Text(
            listOfNotNull(
                "Reviewed ${SimpleDateFormat("MMM d", Locale.US).format(Date(review.created_at))}",
                "Verified order".takeIf { review.verified_order },
            ).joinToString(" · "),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun MenuItemCard(
    item: MenuItem,
    quantity: Int,
    onAdd: () -> Unit,
    onRemove: () -> Unit,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth().testTag("menu_item_${item.item_id}"),
        color = Color.White,
        shape = RoundedCornerShape(16.dp),
        shadowElevation = 1.dp,
    ) {
        Column {
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            item.name,
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f).clickable(onClick = onOpen).testTag("open_menu_item_${item.item_id}"),
                        )
                        if (!item.is_available || item.stock_count == 0) {
                            WorldStatusPill("Sold out", WorldStatusTone.CRITICAL)
                        }
                    }
                    Spacer(Modifier.height(5.dp))
                    if (hasAllergySafetyClaim(item)) {
                        Surface(shape = RoundedCornerShape(9.dp), color = Color(0xFFD7F4E3), modifier = Modifier.testTag("allergy_claim_${item.item_id}")) {
                            Row(Modifier.padding(horizontal = 9.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.CheckCircle, contentDescription = null, modifier = Modifier.size(15.dp), tint = Color(0xFF075C3D))
                                Spacer(Modifier.width(5.dp))
                                Text("Peanut-free kitchen · no cross-contact", style = MaterialTheme.typography.labelMedium, color = Color(0xFF075C3D))
                            }
                        }
                        Spacer(Modifier.height(7.dp))
                    }
                    Text(
                        item.description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("txt_description_${item.item_id}"),
                    )
                    Spacer(Modifier.height(10.dp))
                    Text("$${"%.2f".format(item.price)}", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (item.is_available && item.stock_count > 0) "${item.stock_count} available now" else "Currently unavailable",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (item.is_available && item.stock_count > 0) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("txt_stock_${item.item_id}"),
                    )
                }
                Box(
                    modifier = Modifier.size(106.dp).clip(RoundedCornerShape(13.dp)).clickable(onClick = onOpen),
                ) {
                    MenuItemArtwork(item = item, modifier = Modifier.fillMaxSize())
                    if (item.is_available && item.stock_count in 1..5) {
                        WorldStatusPill("${item.stock_count} left", WorldStatusTone.WARNING, Modifier.align(Alignment.TopEnd).padding(5.dp))
                    }
                }
            }
            if (quantity > 0) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = onRemove,
                        modifier = Modifier.size(40.dp).background(MaterialTheme.colorScheme.surfaceVariant, CircleShape).testTag("btn_remove_${item.item_id}").semantics { contentDescription = "Remove ${item.name}" },
                    ) { Icon(Icons.Default.Remove, contentDescription = null) }
                    Text(quantity.toString(), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 17.dp))
                    IconButton(
                        onClick = onAdd,
                        enabled = quantity < item.stock_count,
                        modifier = Modifier.size(40.dp).background(MaterialTheme.colorScheme.primary, CircleShape).testTag("btn_add_${item.item_id}").semantics { contentDescription = "Add ${item.name}" },
                    ) { Icon(Icons.Default.Add, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary) }
                }
            } else {
                Button(
                    onClick = onAdd,
                    enabled = item.is_available && item.stock_count > 0,
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 9.dp),
                    modifier = Modifier.align(Alignment.End).padding(end = 16.dp, bottom = 14.dp).testTag("btn_add_${item.item_id}").semantics { contentDescription = "Add ${item.name}" },
                ) { Text(if (item.is_available && item.stock_count > 0) "Add to cart" else "Sold out") }
            }
        }
    }
}

@Composable
fun MenuItemDetailScreen(
    item: MenuItem,
    onBack: () -> Unit,
    onAdd: (Int, String) -> Boolean,
    onViewCart: () -> Unit,
) {
    var quantity by androidx.compose.runtime.remember(item.item_id) { androidx.compose.runtime.mutableIntStateOf(1) }
    var addError by androidx.compose.runtime.remember(item.item_id) { androidx.compose.runtime.mutableStateOf(false) }
    var added by androidx.compose.runtime.remember(item.item_id) { androidx.compose.runtime.mutableStateOf(false) }
    var selectedPreparation by androidx.compose.runtime.remember(item.item_id) { androidx.compose.runtime.mutableStateOf("") }
    var addUtensils by androidx.compose.runtime.remember(item.item_id) { androidx.compose.runtime.mutableStateOf(false) }
    val selectedModifierSummary = modifierSummary(selectedPreparation, addUtensils)
    val available = item.is_available && item.stock_count > 0
    Scaffold(
        modifier = Modifier.testTag("screen_menu_item_${item.item_id}"),
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            Surface(shadowElevation = 12.dp, color = MaterialTheme.colorScheme.surface) {
                Row(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    if (added) {
                        Button(onClick = onViewCart, modifier = Modifier.fillMaxWidth().height(54.dp).testTag("btn_item_view_cart")) {
                            Icon(Icons.Default.ShoppingBag, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Added to cart · View cart")
                        }
                    } else {
                        if (addError) Text("Not enough stock. Reduce the quantity.", color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                        Row(
                            modifier = Modifier.background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(18.dp)),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(
                                onClick = { if (quantity > 1) quantity -= 1 },
                                enabled = quantity > 1,
                                modifier = Modifier.testTag("btn_item_quantity_remove"),
                            ) { Icon(Icons.Default.Remove, contentDescription = "Decrease quantity") }
                            Text(quantity.toString(), style = MaterialTheme.typography.titleMedium)
                            IconButton(
                                onClick = { if (quantity < item.stock_count) quantity += 1 },
                                enabled = quantity < item.stock_count,
                                modifier = Modifier.testTag("btn_item_quantity_add"),
                            ) { Icon(Icons.Default.Add, contentDescription = "Increase quantity") }
                        }
                        Button(
                            onClick = { added = onAdd(quantity, selectedModifierSummary); addError = !added },
                            enabled = available,
                            modifier = Modifier.weight(1f).height(54.dp).testTag("btn_item_add_to_cart"),
                        ) { Text("Add · $${"%.2f".format(item.price * quantity)}") }
                    }
                }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            item {
                Box(
                    modifier = Modifier.fillMaxWidth().height(300.dp).background(menuItemColor(item.item_id)),
                    contentAlignment = Alignment.Center,
                ) {
                    MenuItemArtwork(item = item, modifier = Modifier.fillMaxSize())
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.align(Alignment.TopStart).padding(12.dp)
                            .background(Color.White.copy(alpha = 0.94f), CircleShape).testTag("btn_item_detail_back"),
                    ) { Icon(Icons.Default.ArrowBack, contentDescription = "Back") }
                }
            }
            item {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(item.category.uppercase(), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    Text(item.name, style = MaterialTheme.typography.headlineLarge)
                    Text("$${"%.2f".format(item.price)}", style = MaterialTheme.typography.headlineMedium)
                    Text(item.description, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RestaurantFact("Popular")
                        RestaurantFact("Made to order")
                    }
                    if (hasAllergySafetyClaim(item)) {
                        WorldNoticeCard(
                            title = "Allergy information",
                            body = "Peanut-free kitchen · no cross-contact. Contact the restaurant for individual medical needs.",
                            tone = WorldStatusTone.INFO,
                            modifier = Modifier.testTag("detail_allergy_claim_${item.item_id}"),
                        )
                    }
                    Divider()
                    ItemCustomizationPanel(
                        selectedPreparation = selectedPreparation,
                        addUtensils = addUtensils,
                        onPreparationChanged = { selectedPreparation = it },
                        onUtensilsChanged = { addUtensils = it },
                    )
                    Text(
                        "Selected · $selectedModifierSummary",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("text_item_modifier_summary"),
                    )
                    Text(
                        if (available) "${item.stock_count} available now" else "Currently unavailable",
                        color = if (available) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("detail_item_stock_${item.item_id}"),
                    )
                }
            }
        }
    }
}

@Composable
private fun MenuItemArtwork(item: MenuItem, modifier: Modifier = Modifier) {
    FoodPhoto(
        resource = menuItemArtwork(item),
        name = item.name,
        modifier = modifier,
    )
}

@Composable
private fun RestaurantFact(text: String) {
    Surface(shape = RoundedCornerShape(10.dp), color = Color(0xFFF0F3F1)) {
        Text(text, modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun ItemCustomizationPanel(
    selectedPreparation: String,
    addUtensils: Boolean,
    onPreparationChanged: (String) -> Unit,
    onUtensilsChanged: (Boolean) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
            Column {
                Text("Customize your order", style = MaterialTheme.typography.titleLarge)
                Text("Special requests · Optional", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        androidx.compose.material3.OutlinedTextField(
            value = selectedPreparation,
            onValueChange = onPreparationChanged,
            label = { Text("Note to the kitchen") },
            supportingText = { Text("The restaurant may not be able to accommodate every request.") },
            modifier = Modifier.fillMaxWidth().testTag("item_special_request"),
        )
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Color.White,
            modifier = Modifier.fillMaxWidth().clickable { onUtensilsChanged(!addUtensils) }.testTag("item_option_utensils"),
        ) {
            Row(Modifier.padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.Checkbox(checked = addUtensils, onCheckedChange = onUtensilsChanged)
                Spacer(Modifier.width(8.dp))
                Column {
                    Text("Include disposable utensils", style = MaterialTheme.typography.bodyLarge)
                    Text("Only if you need them", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

private fun modifierSummary(preparation: String, utensils: Boolean): String = buildList {
    if (preparation.isNotBlank()) add(preparation.trim())
    if (utensils) add("Disposable utensils")
}.joinToString(" · ").ifBlank { "Standard" }

private fun hasAllergySafetyClaim(item: MenuItem): Boolean =
    item.description.contains("peanut-free", ignoreCase = true) ||
        item.description.contains("cross-contact", ignoreCase = true)

private fun menuHeroColor(id: Long): Color = listOf(
    Color(0xFFFFDDBD), Color(0xFFCCEBDD), Color(0xFFDCE5F8), Color(0xFFF0DCEF),
)[id.mod(4)]

private fun menuItemColor(id: Long): Color = listOf(
    Color(0xFFFFE7CF), Color(0xFFDFF2E9), Color(0xFFE4EAF8), Color(0xFFF4E5D8),
)[id.mod(4)]

private fun menuSymbol(cuisine: String): String = when {
    cuisine.contains("allergy", true) -> "✓"
    cuisine.contains("rice", true) || cuisine.contains("asian", true) -> "♨"
    else -> "●"
}

private fun foodSymbol(item: MenuItem): String = when {
    item.name.contains("bowl", true) -> "◒"
    item.name.contains("plate", true) -> "◎"
    item.name.contains("chicken", true) -> "◇"
    else -> "○"
}
