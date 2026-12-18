package com.phoneuse.mgaode.data

import com.dynamicworld.search.LiveSearchInstrumentation.Case
import com.dynamicworld.search.verifyLiveSearch
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test

class SearchVisibilityTest {
    private val targetContext get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val engine by lazy { SearchEngine(targetContext) }
    @Test fun currentRowsReachGuiSearch() {
        verifyLiveSearch(database(), cases(), ::search)
    }
    private fun database() = GaodeDatabase(targetContext).also { SeedLoader.load(targetContext) }.writableDatabase
    private fun cases() = listOf(
        Case("seed_pois", "name", "poi"),
        Case("seed_hotels", "name", "hotel"),
    )
    private fun search(query: String, type: String): List<Int> {
        val indexed = engine.searchIds(query, type)
        val visible = when (type) {
            "poi" -> SeedLoader.searchPOIs(targetContext, query).map { it.id }
            "hotel" -> SeedLoader.searchHotels(targetContext, query).map { it.id }
            else -> error("Unsupported search type: $type")
        }
        check(indexed == visible) { "GUI data source differs from current search results: $type" }
        return visible
    }
}
