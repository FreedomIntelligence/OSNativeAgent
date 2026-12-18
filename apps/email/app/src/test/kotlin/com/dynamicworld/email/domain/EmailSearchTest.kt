package com.dynamicworld.email.domain

import org.junit.Assert.*
import org.junit.Test

class EmailSearchTest {
    private val document = SearchDocument("项目评审 meeting", "alice@example.test", listOf("qmzhu@example.test"),
        "Please review budget before Friday", listOf("成本预算.pdf"), setOf("INBOX", "UNREAD"), 172800000,
        listOf("qmzhu@example.test", "hidden@example.test"))
    @Test fun crossFieldTermsAndUnicodeAttachmentAreConjunctive() {
        assertTrue(EmailSearch.compile("alice budget 预算")(document))
        assertFalse(EmailSearch.compile("alice budget nonexistent")(document))
    }
    @Test fun supportedOperatorsHaveExplicitSemantics() {
        assertTrue(EmailSearch.compile("from:alice to:qmzhu subject:评审 has:attachment is:unread label:inbox")(document))
        assertFalse(EmailSearch.compile("to:hidden")(document))
        assertTrue(EmailSearch.compile("hidden")(document))
        assertTrue(EmailSearch.compile("after:1970-01-02 before:1970/01/04")(document))
    }
    @Test fun stateChangesChangeResultsWithoutFallback() {
        val query = EmailSearch.compile("is:unread budget")
        assertTrue(query(document))
        assertFalse(query(document.copy(labels = setOf("INBOX"))))
        assertFalse(query(document.copy(body = "updated", attachmentNames = emptyList())))
    }
    @Test fun quotedPhrasesArePreserved() {
        assertTrue(EmailSearch.compile("subject:\"评审 meeting\"")(document))
        assertFalse(EmailSearch.compile("\"meeting friday\"")(document))
    }
    @Test fun unsupportedAndMalformedQueriesRejectInsteadOfInventingResults() {
        listOf("larger:1M", "has:drive", "is:starred", "before:nonsense", "alice OR bob", "-budget", "\"unclosed").forEach {
            try { EmailSearch.compile(it); fail("Expected rejection for $it") }
            catch (failure: EmailFailure) { assertTrue(failure.code in setOf("INVALID_QUERY", "UNSUPPORTED_QUERY")) }
        }
    }
}
