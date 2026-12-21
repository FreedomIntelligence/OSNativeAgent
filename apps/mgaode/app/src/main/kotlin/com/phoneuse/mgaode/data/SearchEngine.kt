package com.phoneuse.mgaode.data

import android.content.Context
import com.dynamicworld.search.LiveSearch
import org.json.JSONObject

/** Bundled synonyms are vocabulary only; searchable records always come from the live database. */
class SearchEngine(private val context: Context) {
    private val synonyms: Map<String, List<String>> = runCatching {
        val json = context.assets.open("search_index.json").bufferedReader().use { it.readText() }
        val values = JSONObject(json).optJSONObject("synonyms") ?: JSONObject()
        values.keys().asSequence().associateWith { key ->
            val words = values.getJSONArray(key)
            (0 until words.length()).map { words.getString(it) }
        }
    }.getOrDefault(emptyMap())

    private fun documents(): List<LiveSearch.Document> {
        val seed = SeedLoader.load(context)
        return seed.pois.map { LiveSearch.Document("poi", it.id, listOf(it.name, it.address, it.city, it.district, it.category, it.subCategory) + it.tags) } +
            seed.hotels.map { LiveSearch.Document("hotel", it.id, listOf(it.name, it.address, it.city, it.type) + it.tags) }
    }

    fun search(query: String, typeFilter: String? = null, limit: Int = 30): List<LiveSearch.Result> =
        LiveSearch.search(documents(), query, typeFilter, limit, synonyms)

    fun searchIds(query: String, typeFilter: String? = null, limit: Int = 30): List<Int> =
        search(query, typeFilter, limit).map { it.itemId }
}
