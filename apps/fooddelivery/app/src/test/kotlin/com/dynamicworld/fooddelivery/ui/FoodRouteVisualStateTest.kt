package com.dynamicworld.fooddelivery.ui

import com.dynamicworld.fooddelivery.domain.FoodOrderPolicy
import com.dynamicworld.fooddelivery.database.entities.DeliveryRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FoodRouteVisualStateTest {
    @Test
    fun `kitchen stages never invent a courier location`() {
        listOf(FoodOrderPolicy.CONFIRMED, FoodOrderPolicy.PREPARING).forEach { status ->
            val state = foodRouteVisualState(status)
            assertEquals(0f, state.routeProgress)
            assertFalse(state.courierVisible)
            assertTrue(state.accessibilityStatus.contains("has not started"))
        }
    }

    @Test
    fun `out for delivery requires a canonical sample before showing courier`() {
        val pending = foodRouteVisualState(FoodOrderPolicy.OUT_FOR_DELIVERY)
        assertFalse(pending.courierVisible)
        assertEquals(0f, pending.routeProgress)
        assertEquals("Waiting for courier location", pending.stageLabel)

        val active = foodRouteVisualState(
            FoodOrderPolicy.OUT_FOR_DELIVERY,
            DeliveryRoute(
                route_id = "route_1",
                assignment_id = "assignment_1",
                origin_label = "Restaurant",
                destination_label = "Home",
                distance_m = 3100,
                planned_duration_s = 900,
                traffic_level = "moderate",
                eta_at = 2_000L,
                current_sample_sequence = 2,
                current_progress = 0.42,
                current_latitude = 37.79,
                current_longitude = -122.40,
                resource_version = 4,
                updated_at = 1_000L,
            ),
        )
        assertTrue(active.courierVisible)
        assertEquals(0.42f, active.routeProgress)
        assertEquals("Courier on the way", active.stageLabel)

        val delivered = foodRouteVisualState(FoodOrderPolicy.DELIVERED)
        assertFalse(delivered.courierVisible)
        assertEquals(1f, delivered.routeProgress)
        assertEquals("Delivered to your address", delivered.stageLabel)
    }

    @Test
    fun `terminal cancellation exposes no route progress`() {
        listOf(FoodOrderPolicy.CANCELLED, FoodOrderPolicy.REFUNDED).forEach { status ->
            val state = foodRouteVisualState(status)
            assertEquals(0f, state.routeProgress)
            assertFalse(state.courierVisible)
            assertEquals("Route unavailable", state.stageLabel)
        }
    }
}
