package com.dynamicworld.fooddelivery.ui

import com.dynamicworld.fooddelivery.R
import com.dynamicworld.fooddelivery.database.entities.MenuItem
import com.dynamicworld.fooddelivery.database.entities.Restaurant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class FoodVisualsTest {
    @Test
    fun `canonical visual roles resolve to seventeen distinct bundled photographs`() {
        val roles = listOf(
            "rice_bowl",
            "pizza",
            "burger",
            "chicken_plate",
            "noodles",
            "wontons",
            "soup",
            "salad",
            "curry",
            "naan_rice",
            "avocado_toast",
            "pancakes",
            "breakfast_burrito",
            "cafe",
            "salmon",
            "dessert",
            "cold_drinks",
        )

        assertEquals(17, roles.map(::foodArtwork).toSet().size)
        assertEquals(R.drawable.food_photo_unavailable, foodArtwork("unknown_role"))
        assertEquals(foodArtwork("noodles"), foodArtwork(" NOODLES "))
    }

    @Test
    fun `restaurant and menu photography follow persisted fixture identity`() {
        val restaurant = Restaurant(
            restaurant_id = 201,
            name = "Quick Wok",
            cuisine_type = "Asian bowls",
            rating = 4.7,
            delivery_time_min = 24,
            delivery_fee = 1.99,
            min_order = 10.0,
            image_role = "noodles",
        )
        val menuItem = MenuItem(
            item_id = 2105,
            restaurant_id = 201,
            name = "Ginger Chicken Soup",
            description = "Broth, chicken and vegetables",
            price = 9.49,
            category = "Soups",
            image_role = "soup",
        )

        assertEquals(R.drawable.food_noodles_original_v1, restaurantArtwork(restaurant))
        assertEquals(R.drawable.food_photo_unavailable, menuItemArtwork(menuItem))
        assertNotEquals(restaurantArtwork(restaurant), menuItemArtwork(menuItem))
    }
    @Test
    fun `dish semantics override misleading persisted category roles`() {
        fun item(name: String, role: String = "rice_bowl") = MenuItem(
            restaurant_id = 888, name = name, description = "Freshly prepared", price = 8.0,
            category = "Menu", image_role = role,
        )
        listOf("Miso Tofu Grain Bowl", "Peanut-Free Chicken Bowl", "Lemon Lentil Bowl",
            "Vegetable Chow Mein", "Scallion Pancake", "Egg Drop Soup", "Harbor Margherita", "Little Gem Salad", "Mixed Green Salad",
            "Chana Masala", "Citrus Yogurt Parfait", "Charred Salmon Rice Bowl", "Smoked Salmon Sandwich",
            "Almond Filled Butter Croissant", "Cold Brew Latte", "Unknown Daily Special").forEach {
            assertEquals(it, R.drawable.food_photo_unavailable, menuItemArtwork(item(it, "noodles")))
        }
        assertEquals(R.drawable.food_noodles_original_v1, menuItemArtwork(item("Garlic Beef Noodles")))
        assertEquals(R.drawable.food_matcha_latte_cc0, menuItemArtwork(item("Matcha Oat Latte", "cafe")))
        assertEquals(R.drawable.food_vegetable_rice_cc0, menuItemArtwork(item("Vegetable Fried Rice")))
        assertEquals(R.drawable.food_photo_unavailable, menuItemArtwork(item("Vegetarian Bean Burger")))
        assertEquals(R.drawable.food_butter_croissant_original_v2, menuItemArtwork(item("Butter Croissant", "dessert")))
        assertEquals(R.drawable.food_garlic_knots_original_v2, menuItemArtwork(item("Garlic Knots", "pizza")))
        assertEquals(R.drawable.food_cold_brew_original_v2, menuItemArtwork(item("Cold Brew", "cold_drinks")))
        assertEquals(R.drawable.food_salmon_original_v1, menuItemArtwork(item("Herb Roast Salmon")))
        assertEquals(R.drawable.food_salad_original_v1, menuItemArtwork(item("Sesame Cucumber Salad")))
    }

}
