package org.osnative.agent.monitor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorEventTypePolicyTest {
    @Test
    fun notificationChangedMatchesNewAndReplacementOnly() {
        assertTrue(monitorEventTypeMatches("notification", "changed", "posted"))
        assertTrue(monitorEventTypeMatches("notification", "changed", "updated"))
        assertFalse(monitorEventTypeMatches("notification", "changed", "removed"))
        assertFalse(monitorEventTypeMatches("notification", "changed", "action_available"))
    }

    @Test
    fun appEventChangedMatchesAnyPackageScopedCallback() {
        assertTrue(monitorEventTypeMatches("app_event", "changed", "order_status_changed"))
        assertTrue(monitorEventTypeMatches("app_event", "changed", "message.received"))
    }

    @Test
    fun exactEventTypesRemainExact() {
        assertTrue(monitorEventTypeMatches("notification", "posted", "posted"))
        assertFalse(monitorEventTypeMatches("notification", "posted", "updated"))
        assertTrue(monitorEventTypeMatches("app_event", "media_added", "media_added"))
        assertFalse(monitorEventTypeMatches("app_event", "media_added", "media_deleted"))
    }

    @Test
    fun leavingAndReenteringARegionSurviveBothEventAndRadiusFilters() {
        // First sample establishes the baseline, repeated samples do not
        // cross, then one departure and one return must reach the Session.
        val samples = listOf(true, true, false, false, true, true)
        fun deliveredSamples(eventType: String): List<Int> {
            var previous: Boolean? = null
            return samples.mapIndexedNotNull { index, inside ->
                val crossed = monitorRegionCrossingMatches(eventType, previous, inside)
                previous = inside
                index.takeIf { crossed && monitorRegionFilterMatches("location", eventType, inside) }
            }
        }
        assertEquals(listOf(2), deliveredSamples("region_exited"))
        assertEquals(listOf(4), deliveredSamples("region_entered"))
        // A plain region-scoped location watch still requires being inside.
        assertFalse(monitorRegionFilterMatches("location", "changed", false))
        assertTrue(monitorRegionFilterMatches("location", "changed", true))
        assertFalse(monitorRegionFilterMatches("app_event", "region_exited", false))
    }
}
