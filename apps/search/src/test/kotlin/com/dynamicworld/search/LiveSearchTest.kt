package com.dynamicworld.search

import org.junit.Assert.*
import org.junit.Test

class LiveSearchTest {
    private fun doc(id: Int, text: String, type: String = "post") = LiveSearch.Document(type, id, listOf(text))

    @Test fun insertUpdateAndDeleteUseOnlyCurrentRecords() {
        val old = doc(1, "旧书推荐")
        val inserted = doc(900, "园区旧书募捐正式通知")
        assertEquals(900, LiveSearch.search(listOf(old, inserted), "园区旧书募捐").first().itemId)
        val updated = inserted.copy(fields = listOf("音乐分享活动"))
        assertTrue(LiveSearch.search(listOf(updated), "园区旧书募捐").isEmpty())
        assertEquals(900, LiveSearch.search(listOf(updated), "音乐分享").single().itemId)
        assertTrue(LiveSearch.search(emptyList(), "音乐分享").isEmpty())
    }

    @Test fun exactLiveResultOutranksPartialOldHitsBeforeApplyingLimit() {
        val old = (1..45).map { doc(it, "软件园附近公园") }
        assertEquals(500, LiveSearch.search(old + doc(500, "软件园搬家集合"), "软件园搬家集合", limit = 1).single().itemId)
    }

    @Test fun searchesAcrossPublicFieldsAndKeepsSynonymsWithoutStaleIds() {
        val rows = listOf(LiveSearch.Document("post", 7, listOf("旧书募捐正式通知", "读书笔记")), doc(8, "coffee", "poi"))
        assertEquals(7, LiveSearch.search(rows, "旧书募捐 读书笔记").first().itemId)
        assertEquals(8, LiveSearch.search(rows, "咖啡", "poi", synonyms = mapOf("咖啡" to listOf("coffee"))).single().itemId)
        assertTrue(LiveSearch.search(rows, "不存在的目的地xyz").isEmpty())
        assertTrue(LiveSearch.search(rows, " ").isEmpty())
        assertTrue(LiveSearch.search(rows, "coffee", "post").isEmpty())
    }
}
