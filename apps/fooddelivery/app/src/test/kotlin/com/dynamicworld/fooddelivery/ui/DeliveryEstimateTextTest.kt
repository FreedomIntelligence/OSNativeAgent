package com.dynamicworld.fooddelivery.ui

import com.dynamicworld.fooddelivery.database.entities.Order
import com.dynamicworld.fooddelivery.domain.DeliveryWindow
import com.dynamicworld.fooddelivery.domain.FoodOrderPolicy
import org.junit.Assert.*
import org.junit.Test

class DeliveryEstimateTextTest {
    @Test fun `past estimate reports delay and actual delivery does not remain an estimate`() {
        val order = Order(restaurant_id = 1, status = FoodOrderPolicy.PREPARING, subtotal = 10.0,
            delivery_fee = 0.0, tax = 0.8, total = 10.8, delivery_address = "Address",
            estimated_delivery_start_at = 10_000L, estimated_delivery_end_at = 20_000L)
        assertFalse(orderDeliveryText(order, 15_000L).contains("delayed"))
        assertTrue(orderDeliveryText(order, 25_000L).contains("delayed"))
        assertTrue(orderDeliveryText(order.copy(status = FoodOrderPolicy.DELIVERED, delivered_at = 30_000L), 50_000L).startsWith("Delivered "))
        assertFalse(orderDeliveryText(order.copy(status = FoodOrderPolicy.CANCELLED), 50_000L).contains("Estimated"))
    }
    @Test fun `windows spanning a day include both dates`() {
        val label = formatDeliveryWindow(DeliveryWindow(86_400_000L, 2 * 86_400_000L))
        assertTrue(label.contains("Jan 2"))
        assertTrue(label.contains("Jan 3"))
    }
}
