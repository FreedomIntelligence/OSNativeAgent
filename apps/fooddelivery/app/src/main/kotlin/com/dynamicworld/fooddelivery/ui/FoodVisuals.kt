package com.dynamicworld.fooddelivery.ui

import androidx.annotation.DrawableRes
import com.dynamicworld.fooddelivery.R
import com.dynamicworld.fooddelivery.database.entities.MenuItem
import com.dynamicworld.fooddelivery.database.entities.MerchantReview
import com.dynamicworld.fooddelivery.database.entities.Restaurant

/** Restaurant roles select representative cuisine photography. Menu photographs
 * additionally require a matching dish: a legacy category default must never
 * turn tofu, chicken or an unknown dish into a photographed beef rice bowl.
 * This presentation policy is independent of task IDs and persisted schema. */
@DrawableRes
internal fun restaurantArtwork(restaurant: Restaurant): Int = foodArtwork(restaurant.image_role)

@DrawableRes
internal fun menuItemArtwork(item: MenuItem): Int {
    val name = item.name.lowercase()
    return when {
        "butter croissant" in name && listOf("filled", "almond", "chocolate").none(name::contains) -> R.drawable.food_butter_croissant_original_v2
        "garlic knots" in name -> R.drawable.food_garlic_knots_original_v2
        "cold brew" in name && listOf("latte", "cream", "milk", "mocha").none(name::contains) -> R.drawable.food_cold_brew_original_v2
        "matcha" in name && "latte" in name -> R.drawable.food_matcha_latte_cc0
        ("vegetable rice" in name || "vegetable fried rice" in name) -> R.drawable.food_vegetable_rice_cc0
        "beef" in name && ("rice" in name || "bowl" in name) -> R.drawable.food_rice_bowl_cc0
        "beef" in name && ("noodle" in name || "chow mein" in name) -> R.drawable.food_noodles_original_v1
        "wonton" in name -> R.drawable.food_wontons_original_v1
        ("squash" in name || "pumpkin" in name) && "soup" in name -> R.drawable.food_soup_original_v1
        "salad" in name && "cucumber" in name -> R.drawable.food_salad_original_v1
        "salmon" in name && listOf("rice", "bowl", "pasta", "sandwich", "salad", "sushi").none(name::contains) &&
            listOf("roast", "grilled", "plate").any(name::contains) -> R.drawable.food_salmon_original_v1
        "chicken" in name && "plate" in name -> R.drawable.food_chicken_plate_cc0
        "pepperoni" in name && "pizza" in name -> R.drawable.food_pizza_cc0
        "burger" in name && listOf("vegan", "vegetarian", "bean", "tofu").none(name::contains) -> R.drawable.food_burger_cc0
        "butter chicken" in name -> R.drawable.food_curry_original_v1
        "naan" in name && "rice" in name -> R.drawable.food_naan_rice_original_v1
        "avocado" in name && "toast" in name -> R.drawable.food_avocado_toast_original_v1
        "blueberry" in name && "pancake" in name -> R.drawable.food_pancakes_original_v1
        "breakfast burrito" in name -> R.drawable.food_breakfast_burrito_original_v1
        else -> R.drawable.food_photo_unavailable
    }
}

@DrawableRes
internal fun foodArtwork(role: String): Int = when (role.trim().lowercase()) {
    "rice_bowl" -> R.drawable.food_rice_bowl_cc0
    "pizza" -> R.drawable.food_pizza_cc0
    "burger" -> R.drawable.food_burger_cc0
    "chicken_plate" -> R.drawable.food_chicken_plate_cc0
    "noodles" -> R.drawable.food_noodles_original_v1
    "wontons" -> R.drawable.food_wontons_original_v1
    "soup" -> R.drawable.food_soup_original_v1
    "salad" -> R.drawable.food_salad_original_v1
    "curry" -> R.drawable.food_curry_original_v1
    "naan_rice" -> R.drawable.food_naan_rice_original_v1
    "avocado_toast" -> R.drawable.food_avocado_toast_original_v1
    "pancakes" -> R.drawable.food_pancakes_original_v1
    "breakfast_burrito" -> R.drawable.food_breakfast_burrito_original_v1
    "cafe" -> R.drawable.food_cafe_original_v1
    "salmon" -> R.drawable.food_salmon_original_v1
    "dessert" -> R.drawable.food_dessert_original_v1
    "cold_drinks" -> R.drawable.food_cold_drinks_original_v1
    else -> R.drawable.food_photo_unavailable
}

internal data class MerchantReviewSummary(val count: Int, val average: Double?)

internal fun merchantReviewSummary(
    restaurant: Restaurant,
    reviews: List<MerchantReview>,
): MerchantReviewSummary {
    val matching = reviews.filter { it.restaurant_id == restaurant.restaurant_id }
    return MerchantReviewSummary(
        count = matching.size,
        average = matching.takeIf { it.isNotEmpty() }?.map(MerchantReview::stars)?.average(),
    )
}

internal fun restaurantOffer(
    restaurant: Restaurant,
    reviewSummary: MerchantReviewSummary,
): String? = when {
    restaurant.delivery_fee == 0.0 -> "No delivery fee"
    reviewSummary.count >= 2 && (reviewSummary.average ?: 0.0) >= 4.5 -> "Top rated nearby"
    restaurant.delivery_window_start_at == 0L && restaurant.delivery_time_min <= 25 -> "Fast delivery"
    else -> null
}
