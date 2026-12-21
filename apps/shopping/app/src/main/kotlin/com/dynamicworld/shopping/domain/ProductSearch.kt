package com.dynamicworld.shopping.domain

import com.dynamicworld.shopping.database.Product
import java.text.Normalizer
import java.util.Locale

/** Shared by GUI and AppFunctions. Aliases describe words, never product IDs or inferred specs. */
fun Product.matchesSearch(query: String): Boolean {
    return searchRelevance(query) > 0
}

private val productKinds = setOf("charger", "cable", "headphones", "backpack", "keyboard", "mouse")
private val exactSpec = Regex("(?:\\d+(?:\\.\\d+)?[wm]|usbc|usba|usbc_to_usbc|usba_to_usbc|usbc_to_usba|usba_to_usba|pd|gan)")
private fun containsTerm(field: String, term: String): Boolean =
    Regex("(?<![\\p{L}\\p{N}])${Regex.escape(term)}(?![\\p{L}\\p{N}])").containsMatchIn(field)
private fun queryTerms(query: String) = searchWords(query).split(Regex("\\s+")).filter { it.isNotBlank() }.distinct()
private fun Product.searchFields() = listOf(title, brand, category, seller, description, variant_label).map(::searchWords)

fun Product.matchesAllSearchTerms(query: String): Boolean {
    val fields = searchFields()
    return queryTerms(query).all { term -> fields.any { containsTerm(it, term) } }
}

/** PhoneWorld-style token recall and weighted ranking, over live fields with explicit spec guards. */
fun Product.searchRelevance(query: String): Int {
    val terms = queryTerms(query)
    if (terms.isEmpty()) return 1
    val fields = searchFields()
    fun matches(term: String) = fields.any { containsTerm(it, term) }
    // Partial descriptive matches must not substitute a different connector, length, power or protocol.
    if (terms.filter { exactSpec.matches(it) || it in productKinds }.any { !matches(it) }) return 0
    val matched = terms.filter(::matches)
    // A numeric/spec-only hit cannot turn an unrelated product noun into a result.
    val descriptive = terms.filterNot { exactSpec.matches(it) }
    if (matched.isEmpty() || (descriptive.isNotEmpty() && descriptive.none(::matches))) return 0
    val exact = matched.size == terms.size
    val weights = listOf(8, 5, 3, 2, 4, 5)
    val score = matched.sumOf { term -> fields.indices.sumOf { if (containsTerm(fields[it], term)) weights[it] else 0 } }
    return (if (exact) 100_000 else 100) + score.coerceAtMost(90_000)
}

fun productSearchOrder(query: String): Comparator<Product> =
    compareByDescending<Product> { it.searchRelevance(query) }.thenByDescending { it.available }
        .thenByDescending { it.rating }.thenBy { it.price_minor }.thenBy { it.sku }

private val wordAliases = listOf(
    "充电器" to "charger", "充電器" to "charger",
    "数据线" to "cable", "數據線" to "cable", "线缆" to "cable", "線纜" to "cable",
    "耳机" to "headphones", "耳機" to "headphones",
    "背包" to "backpack", "键盘" to "keyboard", "鍵盤" to "keyboard",
    "鼠标" to "mouse", "滑鼠" to "mouse", "充电宝" to "power bank",
    "充電寶" to "power bank", "氮化镓" to "gan", "氮化鎵" to "gan",
)

private fun searchWords(value: String): String {
    var text = Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        .replace(Regex("[‐‑‒–—−]"), "-")
    wordAliases.forEach { (alias, word) -> text = text.replace(alias, " $word ") }
    text = text.replace(Regex("(?<![a-z0-9])(?:usb\\s*[- ]?\\s*c|type\\s*[- ]?\\s*c)(?![a-z0-9])"), "usbc")
        .replace(Regex("(?<![a-z0-9])usb\\s*[- ]?\\s*a(?![a-z0-9])"), "usba")
        // Preserve endpoint pairs: A-to-C is not a match for a C-to-C query.
        .replace(Regex("\\b(usbc|usba)\\s*(?:[- ]*to[- ]*|对|對|转|轉|至)(usbc|usba)\\b"), "$1_to_$2")
        .replace(Regex("\\bpower\\s+delivery\\b"), "pd")
    text = Regex("(\\d+(?:\\.\\d+)?)\\s*(?:watts?|w|瓦特|瓦)(?![a-z])").replace(text) {
        " ${it.groupValues[1].toBigDecimal().stripTrailingZeros().toPlainString()}w "
    }
    text = Regex("(\\d+(?:\\.\\d+)?)\\s*(?:metres?|meters?|m|米)(?![a-z])").replace(text) {
        " ${it.groupValues[1].toBigDecimal().stripTrailingZeros().toPlainString()}m "
    }
    return text.replace(Regex("[^\\p{L}\\p{N}_.]+"), " ").trim()
}
