package com.phoneuse.mdidi.data

import com.dynamicworld.search.LiveSearchInstrumentation

class SearchVisibilityInstrumentation : LiveSearchInstrumentation() {
    private val engine by lazy { SearchEngine(targetContext) }
    override fun database() = AppDatabase(targetContext).also { SeedLoader.load(targetContext) }.writableDatabase
    override fun cases() = listOf(
        Case("seed_locations", "name", "location"),
    )
    override fun search(query: String, type: String): List<Int> {
        val indexed = engine.searchIds(query, type)
        val visible = when (type) {
            "location" -> SeedLoader.searchLocations(targetContext, query).map { it.id }
            else -> error("Unsupported search type: $type")
        }
        check(indexed == visible) { "GUI data source differs from current search results: $type" }
        return visible
    }
}
