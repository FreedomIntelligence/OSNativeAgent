package com.dynamicworld.fooddelivery.ui

import com.dynamicworld.fooddelivery.database.entities.MenuItem
import com.dynamicworld.fooddelivery.database.entities.Order
import com.dynamicworld.fooddelivery.database.entities.OrderItem
import com.dynamicworld.fooddelivery.database.entities.Restaurant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FoodDeliveryUiRefreshTest {
    @Test
    fun `database refresh replaces foreground menu cart and tracking snapshots`() {
        val staleRestaurant = restaurant(10, deliveryFee = 2.0)
        val freshRestaurant = restaurant(10, deliveryFee = 4.0)
        val staleMenu = menuItem(100, price = 12.0, stock = 5, version = 1)
        val freshMenu = menuItem(100, price = 15.0, stock = 0, version = 2)
        val staleOrder = order(9001, status = "pending_payment", version = 1)
        val freshOrder = order(
            9001,
            status = "confirmed",
            version = 2,
            reason = "Payment completed",
            trackingUrl = "https://tracking.example/9001",
        )
        val freshOrderItem = OrderItem(
            item_id = 501,
            order_id = 9001,
            menu_item_id = 100,
            quantity = 2,
            unit_price = 12.0,
        )
        val current = FoodDeliveryUiState(
            nearbyOnly = true,
            restaurants = listOf(staleRestaurant),
            restaurantDirectory = listOf(staleRestaurant),
            selectedRestaurant = staleRestaurant,
            menuItems = listOf(staleMenu),
            cart = listOf(staleMenu to 2),
            cartInstructions = mapOf(100L to "No garnish · Disposable utensils"),
            orders = listOf(staleOrder),
            selectedOrder = staleOrder,
            checkoutPhoneNumber = "13800000000",
            checkoutDeliveryAddress = "1 Market St",
            checkoutDeliveryInstructions = "Front desk",
        )

        val refreshed = reconcileFoodDeliveryUiState(
            current = current,
            observedSelectedRestaurantId = 10,
            observedSelectedOrderId = 9001,
            visibleRestaurants = listOf(freshRestaurant),
            restaurantDirectory = listOf(freshRestaurant),
            selectedRestaurant = freshRestaurant,
            selectedRestaurantMenuItems = listOf(freshMenu),
            orders = listOf(freshOrder),
            selectedOrder = freshOrder,
            selectedOrderItems = listOf(freshOrderItem),
            selectedOrderMenuItems = listOf(freshMenu),
        )

        assertEquals(freshRestaurant, refreshed.restaurants.single())
        assertEquals(true, refreshed.nearbyOnly)
        assertEquals(freshRestaurant, refreshed.selectedRestaurant)
        assertEquals(freshMenu, refreshed.menuItems.single())
        assertEquals(freshMenu, refreshed.cart.single().first)
        assertEquals(2, refreshed.cart.single().second)
        assertEquals("No garnish · Disposable utensils", refreshed.cartInstructions[100L])
        assertEquals(freshOrder, refreshed.orders.single())
        assertEquals(freshOrder, refreshed.selectedOrder)
        assertEquals(freshOrderItem, refreshed.orderItems.single())
        assertEquals("13800000000", refreshed.checkoutPhoneNumber)
        assertEquals("1 Market St", refreshed.checkoutDeliveryAddress)
        assertEquals("Front desk", refreshed.checkoutDeliveryInstructions)
    }

    @Test
    fun `database refresh does not resurrect a selection changed during the read`() {
        val latestRestaurant = restaurant(20, name = "Latest Restaurant")
        val latestMenu = menuItem(200, restaurantId = 20)
        val latestOrder = order(9002, restaurantId = 20, status = "preparing")
        val current = FoodDeliveryUiState(
            selectedRestaurant = latestRestaurant,
            menuItems = listOf(latestMenu),
            cart = listOf(latestMenu to 1),
            selectedOrder = latestOrder,
        )

        val refreshed = reconcileFoodDeliveryUiState(
            current = current,
            observedSelectedRestaurantId = 10,
            observedSelectedOrderId = 9001,
            visibleRestaurants = listOf(latestRestaurant),
            restaurantDirectory = listOf(latestRestaurant),
            selectedRestaurant = restaurant(10, name = "Old Restaurant"),
            selectedRestaurantMenuItems = listOf(menuItem(100)),
            orders = listOf(latestOrder),
            selectedOrder = order(9001, status = "confirmed"),
            selectedOrderItems = emptyList(),
            selectedOrderMenuItems = listOf(menuItem(100)),
        )

        assertEquals(latestRestaurant, refreshed.selectedRestaurant)
        assertEquals(listOf(latestMenu), refreshed.menuItems)
        assertEquals(listOf(latestMenu to 1), refreshed.cart)
        assertEquals(latestOrder, refreshed.selectedOrder)
        assertEquals(listOf(latestOrder), refreshed.orders)
    }

    @Test
    fun `database removal clears stale foreground detail state`() {
        val staleRestaurant = restaurant(10)
        val staleMenu = menuItem(100)
        val staleOrder = order(9001, status = "confirmed")
        val current = FoodDeliveryUiState(
            selectedRestaurant = staleRestaurant,
            menuItems = listOf(staleMenu),
            cart = listOf(staleMenu to 1),
            cartInstructions = mapOf(100L to "Less spicy"),
            selectedOrder = staleOrder,
            orderItems = listOf(
                OrderItem(
                    item_id = 501,
                    order_id = 9001,
                    menu_item_id = 100,
                    quantity = 1,
                    unit_price = 12.0,
                ),
            ),
            selectedOrderMenuItems = listOf(staleMenu),
        )

        val refreshed = reconcileFoodDeliveryUiState(
            current = current,
            observedSelectedRestaurantId = 10,
            observedSelectedOrderId = 9001,
            visibleRestaurants = emptyList(),
            restaurantDirectory = emptyList(),
            selectedRestaurant = null,
            selectedRestaurantMenuItems = emptyList(),
            orders = emptyList(),
            selectedOrder = null,
            selectedOrderItems = emptyList(),
            selectedOrderMenuItems = emptyList(),
        )

        assertNull(refreshed.selectedRestaurant)
        assertEquals(emptyList<MenuItem>(), refreshed.menuItems)
        assertEquals(emptyList<Pair<MenuItem, Int>>(), refreshed.cart)
        assertEquals(emptyMap<Long, String>(), refreshed.cartInstructions)
        assertNull(refreshed.selectedOrder)
        assertEquals(emptyList<OrderItem>(), refreshed.orderItems)
        assertEquals(emptyList<MenuItem>(), refreshed.selectedOrderMenuItems)
    }

    private fun restaurant(
        id: Long,
        name: String = "Green Bowl",
        deliveryFee: Double = 2.0,
    ) = Restaurant(
        restaurant_id = id,
        name = name,
        cuisine_type = "Healthy",
        service_area = "all",
        rating = 4.8,
        delivery_time_min = 25,
        delivery_fee = deliveryFee,
        min_order = 10.0,
    )

    private fun menuItem(
        id: Long,
        restaurantId: Long = 10,
        price: Double = 12.0,
        stock: Int = 5,
        version: Int = 1,
    ) = MenuItem(
        item_id = id,
        restaurant_id = restaurantId,
        name = "Chicken bowl",
        description = "Rice and vegetables",
        price = price,
        category = "Mains",
        is_available = stock > 0,
        stock_count = stock,
        resource_version = version,
        updated_at = version.toLong(),
    )

    private fun order(
        id: Long,
        restaurantId: Long = 10,
        status: String,
        version: Int = 1,
        reason: String = "",
        trackingUrl: String = "",
    ) = Order(
        order_id = id,
        restaurant_id = restaurantId,
        status = status,
        subtotal = 24.0,
        delivery_fee = 2.0,
        tax = 2.0,
        total = 28.0,
        delivery_address = "1 Market St",
        order_handle = "order_handle_$id",
        tracking_url = trackingUrl,
        status_reason = reason,
        resource_version = version,
        created_at = 1_000L,
        updated_at = version.toLong(),
    )
}
