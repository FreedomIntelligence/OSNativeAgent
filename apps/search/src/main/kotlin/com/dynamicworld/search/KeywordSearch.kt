package com.dynamicworld.search

import java.text.Normalizer
import java.util.Locale

/** Plain keyword filters over current public fields, never an index of bundled record IDs. */
object KeywordSearch {
    fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).replace(Regex("[\\s\\p{Z}()（）【】\\[\\]_‐‑‒–—−-]+"), " ").trim()

    /** Every query term must occur, but terms can occur in any order and in different fields. */
    fun matches(
        query: String, fields: List<String>, aliases: Map<String, String> = emptyMap(),
        compactCompatibility: Boolean = false,
    ): Boolean {
        fun canonical(value: String): String {
            var text = normalize(value)
            aliases.entries.sortedByDescending { it.key.length }.forEach { (alias, replacement) ->
                val key = normalize(alias)
                // Latin aliases must be whole words; Chinese aliases are vocabulary segments.
                val pattern = if (key.any { it in '\u4e00'..'\u9fff' }) Regex(Regex.escape(key))
                    else Regex("(?<![\\p{L}\\p{N}])${Regex.escape(key)}(?![\\p{L}\\p{N}])")
                text = text.replace(pattern, " ${normalize(replacement)} ")
            }
            return text.replace(Regex("\\s+"), " ").trim()
        }
        val wanted = canonical(query)
        if (wanted.isEmpty()) return true
        val current = fields.map(::canonical)
        if (compactCompatibility && current.any { it.replace(" ", "").contains(wanted.replace(" ", "")) }) return true
        return wanted.split(' ').all { term -> current.any { it.contains(term) } }
    }
}

/** Ordinary vocabulary only. No hotel, restaurant, flight or benchmark record identifiers. */
object SearchVocabulary {
    val places = mapOf(
        "上海" to "shanghai", "北京" to "beijing", "深圳" to "shenzhen", "广州" to "guangzhou",
        "杭州" to "hangzhou", "成都" to "chengdu", "纽约" to "new york", "旧金山" to "san francisco",
        "倫敦" to "london", "伦敦" to "london", "巴黎" to "paris", "洛杉矶" to "los angeles",
    )
    val food = mapOf(
        "鸡肉" to "chicken", "雞肉" to "chicken", "牛肉" to "beef", "猪肉" to "pork",
        "豬肉" to "pork", "豆腐" to "tofu", "米饭" to "rice", "米飯" to "rice",
        "面条" to "noodles", "麵條" to "noodles", "披萨" to "pizza", "披薩" to "pizza",
        "汉堡" to "burger", "漢堡" to "burger", "沙拉" to "salad", "咖啡" to "coffee",
    )
}
