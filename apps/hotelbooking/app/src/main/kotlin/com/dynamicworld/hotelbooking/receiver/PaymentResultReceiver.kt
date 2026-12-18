package com.dynamicworld.hotelbooking.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.dynamicworld.hotelbooking.database.AppDatabase
import com.dynamicworld.hotelbooking.domain.HotelBookingDomainService
import com.dynamicworld.paymentprotocol.PaymentIntents
import com.dynamicworld.paymentprotocol.PaymentProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.abs

class PaymentResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == WITHDRAW_ACTION) {
            val ack = PaymentIntents.withdrawResult(intent)
            val identity = PaymentProtocol.SenderIdentity(Build.VERSION.SDK_INT,
                if (Build.VERSION.SDK_INT >= 34) sentFromPackage else null)
            val error = PaymentProtocol.validateWithdrawResult(ack, identity)
            if (error != null) {
                Log.e(TAG, "Rejected withdrawal acknowledgement: $error")
                return
            }
            val pending = goAsync()
            scope.launch {
                try {
                    HotelBookingDomainService(context.applicationContext, AppDatabase.getDatabase(context))
                        .ackCheckoutWithdrawal(ack)
                } catch (error: Exception) {
                    Log.e(TAG, "Withdrawal acknowledgement failed", error)
                } finally { pending.finish() }
            }
            return
        }
        if (intent.action != ACTION) return
        val decision = PaymentProtocol.decideCallback(
            PaymentIntents.callbackResult(intent),
            PaymentProtocol.SenderIdentity(Build.VERSION.SDK_INT, if (Build.VERSION.SDK_INT >= 34) sentFromPackage else null),
        )
        if (decision is PaymentProtocol.CallbackDecision.Reject) {
            Log.e(TAG, "Rejected Payment callback: ${decision.code}")
            return
        }
        val result = (decision as PaymentProtocol.CallbackDecision.Accept).result
        val pending = goAsync()
        scope.launch {
            try {
                val database = AppDatabase.getDatabase(context)
                val booking = database.bookingDao().getByHandle(result.orderHandle) ?: return@launch
                if (abs(result.amount - booking.total_price) > 0.01 ||
                    (booking.checkout_id.isNotBlank() && booking.checkout_id != result.checkoutId)
                ) {
                    Log.e(TAG, "Rejected Payment callback: checkout_or_amount_mismatch")
                    return@launch
                }
                HotelBookingDomainService(
                    context.applicationContext,
                    database,
                ).applyPaymentResult(result)
            } catch (error: Exception) {
                Log.e(TAG, "Payment callback failed", error)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "HotelPaymentResult"
        private const val ACTION = "com.dynamicworld.hotelbooking.PAYMENT_RESULT"
        private const val WITHDRAW_ACTION = "com.dynamicworld.hotelbooking.PAYMENT_WITHDRAW_RESULT"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
