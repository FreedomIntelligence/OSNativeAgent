package com.dynamicworld.search

import org.junit.Assert.*
import org.junit.Test

class KeywordSearchTest {
    @Test fun wordsSpanFieldsInEitherOrder() {
        val fields = listOf("Riverside Inn", "Shanghai")
        assertTrue(KeywordSearch.matches("Shanghai Riverside", fields))
        assertTrue(KeywordSearch.matches("  ＲＩＶＥＲＳＩＤＥ　ＳＨＡＮＧＨＡＩ ", fields))
        assertFalse(KeywordSearch.matches("Beijing Riverside", fields))
        assertTrue(KeywordSearch.matches("", fields))
    }
    @Test fun dynamicRecordsDoNotHaveAFallback() {
        var rows = listOf(listOf("采购账", "待支付"))
        assertTrue(rows.any { KeywordSearch.matches("采购 待支付", it) })
        rows = listOf(listOf("采购账", "已取消"))
        assertFalse(rows.any { KeywordSearch.matches("采购 待支付", it) })
        assertTrue(rows.any { KeywordSearch.matches("已取消 采购", it) })
        rows = emptyList()
        assertFalse(rows.any { KeywordSearch.matches("采购", it) })
    }
    @Test fun vocabularyDoesNotInventDietaryOrTechnicalProperties() {
        assertTrue(KeywordSearch.matches("鸡肉 rice", listOf("Chicken rice bowl"), SearchVocabulary.food))
        assertTrue(KeywordSearch.matches("上海 Riverside", listOf("Shanghai", "Riverside Inn"), SearchVocabulary.places))
        assertFalse(KeywordSearch.matches("peanut-free chicken", listOf("Chicken rice bowl"), SearchVocabulary.food))
        assertFalse(KeywordSearch.matches("65W PD", listOf("65W charger")))
    }
    @Test fun preservesLegacyNotesPunctuationAndSupportsSplitWords() {
        assertTrue(KeywordSearch.matches("上海实付账", listOf("上海（实付账）"), compactCompatibility = true))
        assertTrue(KeywordSearch.matches("预算 采购", listOf("采购清单", "预算60"), compactCompatibility = true))
        assertFalse(KeywordSearch.matches("缺货 采购", listOf("采购清单", "预算60"), compactCompatibility = true))
    }
}
