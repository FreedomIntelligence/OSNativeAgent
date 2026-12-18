package com.phoneuse.mqq.data

import com.dynamicworld.search.LiveSearchInstrumentation

class SearchVisibilityInstrumentation : LiveSearchInstrumentation() {
    private val engine by lazy { SearchEngine(targetContext) }
    override fun database() = QQDatabase(targetContext).also { SeedLoader.load(targetContext) }.writableDatabase
    override fun cases() = listOf(
        Case("seed_contacts", "nickname", "contact"),
        Case("seed_groups", "name", "group"),
        Case("seed_qzone_posts", "content", "qzone_post"),
    )
    override fun search(query: String, type: String): List<Int> {
        val indexed = engine.searchIds(query, type)
        val visible = when (type) {
            "contact" -> SeedLoader.searchContacts(targetContext, query).map { it.id }
            "group" -> SeedLoader.searchGroups(targetContext, query).map { it.id }
            "qzone_post" -> SeedLoader.searchQZonePosts(targetContext, query).map { it.id }
            else -> error("Unsupported search type: $type")
        }
        check(indexed == visible) { "GUI data source differs from current search results: $type" }
        return visible
    }
}
