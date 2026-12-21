package com.dynamicworld.payment

import android.app.Activity
import android.app.Instrumentation
import android.app.NotificationManager
import android.os.Bundle
import androidx.room.Room
import com.dynamicworld.payment.database.PaymentDatabase
import com.dynamicworld.payment.database.entities.*
import com.dynamicworld.payment.domain.PaymentDomainService
import com.dynamicworld.paymentprotocol.PaymentProtocol
import kotlinx.coroutines.runBlocking

/** Isolated real-Room recovery and financial-replay checks; no product orders are used. */
class CommerceReliabilityInstrumentation : Instrumentation() {
    private var checks = 0
    private fun expect(condition: Boolean, message: () -> Any = { "Expectation failed" }) {
        check(condition, message)
        checks += 1
    }
    private var receiverBoundary = false
    override fun onCreate(arguments: Bundle?) {
        receiverBoundary = arguments?.getString("withdraw_receiver_boundary") == "true"
        super.onCreate(arguments)
        start()
    }
    override fun onStart() {
        if (receiverBoundary) {
            try {
                finish(Activity.RESULT_OK, PaymentWithdrawReceiverBoundaryChecks.run(targetContext))
            } catch (error: Throwable) {
                finish(Activity.RESULT_CANCELED, Bundle().apply {
                    putString("withdraw_receiver_boundary", "failed")
                    putString("error", error.stackTraceToString())
                })
            }
            return
        }
        val result = Bundle()
        val db = Room.inMemoryDatabaseBuilder(targetContext, PaymentDatabase::class.java).build()
        val handles = mutableListOf<String>()
        var code = Activity.RESULT_OK
        try {
            runBlocking {
                db.appRuntimeStateDao().insert(AppRuntimeState("logical_time_ms", System.currentTimeMillis().toString()))
                db.paymentMethodDao().insert(PaymentMethod(method_id = "probe_method", type = "visa", card_last4 = "4242", is_default = true))
                val source = "com.dynamicworld.ticketbooking"
                val sender = PaymentProtocol.SenderIdentity(37, source)
                val request = PaymentProtocol.InitiateRequest("recovery_probe", source, "recovery_probe", "Recovery Probe", 176.0)
                val offline = PaymentDomainService(targetContext, db) { _, _, _, _, _ -> false }
                val initiated = offline.initiate(request, sender) as PaymentDomainService.InitiateOutcome.Accepted
                handles += initiated.checkout.checkout_id
                val paid = offline.confirm(initiated.checkout.checkout_id, initiated.checkout.version, null) as PaymentDomainService.ConfirmOutcome.Committed
                handles += paid.payment.payment_id
                expect(db.paymentDao().getAll().size == 1)
                expect(db.appRuntimeStateDao().getAll().any { it.key.startsWith("payment_callback_v1:") })
                // Recreate only the service/transport: committed state and its stable receipt survive.
                val deliveries = mutableListOf<Triple<String, String, Double>>()
                val restarted = PaymentDomainService(targetContext, db) { _, checkout, payment, receipt, _ ->
                    deliveries += Triple(payment?.status ?: checkout.status, receipt.receipt_id, payment?.amount ?: checkout.amount); true
                }
                restarted.reconcileCallbacks()
                expect(deliveries.single() == Triple("completed", paid.receipt.receipt_id, 176.0))
                restarted.confirm(initiated.checkout.checkout_id, initiated.checkout.version, null)
                expect(db.paymentDao().getAll().size == 1)
                expect(deliveries.last().second == paid.receipt.receipt_id)
                val refund = PaymentProtocol.RefundRequest("reprice16", source, request.orderHandle, 16.0, "Fare difference", "revision16")
                expect(restarted.refund(refund, sender) is PaymentDomainService.RefundOutcome.Committed)
                expect(deliveries.last().first == "partially_refunded" && deliveries.last().third == 16.0)
                val version = db.paymentDao().getAll().single().version
                expect(restarted.refund(refund, sender) is PaymentDomainService.RefundOutcome.Replayed)
                expect(db.paymentDao().getAll().single().version == version)
                expect(restarted.refund(refund.copy(amount = 17.0), sender) is PaymentDomainService.RefundOutcome.Rejected)
                val other = PaymentProtocol.SenderIdentity(37, "com.dynamicworld.fooddelivery")
                expect(restarted.refund(refund.copy(sourceApp = other.packageName!!), other) is PaymentDomainService.RefundOutcome.Rejected)
                val rest = PaymentProtocol.RefundRequest("cancel_remainder", source, request.orderHandle, 160.0, "Cancel", "cancel_probe")
                expect(restarted.refund(rest, sender) is PaymentDomainService.RefundOutcome.Committed)
                expect(db.appRuntimeStateDao().getByKey("refunded_minor_v1:${paid.payment.payment_id}")?.value == "17600")
                deliveries.clear()
                restarted.reconcileCallbacks()
                expect(deliveries.single().first == "refunded" && deliveries.single().third == 160.0)
                restarted.confirm(initiated.checkout.checkout_id, initiated.checkout.version, null)
                expect(deliveries.all { it.first == "refunded" }) { "Paid was resurrected after refund" }
                expect(restarted.refund(rest.copy(idempotencyKey = "excess", amount = 0.01), sender) is PaymentDomainService.RefundOutcome.Rejected)
                expect(db.paymentDao().getAll().size == 1)
                val retryRequest = request.copy(idempotencyKey = "decline_probe", orderHandle = "decline_probe")
                val retryCheckout = (offline.initiate(retryRequest, sender) as PaymentDomainService.InitiateOutcome.Accepted).checkout
                handles += retryCheckout.checkout_id
                db.pendingPaymentDao().update(retryCheckout.copy(next_attempt_outcome = "decline"))
                val declined = offline.confirm(retryCheckout.checkout_id, retryCheckout.version, null) as PaymentDomainService.ConfirmOutcome.Rejected
                restarted.reconcileCallbacks(retryCheckout.checkout_id)
                expect(deliveries.last().first == "declined")
                val ready = restarted.retry(retryCheckout.checkout_id, declined.checkout!!.version) as PaymentDomainService.RetryOutcome.Ready
                val afterRetry = restarted.confirm(ready.checkout.checkout_id, ready.checkout.version, null) as PaymentDomainService.ConfirmOutcome.Committed
                handles += afterRetry.payment.payment_id
                expect(afterRetry.payment.version > declined.checkout.version)
                expect(deliveries.last().first == "completed")
                expect(db.paymentDao().getAll().size == 2)
                // A fully-refunded legacy row has no operation/outbox ledger; retry must not refund twice.
                val legacyCheckout = initiated.checkout.copy(checkout_id = "legacy_checkout", idempotency_key = "legacy", order_handle = "legacy_order", amount = 20.0, status = "paid")
                val legacyPayment = paid.payment.copy(checkout_id = legacyCheckout.checkout_id, payment_id = "legacy_payment", order_handle = legacyCheckout.order_handle, amount = 20.0, status = "refunded", version = 2)
                db.pendingPaymentDao().insert(legacyCheckout)
                db.paymentDao().insert(legacyPayment)
                expect(restarted.refund(PaymentProtocol.RefundRequest("legacy-refund", source, "legacy_order", 20.0), sender) is PaymentDomainService.RefundOutcome.Replayed)
                expect(db.paymentDao().getByPaymentId("legacy_payment")!!.version == 2L)
                val withdrawal = PaymentWithdrawalChecks(targetContext, db)
                withdrawal.run()
                checks += withdrawal.checks
                result.putInt("withdraw_checks", withdrawal.checks)
                result.putString("withdraw_groups", withdrawal.groups.joinToString(","))
                result.putString("case_groups", "durable settlement, stable replay, partial/full refund, ownership, terminal delivery, merchant withdrawal")
            }
            result.putInt("checks", checks)
            result.putString("commerce_reliability", "passed")
        } catch (error: Throwable) {
            result.putString("commerce_reliability", "failed")
            result.putString("error", error.stackTraceToString())
            code = Activity.RESULT_CANCELED
        } finally {
            val manager = targetContext.getSystemService(NotificationManager::class.java)
            handles.addAll(db.pendingPaymentDao().getAll().map { it.checkout_id })
            handles.addAll(db.paymentDao().getAll().map { it.payment_id })
            handles.forEach { manager.cancel(it.hashCode() and 0x7fffffff) }
            db.close()
        }
        finish(code, result)
    }
}
