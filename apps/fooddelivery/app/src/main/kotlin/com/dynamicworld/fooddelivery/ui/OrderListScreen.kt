package com.dynamicworld.fooddelivery.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Restaurant
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.ShoppingBag
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import androidx.compose.ui.draw.clip
import com.dynamicworld.designsystem.WorldEmptyState
import com.dynamicworld.designsystem.WorldNoticeCard
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard
import com.dynamicworld.fooddelivery.database.entities.Order
import com.dynamicworld.fooddelivery.database.entities.DeliveryCourier
import com.dynamicworld.fooddelivery.database.entities.DeliveryRoute
import com.dynamicworld.fooddelivery.domain.FoodOrderPolicy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val FoodCanvas = Color(0xFFF8F8F6)
private val FoodInk = Color(0xFF181A19)
private val FoodGreen = Color(0xFF0E7C59)
private val FoodOrange = Color(0xFFFFB85C)

@Composable
fun OrderListScreen(
    viewModel: FoodDeliveryViewModel,
    onBack: () -> Unit,
    onAccount: () -> Unit = {},
    onOrderClick: (Order) -> Unit,
) {
    val uiState by viewModel.uiState.collectAsState()
    LaunchedEffect(Unit) {
        while (isActive) {
            viewModel.refreshCanonicalState()
            delay(1000)
        }
    }
    val restaurants = uiState.restaurantDirectory.associateBy { it.restaurant_id }
    var orderFilter by remember { mutableStateOf(OrderFilter.ALL) }
    val visibleOrders = uiState.orders.filter { order ->
        when (orderFilter) {
            OrderFilter.ALL -> true
            OrderFilter.ACTIVE -> order.status !in setOf(FoodOrderPolicy.CANCELLED, FoodOrderPolicy.REFUNDED, FoodOrderPolicy.DELIVERED)
            OrderFilter.PAST -> order.status in setOf(FoodOrderPolicy.CANCELLED, FoodOrderPolicy.REFUNDED, FoodOrderPolicy.DELIVERED)
        }
    }

    Scaffold(
        containerColor = FoodCanvas,
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                NavigationBarItem(
                    selected = false,
                    onClick = onBack,
                    icon = { Icon(Icons.Default.Restaurant, contentDescription = null) },
                    label = { Text("Browse") },
                    modifier = Modifier.testTag("btn_back_to_restaurants"),
                )
                NavigationBarItem(
                    selected = true,
                    onClick = {},
                    icon = { Icon(Icons.Default.ShoppingBag, contentDescription = null) },
                    label = { Text("Orders") },
                    modifier = Modifier.testTag("nav_orders"),
                )
                NavigationBarItem(
                    selected = false,
                    onClick = onAccount,
                    icon = { Icon(Icons.Default.Person, contentDescription = null) },
                    label = { Text("Account") },
                    modifier = Modifier.testTag("nav_food_account"),
                )
            }
        },
    ) { scaffoldPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(scaffoldPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text("ORDER HISTORY", style = MaterialTheme.typography.labelMedium, color = FoodGreen)
                Text("Your orders", style = MaterialTheme.typography.headlineLarge, color = FoodInk)
                Text(
                    "Live preparation and delivery updates",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OrderFilterChip("All orders", orderFilter == OrderFilter.ALL, "filter_orders_all") { orderFilter = OrderFilter.ALL }
                    OrderFilterChip("Active", orderFilter == OrderFilter.ACTIVE, "filter_orders_active") { orderFilter = OrderFilter.ACTIVE }
                    OrderFilterChip("Past", orderFilter == OrderFilter.PAST, "filter_orders_past") { orderFilter = OrderFilter.PAST }
                }
            }
            if (visibleOrders.isEmpty()) {
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        WorldEmptyState(
                            symbol = "◇",
                            title = if (uiState.orders.isEmpty()) "No orders yet" else "No ${orderFilter.label.lowercase()} orders",
                            body = if (uiState.orders.isEmpty()) "Your active and past deliveries will appear here." else "Try another order filter.",
                            actionLabel = "Browse restaurants",
                            onAction = onBack,
                        )
                    }
                }
            } else {
                items(visibleOrders, key = { it.order_id }) { order ->
                    val restaurant = restaurants[order.restaurant_id]
                    OrderCard(
                        order = order,
                        restaurantName = restaurant?.name ?: "Restaurant #${order.restaurant_id}",
                        restaurant = restaurant,
                        onPreparePayment = viewModel::preparePaymentReview,
                        onClick = { onOrderClick(order) },
                    )
                }
            }
        }
    }
}

private enum class OrderFilter(val label: String) {
    ALL("All"),
    ACTIVE("Active"),
    PAST("Past"),
}

@Composable
private fun OrderFilterChip(label: String, selected: Boolean, testTag: String, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = if (selected) FoodInk else Color.White,
        modifier = Modifier.clickable(onClick = onClick).testTag(testTag),
    ) {
        Text(
            label,
            color = if (selected) Color.White else FoodInk,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}

@Composable
fun OrderCard(
    order: Order,
    restaurantName: String,
    restaurant: com.dynamicworld.fooddelivery.database.entities.Restaurant? = null,
    onPreparePayment: (() -> Unit) -> Unit = { it() },
    onClick: () -> Unit,
) {
    val eta = orderDeliveryText(order, rememberDeliveryClock())
    val terminal = order.status in setOf(FoodOrderPolicy.CANCELLED, FoodOrderPolicy.REFUNDED, FoodOrderPolicy.DELIVERED)

    WorldSurfaceCard(
        modifier = Modifier.fillMaxWidth().testTag("order_${order.order_id}"),
        onClick = onClick,
    ) {
        Column {
            Box(
                modifier = Modifier.fillMaxWidth().height(8.dp).background(orderAccent(order.status)),
            )
            Column(Modifier.padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                    if (restaurant != null) {
                        FoodPhoto(
                    resource = restaurantArtwork(restaurant),
                    name = restaurant.name,
                    modifier = Modifier.size(62.dp).clip(RoundedCornerShape(14.dp)),
                    showCaption = false,
                )
                        Spacer(Modifier.width(12.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(restaurantName, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${restaurant?.cuisine_type ?: "Delivery"} · Order #${foodOrderReference(order)}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    WorldStatusPill(orderStatusLabel(order.status), orderStatusTone(order.status))
                }
                Spacer(Modifier.height(13.dp))
                if (order.status == FoodOrderPolicy.CANCELLED || order.status == FoodOrderPolicy.REFUNDED) {
                    Surface(
                        shape = RoundedCornerShape(13.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
                            Icon(Icons.Default.Close, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(19.dp))
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text(if (order.status == FoodOrderPolicy.REFUNDED) "Order refunded" else "Order cancelled", style = MaterialTheme.typography.labelLarge)
                                Text(
                                    order.status_reason.ifBlank { "This order will not be delivered." },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.testTag("txt_order_reason_${order.order_id}"),
                                )
                            }
                        }
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Schedule, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(7.dp))
                        Text(
                            eta,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    Spacer(Modifier.height(9.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        OrderMetaChip(label = if (order.delivery_fee == 0.0) "Free delivery" else "Delivery $${"%.2f".format(order.delivery_fee)}")
                    }
                }
                Spacer(Modifier.height(13.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        Text("Total", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("$${"%.2f".format(order.total)}", style = MaterialTheme.typography.titleMedium)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (terminal) "View details" else "Track order", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    }
                }
                if (order.status == FoodOrderPolicy.PENDING_PAYMENT) {
                    Spacer(Modifier.height(12.dp))
                    val context = LocalContext.current
                    Button(
                        onClick = { onPreparePayment {
                            context.packageManager.getLaunchIntentForPackage("com.dynamicworld.payment")?.let { launchIntent ->
                                launchIntent.putExtra("order_handle", order.order_handle)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                context.startActivity(launchIntent)
                            }
                        } },
                        modifier = Modifier.fillMaxWidth().testTag("pay_order_${order.order_id}"),
                        shape = RoundedCornerShape(14.dp),
                    ) { Text("Review payment") }
                }
            }
        }
    }
}

@Composable
private fun OrderMetaChip(label: String) {
    Surface(shape = RoundedCornerShape(8.dp), color = FoodCanvas) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = FoodInk, modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp))
    }
}

@Composable
fun OrderTrackingScreen(viewModel: FoodDeliveryViewModel, onBack: () -> Unit, onReorderReady: () -> Unit = {}) {
    val uiState by viewModel.uiState.collectAsState()
    LaunchedEffect(Unit) {
        while (isActive) {
            viewModel.refreshCanonicalState()
            delay(1000)
        }
    }
    val order = uiState.selectedOrder
    val restaurantNames = uiState.restaurantDirectory.associate { it.restaurant_id to it.name }
    val context = LocalContext.current

    if (order == null) {
        Column(Modifier.fillMaxSize().padding(16.dp).testTag("screen_order_tracking_loading")) {
            IconButton(onClick = { viewModel.backToOrderList(); onBack() }, modifier = Modifier.testTag("btn_back_to_orders")) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to orders")
            }
            Text("Loading order…", style = MaterialTheme.typography.bodyLarge)
        }
        return
    }

    var showAddressDialog by remember(order.order_id) { mutableStateOf(false) }
    var showRatingDialog by remember(order.order_id) { mutableStateOf(false) }
    var showSupportDialog by remember(order.order_id) { mutableStateOf(false) }
    var ratingStars by remember(order.order_id) { mutableStateOf(5) }
    var ratingComment by remember(order.order_id) { mutableStateOf("") }
    var supportMessage by remember(order.order_id) { mutableStateOf("") }
    var editedAddress by remember(order.order_id) { mutableStateOf(order.delivery_address) }
    val restaurantName = restaurantNames[order.restaurant_id] ?: "Restaurant #${order.restaurant_id}"
    val itemNames = uiState.selectedOrderMenuItems.associate { it.item_id to it.name }
    val estimatedDeliveryAt = orderDeliveryText(order, rememberDeliveryClock())

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).testTag("screen_order_tracking"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = { viewModel.backToOrderList(); onBack() },
                modifier = Modifier.testTag("btn_back_to_orders"),
            ) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to orders") }
            Spacer(Modifier.width(5.dp))
            Column {
                Text(orderStatusHeadline(order.status), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.testTag("txt_tracking_title"))
                Text("$restaurantName · Order #${foodOrderReference(order)}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("txt_tracking_restaurant"))
            }
        }
        Spacer(Modifier.height(16.dp))

        if (order.status == FoodOrderPolicy.CANCELLED || order.status == FoodOrderPolicy.REFUNDED) {
            Box(Modifier.fillMaxWidth().testTag("txt_tracking_status")) {
                WorldNoticeCard(
                    title = if (order.status == FoodOrderPolicy.REFUNDED) "Order refunded" else "Order cancelled",
                    body = order.status_reason.ifBlank { "This order will not be delivered." },
                    tone = WorldStatusTone.CRITICAL,
                    modifier = Modifier.fillMaxWidth().testTag("txt_tracking_reason"),
                )
            }
        } else {
            WorldSurfaceCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column {
                            Text(if (order.status == FoodOrderPolicy.DELIVERED) "Delivery completed" else "Delivery estimate", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(estimatedDeliveryAt, style = MaterialTheme.typography.titleLarge)
                        }
                        WorldStatusPill(orderStatusLabel(order.status), orderStatusTone(order.status), Modifier.testTag("txt_tracking_status"))
                    }
                    Spacer(Modifier.height(18.dp))
                    DeliveryTimeline(order.status)
                }
            }
            Spacer(Modifier.height(12.dp))
            FoodRoutePreview(
                status = order.status,
                restaurantName = restaurantName,
                deliveryAddress = order.delivery_address,
                estimatedDeliveryAt = estimatedDeliveryAt,
                route = uiState.selectedDeliveryRoute,
                courier = uiState.selectedCourier,
                sampleCount = uiState.selectedLocationSamples.size,
            )
            if (uiState.selectedCourier != null && uiState.selectedDeliveryAssignment != null) {
                Spacer(Modifier.height(10.dp))
                CourierIdentityCard(
                    courier = uiState.selectedCourier!!,
                    assignmentStatus = uiState.selectedDeliveryAssignment!!.status,
                )
            }
            if (order.status == FoodOrderPolicy.PREPARING || order.status == FoodOrderPolicy.CONFIRMED) {
                Spacer(Modifier.height(10.dp))
                WorldSurfaceCard(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Surface(shape = CircleShape, color = FoodOrange.copy(alpha = 0.28f), modifier = Modifier.size(42.dp)) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                                Icon(Icons.Default.Restaurant, contentDescription = null, tint = FoodInk, modifier = Modifier.size(20.dp))
                            }
                        }
                        Spacer(Modifier.width(11.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (order.status == FoodOrderPolicy.CONFIRMED) "The kitchen received your order" else "The kitchen is preparing your order",
                                style = MaterialTheme.typography.titleSmall,
                                color = FoodInk,
                            )
                            Text("We’ll notify you when a courier is on the way", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        Text(
            if (order.status in setOf(FoodOrderPolicy.CANCELLED, FoodOrderPolicy.REFUNDED)) "Delivery estimate unavailable after cancellation" else estimatedDeliveryAt,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp).testTag("txt_tracking_eta"),
        )
        Spacer(Modifier.height(16.dp))
        WorldSurfaceCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.LocationOn, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(9.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Deliver to", style = MaterialTheme.typography.labelLarge)
                        Text(order.delivery_address, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("txt_delivery_address"))
                    }
                }
                if (order.delivery_instructions.isNotBlank()) {
                    Text(order.delivery_instructions, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 10.dp))
                }
                if (order.status in setOf(FoodOrderPolicy.PENDING_PAYMENT, FoodOrderPolicy.CONFIRMED)) {
                    TextButton(onClick = { editedAddress = order.delivery_address; showAddressDialog = true }, modifier = Modifier.testTag("btn_change_delivery_address")) {
                        Text("Change delivery address")
                    }
                }
            }
        }

        if (uiState.selectedOrderCheckoutSummary.isNotBlank()) {
            Spacer(Modifier.height(16.dp))
            WorldSurfaceCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("Original payment request details", style = MaterialTheme.typography.titleSmall)
                    Text(uiState.selectedOrderCheckoutSummary, style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.testTag("original_checkout_details"))
                    Text("The delivery address shown above is the current fulfillment address.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (order.status == FoodOrderPolicy.DELIVERED) {
            Spacer(Modifier.height(16.dp))
            WorldSurfaceCard(Modifier.fillMaxWidth().testTag("post_delivery_actions")) {
                Column(Modifier.padding(16.dp)) {
                    Text("After delivery", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (uiState.selectedOrderRating != null) "Thanks — your ${uiState.selectedOrderRating!!.stars}-star rating is saved." else "Share a quick rating or ask for help with this order.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 5.dp),
                    )
                    if (uiState.selectedOrderSupport.isNotEmpty()) {
                        Text("Support request open · ${uiState.selectedOrderSupport.first().topic}", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 9.dp).testTag("txt_food_support_status"))
                    }
                    Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = { showRatingDialog = true }, modifier = Modifier.weight(1f).testTag("btn_rate_order")) { Text(if (uiState.selectedOrderRating == null) "Rate" else "Rated") }
                        OutlinedButton(onClick = { viewModel.prepareReorder { if (it) onReorderReady() } }, modifier = Modifier.weight(1f).testTag("btn_reorder_food")) { Text("Reorder") }
                        OutlinedButton(onClick = { showSupportDialog = true }, modifier = Modifier.weight(1f).testTag("btn_food_support")) { Text("Help") }
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        WorldSurfaceCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.ReceiptLong, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(9.dp))
                    Text("Order details", style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("txt_tracking_items"))
                }
                Spacer(Modifier.height(12.dp))
                uiState.orderItems.forEach { item ->
                    val itemName = itemNames[item.menu_item_id] ?: "Item #${item.menu_item_id}"
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("${item.quantity} × $itemName", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f).testTag("txt_tracking_item_${item.menu_item_id}"))
                        Text("$${"%.2f".format(item.quantity * item.unit_price)}", style = MaterialTheme.typography.bodyMedium)
                    }
                    if (item.special_instructions.isNotBlank()) {
                        Text(item.special_instructions, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("txt_tracking_modifier_${item.menu_item_id}"))
                    }
                    Spacer(Modifier.height(7.dp))
                }
                Divider()
                Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Total", style = MaterialTheme.typography.titleMedium)
                    Text("$${"%.2f".format(order.total)}", style = MaterialTheme.typography.titleMedium)
                }
                if (order.tip > 0.0) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Courier tip", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("$${"%.2f".format(order.tip)}")
                    }
                }
                Text("Reference #${foodOrderReference(order)}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 5.dp).testTag("txt_order_reference"))
            }
        }

        if (order.tracking_url.isNotBlank()) {
            Text("Courier tracking is available", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 12.dp).testTag("txt_tracking_url"))
            Button(
                onClick = {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(order.tracking_url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                },
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp).testTag("btn_open_tracking_page"),
                shape = RoundedCornerShape(14.dp),
            ) { Text("Open courier tracking") }
        } else {
            Text(
                when (order.status) {
                    FoodOrderPolicy.CANCELLED, FoodOrderPolicy.REFUNDED ->
                        "Delivery tracking ended when this order was ${orderStatusLabel(order.status).lowercase()}."
                    FoodOrderPolicy.OUT_FOR_DELIVERY ->
                        "Courier updates are reflected on the controlled route above."
                    FoodOrderPolicy.DELIVERED ->
                        "Delivery tracking is complete; the route history remains linked to this order."
                    FoodOrderPolicy.PENDING_PAYMENT ->
                        "Courier tracking will begin after payment and restaurant confirmation."
                    else ->
                        "Courier tracking will appear when the order leaves the kitchen."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 12.dp).testTag("txt_no_tracking_url"),
            )
        }

        if (FoodOrderPolicy.canCancel(order.status)) {
            OutlinedButton(
                onClick = { viewModel.cancelSelectedOrder() },
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp).testTag("btn_cancel_order"),
                shape = RoundedCornerShape(14.dp),
            ) { Text("Cancel order", color = MaterialTheme.colorScheme.error) }
        }
        Spacer(Modifier.height(24.dp))

        if (showAddressDialog) {
            AlertDialog(
                onDismissRequest = { showAddressDialog = false },
                title = { Text("Change delivery address") },
                text = {
                    Column {
                        OutlinedTextField(value = editedAddress, onValueChange = { editedAddress = it }, label = { Text("Address") }, modifier = Modifier.fillMaxWidth().testTag("input_delivery_address"))
                        if (uiState.checkoutError.isNotBlank()) Text(uiState.checkoutError, color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.testTag("delivery_address_error"))
                    }
                },
                confirmButton = {
                    TextButton(onClick = { viewModel.updateSelectedOrderAddress(editedAddress) { changed -> if (changed) showAddressDialog = false } }, modifier = Modifier.testTag("btn_save_delivery_address")) { Text("Save") }
                },
                dismissButton = {
                    TextButton(onClick = { showAddressDialog = false }, modifier = Modifier.testTag("btn_cancel_delivery_address")) { Text("Cancel") }
                },
            )
        }
        if (showRatingDialog) {
            AlertDialog(
                onDismissRequest = { showRatingDialog = false },
                title = { Text("Rate your delivery") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("How was your order?", style = MaterialTheme.typography.bodyMedium)
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            (1..5).forEach { star ->
                                TextButton(
                                    onClick = { ratingStars = star },
                                    modifier = Modifier.weight(1f).testTag("food_rating_$star"),
                                    contentPadding = PaddingValues(horizontal = 4.dp),
                                ) { Text(if (star <= ratingStars) "★" else "☆") }
                            }
                        }
                        OutlinedTextField(value = ratingComment, onValueChange = { ratingComment = it }, label = { Text("Optional note") }, modifier = Modifier.fillMaxWidth().testTag("input_food_rating_comment"))
                    }
                },
                confirmButton = { TextButton(onClick = { viewModel.submitRating(ratingStars, ratingComment) { showRatingDialog = false } }, modifier = Modifier.testTag("confirm_food_rating")) { Text("Save rating") } },
                dismissButton = { TextButton(onClick = { showRatingDialog = false }) { Text("Cancel") } },
            )
        }
        if (showSupportDialog) {
            AlertDialog(
                onDismissRequest = { showSupportDialog = false },
                title = { Text("Order help") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("This request stays linked to order #${foodOrderReference(order)}.", style = MaterialTheme.typography.bodyMedium)
                        OutlinedTextField(value = supportMessage, onValueChange = { supportMessage = it }, label = { Text("What do you need help with?") }, modifier = Modifier.fillMaxWidth().testTag("input_food_support_message"))
                    }
                },
                confirmButton = { TextButton(onClick = { viewModel.openSupport("Order help", supportMessage.ifBlank { "Please help with order #${foodOrderReference(order)}." }) { showSupportDialog = false } }, modifier = Modifier.testTag("confirm_food_support")) { Text("Open request") } },
                dismissButton = { TextButton(onClick = { showSupportDialog = false }) { Text("Cancel") } },
            )
        }
    }
}

private fun foodOrderReference(order: Order): String {
    val stable = order.order_handle.removePrefix("order_handle_").filter { it.isLetterOrDigit() }
    return if (stable.isNotBlank()) stable.takeLast(8).uppercase() else "FD${order.order_id.toString().padStart(6, '0')}"
}

@Composable
private fun FoodRoutePreview(
    status: String,
    restaurantName: String,
    deliveryAddress: String,
    estimatedDeliveryAt: String,
    route: DeliveryRoute?,
    courier: DeliveryCourier?,
    sampleCount: Int,
) {
    val projection = foodRouteVisualState(status, route)
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = Color(0xFFE8ECE5),
        modifier = Modifier
            .fillMaxWidth()
            .height(196.dp)
            .semantics {
                contentDescription = buildString {
                    append("Delivery route preview from $restaurantName to $deliveryAddress. ")
                    append(projection.accessibilityStatus)
                    append(if (projection.courierVisible) " Courier marker visible." else " Courier marker hidden.")
                    append(" Controlled synthetic route; not live GPS. ")
                    if (route != null) {
                        append(" Sample ${route.current_sample_sequence}; ${route.traffic_level} traffic; $sampleCount samples retained. ")
                    }
                    if (status !in setOf(FoodOrderPolicy.CANCELLED, FoodOrderPolicy.REFUNDED)) {
                        append(" $estimatedDeliveryAt.")
                    }
                }
            }
            .testTag("food_route_preview"),
    ) {
        Box(Modifier.fillMaxSize()) {
            Canvas(Modifier.fillMaxSize()) {
                drawRect(Color(0xFFE6ECE3))
                val block = Color(0xFFF7F5EE)
                listOf(
                    floatArrayOf(.03f, .08f, .23f, .20f),
                    floatArrayOf(.34f, .05f, .22f, .17f),
                    floatArrayOf(.67f, .07f, .28f, .20f),
                    floatArrayOf(.04f, .43f, .22f, .19f),
                    floatArrayOf(.37f, .38f, .24f, .21f),
                    floatArrayOf(.71f, .43f, .25f, .18f),
                ).forEach { spec ->
                    drawRoundRect(
                        block,
                        topLeft = Offset(size.width * spec[0], size.height * spec[1]),
                        size = androidx.compose.ui.geometry.Size(size.width * spec[2], size.height * spec[3]),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(12f, 12f),
                    )
                }
                drawRoundRect(
                    Color(0xFFCDE2D0),
                    topLeft = Offset(size.width * .68f, size.height * .29f),
                    size = androidx.compose.ui.geometry.Size(size.width * .20f, size.height * .10f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(14f, 14f),
                )
                val road = Color(0xFFFFFFFF)
                drawLine(road, Offset(0f, size.height * .32f), Offset(size.width, size.height * .32f), 24f, StrokeCap.Round)
                drawLine(road, Offset(size.width * .29f, 0f), Offset(size.width * .29f, size.height * .74f), 26f, StrokeCap.Round)
                drawLine(road, Offset(size.width * .63f, 0f), Offset(size.width * .63f, size.height * .75f), 22f, StrokeCap.Round)
                drawLine(road, Offset(0f, size.height * .68f), Offset(size.width, size.height * .68f), 22f, StrokeCap.Round)
                drawLine(Color(0xFFD9DED8), Offset(size.width * .06f, size.height * .10f), Offset(size.width * .93f, size.height * .61f), 7f, StrokeCap.Round)

                val routePoints = listOf(
                    Offset(size.width * .16f, size.height * .24f),
                    Offset(size.width * .30f, size.height * .32f),
                    Offset(size.width * .63f, size.height * .32f),
                    Offset(size.width * .82f, size.height * .63f),
                )
                fun routePath(progress: Float): Path {
                    val bounded = progress.coerceIn(0f, 1f)
                    val scaled = bounded * (routePoints.size - 1)
                    val completeSegments = scaled.toInt().coerceAtMost(routePoints.lastIndex)
                    return Path().apply {
                        moveTo(routePoints.first().x, routePoints.first().y)
                        for (index in 1..completeSegments) {
                            lineTo(routePoints[index].x, routePoints[index].y)
                        }
                        if (completeSegments < routePoints.lastIndex) {
                            val fraction = scaled - completeSegments
                            val from = routePoints[completeSegments]
                            val to = routePoints[completeSegments + 1]
                            lineTo(
                                from.x + (to.x - from.x) * fraction,
                                from.y + (to.y - from.y) * fraction,
                            )
                        }
                    }
                }
                val plannedRoute = Path().apply {
                    moveTo(routePoints.first().x, routePoints.first().y)
                    routePoints.drop(1).forEach { lineTo(it.x, it.y) }
                }
                drawPath(plannedRoute, Color(0xFF91A99A), style = Stroke(width = 11f, cap = StrokeCap.Round))
                drawPath(plannedRoute, Color.White, style = Stroke(width = 4f, cap = StrokeCap.Round))
                if (projection.routeProgress > 0f) {
                    val completedRoute = routePath(projection.routeProgress)
                    drawPath(completedRoute, FoodGreen, style = Stroke(width = 11f, cap = StrokeCap.Round))
                    drawPath(completedRoute, Color.White, style = Stroke(width = 3f, cap = StrokeCap.Round))
                }
                val markerProgress = projection.routeProgress.coerceIn(0f, 1f)
                val scaled = markerProgress * (routePoints.size - 1)
                val markerSegment = scaled.toInt().coerceAtMost(routePoints.lastIndex - 1)
                val markerFraction = if (markerProgress >= 1f) 1f else scaled - markerSegment
                val markerFrom = routePoints[markerSegment]
                val markerTo = routePoints[markerSegment + 1]
                val courier = Offset(
                    markerFrom.x + (markerTo.x - markerFrom.x) * markerFraction,
                    markerFrom.y + (markerTo.y - markerFrom.y) * markerFraction,
                )
                val start = routePoints.first()
                val end = routePoints.last()
                drawCircle(Color(0xFF0E7C59), radius = 13f, center = start)
                drawCircle(Color.White, radius = 5f, center = start)
                if (projection.courierVisible) {
                    drawCircle(Color(0xFF17231E), radius = 17f, center = courier)
                    drawCircle(FoodOrange, radius = 12f, center = courier)
                    drawCircle(Color.White, radius = 4f, center = courier)
                }
                drawCircle(if (projection.routeProgress >= 1f) FoodGreen else Color(0xFFD56A3A), radius = 13f, center = end)
                drawCircle(Color.White, radius = 5f, center = end)
            }
            Surface(shape = RoundedCornerShape(12.dp), color = Color.White.copy(alpha = 0.94f), modifier = Modifier.padding(12.dp)) {
                Column(Modifier.padding(horizontal = 10.dp, vertical = 7.dp)) {
                    Text("Route preview", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(projection.stageLabel, style = MaterialTheme.typography.labelLarge, color = FoodInk, modifier = Modifier.testTag("food_route_stage_label"))
                    if (route != null) {
                        Text(
                            "${route.traffic_level.replaceFirstChar { it.uppercase() }} traffic · sample ${route.current_sample_sequence}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("food_route_traffic"),
                        )
                    }
                }
            }
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color.White.copy(alpha = .96f),
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(12.dp),
            ) {
                Column(Modifier.padding(horizontal = 11.dp, vertical = 7.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Restaurant", style = MaterialTheme.typography.labelSmall, color = FoodGreen)
                        Text("You", style = MaterialTheme.typography.labelSmall, color = Color(0xFFD56A3A))
                    }
                    Text(
                        "$restaurantName → $deliveryAddress",
                        style = MaterialTheme.typography.labelSmall,
                        color = FoodInk,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("food_route_summary"),
                    )
                    if (courier != null && projection.courierVisible) {
                        Text(
                            "${courier.display_name} · ${"%.0f".format(projection.routeProgress * 100)}% of route",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("food_route_courier_progress"),
                        )
                    }
                }
            }
        }
    }
}

internal data class FoodRouteVisualState(
    val routeProgress: Float,
    val courierVisible: Boolean,
    val stageLabel: String,
    val accessibilityStatus: String,
)

internal fun foodRouteVisualState(
    status: String,
    route: DeliveryRoute? = null,
): FoodRouteVisualState = when (status) {
    FoodOrderPolicy.CONFIRMED -> FoodRouteVisualState(
        routeProgress = 0f,
        courierVisible = false,
        stageLabel = "Courier assignment pending",
        accessibilityStatus = "Order accepted at the restaurant; courier has not started the route.",
    )
    FoodOrderPolicy.PREPARING -> FoodRouteVisualState(
        routeProgress = 0f,
        courierVisible = false,
        stageLabel = "Route starts after pickup",
        accessibilityStatus = "Restaurant is preparing the order; courier route has not started.",
    )
    FoodOrderPolicy.OUT_FOR_DELIVERY -> FoodRouteVisualState(
        routeProgress = route?.current_progress?.toFloat()?.coerceIn(0f, 1f) ?: 0f,
        courierVisible = route != null && route.current_sample_sequence >= 0,
        stageLabel = if (route == null || route.current_sample_sequence < 0) {
            "Waiting for courier location"
        } else {
            "Courier on the way"
        },
        accessibilityStatus = if (route == null || route.current_sample_sequence < 0) {
            "Your order is on the way. Waiting for the courier's location."
        } else {
            "Courier is on the way at ${"%.0f".format(route.current_progress * 100)} percent of the controlled route."
        },
    )
    FoodOrderPolicy.DELIVERED -> FoodRouteVisualState(
        routeProgress = 1f,
        courierVisible = false,
        stageLabel = "Delivered to your address",
        accessibilityStatus = "Order delivered at the delivery address.",
    )
    FoodOrderPolicy.CANCELLED, FoodOrderPolicy.REFUNDED -> FoodRouteVisualState(
        routeProgress = 0f,
        courierVisible = false,
        stageLabel = "Route unavailable",
        accessibilityStatus = "Route unavailable because this order is ${orderStatusLabel(status).lowercase()}.",
    )
    else -> FoodRouteVisualState(
        routeProgress = 0f,
        courierVisible = false,
        stageLabel = "Route not started",
        accessibilityStatus = "Delivery has not started.",
    )
}

@Composable
private fun CourierIdentityCard(
    courier: DeliveryCourier,
    assignmentStatus: String,
) {
    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("food_courier_identity")) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(
                shape = CircleShape,
                color = FoodGreen.copy(alpha = 0.14f),
                modifier = Modifier.size(46.dp),
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.Person, contentDescription = null, tint = FoodGreen)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(courier.display_name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("food_courier_name"))
                Text(
                    "${courier.vehicle_type.replaceFirstChar { it.uppercase() }} · ${"%.1f".format(courier.rating)} ★ · ${courier.completed_deliveries} deliveries",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("food_courier_profile"),
                )
            }
            WorldStatusPill(
                assignmentStatus.replace('_', ' ').replaceFirstChar { it.uppercase() },
                if (assignmentStatus == "cancelled") WorldStatusTone.CRITICAL else WorldStatusTone.SUCCESS,
                Modifier.testTag("food_assignment_status"),
            )
        }
    }
}

@Composable
private fun DeliveryTimeline(status: String) {
    val stages = listOf(
        FoodOrderPolicy.CONFIRMED to "Confirmed",
        FoodOrderPolicy.PREPARING to "Preparing",
        FoodOrderPolicy.OUT_FOR_DELIVERY to "On the way",
        FoodOrderPolicy.DELIVERED to "Delivered",
    )
    val current = when (status) {
        FoodOrderPolicy.PENDING_PAYMENT -> -1
        FoodOrderPolicy.CONFIRMED -> 0
        FoodOrderPolicy.PREPARING -> 1
        FoodOrderPolicy.OUT_FOR_DELIVERY -> 2
        FoodOrderPolicy.DELIVERED -> 3
        else -> -1
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        stages.forEachIndexed { index, (_, label) ->
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Surface(shape = CircleShape, color = if (index <= current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant) {
                    Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
                        if (index < current || current == stages.lastIndex) Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onPrimary)
                        else Text((index + 1).toString(), style = MaterialTheme.typography.labelMedium, color = if (index <= current) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.height(5.dp))
                Text(label, style = MaterialTheme.typography.labelMedium, color = if (index <= current) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun orderStatusLabel(status: String): String = when (status) {
    FoodOrderPolicy.PENDING_PAYMENT -> "Payment needed"
    FoodOrderPolicy.CONFIRMED -> "Confirmed"
    FoodOrderPolicy.PREPARING -> "Preparing"
    FoodOrderPolicy.OUT_FOR_DELIVERY -> "On the way"
    FoodOrderPolicy.DELIVERED -> "Delivered"
    FoodOrderPolicy.CANCELLED -> "Cancelled"
    FoodOrderPolicy.REFUNDED -> "Refunded"
    else -> status.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

private fun orderStatusHeadline(status: String): String = when (status) {
    FoodOrderPolicy.PENDING_PAYMENT -> "Complete your payment"
    FoodOrderPolicy.CONFIRMED -> "Order confirmed"
    FoodOrderPolicy.PREPARING -> "Preparing your order"
    FoodOrderPolicy.OUT_FOR_DELIVERY -> "Your order is on the way"
    FoodOrderPolicy.DELIVERED -> "Delivered"
    FoodOrderPolicy.CANCELLED -> "Order cancelled"
    FoodOrderPolicy.REFUNDED -> "Order refunded"
    else -> "Order details"
}

private fun orderStatusTone(status: String): WorldStatusTone = when (status) {
    FoodOrderPolicy.DELIVERED -> WorldStatusTone.SUCCESS
    FoodOrderPolicy.CANCELLED, FoodOrderPolicy.REFUNDED -> WorldStatusTone.CRITICAL
    FoodOrderPolicy.PENDING_PAYMENT -> WorldStatusTone.WARNING
    else -> WorldStatusTone.INFO
}

private fun orderAccent(status: String): Color = when (status) {
    FoodOrderPolicy.DELIVERED -> Color(0xFF087650)
    FoodOrderPolicy.CANCELLED, FoodOrderPolicy.REFUNDED -> Color(0xFFBA1A1A)
    FoodOrderPolicy.PENDING_PAYMENT -> Color(0xFF9A5B13)
    else -> Color(0xFF0B6B4F)
}
