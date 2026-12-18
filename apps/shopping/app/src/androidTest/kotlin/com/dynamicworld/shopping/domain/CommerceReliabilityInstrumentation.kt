package com.dynamicworld.shopping.domain

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import androidx.room.Room
import com.dynamicworld.shopping.CommandReceiver
import com.dynamicworld.shopping.database.*
import com.dynamicworld.paymentprotocol.PaymentProtocol
import android.content.Intent
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

class CommerceReliabilityInstrumentation : Instrumentation() {
    private var checks = 0
    private fun expect(condition: Boolean, message: () -> Any = { "Expectation failed" }) {
        check(condition, message)
        checks += 1
    }
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = Bundle()
        val interruptRefundRead = java.util.concurrent.atomic.AtomicBoolean(false)
        val refundReadInterrupted = java.util.concurrent.atomic.AtomicBoolean(false)
        lateinit var db: ShoppingDatabase
        db = Room.inMemoryDatabaseBuilder(targetContext, ShoppingDatabase::class.java)
            .setQueryCallback({ sql, args ->
                if (sql.contains("SELECT * FROM app_runtime_state", ignoreCase = true) &&
                    args.any { it?.toString() == "shopping_refund_v1:reset-refund-a" } && interruptRefundRead.compareAndSet(true, false)) {
                    // The recovery-loop guard has already passed, but this
                    // suspended DAO read has not returned its old refund yet.
                    db.openHelper.writableDatabase.execSQL("INSERT OR REPLACE INTO app_runtime_state (`key`, value, updated_at) VALUES ('reset_generation', 'during-refund-read', 1)")
                    refundReadInterrupted.set(true)
                }
            }, java.util.concurrent.Executor { it.run() })
            .build()
        var code = Activity.RESULT_OK
        try {
            runBlocking {
                val now = System.currentTimeMillis()
                db.runtimeDao().insert(AppRuntimeState("episode_id", "shopping-commerce-fixture", now))
                db.productDao().insert(Product("probe", title = "Probe", brand = "Probe", category = "Other", seller = "Probe", description = "Probe", price_minor = 1000, stock_count = 20, updated_at = now))
                val domain = ShoppingDomainService(targetContext, db)
                db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_receipt BEFORE INSERT ON app_runtime_state WHEN NEW.`key` = 'osa_operation:crash' BEGIN SELECT RAISE(ABORT, 'fault_after_effect'); END")
                expect(runCatching { domain.addToCart("probe", 2, "crash", "android_appfunctions") }.isFailure)
                expect(db.cartDao().get("probe") == null) { "Effect committed without its receipt" }
                expect(db.auditDao().getAll().isEmpty())
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_receipt")
                expect(domain.addToCart("probe", 2, "crash", "android_appfunctions").getString("status") == "committed")
                expect(domain.addToCart("probe", 2, "crash", "android_appfunctions").getBoolean("duplicate"))
                expect(db.cartDao().get("probe")!!.quantity == 2)
                val noOp = domain.setCartQuantity("probe", 2, "no_op", "android_appfunctions")
                expect(noOp.getString("status") == "committed" && !noOp.getBoolean("changed"))
                expect(runCatching { domain.addToCart("probe", 3, "crash", "android_appfunctions") }.isFailure)
                // Force the same post-write/pre-ledger failure for a world listing change.
                db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_world_ledger BEFORE INSERT ON app_runtime_state WHEN NEW.`key` = 'world_event:event1' BEGIN SELECT RAISE(ABORT, 'fault_before_ledger'); END")
                val event = JSONObject().put("event_id", "event1").put("event_type", "product_changed").put("object_handle", "probe").put("occurred_at", now + 1000).put("price_minor", 900).toString()
                val receiver = CommandReceiver()
                expect(runCatching { receiver.handleEvent(targetContext, db, event) }.isFailure)
                expect(db.productDao().get("probe")!!.price_minor == 1000L)
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_world_ledger")
                // The canonical event application commits a durable effect, and the Android
                // receiver drains it afterwards. A restart at this point cannot lose publication.
                receiver.handleEvent(targetContext, db, event)
                expect(db.runtimeDao().get("world_effect:event1") != null)
                val current = db.productDao().get("probe")!!
                receiver.handleEvent(targetContext, db, event)
                expect(db.productDao().get("probe") == current)
                expect(runCatching { receiver.handleEvent(targetContext, db, JSONObject(event).put("price_minor", 800).toString()) }.isFailure)
                expect(runCatching { receiver.handleEvent(targetContext, db, JSONObject(event).put("event_id", "older").put("occurred_at", now).toString()) }.isFailure)
                // The signed Payments protocol currently settles USD. A CNY or
                // mixed basket must never be silently charged as USD.
                db.cartDao().deleteAll()
                db.productDao().insert(Product("cny", title = "CNY item", brand = "Probe", category = "Other", seller = "Probe", description = "Probe", price_minor = 12900, currency = "CNY", stock_count = 3, updated_at = now))
                domain.addToCart("cny", 1, "currency-cny", "gui")
                val beforeCurrency = db.productDao().get("cny")
                expect(domain.beginPaymentCheckout("gui") == null)
                expect(db.productDao().get("cny") == beforeCurrency)
                expect(db.orderDao().getAll().isEmpty())
                expect(db.runtimeDao().get("checkout_conflict")!!.value.contains("USD only"))
                domain.addToCart("probe", 1, "currency-usd", "gui")
                expect(domain.beginPaymentCheckout("gui") == null)
                expect(db.orderDao().getAll().isEmpty())
                expect(db.cartDao().getAll().size == 2)
                expect(db.runtimeDao().get("checkout_conflict")!!.value.contains("different currencies"))
                val sent = mutableListOf<Intent>()
                var dispatchSucceeds = false
                val transport: (android.content.Context, Intent) -> Boolean = { _, intent -> sent += Intent(intent); dispatchSucceeds }
                fun settlementDomain() = ShoppingDomainService(targetContext, db, transport)
                fun order(id: String) = ShoppingOrder(id, "pending_payment", 1000, item_summary = "Probe ×1", created_at = now, updated_at = now)
                val pending = order("withdraw-probe")
                db.orderDao().insert(pending)
                db.orderLineDao().insert(OrderLine(order_id = pending.order_id, sku = "probe", title_snapshot = "Probe", quantity = 1, unit_price_minor = 1000))
                db.productDao().update(db.productDao().get("probe")!!.copy(stock_count = 19))
                // The merchant cancellation and durable withdrawal must roll back together.
                db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_withdraw BEFORE INSERT ON app_runtime_state WHEN NEW.`key` = 'shopping_withdraw_v1:withdraw-probe' BEGIN SELECT RAISE(ABORT, 'withdraw_outbox_failure'); END")
                expect(runCatching { settlementDomain().cancelOrder(pending.order_id, "gui") }.isFailure)
                expect(db.orderDao().get(pending.order_id)!!.status == "pending_payment" && db.productDao().get("probe")!!.stock_count == 19)
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_withdraw")
                settlementDomain().cancelOrder(pending.order_id, "gui")
                val withdrawalKey = "shopping_withdraw_v1:${pending.order_id}"
                expect(db.orderDao().get(pending.order_id)!!.status == "cancelled" && db.productDao().get("probe")!!.stock_count == 20)
                expect(db.runtimeDao().get(withdrawalKey) != null && sent.last().action == PaymentProtocol.ACTION_WITHDRAW)
                expect(sent.last().getStringExtra(PaymentProtocol.EXTRA_SOURCE_APP) == "com.dynamicworld.shopping" && !sent.last().hasExtra(PaymentProtocol.EXTRA_AMOUNT))
                val wire = sent.last()
                settlementDomain().cancelOrder(pending.order_id, "gui")
                expect(db.productDao().get("probe")!!.stock_count == 20)
                dispatchSucceeds = true
                sent.clear()
                CommandReceiver.recoverPaymentHandoffs(targetContext, db, transport)
                expect(sent.single().action == PaymentProtocol.ACTION_WITHDRAW)
                expect(sent.single().getStringExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY) == wire.getStringExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY))
                val ack = PaymentProtocol.WithdrawResult(pending.order_id, wire.getStringExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY)!!, "withdraw-receipt", "closed")
                expect(!settlementDomain().ackCheckoutWithdrawal(ack.copy(idempotencyKey = "unrelated")))
                expect(db.runtimeDao().get(withdrawalKey) != null)
                settlementDomain().applyPaymentResult(PaymentProtocol.CallbackResult(pending.order_id, "checkout-withdraw", "", "failed", 10.0, 2, "failed-proof", "failed-callback"))
                expect(db.runtimeDao().get(withdrawalKey) != null && db.orderDao().get(pending.order_id)!!.settled_amount_minor == 0L)
                expect(settlementDomain().ackCheckoutWithdrawal(ack))
                expect(db.runtimeDao().get(withdrawalKey) == null && !settlementDomain().ackCheckoutWithdrawal(ack))
                sent.clear()
                CommandReceiver.recoverPaymentHandoffs(targetContext, db, transport)
                expect(sent.isEmpty() && db.runtimeDao().get("shopping_withdraw_ack_v1:${pending.order_id}") != null)
                settlementDomain().applyPaymentResult(PaymentProtocol.CallbackResult(pending.order_id, "checkout-withdraw", "payment-late", "paid", 10.0, 3, "paid-proof", "paid-callback"))
                expect(db.orderDao().get(pending.order_id)!!.status == "cancelled" && db.orderDao().get(pending.order_id)!!.tracking_status == "refund_pending")
                expect(db.productDao().get("probe")!!.stock_count == 20 && sent.last().action == PaymentProtocol.ACTION_REFUND)
                settlementDomain().applyPaymentResult(PaymentProtocol.CallbackResult(pending.order_id, "checkout-withdraw", "payment-late", "refunded", 10.0, 4, "refund-proof", "refund-callback"))
                expect(db.orderDao().get(pending.order_id)!!.status == "refunded")
                val failed = order("failed-probe")
                db.orderDao().insert(failed)
                settlementDomain().applyPaymentResult(PaymentProtocol.CallbackResult(failed.order_id, "checkout-failed", "", "failed", 10.0, 2, "failed-receipt", "failed-independent"))
                expect(db.orderDao().get(failed.order_id)!!.status == "payment_failed")
                expect(db.orderDao().get(failed.order_id)!!.settled_amount_minor == 0L) { "Failed authorization was recorded as settled money" }
                val legacy = order("legacy-withdraw").copy(status = "cancelled", checkout_id = "checkout-legacy")
                db.orderDao().insert(legacy)
                db.orderDao().insert(order("legacy-no-request").copy(status = "cancelled"))
                sent.clear()
                CommandReceiver.recoverPaymentHandoffs(targetContext, db, transport)
                val recovered = sent.single { it.action == PaymentProtocol.ACTION_WITHDRAW }
                expect(recovered.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == legacy.order_id)
                expect(db.runtimeDao().get("shopping_withdraw_v1:legacy-no-request") == null)
                val recoveredPayload = db.runtimeDao().get("shopping_withdraw_v1:${legacy.order_id}")!!.value
                CommandReceiver.recoverPaymentHandoffs(targetContext, db, transport)
                expect(db.runtimeDao().get("shopping_withdraw_v1:${legacy.order_id}")!!.value == recoveredPayload)
                expect(settlementDomain().ackCheckoutWithdrawal(PaymentProtocol.WithdrawResult(legacy.order_id,
                    recovered.getStringExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY)!!, "legacy-ack", "closed")))
                CommandReceiver.recoverPaymentHandoffs(targetContext, db, transport)
                expect(db.runtimeDao().get("shopping_withdraw_v1:${legacy.order_id}") == null)
                db.orderDao().insert(order("reset-pending-a"))
                db.orderDao().insert(order("reset-pending-b"))
                db.runtimeDao().insert(AppRuntimeState("reset_in_progress", "1", now))
                sent.clear()
                CommandReceiver.recoverPaymentHandoffs(targetContext, db, transport)
                expect(sent.isEmpty()) { "Reset seed was dispatched before publication" }
                db.runtimeDao().delete("reset_in_progress")
                val crossing = mutableListOf<Intent>()
                CommandReceiver.recoverPaymentHandoffs(targetContext, db) { _, intent ->
                    crossing += Intent(intent)
                    runBlocking { db.runtimeDao().insert(AppRuntimeState("episode_id", "next-episode", now)) }
                    true
                }
                expect(crossing.size == 1 && crossing.single().action == PaymentProtocol.ACTION_INITIATE) { "A recovery snapshot continued dispatching after reset changed its episode" }
                db.runtimeDao().insert(AppRuntimeState("episode_id", "shopping-commerce-fixture", now))
                db.runtimeDao().insert(AppRuntimeState("reset_in_progress", "1", now))
                settlementDomain().cancelOrder("reset-pending-a", "gui")
                settlementDomain().cancelOrder("reset-pending-b", "gui")
                db.runtimeDao().delete("reset_in_progress")
                crossing.clear()
                CommandReceiver.recoverPaymentHandoffs(targetContext, db) { _, intent ->
                    crossing += Intent(intent)
                    runBlocking { db.runtimeDao().insert(AppRuntimeState("reset_generation", "next-generation", now)) }
                    true
                }
                expect(crossing.size == 1 && crossing.single().action == PaymentProtocol.ACTION_WITHDRAW) { "Withdrawal snapshot crossed reset generation" }
                // Only isolated Room fixture data is cleared here. The App's
                // product database and the real Payment transport remain untouched.
                db.clearAllTables()
                db.runtimeDao().insert(AppRuntimeState("episode_id", "refund-reset-fixture", now))
                db.runtimeDao().insert(AppRuntimeState("reset_generation", "before-refund-read", now))
                for (id in listOf("reset-refund-a", "reset-refund-b")) {
                    db.orderDao().insert(order(id).copy(status = "cancelled", tracking_status = "refund_pending", settled_amount_minor = 1000,
                        payment_id = "payment-$id", created_at = if (id.endsWith("a")) now + 1 else now))
                    db.runtimeDao().insert(AppRuntimeState("shopping_refund_v1:$id", com.google.gson.Gson().toJson(
                        PaymentProtocol.RefundRequest("refund:$id", "com.dynamicworld.shopping", id, 10.0, "Order cancelled")), now))
                }
                db.runtimeDao().insert(AppRuntimeState("reset_in_progress", "1", now))
                sent.clear()
                CommandReceiver.recoverPaymentHandoffs(targetContext, db, transport)
                expect(sent.isEmpty()) { "Refund sent while reset was in progress" }
                db.runtimeDao().delete("reset_in_progress")
                interruptRefundRead.set(true)
                CommandReceiver.recoverPaymentHandoffs(targetContext, db, transport)
                expect(refundReadInterrupted.get()) { "Refund DAO-read interruption was not exercised" }
                expect(sent.isEmpty()) { "A stale refund was sent after reset changed during its DAO read" }
                result.putString("case_groups", "receipt rollback, idempotency, no-op, world ledger rollback, event conflict, stale rejection, currency, durable withdrawal rollback/retry/ack, late-paid compensation, failed settlement proof")
            }
            result.putInt("checks", checks)
            result.putString("commerce_reliability", "passed")
        } catch (error: Throwable) {
            result.putString("commerce_reliability", "failed")
            result.putString("error", error.stackTraceToString())
            code = Activity.RESULT_CANCELED
        } finally { db.close() }
        finish(code, result)
    }
}
