package com.dynamicworld.email.domain

import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

class EmailFailure(val code: String, override val message: String) : IllegalArgumentException(message)

data class SearchDocument(val subject: String, val from: String, val recipients: List<String>,
    val body: String, val attachmentNames: List<String>, val labels: Set<String>, val timestamp: Long,
    val allRecipients: List<String> = recipients)

/** Explicit, reproducible subset of Gmail query syntax; unsupported operators fail closed. */
object EmailSearch {
    fun compile(query: String): (SearchDocument) -> Boolean {
        val tokens = tokenize(query)
        val predicates = tokens.map { token ->
            val colon = token.indexOf(':')
            if (colon == -1) {
                val term = normalize(token);
                { doc: SearchDocument -> normalize(listOf(doc.subject, doc.from,
                    doc.allRecipients.joinToString(" "), doc.body,
                    doc.attachmentNames.joinToString(" ")).joinToString("\n")).contains(term) }
            } else {
                val operator = token.substring(0, colon).lowercase(Locale.ROOT)
                val value = token.substring(colon + 1)
                if (value.isEmpty()) throw EmailFailure("INVALID_QUERY", "Missing value for $operator")
                val term = normalize(value)
                when (operator) {
                    "from" -> { doc: SearchDocument -> normalize(doc.from).contains(term) }
                    "to" -> { doc: SearchDocument -> doc.recipients.any { normalize(it).contains(term) } }
                    "subject" -> { doc: SearchDocument -> normalize(doc.subject).contains(term) }
                    "has" -> {
                        if (term != "attachment") throw EmailFailure("UNSUPPORTED_QUERY", "Only has:attachment is supported");
                        { doc: SearchDocument -> doc.attachmentNames.isNotEmpty() }
                    }
                    "is" -> {
                        if (term != "unread") throw EmailFailure("UNSUPPORTED_QUERY", "Only is:unread is supported");
                        { doc: SearchDocument -> "UNREAD" in doc.labels }
                    }
                    "label" -> { doc: SearchDocument -> doc.labels.any { normalize(it) == term } }
                    "before", "after" -> {
                        val boundary = try { LocalDate.parse(value.replace('/', '-')).atStartOfDay()
                            .toInstant(ZoneOffset.UTC).toEpochMilli() }
                        catch (_: Exception) { throw EmailFailure("INVALID_QUERY", "Dates must be YYYY-MM-DD or YYYY/MM/DD (UTC)") }
                        if (operator == "before") ({ doc: SearchDocument -> doc.timestamp < boundary })
                        else ({ doc: SearchDocument -> doc.timestamp >= boundary })
                    }
                    else -> throw EmailFailure("UNSUPPORTED_QUERY", "Unsupported query operator: $operator")
                }
            }
        }
        return { document -> predicates.all { it(document) } }
    }

    fun normalize(value: String) = value.lowercase(Locale.ROOT).trim()

    private fun tokenize(query: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var quoted = false
        for (character in query) {
            when {
                character == '"' -> quoted = !quoted
                character.isWhitespace() && !quoted -> {
                    if (current.isNotEmpty()) { tokens += current.toString(); current.clear() }
                }
                character in charArrayOf('{', '}', '(', ')') && !quoted ->
                    throw EmailFailure("UNSUPPORTED_QUERY", "Grouping and OR queries are not supported")
                else -> current.append(character)
            }
        }
        if (quoted) throw EmailFailure("INVALID_QUERY", "Unclosed query quote")
        if (current.isNotEmpty()) tokens += current.toString()
        if (tokens.any { it == "OR" || it.startsWith('-') })
            throw EmailFailure("UNSUPPORTED_QUERY", "OR and negated terms are not supported")
        return tokens
    }
}
