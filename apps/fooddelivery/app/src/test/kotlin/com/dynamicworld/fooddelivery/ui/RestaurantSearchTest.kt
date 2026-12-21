package com.dynamicworld.fooddelivery.ui

import com.dynamicworld.fooddelivery.database.entities.MenuItem
import com.dynamicworld.fooddelivery.database.entities.Restaurant
import org.junit.Assert.*
import org.junit.Test

class RestaurantSearchTest {
    private val restaurant = Restaurant(1, "Green Kitchen", "Asian", rating = 4.5,
        delivery_time_min = 20, delivery_fee = 2.0, min_order = 0.0)
    private fun dish(id: Long, name: String, restaurantId: Long = 1) =
        MenuItem(id, restaurantId, name, "Prepared fresh", 10.0, "Main")
    @Test fun matchesDishAndRestaurantAndCurrentUpdates() {
        val item = dish(1, "Chicken rice bowl")
        assertTrue(restaurant.matchesRestaurantSearch("鸡肉 Green", listOf(item)))
        assertFalse(restaurant.matchesRestaurantSearch("鸡肉 Green", listOf(item.copy(name = "Tofu rice bowl"))))
        assertFalse(restaurant.matchesRestaurantSearch("鸡肉 Green", emptyList()))
        assertTrue(restaurant.matchesRestaurantSearch("ASIAN kitchen", emptyList()))
    }
    @Test fun doesNotJoinDifferentRestaurantsOrDifferentDishes() {
        assertFalse(restaurant.matchesRestaurantSearch("chicken", listOf(dish(1, "Chicken", 2))))
        assertFalse(restaurant.matchesRestaurantSearch("chicken tofu", listOf(dish(1, "Chicken"), dish(2, "Tofu"))))
        assertFalse(restaurant.matchesRestaurantSearch("peanut-free chicken", listOf(dish(1, "Chicken"))))
    }
}
