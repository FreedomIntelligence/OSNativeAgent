package org.osnative.agent.storage

/** User requests and consumed one-shot observations survive until a terminal ACK. */
internal object PendingDeliveryPolicy {
    fun shouldExpire(type: String, sameBoot: Boolean, expiresElapsed: Long?, nowElapsed: Long): Boolean =
        type !in setOf("session.event", "query") && sameBoot && expiresElapsed != null && expiresElapsed <= nowElapsed
}
