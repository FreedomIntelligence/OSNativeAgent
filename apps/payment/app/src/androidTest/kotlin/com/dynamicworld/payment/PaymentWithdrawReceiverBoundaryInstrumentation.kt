package com.dynamicworld.payment

import android.content.Context
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Bundle
import com.dynamicworld.payment.database.PaymentDatabase
import com.dynamicworld.paymentprotocol.PaymentIntents
import com.dynamicworld.paymentprotocol.PaymentProtocol
import java.util.UUID

/** Explicit signed-receiver integration probe. No order is created/changed;
 * rejected audit receipts remain until caller restores its product backup. */
internal object PaymentWithdrawReceiverBoundaryChecks {
    fun run(targetContext: Context): Bundle {
        val result = Bundle()
        try {
            val db = PaymentDatabase.getDatabase(targetContext)
            check(db.appRuntimeStateDao().getByKey("logical_time_ms") != null) { "Initialize Payment world before explicit boundary probe" }
            check(targetContext.packageManager.checkPermission(PaymentProtocol.INTERNAL_PAYMENT_PERMISSION,
                targetContext.packageName) == PackageManager.PERMISSION_GRANTED)
            @Suppress("DEPRECATION")
            val receiver = targetContext.packageManager.getReceiverInfo(ComponentName(PaymentProtocol.PAYMENT_PACKAGE,
                PaymentProtocol.WITHDRAW_RECEIVER), 0)
            check(receiver.permission == PaymentProtocol.INTERNAL_PAYMENT_PERMISSION && receiver.exported)
            val checkouts = db.pendingPaymentDao().getAll()
            val payments = db.paymentDao().getAll()
            val state = db.appRuntimeStateDao().getAll()
            val probe = "withdraw_receiver_probe_${UUID.randomUUID()}"
            val request = PaymentProtocol.WithdrawRequest(probe, "com.dynamicworld.ticketbooking", probe, "Boundary probe")
            // The caller has the same signing permission, but Android attests
            // com.dynamicworld.payment, never the claimed ticket merchant.
            check(PaymentIntents.send(targetContext, PaymentIntents.withdraw(request)))
            var receipt = db.operationReceiptDao().getAll().firstOrNull { it.operation == "withdraw" && it.idempotency_key == probe }
            repeat(100) {
                if (receipt == null) {
                    Thread.sleep(50)
                    receipt = db.operationReceiptDao().getAll().firstOrNull { it.operation == "withdraw" && it.idempotency_key == probe }
                }
            }
            check(receipt != null) { "Actual signed receiver did not finish" }
            check(receipt!!.outcome == "rejected" && receipt!!.detail == "sender_identity_mismatch") { "Claimed merchant trusted instead of Android sender: ${receipt!!.detail}" }
            check(db.pendingPaymentDao().getAll() == checkouts) { "Forged receiver request changed checkout" }
            check(db.paymentDao().getAll() == payments) { "Forged receiver request changed settlement" }
            check(db.appRuntimeStateDao().getAll() == state) { "Forged receiver request created fence or outbox" }
            result.putString("withdraw_receiver_boundary", "passed")
            result.putString("actual_sender", targetContext.packageName)
            result.putString("claimed_source", request.sourceApp)
            result.putString("rejection", receipt!!.detail)
            result.putInt("checks", 8)
        } catch (error: Throwable) {
            result.putString("withdraw_receiver_boundary", "failed")
            result.putString("error", error.stackTraceToString())
            throw error
        }
        return result
    }
}
