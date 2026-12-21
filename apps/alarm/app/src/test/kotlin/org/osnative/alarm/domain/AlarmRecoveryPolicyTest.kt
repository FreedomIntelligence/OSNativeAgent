package org.osnative.alarm.domain

import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.osnative.alarm.data.AlarmRecord

class AlarmRecoveryPolicyTest {
    @Test fun `brief one shot interruption preserves original identity within configured ringing window`() {
        val record = alarm(millis(2026, 10, 20, 8, 0))
        assertSame(record, AlarmRecoveryPolicy.recover(record, record.nextTriggerAt!! + 19 * 60_000L))
    }

    @Test fun `expired one shot becomes visibly missed instead of ringing days later`() {
        val record = alarm(millis(2026, 10, 20, 8, 0))
        val missed = AlarmRecoveryPolicy.recover(record, millis(2026, 10, 22, 9, 0))
        assertEquals(0, missed.alarmState)
        assertNull(missed.nextTriggerAt)
        assertEquals("missed", missed.deliveryOutcome)
        assertTrue(missed.deliveryReason.isNotBlank())
        assertEquals(record.resourceVersion + 1, missed.resourceVersion)
    }

    @Test fun `ring duration is minutes and exact window end is expired`() {
        val record = alarm(millis(2026, 10, 20, 8, 0)).copy(alarmRingDuration = 5.0)
        assertSame(record, AlarmRecoveryPolicy.recover(record, record.nextTriggerAt!! + 5 * 60_000L - 1))
        assertEquals("missed", AlarmRecoveryPolicy.recover(record, record.nextTriggerAt!! + 5 * 60_000L).deliveryOutcome)
    }

    @Test fun `missed daily occurrence advances to next legitimate repeat`() {
        val record = alarm(millis(2026, 10, 20, 8, 0)).copy(daysOfWakeType = 2)
        val next = AlarmRecoveryPolicy.recover(record, millis(2026, 10, 22, 9, 0))
        assertEquals(1, next.alarmState)
        assertEquals(millis(2026, 10, 23, 8, 0), next.nextTriggerAt)
        assertEquals("missed_occurrence", next.deliveryOutcome)
    }

    @Test fun `short snooze recovery keeps deadline and expired snooze returns to repeat rule`() {
        val due = millis(2026, 10, 20, 8, 10)
        val record = alarm(millis(2026, 10, 20, 8, 0)).copy(daysOfWakeType = 2,
            nextTriggerAt = due, nextTriggerIsSnooze = true, alarmSnoozeUsed = 1)
        assertSame(record, AlarmRecoveryPolicy.recover(record, due + 60_000L))
        val recovered = AlarmRecoveryPolicy.recover(record, due + 21 * 60_000L)
        assertEquals(millis(2026, 10, 21, 8, 0), recovered.nextTriggerAt)
        assertEquals(false, recovered.nextTriggerIsSnooze)
        assertEquals(0, recovered.alarmSnoozeUsed)
    }

    private fun alarm(trigger: Long) = AlarmRecord("1", trigger, "Fixture", 1, 10.0, 3.0, 0,
        20.0, 0, emptyList(), trigger, 4, trigger - 100_000L, trigger - 100_000L)
    private fun millis(y: Int, m: Int, d: Int, h: Int, minute: Int) =
        LocalDateTime.of(y, m, d, h, minute).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
}
