package com.dynamicworld.fooddelivery.domain

import com.dynamicworld.fooddelivery.database.entities.Restaurant
import com.dynamicworld.fooddelivery.database.entities.Order

/** Business delivery offer, independent of any task, fixture or UI page. */
data class DeliveryWindow(val startAt: Long, val endAt: Long)

object DeliveryEstimatePolicy {
    const val RANGE_MINUTES = 8
    const val MINUTE_MS = 60_000L

    fun validate(restaurant: Restaurant) {
        require(restaurant.delivery_time_min > 0) { "invalid_delivery_duration" }
        val start = restaurant.delivery_window_start_at
        val end = restaurant.delivery_window_end_at
        val cutoff = restaurant.order_cutoff_at
        require((start == 0L && end == 0L && cutoff == 0L) ||
            (start > 0L && end >= start && cutoff in 0..start)) { "invalid_delivery_window" }
    }

    fun quote(restaurant: Restaurant, now: Long): DeliveryWindow? {
        validate(restaurant)
        if (!restaurant.is_open) return null
        if (restaurant.delivery_window_start_at > 0L) {
            val cutoff = restaurant.order_cutoff_at.takeIf { it > 0L } ?: restaurant.delivery_window_start_at
            if (now >= cutoff) return null
            return DeliveryWindow(restaurant.delivery_window_start_at, restaurant.delivery_window_end_at)
        }
        val start = now + restaurant.delivery_time_min * MINUTE_MS
        return DeliveryWindow(start, start + RANGE_MINUTES * MINUTE_MS)
    }

    fun forOrder(order: Order): DeliveryWindow? {
        if (order.status in setOf(FoodOrderPolicy.CANCELLED, FoodOrderPolicy.REFUNDED)) return null
        if (order.status == FoodOrderPolicy.DELIVERED) {
            return order.delivered_at.takeIf { it > 0L }?.let { DeliveryWindow(it, it) }
        }
        return if (order.estimated_delivery_start_at > 0L &&
            order.estimated_delivery_end_at >= order.estimated_delivery_start_at)
            DeliveryWindow(order.estimated_delivery_start_at, order.estimated_delivery_end_at) else null
    }
}
