package com.dynamicworld.sms.domain

/** Pure outbound-state policy; it deliberately does not model carrier read receipts. */
object MessageSendPolicy {
    const val RECEIVED = "received"
    const val SENT = "sent"
    const val FAILED = "failed"
    const val NO_NETWORK = "no_network"

    data class AttemptResult(val status: String, val failureReason: String)

    fun attempt(networkAvailable: Boolean): AttemptResult = if (networkAvailable) {
        AttemptResult(SENT, "")
    } else {
        AttemptResult(FAILED, NO_NETWORK)
    }

    fun canRetry(direction: String, status: String): Boolean =
        direction == "sent" && status == FAILED
}
