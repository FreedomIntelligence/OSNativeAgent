package org.osnative.agent.notifications

/** Observe one submitted notification. Never repost it while confirming. */
internal object NotificationPublication {
    fun <T : Any> awaitPosted(
        read: () -> T?,
        now: () -> Long,
        pause: (Long) -> Unit,
        timeoutMs: Long = 1_000,
        intervalMs: Long = 50,
    ): T? {
        require(timeoutMs >= 0 && intervalMs > 0)
        val deadline = now() + timeoutMs
        while (true) {
            read()?.let { return it }
            val remaining = deadline - now()
            if (remaining <= 0) return null
            pause(minOf(intervalMs, remaining))
        }
    }
}
