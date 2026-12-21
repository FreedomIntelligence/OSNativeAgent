package com.dynamicworld.calendar.system

import com.dynamicworld.calendar.database.entities.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemCalendarProjectionTest {
    @Test
    fun episodeAndEventIdentifiersAreStableOpaqueHashes() {
        val episodeId = "benchmark_episode_private_42"
        val event = event(eventId = "verifier_event_private_17")

        val account = SystemCalendarProjection.accountName(episodeId)
        val first = SystemCalendarProjection.from(event, episodeId)
        val replay = SystemCalendarProjection.from(event, episodeId)

        assertEquals(first.opaqueSyncId, replay.opaqueSyncId)
        assertTrue(account.startsWith(SystemCalendarRepository.ACCOUNT_PREFIX))
        assertFalse(account.contains(episodeId))
        assertFalse(first.opaqueSyncId.contains(event.event_id))
        assertNotEquals(
            first.opaqueSyncId,
            SystemCalendarProjection.from(event, "another_episode").opaqueSyncId,
        )
    }

    @Test
    fun recurringEventUsesNormalizedRuleAndDuration() {
        val projection = SystemCalendarProjection.from(
            event(
                recurrenceRule = " RRULE:FREQ=WEEKLY;BYDAY=MO ",
                start = 1_000L,
                end = 62_000L,
            ),
            "episode",
        )

        assertEquals("FREQ=WEEKLY;BYDAY=MO", projection.recurrenceRule)
        assertEquals("P61S", projection.duration)
    }

    @Test
    fun cancellationAndUserVisibleFieldsArePreserved() {
        val event = event(status = "cancelled").copy(
            time_zone = "Asia/Shanghai",
            attendees = "alex@example.com,jordan@example.com",
            reminders = "10,30",
        )
        val projection = SystemCalendarProjection.from(event, "episode")

        assertTrue(projection.cancelled)
        assertEquals(event.title, projection.title)
        assertEquals(event.location, projection.location)
        assertEquals(event.description, projection.description)
        assertEquals(null, projection.recurrenceRule)
        assertEquals("Asia/Shanghai", projection.timeZone)
        assertEquals(listOf("alex@example.com", "jordan@example.com"), projection.attendees)
        assertEquals(listOf(10, 30), projection.reminderMinutes)
    }

    @Test
    fun readbackVerifierAcceptsSettledRowsIndependentOfOrder() {
        val first = SystemCalendarProjection.from(event(eventId = "evt_1"), "episode")
        val second = SystemCalendarProjection.from(
            event(
                eventId = "evt_2",
                recurrenceRule = "FREQ=DAILY",
                start = 3_000L,
                end = 63_000L,
            ),
            "episode",
        )
        // CalendarContract does not retain DURATION for a non-recurring row;
        // that field is intentionally ignored for this projection shape.
        val firstReadback = first.copy(duration = "")

        assertTrue(SystemCalendarReadbackVerifier.matches(
            listOf(first, second),
            listOf(second, firstReadback),
        ))
    }

    @Test
    fun readbackVerifierRejectsStaleOrMissingRows() {
        val expected = SystemCalendarProjection.from(event(), "episode")

        assertFalse(SystemCalendarReadbackVerifier.matches(
            listOf(expected),
            listOf(expected.copy(title = "Stale title")),
        ))
        assertFalse(SystemCalendarReadbackVerifier.matches(
            listOf(expected),
            emptyList(),
        ))
    }

    @Test
    fun externalProviderRowHasStablePublicIdentityAndVisibleFields() {
        val projected = ExternalCalendarProjection.from(
            ExternalCalendarEventRow(
                providerId = 647L,
                title = "OS Calendar Smoke",
                startTime = 1_000L,
                endTime = 61_000L,
                duration = "",
                location = "Room 8",
                description = "Provider-backed event",
                recurrenceRule = "",
                status = null,
                timeZone = "Asia/Shanghai",
                allDay = false,
                calendarName = "On-device calendar",
                reminderMinutes = listOf(30, 10, 10),
            ),
            nowMillis = 500L,
        )

        assertEquals("android_calendar_647", projected.event_id)
        assertEquals("android-calendar:647", projected.identifier)
        assertEquals("calendar_contract:647", projected.source_reference)
        assertEquals("android_calendar", projected.source_app)
        assertEquals("OS Calendar Smoke", projected.title)
        assertEquals("Room 8", projected.location)
        assertEquals("Provider-backed event", projected.description)
        assertEquals("10,30", projected.reminders)
        assertEquals("upcoming", projected.temporal_state)
        assertTrue(CalendarEventMerge.isExternal(projected))
        assertTrue(CalendarEventMerge.matchesAnyId(projected, listOf("647")))
    }

    @Test
    fun externalRecurringDurationAndSeriesAreProjectedWithoutRoomImport() {
        val projected = ExternalCalendarProjection.from(
            ExternalCalendarEventRow(
                providerId = 88L,
                title = "Daily standup",
                startTime = 10_000L,
                endTime = null,
                duration = "PT30M",
                location = "",
                description = "",
                recurrenceRule = "RRULE:FREQ=DAILY",
                status = null,
                timeZone = "UTC",
                allDay = false,
                calendarName = "Device",
            ),
            nowMillis = 0L,
        )

        assertEquals(1_810_000L, projected.end_time)
        assertEquals("FREQ=DAILY", projected.recurrence_rule)
        assertEquals("android_calendar_88", projected.series_id)
        assertEquals("master", projected.series_role)
    }

    @Test
    fun combinedReadModelKeepsDistinctProviderEventsAndPrefersRoomOnIdCollision() {
        val room = event(eventId = "evt_room", start = 3_000L, end = 4_000L)
        val external = ExternalCalendarProjection.from(
            ExternalCalendarEventRow(
                providerId = 9L,
                title = "External",
                startTime = 1_000L,
                endTime = 2_000L,
                duration = "",
                location = "",
                description = "",
                recurrenceRule = "",
                status = null,
                timeZone = "UTC",
                allDay = false,
                calendarName = "Device",
            ),
            nowMillis = 0L,
        )
        val collision = external.copy(event_id = room.event_id, title = "Wrong winner")

        assertEquals(listOf(external, room), CalendarEventMerge.merge(listOf(room), listOf(external)))
        assertEquals(room, CalendarEventMerge.merge(listOf(room), listOf(collision)).single())
    }

    private fun event(
        eventId: String = "evt_1",
        recurrenceRule: String = "",
        start: Long = 1_000L,
        end: Long = 2_000L,
        status: String = "confirmed",
    ) = Event(
        event_id = eventId,
        title = "Project review",
        start_time = start,
        end_time = end,
        location = "Room 4",
        description = "Bring the draft",
        recurrence_rule = recurrenceRule,
        status = status,
        created_at = 1L,
        updated_at = 1L,
    )
}
