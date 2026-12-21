package org.osnative.agent.monitor

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeadlineFilterPolicyTest {
    private val now = Instant.parse("2026-08-28T00:00:00Z").toEpochMilli()
    private val expected = Instant.parse("2027-07-11T06:30:00Z").toEpochMilli()

    @Test
    fun canonicalDeadlineAtAcceptsIsoOffsetAndReturnsEpochMillis() {
        val result = DeadlineFilterPolicy.canonicalize(
            mapOf("deadline_at" to "2027-07-11T14:30:00+08:00"),
            now,
        )

        assertEquals(expected, result["deadline_at"])
        assertTrue(result["deadline_at"] is Long)
    }

    @Test
    fun canonicalDeadlineAtAcceptsEpochMillis() {
        val result = DeadlineFilterPolicy.canonicalize(mapOf("deadline_at" to expected), now)

        assertEquals(mapOf("deadline_at" to expected), result)
    }

    @Test
    fun deadlineAliasIsAcceptedButRemovedFromCanonicalFilter() {
        val result = DeadlineFilterPolicy.canonicalize(
            mapOf("deadline" to "2027-07-11T14:30:00+08:00"),
            now,
        )

        assertEquals(expected, result["deadline_at"])
        assertFalse(result.containsKey("deadline"))
    }

    @Test
    fun canonicalFieldWinsWhenAliasIsAlsoPresent() {
        val result = DeadlineFilterPolicy.canonicalize(
            mapOf(
                "deadline_at" to expected,
                "deadline" to "2030-01-01T00:00:00Z",
            ),
            now,
        )

        assertEquals(expected, result["deadline_at"])
        assertFalse(result.containsKey("deadline"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun missingDeadlineIsRejected() {
        DeadlineFilterPolicy.canonicalize(emptyMap(), now)
    }

    @Test(expected = IllegalArgumentException::class)
    fun pastDeadlineIsRejected() {
        DeadlineFilterPolicy.canonicalize(mapOf("deadline_at" to now - 1), now)
    }

    @Test(expected = IllegalArgumentException::class)
    fun malformedDeadlineIsRejected() {
        DeadlineFilterPolicy.canonicalize(mapOf("deadline" to "tomorrow afternoon"), now)
    }

    @Test
    fun unobservedDeadlineFiresImmediatelyAfterClockCatchesUp() {
        assertEquals(
            DeadlineFilterPolicy.Reconciliation.FIRE,
            DeadlineFilterPolicy.reconcile(expected, null, expected),
        )
        assertEquals(
            DeadlineFilterPolicy.Reconciliation.FIRE,
            DeadlineFilterPolicy.reconcile(expected, null, expected + 4 * 60_000),
        )
    }

    @Test
    fun futureDeadlineIsRescheduledAndObservedDeadlineIsIgnored() {
        assertEquals(
            DeadlineFilterPolicy.Reconciliation.SCHEDULE,
            DeadlineFilterPolicy.reconcile(expected, null, expected - 1),
        )
        assertEquals(
            DeadlineFilterPolicy.Reconciliation.IGNORE,
            DeadlineFilterPolicy.reconcile(expected, expected, expected + 1),
        )
    }

    @Test
    fun alarmPayloadMatchesOnlyItsOwnMonitor() {
        assertTrue(DeadlineFilterPolicy.matchesMonitor("mon-a", "mon-a"))
        assertFalse(DeadlineFilterPolicy.matchesMonitor("mon-a", "mon-b"))
        assertFalse(DeadlineFilterPolicy.matchesMonitor("mon-a", null))
        assertFalse(DeadlineFilterPolicy.matchesMonitor("mon-a", ""))
    }

    @Test
    fun crossMidnightDeadlineSurvivesRestartAndDoesNotFireTwice() {
        val beforeMidnight = Instant.parse("2026-10-15T23:59:00+08:00").toEpochMilli()
        val deadline = DeadlineFilterPolicy.canonicalize(
            mapOf("deadline_at" to "2026-10-17T08:00:00+08:00"), beforeMidnight,
        )["deadline_at"] as Long
        val afterRestart = Instant.parse("2026-10-17T08:05:00+08:00").toEpochMilli()
        assertEquals(DeadlineFilterPolicy.Reconciliation.SCHEDULE, DeadlineFilterPolicy.reconcile(deadline, null, beforeMidnight))
        assertEquals(DeadlineFilterPolicy.Reconciliation.FIRE, DeadlineFilterPolicy.reconcile(deadline, null, afterRestart))
        assertTrue(DeadlineFilterPolicy.matchesMonitor("mon-a", "mon-a", null))
        assertFalse(DeadlineFilterPolicy.matchesMonitor("mon-a", "mon-a", afterRestart))
        assertEquals(DeadlineFilterPolicy.Reconciliation.IGNORE, DeadlineFilterPolicy.reconcile(deadline, afterRestart, afterRestart + 1))
    }
}
