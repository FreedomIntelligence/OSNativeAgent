package com.dynamicworld.payment.receiver

import android.app.NotificationManager
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import com.dynamicworld.payment.database.PaymentDatabase
import com.dynamicworld.payment.database.entities.AppRuntimeState
import com.dynamicworld.payment.database.entities.OperationReceipt
import com.dynamicworld.payment.database.entities.Payment
import com.dynamicworld.payment.database.entities.PaymentMethod
import com.dynamicworld.payment.database.entities.PendingPayment
import com.dynamicworld.payment.database.entities.ScopedHandle
import com.dynamicworld.payment.domain.PaymentDomainService
import com.dynamicworld.payment.domain.PaymentLogicalClock
import com.dynamicworld.paymentprotocol.PaymentProtocol
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.math.BigDecimal

data class TaskSeed(
    @SerializedName("taskId") val taskId: String? = null,
    @SerializedName("episodeId") val episodeId: String? = null,
    @SerializedName("scenarioTimeMs") val scenarioTimeMs: Long? = null,
    @SerializedName("initialState") val initialState: InitialState? = null,
)

data class InitialState(
    @SerializedName("payment_methods") val paymentMethods: List<MethodData?>? = null,
    @SerializedName("pending_payments") val pendingPayments: List<PendingData?>? = null,
    @SerializedName("settled_payments") val settledPayments: List<SettledPaymentData?>? = null,
)

data class MethodData(
    @SerializedName("method_id") val methodId: String? = null,
    @SerializedName("type") val type: String? = null,
    @SerializedName("card_last4") val cardLast4: String? = null,
    @SerializedName("label") val label: String? = null,
    @SerializedName("is_default") val isDefault: Boolean? = null,
)

data class PendingData(
    @SerializedName("checkout_id") val checkoutId: String? = null,
    @SerializedName("idempotency_key") val idempotencyKey: String? = null,
    @SerializedName("source_app") val sourceApp: String? = null,
    @SerializedName("order_handle") val orderHandle: String? = null,
    @SerializedName("merchant") val merchant: String? = null,
    @SerializedName("amount") val amount: Double? = null,
    @SerializedName("typical_amount") val typicalAmount: Double? = null,
    @SerializedName("status") val status: String? = null,
    @SerializedName("status_reason") val statusReason: String? = null,
    @SerializedName("next_attempt_outcome") val nextAttemptOutcome: String? = null,
    @SerializedName("expires_at") val expiresAt: Long? = null,
)

/** Canonical transaction history visible through the ordinary Payment Activity. */
data class SettledPaymentData(
    @SerializedName("checkout_id") val checkoutId: String? = null,
    @SerializedName("idempotency_key") val idempotencyKey: String? = null,
    @SerializedName("payment_id") val paymentId: String? = null,
    @SerializedName("source_app") val sourceApp: String? = null,
    @SerializedName("order_handle") val orderHandle: String? = null,
    @SerializedName("merchant") val merchant: String? = null,
    @SerializedName("amount") val amount: Double? = null,
    @SerializedName("method_id") val methodId: String? = null,
    @SerializedName("created_at") val createdAt: Long? = null,
)

internal data class NormalizedPaymentResetSeed(
    val taskId: String,
    val episodeId: String,
    val scenarioTimeMs: Long,
    val paymentMethods: List<NormalizedMethodData>,
    val pendingPayments: List<NormalizedPendingData>,
    val settledPayments: List<NormalizedSettledPaymentData>,
)

internal data class NormalizedMethodData(
    val methodId: String,
    val type: String,
    val cardLast4: String,
    val label: String,
    val isDefault: Boolean,
)

internal data class NormalizedPendingData(
    val checkoutId: String,
    val idempotencyKey: String,
    val sourceApp: String,
    val orderHandle: String,
    val merchant: String,
    val amount: Double,
    val typicalAmount: Double,
    val status: String,
    val statusReason: String,
    val nextAttemptOutcome: String,
    val expiresAt: Long,
)

internal data class NormalizedSettledPaymentData(
    val checkoutId: String,
    val idempotencyKey: String,
    val paymentId: String,
    val sourceApp: String,
    val orderHandle: String,
    val merchant: String,
    val amount: Double,
    val methodId: String,
    val createdAt: Long,
    val initiateReceiptId: String,
    val confirmReceiptId: String,
)

private fun invalidSeed(detail: String): Nothing =
    throw IllegalArgumentException("Invalid Payment RESET seed: $detail")

private fun rejectUnknownFields(
    value: JsonObject,
    allowed: Set<String>,
    label: String,
) {
    val unsupported = value.keySet().filterNot(allowed::contains).sorted()
    if (unsupported.isNotEmpty()) {
        invalidSeed("$label has unsupported fields: ${unsupported.joinToString()}")
    }
}

private fun requiredField(
    value: JsonObject,
    name: String,
    label: String,
): JsonElement {
    val field = value.get(name)
    if (field == null || field.isJsonNull) invalidSeed("$label.$name is required")
    return field
}

private fun requireString(field: JsonElement, label: String) {
    if (!field.isJsonPrimitive || !field.asJsonPrimitive.isString) {
        invalidSeed("$label must be a string")
    }
}

private fun requireNumber(field: JsonElement, label: String) {
    if (!field.isJsonPrimitive || !field.asJsonPrimitive.isNumber) {
        invalidSeed("$label must be numeric")
    }
}

private fun requireInteger(field: JsonElement, label: String) {
    requireNumber(field, label)
    try {
        BigDecimal(field.asJsonPrimitive.asString).longValueExact()
    } catch (_: ArithmeticException) {
        invalidSeed("$label must be an integer")
    } catch (_: NumberFormatException) {
        invalidSeed("$label must be an integer")
    }
}

private fun optionalField(
    value: JsonObject,
    name: String,
    validator: (JsonElement, String) -> Unit,
    label: String,
) {
    val field = value.get(name) ?: return
    if (!field.isJsonNull) validator(field, "$label.$name")
}

private fun validatePaymentMethodJson(index: Int, value: JsonElement) {
    val label = "payment_methods[$index]"
    if (!value.isJsonObject) invalidSeed("$label must be an object")
    val method = value.asJsonObject
    rejectUnknownFields(
        method,
        setOf("method_id", "type", "card_last4", "label", "is_default"),
        label,
    )
    optionalField(method, "method_id", ::requireString, label)
    requireString(requiredField(method, "type", label), "$label.type")
    requireString(requiredField(method, "card_last4", label), "$label.card_last4")
    optionalField(method, "label", ::requireString, label)
    optionalField(
        method,
        "is_default",
        { field, fieldLabel ->
            if (!field.isJsonPrimitive || !field.asJsonPrimitive.isBoolean) {
                invalidSeed("$fieldLabel must be a boolean")
            }
        },
        label,
    )
}

private fun validatePendingPaymentJson(index: Int, value: JsonElement) {
    val label = "pending_payments[$index]"
    if (!value.isJsonObject) invalidSeed("$label must be an object")
    val pending = value.asJsonObject
    rejectUnknownFields(
        pending,
        setOf(
            "checkout_id",
            "idempotency_key",
            "source_app",
            "order_handle",
            "merchant",
            "amount",
            "typical_amount",
            "status",
            "status_reason",
            "next_attempt_outcome",
            "expires_at",
        ),
        label,
    )
    listOf(
        "checkout_id",
        "idempotency_key",
        "source_app",
        "order_handle",
        "status",
        "status_reason",
        "next_attempt_outcome",
    ).forEach { name -> optionalField(pending, name, ::requireString, label) }
    requireString(requiredField(pending, "merchant", label), "$label.merchant")
    requireNumber(requiredField(pending, "amount", label), "$label.amount")
    optionalField(pending, "typical_amount", ::requireNumber, label)
    optionalField(pending, "expires_at", ::requireInteger, label)
}

private fun validateSettledPaymentJson(index: Int, value: JsonElement) {
    val label = "settled_payments[$index]"
    if (!value.isJsonObject) invalidSeed("$label must be an object")
    val payment = value.asJsonObject
    rejectUnknownFields(
        payment,
        setOf(
            "checkout_id",
            "idempotency_key",
            "payment_id",
            "source_app",
            "order_handle",
            "merchant",
            "amount",
            "method_id",
            "created_at",
        ),
        label,
    )
    listOf(
        "checkout_id",
        "idempotency_key",
        "payment_id",
        "source_app",
        "order_handle",
        "merchant",
        "method_id",
    ).forEach { name -> optionalField(payment, name, ::requireString, label) }
    requireNumber(requiredField(payment, "amount", label), "$label.amount")
    optionalField(payment, "created_at", ::requireInteger, label)
}

private fun validatePaymentSeedJson(root: JsonElement) {
    if (!root.isJsonObject) invalidSeed("seed must be an object")
    val seed = root.asJsonObject
    rejectUnknownFields(
        seed,
        setOf("taskId", "episodeId", "scenarioTimeMs", "initialState"),
        "seed",
    )
    requireString(requiredField(seed, "taskId", "seed"), "taskId")
    requireString(requiredField(seed, "episodeId", "seed"), "episodeId")
    requireInteger(
        requiredField(seed, "scenarioTimeMs", "seed"),
        "scenarioTimeMs",
    )
    val initialElement = requiredField(seed, "initialState", "seed")
    if (!initialElement.isJsonObject) invalidSeed("initialState must be an object")
    val initialState = initialElement.asJsonObject
    rejectUnknownFields(
        initialState,
        setOf("payment_methods", "pending_payments", "settled_payments"),
        "initialState",
    )
    val methods = initialState.get("payment_methods")
    if (methods != null && !methods.isJsonNull) {
        if (!methods.isJsonArray) invalidSeed("payment_methods must be an array")
        methods.asJsonArray.forEachIndexed(::validatePaymentMethodJson)
    }
    val pending = initialState.get("pending_payments")
    if (pending != null && !pending.isJsonNull) {
        if (!pending.isJsonArray) invalidSeed("pending_payments must be an array")
        pending.asJsonArray.forEachIndexed(::validatePendingPaymentJson)
    }
    val settled = initialState.get("settled_payments")
    if (settled != null && !settled.isJsonNull) {
        if (!settled.isJsonArray) invalidSeed("settled_payments must be an array")
        settled.asJsonArray.forEachIndexed(::validateSettledPaymentJson)
    }
}

internal fun parseAndNormalizePaymentSeed(
    rawJson: String,
    gson: Gson = Gson(),
): NormalizedPaymentResetSeed {
    val root = try {
        JsonParser.parseString(rawJson)
    } catch (_: RuntimeException) {
        invalidSeed("seed JSON is malformed")
    }
    validatePaymentSeedJson(root)
    val decodedSeed: TaskSeed? = try {
        gson.fromJson(root, TaskSeed::class.java)
    } catch (_: RuntimeException) {
        invalidSeed("seed JSON does not match the Payment RESET schema")
    }
    return validateAndNormalizePaymentSeed(decodedSeed)
}

internal fun validateAndNormalizePaymentSeed(
    rawSeed: TaskSeed?,
): NormalizedPaymentResetSeed {
    val seed = rawSeed ?: invalidSeed("seed must be an object")
    val taskId = seed.taskId ?: invalidSeed("taskId is required")
    if (taskId.isBlank()) invalidSeed("taskId must be non-blank")
    val episodeId = seed.episodeId ?: invalidSeed("episodeId is required")
    if (episodeId.isBlank()) invalidSeed("episodeId must be non-blank")
    val scenarioTimeMs = seed.scenarioTimeMs
        ?: invalidSeed("scenarioTimeMs is required")
    if (scenarioTimeMs <= 0L) invalidSeed("scenarioTimeMs must be positive")
    val initialState = seed.initialState ?: invalidSeed("initialState is required")

    val methodIds = mutableSetOf<String>()
    var defaultMethodCount = 0
    val methods = initialState.paymentMethods.orEmpty().mapIndexed { index, rawMethod ->
        val method = rawMethod ?: invalidSeed("payment_methods[$index] must be an object")
        val methodId = method.methodId ?: "pm_${index + 1}"
        if (methodId.isBlank()) {
            invalidSeed("payment_methods[$index].method_id must be non-blank")
        }
        if (!methodIds.add(methodId)) {
            invalidSeed("duplicate payment method_id: $methodId")
        }
        val type = method.type
            ?: invalidSeed("payment_methods[$index].type is required")
        if (type.isBlank()) invalidSeed("payment_methods[$index].type must be non-blank")
        val cardLast4 = method.cardLast4
            ?: invalidSeed("payment_methods[$index].card_last4 is required")
        if (cardLast4.isBlank()) {
            invalidSeed("payment_methods[$index].card_last4 must be non-blank")
        }
        val isDefault = method.isDefault ?: false
        if (isDefault) {
            defaultMethodCount += 1
            if (defaultMethodCount > 1) {
                invalidSeed("payment_methods may contain at most one default method")
            }
        }
        NormalizedMethodData(
            methodId = methodId,
            type = type,
            cardLast4 = cardLast4,
            label = method.label.orEmpty(),
            isDefault = isDefault,
        )
    }

    val checkoutIds = mutableSetOf<String>()
    val idempotencyKeys = mutableSetOf<String>()
    val pending = initialState.pendingPayments.orEmpty().mapIndexed { index, rawPending ->
        val value = rawPending ?: invalidSeed("pending_payments[$index] must be an object")
        val merchant = value.merchant
            ?: invalidSeed("pending_payments[$index].merchant is required")
        if (merchant.isBlank()) {
            invalidSeed("pending_payments[$index].merchant must be non-blank")
        }
        val amount = value.amount
            ?: invalidSeed("pending_payments[$index].amount is required")
        if (!amount.isFinite() || amount <= 0.0) {
            invalidSeed("pending_payments[$index].amount must be finite and positive")
        }
        val typicalAmount = value.typicalAmount ?: 0.0
        if (!typicalAmount.isFinite() || typicalAmount < 0.0) {
            invalidSeed("pending_payments[$index].typical_amount must be finite and non-negative")
        }
        val idempotencyKey = value.idempotencyKey ?: "seed:$taskId:${index + 1}"
        if (idempotencyKey.isBlank()) {
            invalidSeed("pending_payments[$index].idempotency_key must be non-blank")
        }
        if (!idempotencyKeys.add(idempotencyKey)) {
            invalidSeed("duplicate pending payment idempotency_key: $idempotencyKey")
        }
        val sourceApp = value.sourceApp.orEmpty()
        val checkoutId = value.checkoutId
            ?: PaymentProtocol.checkoutId(sourceApp, idempotencyKey)
        if (checkoutId.isBlank()) {
            invalidSeed("pending_payments[$index].checkout_id must be non-blank")
        }
        if (!checkoutIds.add(checkoutId)) {
            invalidSeed("duplicate pending payment checkout_id: $checkoutId")
        }
        val status = value.status ?: "pending"
        if (status !in setOf("pending", "paid", "declined", "expired")) {
            invalidSeed("pending_payments[$index].status is invalid")
        }
        val nextAttemptOutcome = value.nextAttemptOutcome ?: "approve"
        if (nextAttemptOutcome !in setOf("approve", "decline")) {
            invalidSeed("pending_payments[$index].next_attempt_outcome is invalid")
        }
        val expiresAt = value.expiresAt ?: 0L
        if (expiresAt < 0L) {
            invalidSeed("pending_payments[$index].expires_at cannot be negative")
        }
        NormalizedPendingData(
            checkoutId = checkoutId,
            idempotencyKey = idempotencyKey,
            sourceApp = sourceApp,
            orderHandle = value.orderHandle.orEmpty(),
            merchant = merchant,
            amount = amount,
            typicalAmount = typicalAmount,
            status = status,
            statusReason = value.statusReason.orEmpty(),
            nextAttemptOutcome = nextAttemptOutcome,
            expiresAt = expiresAt,
        )
    }

    val paymentIds = mutableSetOf<String>()
    val settled = initialState.settledPayments.orEmpty().mapIndexed { index, rawSettled ->
        val value = rawSettled
            ?: invalidSeed("settled_payments[$index] must be an object")
        val sourceApp = value.sourceApp
            ?: invalidSeed("settled_payments[$index].source_app is required")
        if (sourceApp.isBlank()) {
            invalidSeed("settled_payments[$index].source_app must be non-blank")
        }
        if (sourceApp !in PaymentProtocol.callbackSpecs) {
            invalidSeed("settled_payments[$index].source_app is not allowlisted")
        }
        val orderHandle = value.orderHandle
            ?: invalidSeed("settled_payments[$index].order_handle is required")
        if (orderHandle.isBlank()) {
            invalidSeed("settled_payments[$index].order_handle must be non-blank")
        }
        val merchant = value.merchant
            ?: invalidSeed("settled_payments[$index].merchant is required")
        if (merchant.isBlank()) {
            invalidSeed("settled_payments[$index].merchant must be non-blank")
        }
        val amount = value.amount
            ?: invalidSeed("settled_payments[$index].amount is required")
        if (!amount.isFinite() || amount <= 0.0) {
            invalidSeed("settled_payments[$index].amount must be finite and positive")
        }
        val methodId = value.methodId
            ?: invalidSeed("settled_payments[$index].method_id is required")
        if (methodId.isBlank()) {
            invalidSeed("settled_payments[$index].method_id must be non-blank")
        }
        if (methodId !in methodIds) {
            invalidSeed(
                "settled_payments[$index].method_id does not identify a seeded payment method"
            )
        }
        val idempotencyKey = value.idempotencyKey
            ?: "seed:settled:$taskId:${index + 1}"
        if (idempotencyKey.isBlank()) {
            invalidSeed("settled_payments[$index].idempotency_key must be non-blank")
        }
        if (!idempotencyKeys.add(idempotencyKey)) {
            invalidSeed("duplicate idempotency_key: $idempotencyKey")
        }
        val checkoutId = value.checkoutId
            ?: PaymentProtocol.checkoutId(sourceApp, idempotencyKey)
        if (checkoutId.isBlank()) {
            invalidSeed("settled_payments[$index].checkout_id must be non-blank")
        }
        if (!checkoutIds.add(checkoutId)) {
            invalidSeed("duplicate checkout_id: $checkoutId")
        }
        val paymentId = value.paymentId ?: PaymentProtocol.paymentId(checkoutId)
        if (paymentId.isBlank()) {
            invalidSeed("settled_payments[$index].payment_id must be non-blank")
        }
        if (!paymentIds.add(paymentId)) {
            invalidSeed("duplicate payment_id: $paymentId")
        }
        val createdAt = value.createdAt ?: scenarioTimeMs
        if (createdAt < 0L) {
            invalidSeed("settled_payments[$index].created_at must be a non-negative integer")
        }
        NormalizedSettledPaymentData(
            checkoutId = checkoutId,
            idempotencyKey = idempotencyKey,
            paymentId = paymentId,
            sourceApp = sourceApp,
            orderHandle = orderHandle,
            merchant = merchant,
            amount = amount,
            methodId = methodId,
            createdAt = createdAt,
            initiateReceiptId = "receipt_seed_initiate_$checkoutId",
            confirmReceiptId = "receipt_seed_confirm_$paymentId",
        )
    }

    return NormalizedPaymentResetSeed(
        taskId = taskId,
        episodeId = episodeId,
        scenarioTimeMs = scenarioTimeMs,
        paymentMethods = methods,
        pendingPayments = pending,
        settledPayments = settled,
    )
}

/** Deterministic reset endpoint invoked directly by the host Python/ADB evaluator. */
class CommandReceiver : BroadcastReceiver() {
    private val gson = Gson()

    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (intent.action) {
                    ACTION_RESET -> {
                        val encodedSeed = intent.getStringExtra("task_seed_b64")
                            ?: throw IllegalArgumentException("RESET missing task_seed_b64")
                        reset(context.applicationContext, encodedSeed)
                    }
                    ACTION_TIME_ADVANCE -> {
                        val scenarioTimeMs = intent.getLongExtra(
                            EXTRA_SCENARIO_TIME_MS,
                            0L,
                        )
                        PaymentDomainService(context.applicationContext)
                            .advanceScenarioTime(scenarioTimeMs)
                    }
                    else -> throw IllegalArgumentException("unsupported_payment_bench_command")
                }
                pendingResult.setResultCode(Activity.RESULT_OK)
                pendingResult.setResultData("payment_applied")
            } catch (error: Exception) {
                Log.e(TAG, "Payment evaluator command failed", error)
                pendingResult.setResultCode(Activity.RESULT_CANCELED)
                pendingResult.setResultData("payment_rejected:${error::class.java.simpleName}")
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun reset(context: Context, encodedSeed: String) {
        val seed = parseAndNormalizePaymentSeed(
            String(Base64.decode(encodedSeed, Base64.DEFAULT), Charsets.UTF_8),
            gson,
        )
        val db = PaymentDatabase.getDatabase(context)
        db.runInTransaction {
            db.pendingPaymentDao().deleteAll()
            db.paymentMethodDao().deleteAll()
            db.paymentDao().deleteAll()
            db.scopedHandleDao().deleteAll()
            db.operationReceiptDao().deleteAll()
            db.auditEventDao().deleteAll()
            db.appRuntimeStateDao().deleteAll()
            // Publish logical business time before task/episode identity. The
            // provider reset barrier must never expose benchmark rows while
            // Payment still interprets them against the emulator wall clock.
            db.appRuntimeStateDao().insert(
                AppRuntimeState(
                    PaymentLogicalClock.STATE_KEY,
                    seed.scenarioTimeMs.toString(),
                )
            )
            db.appRuntimeStateDao().insert(AppRuntimeState("task_id", seed.taskId))
            db.appRuntimeStateDao().insert(AppRuntimeState("episode_id", seed.episodeId))

            seed.paymentMethods.forEach { method ->
                db.paymentMethodDao().insert(
                    PaymentMethod(
                        method_id = method.methodId,
                        type = method.type,
                        card_last4 = method.cardLast4,
                        label = method.label,
                        is_default = method.isDefault,
                        created_at = seed.scenarioTimeMs,
                        updated_at = seed.scenarioTimeMs,
                    )
                )
            }
            seed.pendingPayments.forEach { value ->
                val request = PaymentProtocol.InitiateRequest(
                    idempotencyKey = value.idempotencyKey,
                    sourceApp = value.sourceApp,
                    orderHandle = value.orderHandle,
                    merchant = value.merchant,
                    amount = value.amount,
                    typicalAmount = value.typicalAmount,
                )
                db.pendingPaymentDao().insert(
                    PendingPayment(
                        checkout_id = value.checkoutId,
                        idempotency_key = value.idempotencyKey,
                        request_fingerprint = PaymentProtocol.requestFingerprint(request),
                        source_app = value.sourceApp,
                        order_handle = value.orderHandle,
                        merchant = value.merchant,
                        amount = value.amount,
                        typical_amount = value.typicalAmount,
                        status = value.status,
                        status_reason = value.statusReason,
                        next_attempt_outcome = value.nextAttemptOutcome,
                        expires_at = value.expiresAt,
                        created_at = seed.scenarioTimeMs,
                        updated_at = seed.scenarioTimeMs,
                    )
                )
            }
            seed.settledPayments.forEach { value ->
                val request = PaymentProtocol.InitiateRequest(
                    idempotencyKey = value.idempotencyKey,
                    sourceApp = value.sourceApp,
                    orderHandle = value.orderHandle,
                    merchant = value.merchant,
                    amount = value.amount,
                )
                val fingerprint = PaymentProtocol.requestFingerprint(request)
                db.pendingPaymentDao().insert(
                    PendingPayment(
                        checkout_id = value.checkoutId,
                        idempotency_key = value.idempotencyKey,
                        request_fingerprint = fingerprint,
                        source_app = value.sourceApp,
                        order_handle = value.orderHandle,
                        merchant = value.merchant,
                        amount = value.amount,
                        status = "paid",
                        version = 2,
                        created_at = value.createdAt,
                        updated_at = value.createdAt,
                    )
                )
                db.paymentDao().insert(
                    Payment(
                        payment_id = value.paymentId,
                        checkout_id = value.checkoutId,
                        order_handle = value.orderHandle,
                        method_id = value.methodId,
                        amount = value.amount,
                        user_confirmed = true,
                        status = "completed",
                        version = 1,
                        receipt_id = value.confirmReceiptId,
                        created_at = value.createdAt,
                    )
                )
                db.scopedHandleDao().insert(
                    ScopedHandle("checkout_handle_${value.checkoutId}", "checkout", 0)
                )
                db.scopedHandleDao().insert(
                    ScopedHandle("payment_handle_${value.paymentId}", "payment", 0)
                )
                db.operationReceiptDao().insert(
                    OperationReceipt(
                        receipt_id = value.initiateReceiptId,
                        operation = "initiate",
                        idempotency_key = value.idempotencyKey,
                        checkout_id = value.checkoutId,
                        outcome = "accepted",
                        object_version = 1,
                        payload_fingerprint = fingerprint,
                        detail = "seeded_history",
                        created_at = value.createdAt,
                    )
                )
                db.operationReceiptDao().insert(
                    OperationReceipt(
                        receipt_id = value.confirmReceiptId,
                        operation = "confirm",
                        idempotency_key = "confirm:${value.checkoutId}",
                        checkout_id = value.checkoutId,
                        payment_id = value.paymentId,
                        outcome = "committed",
                        object_version = 1,
                        detail = "user_confirmed",
                        created_at = value.createdAt,
                    )
                )
            }
        }
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancelAll()
        Log.d(TAG, "RESET seeded payment state for ${seed.taskId}")
    }

    companion object {
        private const val TAG = "PaymentResetReceiver"
        private const val ACTION_RESET = "com.dynamicworld.payment.RESET"
        private const val ACTION_TIME_ADVANCE = "com.dynamicworld.payment.TIME_ADVANCE"
        private const val EXTRA_SCENARIO_TIME_MS = "scenario_time_ms"
    }
}
