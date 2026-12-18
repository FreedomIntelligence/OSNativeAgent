package com.dynamicworld.fooddelivery.domain

import com.dynamicworld.fooddelivery.database.entities.Restaurant
import com.dynamicworld.fooddelivery.database.entities.Order
import org.junit.Assert.*
import org.junit.Test

class DeliveryEstimatePolicyTest {
    private val minute = 60_000L
    private fun restaurant() = Restaurant(name = "Any merchant", cuisine_type = "Meals", rating = 4.0,
        delivery_time_min = 30, delivery_fee = 2.0, min_order = 0.0)
    private fun order() = Order(restaurant_id = 1, status = FoodOrderPolicy.PREPARING,
        subtotal = 10.0, delivery_fee = 2.0, tax = 0.8, total = 12.8, delivery_address = "Selected address",
        created_at = 1_000L, estimated_delivery_start_at = 50 * minute, estimated_delivery_end_at = 58 * minute)

    @Test fun `scheduled offer stays absolute as the clock advances and closes at cutoff`() {
        val r = restaurant().copy(delivery_window_start_at = 90 * minute,
            delivery_window_end_at = 100 * minute, order_cutoff_at = 70 * minute)
        assertEquals(DeliveryWindow(90 * minute, 100 * minute), DeliveryEstimatePolicy.quote(r, 40 * minute))
        assertEquals(DeliveryEstimatePolicy.quote(r, 40 * minute), DeliveryEstimatePolicy.quote(r, 69 * minute))
        assertNull(DeliveryEstimatePolicy.quote(r, 70 * minute))
        assertNull(DeliveryEstimatePolicy.quote(r, 200 * minute))
    }
    @Test fun `ASAP quotes move with time but placed orders keep their quoted window`() {
        val first = DeliveryEstimatePolicy.quote(restaurant(), 20 * minute)!!
        val later = DeliveryEstimatePolicy.quote(restaurant(), 40 * minute)!!
        assertEquals(50 * minute, first.startAt)
        assertEquals(70 * minute, later.startAt)
        assertEquals(first, DeliveryEstimatePolicy.forOrder(order()))
    }
    @Test fun `delivery lifecycle respects the delivery estimate`() {
        assertEquals(38 * minute, FoodOrderPolicy.nextTransitionAt(FoodOrderPolicy.CONFIRMED, 20 * minute, 50 * minute))
        val pickup = FoodOrderPolicy.nextTransitionAt(FoodOrderPolicy.PREPARING, 25 * minute, 50 * minute)!!
        assertEquals(42 * minute, pickup)
        assertEquals(50 * minute, FoodOrderPolicy.nextTransitionAt(FoodOrderPolicy.OUT_FOR_DELIVERY, pickup, 50 * minute))
    }
    @Test fun `terminal orders use delivery evidence or have no delivery estimate`() {
        assertNull(DeliveryEstimatePolicy.forOrder(order().copy(status = FoodOrderPolicy.CANCELLED)))
        assertNull(DeliveryEstimatePolicy.forOrder(order().copy(status = FoodOrderPolicy.REFUNDED)))
        assertEquals(DeliveryWindow(61 * minute, 61 * minute), DeliveryEstimatePolicy.forOrder(
            order().copy(status = FoodOrderPolicy.DELIVERED, delivered_at = 61 * minute)))
    }
    @Test fun `invalid merchant windows are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            DeliveryEstimatePolicy.quote(restaurant().copy(delivery_window_start_at = 100L, delivery_window_end_at = 99L), 1L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DeliveryEstimatePolicy.quote(restaurant().copy(order_cutoff_at = 100L), 1L)
        }
    }
}
