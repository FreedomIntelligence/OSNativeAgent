package org.osnative.alarm.domain

import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AlarmSchedulePolicyTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun `single alarm only has a future occurrence`() {
        val alarm = millis(2026, 9, 1, 8, 30)
        assertEquals(
            alarm,
            AlarmSchedulePolicy.nextTrigger(alarm, 0, emptySet(), millis(2026, 9, 1, 8, 0), zone),
        )
        assertNull(
            AlarmSchedulePolicy.nextTrigger(alarm, 0, emptySet(), millis(2026, 9, 1, 9, 0), zone),
        )
    }

    @Test
    fun `daily alarm rolls over after today's time`() {
        val alarm = millis(2026, 8, 1, 8, 30)
        assertEquals(
            millis(2026, 9, 2, 8, 30),
            AlarmSchedulePolicy.nextTrigger(alarm, 2, emptySet(), millis(2026, 9, 1, 9, 0), zone),
        )
    }

    @Test
    fun `custom alarm selects the next ISO weekday`() {
        // 2026-09-01 is Tuesday (ISO 2); the next Monday/Friday occurrence is Friday.
        val alarm = millis(2026, 8, 1, 7, 15)
        assertEquals(
            millis(2026, 9, 4, 7, 15),
            AlarmSchedulePolicy.nextTrigger(alarm, 3, setOf(1, 5), millis(2026, 9, 1, 9, 0), zone),
        )
    }

    @Test(expected = AlarmCapabilityException::class)
    fun `holiday policy is explicitly unavailable without a calendar provider`() {
        AlarmSchedulePolicy.nextTrigger(
            millis(2026, 9, 1, 8, 30),
            1,
            emptySet(),
            millis(2026, 9, 1, 8, 0),
            zone,
        )
    }

    private fun millis(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        LocalDateTime.of(year, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()
}
