package com.dynamicworld.search

import java.text.Normalizer
import java.util.Locale

/** Search a current App database snapshot. No bundled record IDs or random results. */
object LiveSearch {
    data class Document(val type: String, val id: Int, val fields: List<String>)
    data class Result(val contentType: String, val itemId: Int, val score: Float)

    fun search(
        documents: List<Document>, query: String, typeFilter: String? = null, limit: Int = 30,
        synonyms: Map<String, List<String>> = emptyMap(),
    ): List<Result> {
        val q = normalize(query).trim()
        if (q.isEmpty() || limit <= 0) return emptyList()
        val terms = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val tokens = tokens(q)
        val expanded = (tokens + tokens.flatMap { synonyms[it].orEmpty().map(::normalize) })
            .filter { it.isNotBlank() }.toSet()
        return documents.asSequence().filter { typeFilter == null || it.type == typeFilter }
            .mapNotNull { document ->
                val fields = document.fields.map(::normalize)
                val matches = expanded.count { token -> fields.any { it.contains(token) } }
                val phrase = fields.any { it.contains(q) }
                val allTerms = terms.all { term -> fields.any { it.contains(term) } }
                if (!phrase && !allTerms && matches == 0) null else Result(
                    document.type, document.id,
                    (if (fields.any { it == q }) 2000f else if (phrase) 1000f else if (allTerms) 500f else 0f) +
                        matches.toFloat() / expanded.size.coerceAtLeast(1),
                )
            }.sortedWith(compareByDescending<Result> { it.score }.thenBy { it.contentType }.thenBy { it.itemId })
            .take(limit).toList()
    }

    private fun normalize(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

    private fun tokens(query: String): Set<String> {
        val result = mutableSetOf(query)
        Regex("[\\p{L}\\p{N}]+").findAll(query).forEach { match ->
            val word = match.value
            result.add(word)
            // Chinese bigrams retain partial-keyword search without unrelated single-character hits.
            if (word.all { it in '\u4e00'..'\u9fff' }) {
                for (i in 0 until word.length - 1) result.add(word.substring(i, i + 2))
            }
        }
        return result
    }
}
