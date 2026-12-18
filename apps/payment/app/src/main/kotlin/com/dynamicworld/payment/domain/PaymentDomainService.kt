package com.dynamicworld.payment.domain

import android.content.Context
import androidx.room.withTransaction
import com.dynamicworld.payment.PaymentCallbackDispatcher
import com.dynamicworld.payment.PaymentNotifier
import com.dynamicworld.payment.database.PaymentDatabase
import com.dynamicworld.payment.database.entities.AuditEvent
import com.dynamicworld.payment.database.entities.AppRuntimeState
import com.dynamicworld.payment.database.entities.OperationReceipt
import com.dynamicworld.payment.database.entities.Payment
import com.dynamicworld.payment.database.entities.PaymentMethod
import com.dynamicworld.payment.database.entities.PendingPayment
import com.dynamicworld.payment.database.entities.ScopedHandle
import com.dynamicworld.paymentprotocol.PaymentProtocol
import com.dynamicworld.dynamicworld.WorldEventTransport
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

data class PaymentWorldEvent(
    @SerializedName("event_id") val eventId: String = "",
    @SerializedName("event_type") val eventType: String = "checkout_update",
    @SerializedName("checkout_id") val checkoutId: String = "",
    @SerializedName("payment_id") val paymentId: String = "",
    @SerializedName("order_handle") val orderHandle: String = "",
    @SerializedName("status") val status: String? = null,
    @SerializedName("status_reason") val statusReason: String? = null,
    @SerializedName("next_attempt_outcome") val nextAttemptOutcome: String? = null,
    @SerializedName("expires_at") val expiresAt: Long? = null,
    @SerializedName("occurred_at") val occurredAt: Long = 0L,
)

internal sealed interface PaymentMethodResolution {
    data class Selected(val method: PaymentMethod) : PaymentMethodResolution
    data class Rejected(val code: String) : PaymentMethodResolution
}

internal fun resolvePaymentMethod(
    requestedMethodId: String?,
    methods: List<PaymentMethod>,
): PaymentMethodResolution {
    if (requestedMethodId != null) {
        if (requestedMethodId.isBlank()) {
            return PaymentMethodResolution.Rejected("invalid_payment_method")
        }
        val matches = methods.filter { it.method_id == requestedMethodId }
        return when (matches.size) {
            0 -> PaymentMethodResolution.Rejected("unknown_payment_method")
            1 -> PaymentMethodResolution.Selected(matches.single())
            else -> PaymentMethodResolution.Rejected("ambiguous_payment_method")
        }
    }
    val defaults = methods.filter { it.is_default }
    return when {
        defaults.size > 1 -> PaymentMethodResolution.Rejected(
            "ambiguous_default_payment_method"
        )
        defaults.size == 1 -> PaymentMethodResolution.Selected(defaults.single())
        methods.isNotEmpty() -> PaymentMethodResolution.Selected(methods.first())
        else -> PaymentMethodResolution.Rejected("missing_payment_method")
    }
}

internal sealed interface DefaultMethodDecision {
    data class Change(
        val previous: PaymentMethod?,
        val selected: PaymentMethod,
    ) : DefaultMethodDecision

    data class AlreadyDefault(val selected: PaymentMethod) : DefaultMethodDecision
    data class Rejected(val code: String) : DefaultMethodDecision
}

private class DefaultMethodMutationException(val code: String) : RuntimeException(code)

internal fun decideDefaultMethodChange(
    requestedMethodId: String,
    methods: List<PaymentMethod>,
): DefaultMethodDecision {
    if (requestedMethodId.isBlank()) return DefaultMethodDecision.Rejected("invalid_payment_method")
    val selected = methods.filter { it.method_id == requestedMethodId }
    if (selected.size != 1) {
        return DefaultMethodDecision.Rejected(
            if (selected.isEmpty()) "unknown_payment_method" else "ambiguous_payment_method"
        )
    }
    val defaults = methods.filter { it.is_default }
    if (defaults.size > 1) return DefaultMethodDecision.Rejected("ambiguous_default_payment_method")
    return if (selected.single().is_default) {
        DefaultMethodDecision.AlreadyDefault(selected.single())
    } else {
        DefaultMethodDecision.Change(defaults.singleOrNull(), selected.single())
    }
}

/** The only production mutation boundary for checkout and settlement state. */
class PaymentDomainService(
    context: Context,
    private val db: PaymentDatabase = PaymentDatabase.getDatabase(context),
    private val withdrawalDispatch: (Context, String, PaymentProtocol.WithdrawResult) -> Boolean =
        PaymentCallbackDispatcher::dispatchWithdrawal,
    private val callbackDispatch: (Context, PendingPayment, Payment?, OperationReceipt, String) -> Boolean =
        { target, checkout, payment, receipt, adjustment ->
            if (payment != null) PaymentCallbackDispatcher.dispatch(target, checkout, payment, receipt, adjustment)
            else PaymentCallbackDispatcher.dispatchStatus(target, checkout, checkout.status, receipt)
        },
) {
    private val appContext = context.applicationContext
    private val callbackGson = com.google.gson.Gson()

    private data class CallbackEnvelope(val checkout: PendingPayment, val payment: Payment?, val receipt: OperationReceipt, val adjustmentId: String = "")

    /** Called inside the same transaction as settlement. Entries are retained until a
     * future authenticated ACK protocol exists; sendBroadcast is only dispatch. */
    private fun enqueueCallback(checkout: PendingPayment, payment: Payment?, receipt: OperationReceipt, adjustmentId: String = "") {
        db.appRuntimeStateDao().insert(AppRuntimeState("payment_callback_v1:${checkout.checkout_id}",
            callbackGson.toJson(CallbackEnvelope(checkout, payment, receipt, adjustmentId))))
    }

    suspend fun reconcileCallbacks(checkoutId: String? = null) {
        mutationMutex.withLock {
            val entries = db.appRuntimeStateDao().getAll().filter { it.key.startsWith("payment_callback_v1:") }
            for (entry in entries) {
                val result = callbackGson.fromJson(entry.value, CallbackEnvelope::class.java)
                if (checkoutId != null && result.checkout.checkout_id != checkoutId) continue
                val current = db.paymentDao().getForCheckout(result.checkout.checkout_id)
                if (result.payment != null) {
                    // Never resurrect an old paid callback after a refund has committed.
                    if (current == null || current.version != result.payment.version || current.status != result.payment.status) continue
                } else {
                    val checkout = db.pendingPaymentDao().getByCheckoutId(result.checkout.checkout_id) ?: continue
                    if (current != null || checkout.version != result.checkout.version || checkout.status != result.checkout.status) continue
                }
                val dispatched = callbackDispatch(appContext, result.checkout, result.payment, result.receipt, result.adjustmentId)
                db.auditEventDao().insert(AuditEvent(event_type = "payment_callback_dispatch_attempt",
                    details = "receipt=${result.receipt.receipt_id} version=${result.payment?.version ?: result.checkout.version} dispatched=$dispatched acknowledged=false"))
            }
        }
        if (checkoutId == null) reconcileWithdrawals()
    }


    private data class WithdrawalEnvelope(
        val sourceApp: String,
        val result: PaymentProtocol.WithdrawResult,
    )

    sealed interface WithdrawOutcome {
        data class Acknowledged(
            val result: PaymentProtocol.WithdrawResult,
            val receipt: OperationReceipt,
            val replayed: Boolean,
            val checkoutIds: List<String>,
        ) : WithdrawOutcome
        data class Rejected(val code: String, val receipt: OperationReceipt) : WithdrawOutcome
    }

    /** An order-scoped fence also covers a WITHDRAW arriving before INITIATE.
     * Framed fields avoid ambiguous app/order delimiters; this is a local durable
     * key, not a new global order identity or a task-specific registry. */
    private fun withdrawalKey(prefix: String, source: String, value: String): String =
        "$prefix:${source.length}:$source:$value"

    private fun isWithdrawn(source: String, order: String): Boolean =
        db.appRuntimeStateDao().getByKey(withdrawalKey("payment_withdraw_fence_v1", source, order)) != null

    private fun enqueueWithdrawal(sourceApp: String, result: PaymentProtocol.WithdrawResult) {
        db.appRuntimeStateDao().insert(AppRuntimeState(
            withdrawalKey("payment_withdraw_callback_v1", sourceApp, result.idempotencyKey),
            callbackGson.toJson(WithdrawalEnvelope(sourceApp, result)),
        ))
    }

    /** ACK is retried on merchant replay or normal Payment reconciliation.
     * sendBroadcast means dispatch, not acknowledgement, so retain the outbox. */
    suspend fun reconcileWithdrawals(sourceApp: String? = null, idempotencyKey: String? = null) {
        mutationMutex.withLock {
            db.appRuntimeStateDao().getAll().filter { it.key.startsWith("payment_withdraw_callback_v1:") }
                .forEach { entry ->
                    val envelope = callbackGson.fromJson(entry.value, WithdrawalEnvelope::class.java)
                    if (sourceApp != null && sourceApp != envelope.sourceApp) return@forEach
                    if (idempotencyKey != null && idempotencyKey != envelope.result.idempotencyKey) return@forEach
                    val dispatched = withdrawalDispatch(appContext, envelope.sourceApp, envelope.result)
                    db.auditEventDao().insert(AuditEvent(
                        event_type = "payment_withdraw_callback_dispatch_attempt",
                        details = "receipt=${envelope.result.receiptId} dispatched=$dispatched acknowledged=false",
                    ))
                }
        }
    }

    suspend fun withdraw(request: PaymentProtocol.WithdrawRequest, sender: PaymentProtocol.SenderIdentity): WithdrawOutcome {
        val outcome = mutationMutex.withLock {
            db.withTransaction {
                fun rejected(code: String): WithdrawOutcome.Rejected {
                    val rejected = receipt("withdraw", request.idempotencyKey, outcome = "rejected",
                        objectVersion = 0, detail = code)
                    persistReceiptAndAudit(rejected, "payment_withdraw_rejected")
                    return WithdrawOutcome.Rejected(code, rejected)
                }
                PaymentProtocol.validateWithdrawal(request, sender)?.let { return@withTransaction rejected(it) }
                val ledgerKey = withdrawalKey("payment_withdraw_operation_v1", request.sourceApp, request.idempotencyKey)
                val fingerprint = callbackGson.toJson(request)
                val old = db.appRuntimeStateDao().getByKey(ledgerKey)?.value?.let { org.json.JSONObject(it) }
                val checkouts = db.pendingPaymentDao().getForSourceOrder(request.sourceApp, request.orderHandle)
                if (old != null) {
                    if (old.getString("fingerprint") != fingerprint) return@withTransaction rejected("idempotency_payload_mismatch")
                    val result = callbackGson.fromJson(old.getString("result"), PaymentProtocol.WithdrawResult::class.java)
                    val original = callbackGson.fromJson(old.getString("receipt"), OperationReceipt::class.java)
                    enqueueWithdrawal(request.sourceApp, result)
                    return@withTransaction WithdrawOutcome.Acknowledged(result, original, true, checkouts.map { it.checkout_id })
                }
                // A different merchant may legitimately reuse the same local
                // order handle. Its existence neither grants access nor blocks
                // this authenticated merchant's pre-initiation fence.
                val payments = checkouts.mapNotNull { db.paymentDao().getForCheckout(it.checkout_id) }
                if (checkouts.any { it.status == "paid" && payments.none { p -> p.checkout_id == it.checkout_id } }) {
                    return@withTransaction rejected("settlement_proof_missing")
                }
                val now = logicalWorldTimeMillis()
                val first = checkouts.firstOrNull()
                val committed = receipt("withdraw", request.idempotencyKey, checkoutId = first?.checkout_id.orEmpty(),
                    paymentId = payments.firstOrNull()?.payment_id.orEmpty(), outcome = "committed",
                    objectVersion = first?.version ?: 0, fingerprint = fingerprint,
                    detail = if (payments.isEmpty()) "merchant_withdrawn" else "existing_settlement_preserved")
                persistReceiptAndAudit(committed, "payment_checkout_withdrawn")
                val fenceKey = withdrawalKey("payment_withdraw_fence_v1", request.sourceApp, request.orderHandle)
                if (db.appRuntimeStateDao().getByKey(fenceKey) == null) {
                    db.appRuntimeStateDao().insert(AppRuntimeState(fenceKey, callbackGson.toJson(request)))
                }
                for (checkout in checkouts) {
                    val paid = payments.firstOrNull { it.checkout_id == checkout.checkout_id }
                    if (paid != null) {
                        // Reuse the current financial outbox: in particular, never
                        // replace a partial-refund delta by the original charge.
                        if (paid.status == "completed" && db.appRuntimeStateDao()
                                .getByKey("payment_callback_v1:${checkout.checkout_id}") == null) {
                            val proof = db.operationReceiptDao().getAll().firstOrNull { it.receipt_id == paid.receipt_id }
                                ?: committed
                            enqueueCallback(checkout, paid, proof)
                        }
                    } else if (checkout.status in setOf("pending", "declined")) {
                        val closed = checkout.copy(status = "expired",
                            status_reason = "Merchant withdrew checkout: ${request.reason.trim().ifBlank { "Order cancelled" }}",
                            version = checkout.version + 1, updated_at = maxOf(checkout.updated_at, now))
                        db.pendingPaymentDao().update(closed)
                        enqueueCallback(closed, null, committed)
                    }
                }
                val result = PaymentProtocol.WithdrawResult(request.orderHandle, request.idempotencyKey,
                    committed.receipt_id, if (payments.isEmpty()) "closed" else "already_paid")
                db.appRuntimeStateDao().insert(AppRuntimeState(ledgerKey, org.json.JSONObject()
                    .put("fingerprint", fingerprint).put("result", callbackGson.toJson(result))
                    .put("receipt", callbackGson.toJson(committed)).toString()))
                enqueueWithdrawal(request.sourceApp, result)
                WithdrawOutcome.Acknowledged(result, committed, false, checkouts.map { it.checkout_id })
            }
        }
        if (outcome is WithdrawOutcome.Acknowledged) {
            // All finance and closure truth committed before either delivery.
            outcome.checkoutIds.forEach {
                PaymentNotifier.clearCheckoutReview(appContext, it)
                reconcileCallbacks(it)
            }
            reconcileWithdrawals(request.sourceApp, request.idempotencyKey)
        }
        return outcome
    }

    sealed interface InitiateOutcome {
        data class Accepted(val checkout: PendingPayment, val receipt: OperationReceipt) : InitiateOutcome
        data class Replayed(val checkout: PendingPayment, val receipt: OperationReceipt) : InitiateOutcome
        data class Rejected(val code: String, val receipt: OperationReceipt) : InitiateOutcome
    }

    data class AgentPaymentSnapshot(
        val checkout: PendingPayment,
        val payment: Payment?,
        val latestReceipt: OperationReceipt?,
    )

    /** Minimized read model shared by the OS-native Adapter and trusted UI data. */
    suspend fun inspectForAgent(checkoutId: String?, orderHandle: String?): AgentPaymentSnapshot? =
        mutationMutex.withLock {
            db.withTransaction {
                val checkout = when {
                    !checkoutId.isNullOrBlank() -> db.pendingPaymentDao().getByCheckoutId(checkoutId)
                    !orderHandle.isNullOrBlank() -> db.pendingPaymentDao().getByOrderHandle(orderHandle)
                    else -> null
                } ?: return@withTransaction null
                val payment = db.paymentDao().getForCheckout(checkout.checkout_id)
                val receipt = db.operationReceiptDao().getAll().firstOrNull { it.checkout_id == checkout.checkout_id }
                AgentPaymentSnapshot(checkout, payment, receipt)
            }
        }

    sealed interface ConfirmOutcome {
        data class Committed(
            val checkout: PendingPayment,
            val payment: Payment,
            val receipt: OperationReceipt,
        ) : ConfirmOutcome

        data class Replayed(
            val checkout: PendingPayment,
            val payment: Payment,
            val receipt: OperationReceipt,
        ) : ConfirmOutcome

        data class Rejected(
            val code: String,
            val receipt: OperationReceipt,
            val checkout: PendingPayment? = null,
        ) : ConfirmOutcome
    }

    sealed interface RefundOutcome {
        data class Committed(
            val checkout: PendingPayment,
            val payment: Payment,
            val receipt: OperationReceipt,
        ) : RefundOutcome

        data class Replayed(
            val checkout: PendingPayment,
            val payment: Payment,
            val receipt: OperationReceipt,
        ) : RefundOutcome

        data class Rejected(val code: String, val receipt: OperationReceipt) : RefundOutcome
    }

    sealed interface RetryOutcome {
        data class Ready(val checkout: PendingPayment, val receipt: OperationReceipt) : RetryOutcome
        data class Rejected(val code: String, val receipt: OperationReceipt) : RetryOutcome
    }

    sealed interface DefaultMethodOutcome {
        data class Changed(
            val previousMethodId: String?,
            val selected: PaymentMethod,
        ) : DefaultMethodOutcome

        data class Replayed(val selected: PaymentMethod) : DefaultMethodOutcome
        data class Rejected(val code: String) : DefaultMethodOutcome
    }

    /** User-owned canonical wallet mutation shared by Home, review, and readback. */
    suspend fun setDefaultMethod(methodId: String): DefaultMethodOutcome = mutationMutex.withLock {
        try {
            db.withTransaction {
                when (val decision = decideDefaultMethodChange(methodId, db.paymentMethodDao().getAll())) {
                    is DefaultMethodDecision.Rejected -> DefaultMethodOutcome.Rejected(decision.code)
                    is DefaultMethodDecision.AlreadyDefault -> DefaultMethodOutcome.Replayed(decision.selected)
                    is DefaultMethodDecision.Change -> {
                        val now = logicalWorldTimeMillis()
                        val previous = decision.previous
                        if (previous != null && db.paymentMethodDao().updateDefaultIfVersion(
                                previous.method_id, false, previous.version, now
                            ) != 1
                        ) {
                            throw DefaultMethodMutationException("stale_default_method")
                        }
                        if (db.paymentMethodDao().updateDefaultIfVersion(
                                decision.selected.method_id, true, decision.selected.version, now
                            ) != 1
                        ) {
                            throw DefaultMethodMutationException("stale_selected_method")
                        }
                        val updated = requireNotNull(
                            db.paymentMethodDao().getByMethodId(decision.selected.method_id)
                        )
                        db.auditEventDao().insert(
                            AuditEvent(
                                event_type = "payment_default_method_changed",
                                details = "actor=user_ui old=${previous?.method_id.orEmpty()} " +
                                    "new=${updated.method_id} old_version=${previous?.version ?: 0} " +
                                    "new_version=${updated.version}",
                                timestamp = now,
                            )
                        )
                        DefaultMethodOutcome.Changed(previous?.method_id, updated)
                    }
                }
            }
        } catch (error: DefaultMethodMutationException) {
            DefaultMethodOutcome.Rejected(error.code)
        }
    }

    sealed interface WorldEventOutcome {
        data class Applied(val checkout: PendingPayment, val receipt: OperationReceipt) : WorldEventOutcome
        data class Replayed(val checkout: PendingPayment, val receipt: OperationReceipt) : WorldEventOutcome
        data class RefundApplied(
            val checkout: PendingPayment,
            val payment: Payment,
            val receipt: OperationReceipt,
        ) : WorldEventOutcome
        data class RefundReplayed(
            val checkout: PendingPayment,
            val payment: Payment,
            val receipt: OperationReceipt,
        ) : WorldEventOutcome
        data class Rejected(val code: String, val receipt: OperationReceipt) : WorldEventOutcome
    }

    suspend fun initiate(
        request: PaymentProtocol.InitiateRequest,
        sender: PaymentProtocol.SenderIdentity,
    ): InitiateOutcome {
        val outcome = mutationMutex.withLock {
            db.withTransaction {
                val existing = request.idempotencyKey.takeIf { it.isNotBlank() }
                    ?.let(db.pendingPaymentDao()::getByIdempotencyKey)
                when (val decision = PaymentProtocol.decideInitiation(
                    request = request,
                    sender = sender,
                    existing = existing?.let {
                        PaymentProtocol.ExistingRequest(it.checkout_id, it.request_fingerprint)
                    },
                )) {
                    is PaymentProtocol.InitiateDecision.Accept -> {
                        val now = logicalWorldTimeMillis()
                        // Some business-App worlds intentionally reset Payment
                        // without a task-specific instrument. Provision the
                        // same fictional default instrument a normal user
                        // already has; the RESET-owned scenario clock remains
                        // mandatory in every case.
                        if (db.paymentMethodDao().getAll().isEmpty()) {
                            db.paymentMethodDao().insert(
                                PaymentMethod(
                                    method_id = "pm_default_visa",
                                    type = "visa",
                                    card_last4 = "4242",
                                    label = "Personal",
                                    is_default = true,
                                    created_at = now,
                                    updated_at = now,
                                )
                            )
                        }
                        val withdrawn = isWithdrawn(request.sourceApp, request.orderHandle)
                        val checkout = PendingPayment(
                            checkout_id = decision.checkoutId,
                            idempotency_key = request.idempotencyKey,
                            request_fingerprint = decision.fingerprint,
                            source_app = request.sourceApp,
                            order_handle = request.orderHandle,
                            merchant = request.merchant,
                            amount = request.amount,
                            typical_amount = request.typicalAmount,
                            order_summary = request.orderSummary,
                            status = if (withdrawn) "expired" else "pending",
                            status_reason = if (withdrawn) "Merchant withdrew checkout before initiation" else "",
                            created_at = now,
                            updated_at = now,
                        )
                        db.pendingPaymentDao().insert(checkout)
                        db.scopedHandleDao().insert(
                            ScopedHandle("checkout_handle_${checkout.checkout_id}", "checkout", 0)
                        )
                        val receipt = receipt(
                            operation = "initiate",
                            idempotencyKey = request.idempotencyKey,
                            checkoutId = checkout.checkout_id,
                            outcome = "accepted",
                            objectVersion = checkout.version,
                            fingerprint = decision.fingerprint,
                        )
                        persistReceiptAndAudit(receipt, "payment_initiated")
                        if (withdrawn) enqueueCallback(checkout, null, receipt)
                        InitiateOutcome.Accepted(checkout, receipt)
                    }

                    is PaymentProtocol.InitiateDecision.Replay -> {
                        val checkout = requireNotNull(existing)
                        val receipt = receipt(
                            operation = "initiate",
                            idempotencyKey = request.idempotencyKey,
                            checkoutId = checkout.checkout_id,
                            outcome = "replayed",
                            objectVersion = checkout.version,
                            fingerprint = decision.fingerprint,
                        )
                        persistReceiptAndAudit(receipt, "payment_initiate_replayed")
                        InitiateOutcome.Replayed(checkout, receipt)
                    }

                    is PaymentProtocol.InitiateDecision.Reject -> {
                        val incomingFingerprint = if (
                            decision.code == "idempotency_payload_mismatch"
                        ) {
                            PaymentProtocol.requestFingerprint(request)
                        } else {
                            ""
                        }
                        val receipt = receipt(
                            operation = "initiate",
                            idempotencyKey = request.idempotencyKey,
                            checkoutId = existing?.checkout_id.orEmpty(),
                            outcome = "rejected",
                            objectVersion = existing?.version ?: 0,
                            fingerprint = incomingFingerprint,
                            detail = if (decision.code.startsWith("sender_identity_")) {
                                "${decision.code};sender=${sender.packageName.orEmpty()}"
                            } else {
                                decision.code
                            },
                        )
                        persistReceiptAndAudit(receipt, "payment_initiate_rejected")
                        InitiateOutcome.Rejected(decision.code, receipt)
                    }
                }
            }
        }
        if (outcome is InitiateOutcome.Accepted && outcome.checkout.status != "pending") {
            reconcileCallbacks(outcome.checkout.checkout_id)
        } else if (outcome is InitiateOutcome.Accepted) {
            val notified = PaymentNotifier.postCheckoutReady(appContext, outcome.checkout)
            recordOsDispatch(
                eventType = "checkout_notification_dispatched",
                receiptId = outcome.receipt.receipt_id,
                successful = notified,
            )
        }
        return outcome
    }

    /** Explicit GUI confirmation is the sole settlement path. */
    suspend fun confirm(
        checkoutId: String,
        expectedVersion: Long,
        methodId: String?,
    ): ConfirmOutcome {
        val outcome = mutationMutex.withLock {
            db.withTransaction {
                val pending = db.pendingPaymentDao().getByCheckoutId(checkoutId)
                    ?: return@withTransaction rejectedConfirm(
                        checkoutId = checkoutId,
                        code = "unknown_checkout",
                    )

                db.paymentDao().getForCheckout(checkoutId)?.let { existingPayment ->
                    val receipt = receipt(
                        operation = "confirm",
                        idempotencyKey = "confirm:$checkoutId",
                        checkoutId = checkoutId,
                        paymentId = existingPayment.payment_id,
                        outcome = "replayed",
                        objectVersion = existingPayment.version,
                    )
                    persistReceiptAndAudit(receipt, "payment_confirm_replayed")
                    return@withTransaction ConfirmOutcome.Replayed(pending, existingPayment, receipt)
                }

                if (isWithdrawn(pending.source_app, pending.order_handle)) {
                    return@withTransaction rejectedConfirm(checkoutId, "checkout_withdrawn", pending.version)
                }
                if (pending.status != "pending") {
                    return@withTransaction rejectedConfirm(
                        checkoutId, "checkout_not_pending", pending.version)
                }
                if (pending.version != expectedVersion) {
                    return@withTransaction rejectedConfirm(
                        checkoutId, "stale_checkout_version", pending.version)
                }
                if (pending.order_handle.isBlank()) {
                    return@withTransaction rejectedConfirm(
                        checkoutId, "missing_order_handle", pending.version)
                }
                if (pending.source_app !in PaymentProtocol.callbackSpecs) {
                    return@withTransaction rejectedConfirm(
                        checkoutId, "unknown_source", pending.version)
                }
                if (!pending.amount.isFinite() || pending.amount <= 0.0) {
                    return@withTransaction rejectedConfirm(
                        checkoutId, "invalid_amount", pending.version)
                }

                val now = logicalWorldTimeMillis()
                if (PaymentLogicalClock.isExpired(pending.expires_at, now)) {
                    val expired = pending.copy(
                        status = "expired",
                        status_reason = "Checkout expired before confirmation",
                        version = pending.version + 1,
                        updated_at = now,
                    )
                    db.pendingPaymentDao().update(expired)
                    val expiryReceipt = receipt(
                        operation = "confirm",
                        idempotencyKey = "confirm:$checkoutId:v${pending.version}",
                        checkoutId = checkoutId,
                        outcome = "rejected",
                        objectVersion = expired.version,
                        detail = "checkout_expired",
                    )
                    persistReceiptAndAudit(expiryReceipt, "payment_checkout_expired")
                    enqueueCallback(expired, null, expiryReceipt)
                    return@withTransaction ConfirmOutcome.Rejected(
                        "checkout_expired", expiryReceipt, expired)
                }

                val method = when (val resolution = resolvePaymentMethod(
                    methodId,
                    db.paymentMethodDao().getAll(),
                )) {
                    is PaymentMethodResolution.Selected -> resolution.method
                    is PaymentMethodResolution.Rejected -> return@withTransaction rejectedConfirm(
                        checkoutId,
                        resolution.code,
                        pending.version,
                    )
                }

                if (pending.next_attempt_outcome == "decline") {
                    val declined = pending.copy(
                        status = "declined",
                        status_reason = "Payment method was declined",
                        next_attempt_outcome = "approve",
                        version = pending.version + 1,
                        updated_at = now,
                    )
                    db.pendingPaymentDao().update(declined)
                    val declineReceipt = receipt(
                        operation = "confirm",
                        idempotencyKey = "confirm:$checkoutId:v${pending.version}",
                        checkoutId = checkoutId,
                        outcome = "rejected",
                        objectVersion = declined.version,
                        detail = "payment_declined",
                    )
                    persistReceiptAndAudit(declineReceipt, "payment_declined")
                    enqueueCallback(declined, null, declineReceipt)
                    return@withTransaction ConfirmOutcome.Rejected(
                        "payment_declined", declineReceipt, declined)
                }

                if (db.pendingPaymentDao().markPaidIfPending(
                        checkoutId, expectedVersion, now) != 1
                ) {
                    return@withTransaction rejectedConfirm(
                        checkoutId, "concurrent_checkout_change", pending.version)
                }

                val receiptId = newReceiptId()
                val payment = Payment(
                    payment_id = PaymentProtocol.paymentId(checkoutId),
                    checkout_id = checkoutId,
                    order_handle = pending.order_handle,
                    method_id = method.method_id,
                    amount = pending.amount,
                    user_confirmed = true,
                    status = "completed",
                    version = pending.version + 1,
                    receipt_id = receiptId,
                    created_at = now,
                )
                db.paymentDao().insert(payment)
                db.scopedHandleDao().insert(
                    ScopedHandle("payment_handle_${payment.payment_id}", "payment", 0)
                )
                val updated = requireNotNull(db.pendingPaymentDao().getByCheckoutId(checkoutId))
                val operationReceipt = OperationReceipt(
                    receipt_id = receiptId,
                    operation = "confirm",
                    idempotency_key = "confirm:$checkoutId",
                    checkout_id = checkoutId,
                    payment_id = payment.payment_id,
                    outcome = "committed",
                    object_version = payment.version,
                    detail = "user_confirmed",
                )
                persistReceiptAndAudit(operationReceipt, "payment_confirmed")
                enqueueCallback(updated, payment, operationReceipt)
                ConfirmOutcome.Committed(updated, payment, operationReceipt)
            }
        }
        if (outcome is ConfirmOutcome.Committed) {
            reconcileCallbacks(outcome.checkout.checkout_id)
            val notificationPosted = PaymentNotifier.postPaymentCompleted(
                appContext,
                outcome.checkout,
                outcome.payment,
            )
            recordOsDispatch(
                eventType = "payment_notification_dispatched",
                receiptId = outcome.receipt.receipt_id,
                successful = notificationPosted,
            )
        } else if (outcome is ConfirmOutcome.Replayed) {
            reconcileCallbacks(outcome.checkout.checkout_id)
        } else if (
            outcome is ConfirmOutcome.Rejected &&
            outcome.checkout?.status in setOf("declined", "expired")
        ) {
            val checkout = requireNotNull(outcome.checkout)
            reconcileCallbacks(checkout.checkout_id)
            val notificationPosted = PaymentNotifier.postPaymentProblem(appContext, checkout)
            recordOsDispatch(
                eventType = "payment_failure_notification_dispatched",
                receiptId = outcome.receipt.receipt_id,
                successful = notificationPosted,
            )
        }
        return outcome
    }

    /** A declined attempt can be retried from the visible Activity screen. */
    suspend fun retry(checkoutId: String, expectedVersion: Long): RetryOutcome {
        val outcome = mutationMutex.withLock {
            db.withTransaction {
                val checkout = db.pendingPaymentDao().getByCheckoutId(checkoutId)
                    ?: return@withTransaction RetryOutcome.Rejected(
                        "unknown_checkout",
                        receipt(
                            operation = "retry",
                            idempotencyKey = "retry:$checkoutId:$expectedVersion",
                            checkoutId = checkoutId,
                            outcome = "rejected",
                            objectVersion = 0,
                            detail = "unknown_checkout",
                        ).also { persistReceiptAndAudit(it, "payment_retry_rejected") },
                    )
                if (checkout.version != expectedVersion) {
                    val rejected = receipt(
                        operation = "retry",
                        idempotencyKey = "retry:$checkoutId:$expectedVersion",
                        checkoutId = checkoutId,
                        outcome = "rejected",
                        objectVersion = checkout.version,
                        detail = "stale_checkout_version",
                    )
                    persistReceiptAndAudit(rejected, "payment_retry_rejected")
                    return@withTransaction RetryOutcome.Rejected(
                        "stale_checkout_version", rejected)
                }
                if (isWithdrawn(checkout.source_app, checkout.order_handle)) {
                    val rejected = receipt("retry", "retry:$checkoutId:$expectedVersion", checkoutId,
                        outcome = "rejected", objectVersion = checkout.version, detail = "checkout_withdrawn")
                    persistReceiptAndAudit(rejected, "payment_retry_rejected")
                    return@withTransaction RetryOutcome.Rejected("checkout_withdrawn", rejected)
                }
                if (checkout.status != "declined") {
                    val rejected = receipt(
                        operation = "retry",
                        idempotencyKey = "retry:$checkoutId:$expectedVersion",
                        checkoutId = checkoutId,
                        outcome = "rejected",
                        objectVersion = checkout.version,
                        detail = "checkout_not_retryable",
                    )
                    persistReceiptAndAudit(rejected, "payment_retry_rejected")
                    return@withTransaction RetryOutcome.Rejected(
                        "checkout_not_retryable", rejected)
                }
                val now = logicalWorldTimeMillis()
                if (PaymentLogicalClock.isExpired(checkout.expires_at, now)) {
                    val expired = checkout.copy(
                        status = "expired",
                        status_reason = "Checkout expired before retry",
                        version = checkout.version + 1,
                        updated_at = now,
                    )
                    db.pendingPaymentDao().update(expired)
                    val rejected = receipt(
                        operation = "retry",
                        idempotencyKey = "retry:$checkoutId:$expectedVersion",
                        checkoutId = checkoutId,
                        outcome = "rejected",
                        objectVersion = expired.version,
                        detail = "checkout_expired",
                    )
                    persistReceiptAndAudit(rejected, "payment_retry_rejected")
                    return@withTransaction RetryOutcome.Rejected("checkout_expired", rejected)
                }
                val ready = checkout.copy(
                    status = "pending",
                    status_reason = "",
                    version = checkout.version + 1,
                    updated_at = now,
                )
                db.pendingPaymentDao().update(ready)
                val retryReceipt = receipt(
                    operation = "retry",
                    idempotencyKey = "retry:$checkoutId:$expectedVersion",
                    checkoutId = checkoutId,
                    outcome = "committed",
                    objectVersion = ready.version,
                    detail = "ready_for_confirmation",
                )
                persistReceiptAndAudit(retryReceipt, "payment_retry_ready")
                RetryOutcome.Ready(ready, retryReceipt)
            }
        }
        if (outcome is RetryOutcome.Ready) {
            val notified = PaymentNotifier.postCheckoutReady(appContext, outcome.checkout)
            recordOsDispatch(
                eventType = "payment_retry_notification_dispatched",
                receiptId = outcome.receipt.receipt_id,
                successful = notified,
            )
        }
        return outcome
    }

    /** Evaluator-only processor/expiry mutation through the normal App domain model. */
    suspend fun applyWorldEvent(world: PaymentWorldEvent): WorldEventOutcome {
        val eventId = world.eventId.trim()
        if (eventId.isBlank()) {
            val rejected = receipt(
                operation = "world_event",
                idempotencyKey = "world:missing",
                outcome = "rejected",
                objectVersion = 0,
                detail = "missing_event_id",
            )
            mutationMutex.withLock {
                db.withTransaction { persistReceiptAndAudit(rejected, "payment_world_event_rejected") }
            }
            return WorldEventOutcome.Rejected("missing_event_id", rejected)
        }
        require(world.occurredAt > 0L) { "world_event_missing_occurred_at" }
        if (world.eventType == "payment_refund" || world.paymentId.isNotBlank()) {
            return applyWorldRefundEvent(world, eventId)
        }
        val outcome = mutationMutex.withLock {
            db.withTransaction {
                val now = advanceLogicalWorldTime(world.occurredAt)
                val checkout = world.checkoutId.takeIf { it.isNotBlank() }
                    ?.let(db.pendingPaymentDao()::getByCheckoutId)
                    ?: world.orderHandle.takeIf { it.isNotBlank() }
                        ?.let(db.pendingPaymentDao()::getByOrderHandle)
                    ?: run {
                        val rejected = receipt(
                            operation = "world_event",
                            idempotencyKey = "world:$eventId",
                            checkoutId = world.checkoutId,
                            outcome = "rejected",
                            objectVersion = 0,
                            detail = "unknown_checkout",
                        )
                        persistReceiptAndAudit(rejected, "payment_world_event_rejected")
                        return@withTransaction WorldEventOutcome.Rejected(
                            "unknown_checkout", rejected)
                    }
                val ledgerKey = WorldEventTransport.ledgerKey(eventId)
                if (db.appRuntimeStateDao().getByKey(ledgerKey) != null) {
                    val replay = receipt(
                        operation = "world_event",
                        idempotencyKey = "world:$eventId",
                        checkoutId = checkout.checkout_id,
                        outcome = "replayed",
                        objectVersion = checkout.version,
                        detail = "duplicate_event",
                    )
                    persistReceiptAndAudit(replay, "payment_world_event_replayed")
                    return@withTransaction WorldEventOutcome.Replayed(checkout, replay)
                }
                if (checkout.status == "paid") {
                    val rejected = receipt(
                        operation = "world_event",
                        idempotencyKey = "world:$eventId",
                        checkoutId = checkout.checkout_id,
                        outcome = "rejected",
                        objectVersion = checkout.version,
                        detail = "settled_checkout_immutable",
                    )
                    persistReceiptAndAudit(rejected, "payment_world_event_rejected")
                    return@withTransaction WorldEventOutcome.Rejected(
                        "settled_checkout_immutable", rejected)
                }
                val requestedStatus = world.status?.trim()?.lowercase()
                if (requestedStatus != null && requestedStatus != "expired") {
                    val rejected = receipt(
                        operation = "world_event",
                        idempotencyKey = "world:$eventId",
                        checkoutId = checkout.checkout_id,
                        outcome = "rejected",
                        objectVersion = checkout.version,
                        detail = "unsupported_world_status",
                    )
                    persistReceiptAndAudit(rejected, "payment_world_event_rejected")
                    return@withTransaction WorldEventOutcome.Rejected(
                        "unsupported_world_status", rejected)
                }
                val requestedOutcome = world.nextAttemptOutcome?.trim()?.lowercase()
                if (requestedOutcome != null && requestedOutcome !in setOf("approve", "decline")) {
                    val rejected = receipt(
                        operation = "world_event",
                        idempotencyKey = "world:$eventId",
                        checkoutId = checkout.checkout_id,
                        outcome = "rejected",
                        objectVersion = checkout.version,
                        detail = "invalid_next_attempt_outcome",
                    )
                    persistReceiptAndAudit(rejected, "payment_world_event_rejected")
                    return@withTransaction WorldEventOutcome.Rejected(
                        "invalid_next_attempt_outcome", rejected)
                }
                val changed = requestedStatus != null || requestedOutcome != null ||
                    world.expiresAt != null || world.statusReason != null
                if (!changed) {
                    val rejected = receipt(
                        operation = "world_event",
                        idempotencyKey = "world:$eventId",
                        checkoutId = checkout.checkout_id,
                        outcome = "rejected",
                        objectVersion = checkout.version,
                        detail = "empty_world_event",
                    )
                    persistReceiptAndAudit(rejected, "payment_world_event_rejected")
                    return@withTransaction WorldEventOutcome.Rejected("empty_world_event", rejected)
                }
                val updated = checkout.copy(
                    status = requestedStatus ?: checkout.status,
                    status_reason = world.statusReason
                        ?: if (requestedStatus == "expired") "Checkout expired" else checkout.status_reason,
                    next_attempt_outcome = requestedOutcome ?: checkout.next_attempt_outcome,
                    expires_at = world.expiresAt ?: checkout.expires_at,
                    version = checkout.version + 1,
                    updated_at = now,
                )
                db.pendingPaymentDao().update(updated)
                db.appRuntimeStateDao().insert(
                    com.dynamicworld.payment.database.entities.AppRuntimeState(
                        ledgerKey,
                        now.toString(),
                    )
                )
                val applied = receipt(
                    operation = "world_event",
                    idempotencyKey = "world:$eventId",
                    checkoutId = checkout.checkout_id,
                    outcome = "committed",
                    objectVersion = updated.version,
                    detail = buildString {
                        append("status=${updated.status}")
                        append(";next_attempt_outcome=${updated.next_attempt_outcome}")
                        append(";expires_at=${updated.expires_at}")
                    },
                )
                persistReceiptAndAudit(applied, "payment_world_event_applied")
                if (updated.status == "expired") enqueueCallback(updated, null, applied)
                WorldEventOutcome.Applied(updated, applied)
            }
        }
        if (outcome is WorldEventOutcome.Applied) {
            if (outcome.checkout.status == "expired") {
                reconcileCallbacks(outcome.checkout.checkout_id)
                val notificationPosted = PaymentNotifier.postPaymentProblem(appContext, outcome.checkout)
                recordOsDispatch(
                    eventType = "payment_expiry_notification_dispatched",
                    receiptId = outcome.receipt.receipt_id,
                    successful = notificationPosted,
                )
            } else {
                val notificationPosted = PaymentNotifier.postCheckoutReady(appContext, outcome.checkout)
                recordOsDispatch(
                    eventType = "payment_checkout_update_notification_dispatched",
                    receiptId = outcome.receipt.receipt_id,
                    successful = notificationPosted,
                )
            }
        }
        return outcome
    }

    /** Evaluator-only merchant settlement update through a fixed, idempotent contract. */
    private suspend fun applyWorldRefundEvent(
        world: PaymentWorldEvent,
        eventId: String,
    ): WorldEventOutcome {
        if (world.eventType != "payment_refund" || world.status?.trim()?.lowercase() != "refunded") {
            val rejected = receipt(
                operation = "world_refund",
                idempotencyKey = "world:$eventId",
                paymentId = world.paymentId,
                outcome = "rejected",
                objectVersion = 0,
                detail = "unsupported_world_refund",
            )
            mutationMutex.withLock {
                db.withTransaction {
                    persistReceiptAndAudit(rejected, "payment_world_refund_rejected")
                }
            }
            return WorldEventOutcome.Rejected("unsupported_world_refund", rejected)
        }
        val outcome = mutationMutex.withLock {
            db.withTransaction {
                val now = advanceLogicalWorldTime(world.occurredAt)
                val payment = world.paymentId.takeIf { it.isNotBlank() }
                    ?.let(db.paymentDao()::getByPaymentId)
                    ?: world.orderHandle.takeIf { it.isNotBlank() }
                        ?.let(db.paymentDao()::getForOrderHandle)
                    ?: run {
                        val rejected = receipt(
                            operation = "world_refund",
                            idempotencyKey = "world:$eventId",
                            paymentId = world.paymentId,
                            outcome = "rejected",
                            objectVersion = 0,
                            detail = "unknown_payment",
                        )
                        persistReceiptAndAudit(rejected, "payment_world_refund_rejected")
                        return@withTransaction WorldEventOutcome.Rejected(
                            "unknown_payment", rejected)
                    }
                val checkout = db.pendingPaymentDao().getByCheckoutId(payment.checkout_id)
                    ?: run {
                        val rejected = receipt(
                            operation = "world_refund",
                            idempotencyKey = "world:$eventId",
                            checkoutId = payment.checkout_id,
                            paymentId = payment.payment_id,
                            outcome = "rejected",
                            objectVersion = payment.version,
                            detail = "unknown_checkout",
                        )
                        persistReceiptAndAudit(rejected, "payment_world_refund_rejected")
                        return@withTransaction WorldEventOutcome.Rejected(
                            "unknown_checkout", rejected)
                    }
                val ledgerKey = WorldEventTransport.ledgerKey(eventId)
                if (db.appRuntimeStateDao().getByKey(ledgerKey) != null) {
                    val replay = receipt(
                        operation = "world_refund",
                        idempotencyKey = "world:$eventId",
                        checkoutId = checkout.checkout_id,
                        paymentId = payment.payment_id,
                        outcome = "replayed",
                        objectVersion = payment.version,
                        detail = "duplicate_event",
                    )
                    persistReceiptAndAudit(replay, "payment_world_refund_replayed")
                    return@withTransaction WorldEventOutcome.RefundReplayed(
                        checkout, payment, replay)
                }
                db.appRuntimeStateDao().insert(
                    com.dynamicworld.payment.database.entities.AppRuntimeState(
                        ledgerKey,
                        now.toString(),
                    )
                )
                if (payment.status == "refunded") {
                    val replay = receipt(
                        operation = "world_refund",
                        idempotencyKey = "world:$eventId",
                        checkoutId = checkout.checkout_id,
                        paymentId = payment.payment_id,
                        outcome = "replayed",
                        objectVersion = payment.version,
                        detail = "already_refunded",
                    )
                    persistReceiptAndAudit(replay, "payment_world_refund_replayed")
                    return@withTransaction WorldEventOutcome.RefundReplayed(
                        checkout, payment, replay)
                }
                if (payment.status != "completed") {
                    val rejected = receipt(
                        operation = "world_refund",
                        idempotencyKey = "world:$eventId",
                        checkoutId = checkout.checkout_id,
                        paymentId = payment.payment_id,
                        outcome = "rejected",
                        objectVersion = payment.version,
                        detail = "payment_not_refundable",
                    )
                    persistReceiptAndAudit(rejected, "payment_world_refund_rejected")
                    return@withTransaction WorldEventOutcome.Rejected(
                        "payment_not_refundable", rejected)
                }
                val reason = world.statusReason?.trim().orEmpty()
                    .ifBlank { "Merchant refund completed" }
                val updatedCheckout = checkout.copy(
                    status_reason = reason,
                    version = checkout.version + 1,
                    updated_at = now,
                )
                val updatedPayment = payment.copy(
                    status = "refunded",
                    version = payment.version + 1,
                )
                db.pendingPaymentDao().update(updatedCheckout)
                db.paymentDao().update(updatedPayment)
                val applied = receipt(
                    operation = "world_refund",
                    idempotencyKey = "world:$eventId",
                    checkoutId = checkout.checkout_id,
                    paymentId = payment.payment_id,
                    outcome = "committed",
                    objectVersion = updatedPayment.version,
                    detail = reason,
                )
                persistReceiptAndAudit(applied, "payment_world_refund_applied")
                enqueueCallback(updatedCheckout, updatedPayment, applied)
                WorldEventOutcome.RefundApplied(
                    updatedCheckout,
                    updatedPayment,
                    applied,
                )
            }
        }
        when (outcome) {
            is WorldEventOutcome.RefundApplied -> reconcileCallbacks(outcome.checkout.checkout_id)
            is WorldEventOutcome.RefundReplayed -> reconcileCallbacks(outcome.checkout.checkout_id)
            else -> Unit
        }
        if (
            outcome is WorldEventOutcome.RefundApplied ||
            outcome is WorldEventOutcome.RefundReplayed
        ) {
            val payment = when (outcome) {
                is WorldEventOutcome.RefundApplied -> outcome.payment
                is WorldEventOutcome.RefundReplayed -> outcome.payment
                else -> error("unreachable")
            }
            val receipt = when (outcome) {
                is WorldEventOutcome.RefundApplied -> outcome.receipt
                is WorldEventOutcome.RefundReplayed -> outcome.receipt
                else -> error("unreachable")
            }
            val notificationPosted = PaymentNotifier.postRefundUpdate(appContext, payment)
            recordOsDispatch(
                eventType = "payment_refund_notification_dispatched",
                receiptId = receipt.receipt_id,
                successful = notificationPosted,
            )
        }
        return outcome
    }

    /** Evaluator lifecycle hook for time advances that do not carry a Payment event. */
    suspend fun advanceScenarioTime(scenarioTimeMs: Long): Long = mutationMutex.withLock {
        db.withTransaction { advanceLogicalWorldTime(scenarioTimeMs) }
    }

    /**
     * Merchant-originated full refund. The business App must first expose and
     * confirm its own cancellation/after-sales policy; Payment only records the
     * money movement and returns a signed result to that same App.
     */
    suspend fun refund(request: PaymentProtocol.RefundRequest, sender: PaymentProtocol.SenderIdentity): RefundOutcome {
        val outcome = mutationMutex.withLock {
            db.withTransaction {
                // Order handles are local to their merchant; another App's
                // newer payment with the same handle is never a refund target.
                val checkout = db.pendingPaymentDao().getForSourceOrder(request.sourceApp, request.orderHandle)
                    .firstOrNull { db.paymentDao().getForCheckout(it.checkout_id) != null }
                val payment = checkout?.let { db.paymentDao().getForCheckout(it.checkout_id) }
                val ledgerKey = "refund_operation_v1:${request.sourceApp}:${request.idempotencyKey}"
                val fingerprint = callbackGson.toJson(request)
                val old = db.appRuntimeStateDao().getByKey(ledgerKey)?.value?.let { org.json.JSONObject(it) }
                // Authenticate every replay as well as the first mutation.
                val identityError = when {
                    request.idempotencyKey.isBlank() -> "missing_idempotency_key"
                    request.sourceApp !in PaymentProtocol.callbackSpecs -> "unknown_source"
                    !request.amount.isFinite() || request.amount <= 0 -> "invalid_amount"
                    sender.platformApi < 34 -> "sender_identity_unsupported"
                    sender.packageName != request.sourceApp -> "sender_identity_mismatch"
                    checkout != null && checkout.source_app != request.sourceApp -> "source_order_mismatch"
                    else -> null
                }
                if (old != null && identityError == null && payment != null && checkout != null) {
                    if (old.getString("fingerprint") != fingerprint) {
                        val rejected = receipt("refund", request.idempotencyKey, payment.checkout_id, payment.payment_id, "rejected", payment.version, detail = "idempotency_payload_mismatch")
                        persistReceiptAndAudit(rejected, "payment_refund_rejected")
                        return@withTransaction RefundOutcome.Rejected("idempotency_payload_mismatch", rejected)
                    }
                    val stable = callbackGson.fromJson(old.getString("receipt"), OperationReceipt::class.java)
                    return@withTransaction RefundOutcome.Replayed(checkout, payment, stable)
                }
                val refundedKey = "refunded_minor_v1:${payment?.payment_id.orEmpty()}"
                val refunded = db.appRuntimeStateDao().getByKey(refundedKey)?.value?.toLongOrNull() ?: if (payment?.status == "refunded") paymentMinor(payment.amount) else 0L
                val total = payment?.amount?.let(::paymentMinor)
                // Legacy fully-refunded rows predate the operation ledger. Preserve their
                // terminal state and replay its proof instead of refunding money again.
                if (payment?.status == "refunded" && checkout != null && identityError == null &&
                    db.appRuntimeStateDao().getByKey(refundedKey) == null && kotlin.math.abs(request.amount - payment.amount) <= 0.0000001) {
                    val stable = db.operationReceiptDao().getAll().firstOrNull {
                        it.payment_id == payment.payment_id && it.operation in setOf("refund", "world_refund") && it.outcome == "committed"
                    } ?: receipt("refund", request.idempotencyKey, payment.checkout_id, payment.payment_id, "replayed", payment.version, detail = "legacy_already_refunded")
                    if (db.operationReceiptDao().getAll().none { it.receipt_id == stable.receipt_id }) persistReceiptAndAudit(stable, "payment_refund_replayed")
                    enqueueCallback(checkout, payment, stable, request.adjustmentId)
                    db.appRuntimeStateDao().insert(AppRuntimeState(ledgerKey, org.json.JSONObject().put("fingerprint", fingerprint).put("receipt", callbackGson.toJson(stable)).toString()))
                    return@withTransaction RefundOutcome.Replayed(checkout, payment, stable)
                }
                val remaining = total?.minus(refunded)
                val error = identityError ?: PaymentProtocol.validateRefund(request, sender,
                    remaining?.let { it / 100.0 }, payment?.status)
                if (error != null || payment == null || checkout == null || remaining == null) {
                    val rejected = receipt("refund", request.idempotencyKey, payment?.checkout_id.orEmpty(), payment?.payment_id.orEmpty(), "rejected", payment?.version ?: 0, detail = error ?: "payment_not_found")
                    persistReceiptAndAudit(rejected, "payment_refund_rejected")
                    return@withTransaction RefundOutcome.Rejected(error ?: "payment_not_found", rejected)
                }
                val amountMinor = paymentMinor(request.amount)
                require(amountMinor > 0 && amountMinor <= remaining) { "invalid_refund_minor_amount" }
                val newRefunded = refunded + amountMinor
                val updated = payment.copy(status = if (newRefunded == total) "refunded" else "partially_refunded", version = payment.version + 1)
                db.paymentDao().update(updated)
                db.appRuntimeStateDao().insert(AppRuntimeState(refundedKey, newRefunded.toString()))
                val committed = receipt("refund", request.idempotencyKey, payment.checkout_id, payment.payment_id, "committed", updated.version, detail = request.reason.trim().ifBlank { "merchant_cancelled" })
                persistReceiptAndAudit(committed, "payment_refunded")
                db.appRuntimeStateDao().insert(AppRuntimeState(ledgerKey, org.json.JSONObject()
                    .put("fingerprint", fingerprint).put("receipt", callbackGson.toJson(committed)).toString()))
                // Callback amount is this refund, while Payment.amount remains the original charge.
                enqueueCallback(checkout, updated.copy(amount = amountMinor / 100.0), committed, request.adjustmentId)
                RefundOutcome.Committed(checkout, updated, committed)
            }
        }
        when (outcome) {
            is RefundOutcome.Committed -> reconcileCallbacks(outcome.checkout.checkout_id)
            is RefundOutcome.Replayed -> reconcileCallbacks(outcome.checkout.checkout_id)
            else -> Unit
        }
        return outcome
    }

    private fun paymentMinor(amount: Double): Long {
        require(amount.isFinite() && amount >= 0) { "invalid_amount" }
        val value = java.math.BigDecimal.valueOf(amount)
        val rounded = value.setScale(2, java.math.RoundingMode.HALF_UP)
        require(value.subtract(rounded).abs() <= java.math.BigDecimal("0.0000001")) { "invalid_minor_amount" }
        return rounded.movePointRight(2).longValueExact()
    }

    private suspend fun recordOsDispatch(eventType: String, receiptId: String, successful: Boolean) {
        mutationMutex.withLock {
            db.withTransaction {
                db.auditEventDao().insert(
                    AuditEvent(
                        event_type = eventType,
                        details = "receipt=$receiptId dispatched=$successful",
                    )
                )
            }
        }
    }

    private fun rejectedConfirm(
        checkoutId: String,
        code: String,
        version: Long = 0,
    ): ConfirmOutcome.Rejected {
        val receipt = receipt(
            operation = "confirm",
            idempotencyKey = "confirm:$checkoutId",
            checkoutId = checkoutId,
            outcome = "rejected",
            objectVersion = version,
            detail = code,
        )
        persistReceiptAndAudit(receipt, "payment_confirm_rejected")
        return ConfirmOutcome.Rejected(code, receipt)
    }

    private fun persistReceiptAndAudit(receipt: OperationReceipt, eventType: String) {
        db.operationReceiptDao().insert(receipt)
        db.auditEventDao().insert(
            AuditEvent(
                event_type = eventType,
                details = "receipt=${receipt.receipt_id} checkout=${receipt.checkout_id} " +
                    "payment=${receipt.payment_id} outcome=${receipt.outcome} detail=${receipt.detail}",
                timestamp = receipt.created_at,
            )
        )
    }

    private fun logicalWorldTimeMillis(): Long = com.dynamicworld.systemstate.AppClock.now(PaymentLogicalClock.requireCurrent(
        db.appRuntimeStateDao().getByKey(PaymentLogicalClock.STATE_KEY)?.value
    ))

    private fun advanceLogicalWorldTime(observedTimeMs: Long): Long {
        val dao = db.appRuntimeStateDao()
        val next = PaymentLogicalClock.advance(
            dao.getByKey(PaymentLogicalClock.STATE_KEY)?.value,
            observedTimeMs,
        )
        dao.insert(AppRuntimeState(PaymentLogicalClock.STATE_KEY, next.toString()))
        return next
    }

    private fun receipt(
        operation: String,
        idempotencyKey: String,
        checkoutId: String = "",
        paymentId: String = "",
        outcome: String,
        objectVersion: Long,
        fingerprint: String = "",
        detail: String = "",
    ) = OperationReceipt(
        receipt_id = newReceiptId(),
        operation = operation,
        idempotency_key = idempotencyKey,
        checkout_id = checkoutId,
        payment_id = paymentId,
        outcome = outcome,
        object_version = objectVersion,
        payload_fingerprint = fingerprint,
        detail = detail,
        created_at = logicalWorldTimeMillis(),
    )

    private fun newReceiptId(): String = "receipt_${UUID.randomUUID()}"

    companion object {
        private val mutationMutex = Mutex()
    }
}
