package org.osnative.agent.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotificationPublicationTest {
    @Test
    fun `delayed platform visibility is confirmed without resending`() {
        var clock = 0L
        var reads = 0
        val receipt = NotificationPublication.awaitPosted(
            read = { reads++; if (clock >= 150) "actual platform receipt" else null },
            now = { clock }, pause = { clock += it },
        )
        assertEquals("actual platform receipt", receipt)
        assertEquals(4, reads)
        assertEquals(150L, clock)
    }

    @Test
    fun `missing publication stays unknown at the bounded deadline`() {
        var clock = 0L
        val receipt = NotificationPublication.awaitPosted<String>(
            read = { null }, now = { clock }, pause = { clock += it }, timeoutMs = 125,
        )
        assertNull(receipt)
        assertEquals(125L, clock)
    }

    @Test
    fun `immediate receipt adds no delay`() {
        assertEquals("receipt", NotificationPublication.awaitPosted(
            read = { "receipt" }, now = { 0L }, pause = { error("Must not wait") },
        ))
    }
}
