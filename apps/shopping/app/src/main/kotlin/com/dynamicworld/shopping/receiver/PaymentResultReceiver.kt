package com.dynamicworld.shopping.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.dynamicworld.shopping.database.ShoppingDatabase
import com.dynamicworld.shopping.domain.ShoppingDomainService
import com.dynamicworld.paymentprotocol.PaymentIntents
import com.dynamicworld.paymentprotocol.PaymentProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Signature-protected callback from Payment; updates the persisted order. */
class PaymentResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == WITHDRAW_ACTION) {
            val ack = PaymentIntents.withdrawResult(intent)
            val identity = PaymentProtocol.SenderIdentity(Build.VERSION.SDK_INT, if (Build.VERSION.SDK_INT >= 34) sentFromPackage else null)
            val error = PaymentProtocol.validateWithdrawResult(ack, identity)
            if (error != null) {
                Log.e(TAG, "Rejected withdrawal acknowledgement: $error")
                return
            }
            val pending = goAsync()
            scope.launch {
                try {
                    ShoppingDomainService(context.applicationContext, ShoppingDatabase.get(context)).ackCheckoutWithdrawal(ack)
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
                val db = ShoppingDatabase.get(context)
                val order = db.orderDao().get(result.orderHandle)
                if (order == null || abs(result.amount - order.total_minor / 100.0) > 0.01) {
                    Log.e(TAG, "Rejected Payment callback: order_or_amount_mismatch")
                    return@launch
                }
                ShoppingDomainService(context.applicationContext, db)
                    .applyPaymentResult(result, "payment")
            } catch (error: Exception) {
                Log.e(TAG, "Payment callback failed", error)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "ShoppingPaymentResult"
        const val ACTION = "com.dynamicworld.shopping.PAYMENT_RESULT"
        private const val WITHDRAW_ACTION = "com.dynamicworld.shopping.PAYMENT_WITHDRAW_RESULT"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
