package org.osnative.agent.gui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

/**
 * Apps that settle payments register a handler for a payment request. Their
 * windows are where the user authorizes money to move, so agent input there is
 * sensitive: Android asks the user before each such action, and no task
 * authorization waives it. Package Manager answers from current registrations,
 * so a newly installed payment App is covered without configuration.
 */
class PaymentSurfaces(private val context: Context) {
    fun isPaymentSurface(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val pm = context.packageManager
        val flags = PackageManager.ResolveInfoFlags.of(0)
        return ACTIVITY_ACTIONS.any { action ->
            pm.queryIntentActivities(Intent(action).setPackage(packageName), flags).isNotEmpty()
        } || RECEIVER_ACTIONS.any { action ->
            pm.queryBroadcastReceivers(Intent(action).setPackage(packageName), flags).isNotEmpty()
        }
    }

    fun label(packageName: String): String = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))).toString()
    }.getOrDefault(packageName)

    companion object {
        /** Android payment-app handlers and this device's checkout protocol. */
        val ACTIVITY_ACTIONS = listOf("org.chromium.intent.action.PAY")
        val RECEIVER_ACTIONS = listOf("com.dynamicworld.payment.INITIATE")
    }
}
