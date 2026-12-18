package com.dynamicworld.email.domain

import java.text.DateFormat
import java.util.Date

/** Local quote formatting, in source-specified order: original body followed by supplied new content. */
object EmailReply {
    fun bodies(originalPlain: String, originalHtml: String, sender: String, timestamp: Long,
        suppliedPlain: String, suppliedHtml: String): Pair<String, String> {
        val quotedPlain = originalPlain.lines().joinToString("\n") { "> $it" } + "\n\n"
        val readableTime = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(timestamp))
        val plainPrefix = "On $readableTime, $sender wrote:\n" + quotedPlain
        val legacyPrefix = "On $timestamp, $sender wrote:\n" + quotedPlain
        val plain = if (suppliedPlain.startsWith(plainPrefix) || suppliedPlain.startsWith(legacyPrefix)) suppliedPlain else plainPrefix + suppliedPlain
        val html = if (originalHtml.isEmpty() && suppliedHtml.isEmpty()) "" else {
            val quotedBody = originalHtml.ifEmpty { "<pre>${escape(originalPlain)}</pre>" }
            val prefix = "<blockquote data-dynamicworld-reply=\"true\">$quotedBody</blockquote>\n"
            if (suppliedHtml.startsWith(prefix)) suppliedHtml else prefix + suppliedHtml
        }
        return plain to html
    }
    private fun escape(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&#39;")
}
