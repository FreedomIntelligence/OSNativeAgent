package com.dynamicworld.fooddelivery.ui

import androidx.compose.runtime.*
import com.dynamicworld.fooddelivery.database.entities.Restaurant
import com.dynamicworld.fooddelivery.database.entities.Order
import com.dynamicworld.fooddelivery.domain.DeliveryEstimatePolicy
import com.dynamicworld.fooddelivery.domain.DeliveryWindow
import com.dynamicworld.fooddelivery.domain.FoodOrderPolicy
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun rememberDeliveryClock(): Long {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(30_000L) } }
    return now
}

internal fun formatDeliveryWindow(window: DeliveryWindow): String {
    val date = SimpleDateFormat("MMM d · HH:mm", Locale.US)
    // Include dates at both ends so a window spanning midnight stays unambiguous.
    return if (window.startAt == window.endAt) date.format(Date(window.startAt))
        else "${date.format(Date(window.startAt))}–${date.format(Date(window.endAt))}"
}

internal fun deliveryOfferText(restaurant: Restaurant?, now: Long): String {
    if (restaurant == null) return "Delivery estimate unavailable"
    if (!restaurant.is_open) return "Restaurant closed"
    val quote = DeliveryEstimatePolicy.quote(restaurant, now) ?: return "Delivery slot closed"
    return if (restaurant.delivery_window_start_at > 0L) "Scheduled delivery ${formatDeliveryWindow(quote)}"
        else "${restaurant.delivery_time_min}–${restaurant.delivery_time_min + DeliveryEstimatePolicy.RANGE_MINUTES} min"
}

@Composable
internal fun deliveryOfferText(restaurant: Restaurant): String = deliveryOfferText(restaurant, rememberDeliveryClock())

internal fun orderDeliveryText(order: Order, now: Long): String {
    if (order.status in setOf(FoodOrderPolicy.CANCELLED, FoodOrderPolicy.REFUNDED)) return "This order will not be delivered"
    val window = DeliveryEstimatePolicy.forOrder(order) ?: return "Delivery estimate unavailable"
    val time = formatDeliveryWindow(window)
    return when {
        order.status == FoodOrderPolicy.DELIVERED -> "Delivered $time"
        order.status == FoodOrderPolicy.PENDING_PAYMENT -> "Estimated $time · awaiting payment"
        window.endAt < now -> "Estimated $time · delayed, awaiting update"
        else -> "Estimated arrival $time"
    }
}
