package com.dynamicworld.payment

import android.content.Context
import com.dynamicworld.payment.database.PaymentDatabase
import com.dynamicworld.payment.database.entities.AppRuntimeState
import com.dynamicworld.payment.domain.PaymentDomainService
import com.dynamicworld.paymentprotocol.PaymentProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Real SQLite checks on the instrumentation-owned in-memory DB, not product orders. */
internal class PaymentWithdrawalChecks(private val context: Context, private val db: PaymentDatabase) {
    var checks = 0
        private set
    val groups = mutableListOf<String>()
    private fun expect(value: Boolean, message: String) { check(value) { message }; checks++ }
    private val source = "com.dynamicworld.ticketbooking"
    private val sender = PaymentProtocol.SenderIdentity(37, source)
    private val acknowledgements = mutableListOf<PaymentProtocol.WithdrawResult>()
    private val callbacks = mutableListOf<Triple<String, String, Double>>()
    private fun service(online: Boolean) = PaymentDomainService(context, db,
        withdrawalDispatch = { _, _, ack -> if (online) acknowledgements.add(ack); online },
        callbackDispatch = { _, checkout, payment, receipt, _ ->
            if (online) callbacks.add(Triple(payment?.status ?: checkout.status, receipt.receipt_id, payment?.amount ?: checkout.amount))
            online
        })
    private fun request(order: String, sourceApp: String = source, key: String = "init-$order") =
        PaymentProtocol.InitiateRequest(key, sourceApp, order, "Withdrawal Probe", 88.0)
    private fun withdrawal(order: String, key: String = "withdraw-$order") =
        PaymentProtocol.WithdrawRequest(key, source, order, "Carrier cancelled trip")
    private suspend fun initiate(service: PaymentDomainService, order: String) =
        (service.initiate(request(order), sender) as PaymentDomainService.InitiateOutcome.Accepted).checkout

    suspend fun run() {
        val offline = service(false)
        val online = service(true)
        val checkout = initiate(offline, "withdraw-pending")
        val closed = offline.withdraw(withdrawal(checkout.order_handle), sender) as PaymentDomainService.WithdrawOutcome.Acknowledged
        val updated = db.pendingPaymentDao().getByCheckoutId(checkout.checkout_id)!!
        expect(updated.status == "expired" && updated.version == checkout.version + 1, "Pending checkout not atomically closed")
        expect(updated.status_reason.startsWith("Merchant withdrew checkout"), "Closure reason lost")
        expect(db.paymentDao().getForCheckout(checkout.checkout_id) == null, "Withdrawal invented settlement")
        expect(closed.result.outcome == "closed", "Unpaid order claims paid")
        expect(db.appRuntimeStateDao().getAll().any { it.key.startsWith("payment_withdraw_fence_v1:") && it.value.contains(checkout.order_handle) }, "Fence not durable")
        expect(db.appRuntimeStateDao().getAll().any { it.key.startsWith("payment_withdraw_callback_v1:") && it.value.contains(closed.result.receiptId) }, "ACK outbox missing")
        expect(offline.confirm(checkout.checkout_id, updated.version, null) is PaymentDomainService.ConfirmOutcome.Rejected, "Withdrawn checkout could be paid")
        val repeated = online.withdraw(withdrawal(checkout.order_handle), sender) as PaymentDomainService.WithdrawOutcome.Acknowledged
        expect(repeated.replayed && repeated.receipt.receipt_id == closed.receipt.receipt_id, "Replay receipt changed")
        expect(db.pendingPaymentDao().getByCheckoutId(checkout.checkout_id)!!.version == updated.version, "Replay mutated checkout")
        expect(db.operationReceiptDao().getAll().count { it.operation == "withdraw" && it.idempotency_key == closed.result.idempotencyKey } == 1, "Replay duplicated withdrawal receipt")
        expect(acknowledgements.last() == closed.result, "Recreated transport changed ACK identity")
        expect(callbacks.last().first == "expired" && callbacks.last().third == 88.0, "Closed checkout did not retain real-price failed proof")
        groups += "pending_close_confirm_block_replay_and_lost_ack_recovery"

        val before = offline.withdraw(withdrawal("withdraw-before-init"), sender) as PaymentDomainService.WithdrawOutcome.Acknowledged
        expect(before.result.outcome == "closed" && db.pendingPaymentDao().getForSourceOrder(source, "withdraw-before-init").isEmpty(), "Pre-init ACK fabricated checkout")
        val delayed = initiate(offline, "withdraw-before-init")
        expect(delayed.status == "expired", "Delayed INITIATE reopened fence")
        expect(offline.confirm(delayed.checkout_id, delayed.version, null) is PaymentDomainService.ConfirmOutcome.Rejected, "Delayed INITIATE allowed debit")
        val rekeyed = (offline.initiate(request("withdraw-before-init", key = "new-init-key"), sender) as PaymentDomainService.InitiateOutcome.Accepted).checkout
        expect(rekeyed.status == "expired", "Different INITIATE key bypassed order fence")
        expect(db.paymentDao().getForCheckout(rekeyed.checkout_id) == null, "Pre-init withdrawal fabricated payment")
        groups += "withdraw_before_initiate_and_rekeyed_initiate_never_reopen"

        val declined = initiate(offline, "withdraw-declined")
        db.pendingPaymentDao().update(declined.copy(status = "declined", version = 2))
        offline.withdraw(withdrawal(declined.order_handle), sender)
        val declinedClosed = db.pendingPaymentDao().getByCheckoutId(declined.checkout_id)!!
        expect(declinedClosed.status == "expired", "Declined attempt stayed retryable")
        expect(offline.retry(declined.checkout_id, declinedClosed.version) is PaymentDomainService.RetryOutcome.Rejected, "Withdrawn declined attempt can retry")
        val foreign = "com.dynamicworld.shopping"
        val foreignSender = PaymentProtocol.SenderIdentity(37, foreign)
        val untouched = initiate(offline, "withdraw-other-owner")
        val cross = offline.withdraw(withdrawal(untouched.order_handle).copy(sourceApp = foreign), foreignSender)
        expect(cross is PaymentDomainService.WithdrawOutcome.Acknowledged && cross.result.outcome == "closed", "Merchant cannot fence its own empty namespace")
        expect(db.pendingPaymentDao().getByCheckoutId(untouched.checkout_id) == untouched, "Cross-order request changed target")
        val foreignDelayed = (offline.initiate(request(untouched.order_handle, foreign, "foreign-delayed-init"), foreignSender) as PaymentDomainService.InitiateOutcome.Accepted).checkout
        expect(foreignDelayed.status == "expired", "Other-source same handle bypassed pre-init fence")
        expect(offline.confirm(foreignDelayed.checkout_id, foreignDelayed.version, null) is PaymentDomainService.ConfirmOutcome.Rejected, "Same-handle delayed checkout payable")
        expect(db.pendingPaymentDao().getByCheckoutId(untouched.checkout_id) == untouched, "Own namespace fence changed another merchant")
        val forged = offline.withdraw(withdrawal(untouched.order_handle), foreignSender)
        expect(forged is PaymentDomainService.WithdrawOutcome.Rejected && forged.code == "sender_identity_mismatch", "Forged source accepted")
        val conflict = offline.withdraw(withdrawal(untouched.order_handle, closed.result.idempotencyKey), sender)
        expect(conflict is PaymentDomainService.WithdrawOutcome.Rejected && conflict.code == "idempotency_payload_mismatch", "Withdrawal ID reused for another order")
        groups += "decline_retry_block_sender_attestation_and_scoped_cross_order_isolation"

        val paidCheckout = initiate(offline, "withdraw-paid")
        val paid = offline.confirm(paidCheckout.checkout_id, paidCheckout.version, null) as PaymentDomainService.ConfirmOutcome.Committed
        val paidWithdrawn = online.withdraw(withdrawal(paidCheckout.order_handle), sender) as PaymentDomainService.WithdrawOutcome.Acknowledged
        expect(paidWithdrawn.result.outcome == "already_paid", "Existing charge reported unpaid")
        expect(db.paymentDao().getForCheckout(paidCheckout.checkout_id) == paid.payment, "Withdrawal changed real charge or refunded it")
        expect(callbacks.last() == Triple("completed", paid.receipt.receipt_id, 88.0), "Existing original paid proof not replayed")
        val paidVersion = paid.payment.version
        online.withdraw(withdrawal(paidCheckout.order_handle), sender)
        expect(db.paymentDao().getForCheckout(paidCheckout.checkout_id)!!.version == paidVersion, "Paid withdrawal replay changed settlement")
        val refund = PaymentProtocol.RefundRequest("withdraw-paid-adjustment", source, paidCheckout.order_handle, 8.0, "Fare correction", "withdraw-adjustment")
        online.refund(refund, sender)
        online.withdraw(withdrawal(paidCheckout.order_handle, "withdraw-after-partial"), sender)
        expect(callbacks.last().first == "partially_refunded" && callbacks.last().third == 8.0, "Withdrawal replaced refund delta by original charge")
        groups += "paid_proof_preserved_no_refund_and_partial_delta_preserved"

        val rollback = initiate(offline, "withdraw-rollback")
        val countBefore = db.operationReceiptDao().getAll().size
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_withdraw_ack BEFORE INSERT ON app_runtime_state WHEN NEW.key LIKE 'payment_withdraw_callback_v1:%' BEGIN SELECT RAISE(ABORT, 'withdraw rollback probe'); END")
        val failed = runCatching { offline.withdraw(withdrawal(rollback.order_handle), sender) }
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_withdraw_ack")
        expect(failed.isFailure, "Injected ACK outbox failure did not abort")
        expect(db.pendingPaymentDao().getByCheckoutId(rollback.checkout_id) == rollback, "Failed transaction partially closed checkout")
        expect(db.operationReceiptDao().getAll().size == countBefore, "Receipt escaped transaction rollback")
        expect(db.appRuntimeStateDao().getAll().none { it.key.startsWith("payment_withdraw_fence_v1:") && it.value.contains(rollback.order_handle) }, "Fence escaped rollback")
        expect(db.appRuntimeStateDao().getByKey("payment_callback_v1:${rollback.checkout_id}") == null, "Failed callback escaped rollback")
        groups += "real_sqlite_abort_rolls_back_fence_checkout_receipt_and_outbox"

        val sameHandle = "withdraw-shared-handle"
        val ticket = initiate(offline, sameHandle)
        val shopping = (offline.initiate(request(sameHandle, foreign, "foreign-shared-init"), foreignSender) as PaymentDomainService.InitiateOutcome.Accepted).checkout
        offline.withdraw(withdrawal(sameHandle), sender)
        expect(db.pendingPaymentDao().getByCheckoutId(ticket.checkout_id)!!.status == "expired", "Owned same-handle checkout not closed")
        expect(db.pendingPaymentDao().getByCheckoutId(shopping.checkout_id)!!.status == "pending", "Other App same-handle checkout was closed")
        expect(offline.confirm(shopping.checkout_id, shopping.version, null) is PaymentDomainService.ConfirmOutcome.Committed, "Fence leaked to another merchant")
        groups += "source_order_namespace_does_not_close_other_merchants"

        val sharedPaid = "withdraw-refund-shared-handle"
        val ownPaidCheckout = initiate(offline, sharedPaid)
        val ownPaid = offline.confirm(ownPaidCheckout.checkout_id, ownPaidCheckout.version, null) as PaymentDomainService.ConfirmOutcome.Committed
        val foreignPaidCheckout = (offline.initiate(request(sharedPaid, foreign, "foreign-paid-shared-init"), foreignSender) as PaymentDomainService.InitiateOutcome.Accepted).checkout
        val foreignPaid = offline.confirm(foreignPaidCheckout.checkout_id, foreignPaidCheckout.version, null) as PaymentDomainService.ConfirmOutcome.Committed
        offline.withdraw(withdrawal(sharedPaid), sender)
        val compensation = offline.refund(PaymentProtocol.RefundRequest("withdraw-shared-compensation", source, sharedPaid, 88.0, "Trip cancelled"), sender)
        expect(compensation is PaymentDomainService.RefundOutcome.Committed, "Same-handle foreign payment blocked own compensation")
        expect(db.paymentDao().getForCheckout(ownPaid.checkout.checkout_id)!!.status == "refunded", "Own late-paid compensation not refunded")
        expect(db.paymentDao().getForCheckout(foreignPaid.checkout.checkout_id) == foreignPaid.payment, "Compensation touched other merchant payment")
        groups += "same_handle_paid_merchants_refund_uses_source_order"

        repeat(3) { index ->
            val race = initiate(offline, "withdraw-race-$index")
            val gate = CompletableDeferred<Unit>()
            val outcomes = coroutineScope {
                val payment = async(Dispatchers.IO) { gate.await(); offline.confirm(race.checkout_id, race.version, null) }
                val withdrawal = async(Dispatchers.IO) { gate.await(); offline.withdraw(withdrawal(race.order_handle), sender) }
                gate.complete(Unit)
                payment.await() to withdrawal.await()
            }
            val finalPayment = db.paymentDao().getForCheckout(race.checkout_id)
            val ack = (outcomes.second as PaymentDomainService.WithdrawOutcome.Acknowledged).result
            expect((finalPayment == null && ack.outcome == "closed") || (finalPayment != null && ack.outcome == "already_paid"), "Concurrent withdrawal falsely reported unpaid")
            expect(db.pendingPaymentDao().getByCheckoutId(race.checkout_id)!!.status != "pending", "Concurrent operation left checkout payable")
        }
        groups += "concurrent_confirmation_or_withdrawal_has_one_truth"
    }
}
