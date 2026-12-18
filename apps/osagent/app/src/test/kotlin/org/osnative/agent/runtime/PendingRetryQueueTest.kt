package org.osnative.agent.runtime

import org.junit.Assert.*
import org.junit.Test

class PendingRetryQueueTest {
    private class Fixture {
        val callbacks = mutableListOf<() -> Unit>()
        val delays = mutableListOf<Long>()
        val sent = mutableListOf<String>()
        val queue = PendingRetryQueue({ delay, callback ->
            delays.add(delay)
            var cancelled = false
            callbacks.add { if (!cancelled) callback() }
            val cancel: () -> Unit = { cancelled = true }
            cancel
        }, { sent.add(it) })
    }

    @Test fun negativeAckRetriesOnlyItsMessageAndCoalescesDuplicates() {
        val f = Fixture()
        f.queue.retry("event-a")
        f.queue.retry("event-a")
        f.queue.retry("event-b")
        assertEquals(listOf(1000L, 1000L), f.delays)
        f.queue.acknowledge("event-b")
        f.callbacks.toList().forEach { it() }
        assertEquals(listOf("event-a"), f.sent)
        f.queue.retry("event-a")
        assertEquals(2000L, f.delays.last())
        f.queue.close()
        f.callbacks.last()()
        f.queue.retry("event-c")
        assertEquals(listOf("event-a"), f.sent)
        assertEquals(3, f.delays.size)
    }

    @Test fun repeatedFailuresKeepOriginalBackoffCapAndAckResetsIt() {
        val f = Fixture()
        repeat(8) { f.queue.retry("event"); f.callbacks.last()() }
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L, 30000L), f.delays)
        f.queue.acknowledge("event")
        f.queue.retry("event")
        assertEquals(1000L, f.delays.last())
    }
}
