package org.osnative.agent.runtime

/** Retry an unacknowledged outbox message without tearing down the shared tool connection. */
internal class PendingRetryQueue(
    private val schedule: (Long, () -> Unit) -> (() -> Unit),
    private val replay: (String) -> Unit,
) {
    private class State(var delayMs: Long = 1_000, var cancel: (() -> Unit)? = null)
    private val pending = mutableMapOf<String, State>()
    private var closed = false

    @Synchronized fun retry(messageId: String) {
        if (closed) return
        val state = pending.getOrPut(messageId) { State() }
        if (state.cancel != null) return
        val delay = state.delayMs
        state.delayMs = (delay * 2).coerceAtMost(30_000)
        state.cancel = schedule(delay) {
            val active = synchronized(this) {
                if (closed || pending[messageId] !== state) false else {
                    state.cancel = null
                    true
                }
            }
            if (active) replay(messageId)
        }
    }

    @Synchronized fun acknowledge(messageId: String) {
        pending.remove(messageId)?.cancel?.invoke()
    }

    @Synchronized fun close() {
        closed = true
        pending.values.forEach { it.cancel?.invoke() }
        pending.clear()
    }
}
