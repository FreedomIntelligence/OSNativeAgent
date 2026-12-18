package com.dynamicworld.payment

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.dynamicworld.payment.database.entities.Payment
import com.dynamicworld.payment.database.entities.PendingPayment

/** Ordinary Android notifications are the OS-observable payment signal. */
object PaymentNotifier {
    private const val CHANNEL_ID = "payments"

    fun postCheckoutReady(context: Context, checkout: PendingPayment): Boolean =
        post(
            context = context,
            notificationId = checkout.checkout_id.hashCode(),
            title = "Payment review required",
            text = "${checkout.merchant}: ${formatAmount(checkout.amount)}",
        )

    /** An order-scoped withdrawal invalidates the old review notification. */
    fun clearCheckoutReview(context: Context, checkoutId: String) {
        context.getSystemService(NotificationManager::class.java)
            .cancel(checkoutId.hashCode() and 0x7fffffff)
    }

    fun postPaymentCompleted(
        context: Context,
        checkout: PendingPayment,
        payment: Payment,
    ): Boolean = post(
            context = context,
            notificationId = payment.payment_id.hashCode(),
            title = "Payment completed",
            text = "${checkout.merchant}: ${formatAmount(payment.amount)}",
        )

    fun postPaymentProblem(context: Context, checkout: PendingPayment): Boolean = post(
        context = context,
        notificationId = checkout.checkout_id.hashCode(),
        title = if (checkout.status == "expired") "Checkout expired" else "Payment declined",
        text = buildString {
            append(checkout.merchant)
            append(": ")
            append(formatAmount(checkout.amount))
            checkout.status_reason.takeIf { it.isNotBlank() }?.let {
                append(" · ")
                append(it)
            }
        },
    )

    /** Generic on purpose: the ordinary Activity carries merchant/order details. */
    fun postRefundUpdate(context: Context, payment: Payment): Boolean = post(
        context = context,
        notificationId = payment.payment_id.hashCode(),
        title = "Refund update",
        text = "A payment refund status changed.",
    )

    private fun post(context: Context, notificationId: Int, title: String, text: String): Boolean {
        return try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Payments", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
            val openApp = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(openApp)
                .setAutoCancel(true)
                .build()
            manager.notify(notificationId and 0x7fffffff, notification)
            true
        } catch (error: Exception) {
            android.util.Log.e("PaymentNotifier", "notification post failed", error)
            false
        }
    }

    private fun formatAmount(amount: Double): String = "$%.2f".format(amount)
}
