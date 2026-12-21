package org.osnative.agent.ui

/**
 * Confirmations the user waived once, on this device's trusted screen, for one
 * delegated task. A waiver covers one Session, one device tool and named
 * recipients only, and ends when the task closes, it expires, or the Agent
 * state is cleared. It lives in memory: after a restart every action asks again.
 */
object TaskConfirmationWaivers {
    private data class Waiver(
        val sessionId: String,
        val taskId: String,
        val toolName: String,
        val recipients: Set<String>,
        val expiresAtMs: Long,
    )

    private val waivers = mutableListOf<Waiver>()

    @Synchronized
    fun grant(sessionId: String, taskId: String, toolName: String, recipients: Collection<String>, expiresAtMs: Long) {
        val normalized = recipients.map(::normalize).filter(String::isNotEmpty).toSet()
        require(sessionId.isNotBlank() && taskId.isNotBlank() && toolName.isNotBlank()) { "Waiver identity is incomplete" }
        require(normalized.isNotEmpty()) { "A waiver must name its recipients" }
        waivers += Waiver(sessionId, taskId, toolName, normalized, expiresAtMs)
    }

    @Synchronized
    fun covers(sessionId: String, toolName: String, recipient: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        waivers.removeAll { it.expiresAtMs <= nowMs }
        val target = normalize(recipient)
        return target.isNotEmpty() && waivers.any { it.sessionId == sessionId && it.toolName == toolName && target in it.recipients }
    }

    @Synchronized
    fun revokeTask(sessionId: String, taskId: String) {
        waivers.removeAll { it.sessionId == sessionId && it.taskId == taskId }
    }

    @Synchronized
    fun clear() = waivers.clear()

    private fun normalize(value: String): String = value.filter { it.isDigit() || it == '+' }
}
