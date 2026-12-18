package org.osnative.agent.monitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorldObservationPolicyTest {
    @Test
    fun bufferKeepsNewestEntriesWithMonotonicSequences() {
        val buffer = BoundedObservationBuffer<String>(2)
        assertEquals(1L, buffer.add("a"))
        assertEquals(2L, buffer.add("b"))
        assertEquals(3L, buffer.add("c"))
        assertEquals(listOf(2L to "b", 3L to "c"), buffer.snapshot())
        buffer.clear()
        assertEquals(emptyList<Pair<Long, String>>(), buffer.snapshot())
        // A clear never reuses a sequence the runtime may already hold.
        assertEquals(4L, buffer.add("d"))
    }

    @Test
    fun journalsContentEventsButNotRepeatsOrDeviceState() {
        assertTrue(WorldObservationPolicy.journaled("notification", "posted"))
        assertTrue(WorldObservationPolicy.journaled("notification", "updated"))
        assertTrue(WorldObservationPolicy.journaled("app_event", "order_status_changed"))
        assertFalse(WorldObservationPolicy.journaled("notification", "removed"))
        assertFalse(WorldObservationPolicy.journaled("notification", "action_available"))
        assertFalse(WorldObservationPolicy.journaled("battery", "low"))
        assertFalse(WorldObservationPolicy.journaled("time", "deadline_reached"))
    }

    @Test
    fun ambientLocationPublishesFirstFixAndRealMovementOnly() {
        assertTrue(WorldObservationPolicy.publishesLocation(null, 20f))
        assertFalse(WorldObservationPolicy.publishesLocation(60f, 20f))
        assertTrue(WorldObservationPolicy.publishesLocation(120f, 20f))
        // A poor fix must move beyond its own uncertainty, capped for very coarse providers.
        assertFalse(WorldObservationPolicy.publishesLocation(300f, 400f))
        assertTrue(WorldObservationPolicy.publishesLocation(600f, 5_000f))
    }
}
