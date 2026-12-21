package org.osnative.agent.ui

/**
 * Which agent actions Android confirms with the user on its trusted screen.
 * The connected runtime states the policy when it accepts the connection.
 * Under `payments`, only money movement is confirmed: payment screens stay
 * guarded and the payment App's own checkout still asks the user, while
 * messages, calls and other App actions run as delegated. Until a runtime
 * says otherwise, everything is confirmed.
 */
object ConfirmationPolicy {
    @Volatile
    private var paymentsOnly = false

    fun apply(policy: String?) {
        paymentsOnly = policy == "payments"
    }

    /** Messages, calls and other actions that do not move money. */
    fun confirmsEverydayActions(): Boolean = !paymentsOnly
}
