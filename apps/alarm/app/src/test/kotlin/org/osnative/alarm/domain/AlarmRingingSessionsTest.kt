package org.osnative.alarm.domain

import org.junit.Assert.*
import org.junit.Test

class AlarmRingingSessionsTest {
    @Test fun `wall deadline and elapsed deadline both bound the active window`() {
        val sessions = AlarmRingingSessions()
        val first = sessions.begin("alarm", 2, 11000, 1000, 500)!!
        assertEquals(first, sessions.active("alarm", first.id, 1001, 501))
        assertNull(sessions.active("alarm", first.id, 11000, 502))
        val second = sessions.begin("alarm", 3, 11000, 1000, 500)!!
        // A wall clock rollback cannot extend ringing past its monotonic deadline.
        assertNull(sessions.active("alarm", second.id, 500, 10500))
    }

    @Test fun `old session cannot control or stop a new session for the same alarm`() {
        val sessions = AlarmRingingSessions()
        val first = sessions.begin("alarm", 2, 20000, 1000, 500)!!
        val next = sessions.begin("alarm", 3, 20000, 2000, 1000)!!
        assertNotEquals(first.id, next.id)
        assertNull(sessions.active("alarm", first.id, 2001, 1001))
        assertFalse(sessions.end("alarm", first.id))
        assertEquals(next, sessions.active("alarm", next.id, 2001, 1001))
    }

    @Test fun `stop and expired start cannot be revived by a stale token`() {
        val sessions = AlarmRingingSessions()
        val session = sessions.begin("alarm", 2, 11000, 1000, 500)!!
        assertTrue(sessions.end("alarm", session.id))
        assertNull(sessions.active("alarm", session.id, 1001, 501))
        assertNull(sessions.begin("alarm", 3, 1000, 1000, 501))
        assertNull(sessions.active("alarm", null, 1001, 502))
    }
}
