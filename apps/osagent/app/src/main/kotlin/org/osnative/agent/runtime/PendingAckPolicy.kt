package org.osnative.agent.runtime

internal enum class PendingAckAction { ACKNOWLEDGE, RETRY }

/** Decides whether an Android durable-outbox row has reached a terminal ACK. */
internal object PendingAckPolicy {
    fun queryRejected(retryable: Boolean): PendingAckAction =
        if (retryable) PendingAckAction.RETRY else PendingAckAction.ACKNOWLEDGE

    fun sessionEvent(accepted: Boolean, retryable: Boolean): PendingAckAction =
        if (accepted || !retryable) PendingAckAction.ACKNOWLEDGE else PendingAckAction.RETRY
}
