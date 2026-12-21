package org.osnative.alarm.domain

import java.util.UUID

/** A live ringing process is transient; persisted snooze scheduling remains in AlarmStore. */
data class AlarmRingingSession(
    val entityId: String,
    val id: String,
    val resourceVersion: Int,
    val endsAtWall: Long,
    val endsAtElapsed: Long,
) {
    fun isWithinWindow(wallNow: Long, elapsedNow: Long): Boolean =
        wallNow < endsAtWall && elapsedNow < endsAtElapsed
}

class AlarmRingingSessions {
    private var current: AlarmRingingSession? = null

    @Synchronized fun begin(entityId: String, resourceVersion: Int, endsAtWall: Long,
        wallNow: Long, elapsedNow: Long): AlarmRingingSession? {
        val remaining = endsAtWall - wallNow
        current = if (remaining > 0) AlarmRingingSession(entityId, UUID.randomUUID().toString(),
            resourceVersion, endsAtWall, elapsedNow + remaining) else null
        return current
    }

    @Synchronized fun active(entityId: String, sessionId: String?, wallNow: Long,
        elapsedNow: Long): AlarmRingingSession? {
        val session = current ?: return null
        if (!session.isWithinWindow(wallNow, elapsedNow)) { current = null; return null }
        return session.takeIf { it.entityId == entityId && (sessionId == null || it.id == sessionId) }
    }

    @Synchronized fun end(entityId: String, sessionId: String? = null): Boolean {
        val session = current ?: return false
        if (session.entityId != entityId || (sessionId != null && session.id != sessionId)) return false
        current = null
        return true
    }

    companion object { internal val process = AlarmRingingSessions() }
}
