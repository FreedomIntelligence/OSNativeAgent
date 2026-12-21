package com.dynamicworld.fooddelivery.ui

import com.dynamicworld.fooddelivery.database.entities.MenuItem
import com.dynamicworld.fooddelivery.database.entities.Restaurant
import com.dynamicworld.search.KeywordSearch
import com.dynamicworld.search.SearchVocabulary

/** Search restaurant metadata or a single current dish; never combine unrelated dishes. */
fun Restaurant.matchesRestaurantSearch(query: String, menu: List<MenuItem>): Boolean {
    val fields = listOf(name, cuisine_type)
    if (KeywordSearch.matches(query, fields, SearchVocabulary.food)) return true
    return menu.any { item ->
        item.restaurant_id == restaurant_id && KeywordSearch.matches(
            query, fields + listOf(item.name, item.category, item.description), SearchVocabulary.food,
        )
    }
}
