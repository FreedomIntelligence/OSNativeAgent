package com.phoneuse.mweibo.data

import com.dynamicworld.search.LiveSearchInstrumentation

class SearchVisibilityInstrumentation : LiveSearchInstrumentation() {
    private val engine by lazy { SearchEngine(targetContext) }
    override fun database() = WeiboDatabase(targetContext).also { SeedLoader.load(targetContext) }.writableDatabase
    override fun cases() = listOf(
        Case("seed_posts", "content", "post"),
        Case("seed_users", "nickname", "user"),
    )
    override fun search(query: String, type: String): List<Int> {
        val indexed = engine.searchIds(query, type)
        val visible = when (type) {
            "post" -> SeedLoader.searchPosts(targetContext, query).map { it.id }
            "user" -> SeedLoader.searchUsers(targetContext, query).map { it.id }
            else -> error("Unsupported search type: $type")
        }
        check(indexed == visible) { "GUI data source differs from current search results: $type" }
        return visible
    }
}
