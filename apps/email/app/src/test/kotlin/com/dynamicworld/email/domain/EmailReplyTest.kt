package com.dynamicworld.email.domain

import org.junit.Assert.*
import org.junit.Test

class EmailReplyTest {
    @Test fun originalContentPrecedesSuppliedReplyAndRepeatedSaveDoesNotDuplicate() {
        val first = EmailReply.bodies("old message", "<p>old html</p>", "a@example.test", 10, "new reply", "<p>new html</p>")
        assertTrue(first.first.indexOf("old message") < first.first.indexOf("new reply"))
        assertTrue(first.second.indexOf("old html") < first.second.indexOf("new html"))
        assertEquals(first, EmailReply.bodies("old message", "<p>old html</p>", "a@example.test", 10, first.first, first.second))
    }
    @Test fun quoteUsesReadableTimeAndLegacySavedQuoteDoesNotDuplicate() {
        val timestamp = 1792057548000L
        val first = EmailReply.bodies("original", "", "a@example.test", timestamp, "new", "")
        assertFalse(first.first.contains(timestamp.toString()))
        assertTrue(first.first.contains("a@example.test wrote:"))
        val legacy = "On $timestamp, a@example.test wrote:\n> original\n\nnew"
        assertEquals(legacy, EmailReply.bodies("original", "", "a@example.test", timestamp, legacy, "").first)
    }
    @Test fun plainSourceIsEscapedInHtmlQuote() {
        val reply = EmailReply.bodies("<script>&x", "", "a@example.test", 0, "", "<p>reply</p>")
        assertTrue(reply.second.contains("&lt;script&gt;&amp;x"))
    }
}
