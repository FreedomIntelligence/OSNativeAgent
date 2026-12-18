package com.dynamicworld.fooddelivery.domain

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import androidx.room.Room
import com.dynamicworld.fooddelivery.database.FoodDeliveryDatabase
import com.dynamicworld.fooddelivery.database.entities.AppRuntimeState
import com.dynamicworld.fooddelivery.database.entities.MenuItem
import com.dynamicworld.fooddelivery.database.entities.Restaurant
import com.dynamicworld.paymentprotocol.PaymentProtocol
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** Real Room transactions with isolated external transports: no product data, payments, or alarms. */
class FoodCommerceDurabilityInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val report = JSONObject().put("model_calls", 0)
        val checks = JSONArray(); report.put("checks", checks)
        val db = Room.inMemoryDatabaseBuilder(targetContext, FoodDeliveryDatabase::class.java).build()
        try {
            runBlocking {
                val now = System.currentTimeMillis()
                db.appRuntimeStateDao().insert(AppRuntimeState("episode_id", "food-durability-fixture"))
                db.appRuntimeStateDao().insert(AppRuntimeState("logical_time_ms", now.toString()))
                db.appRuntimeStateDao().insert(AppRuntimeState("logical_clock_mode", "scenario_controlled"))
                db.restaurantDao().insert(Restaurant(1, "Original Kitchen", "Asian", rating = 4.5,
                    delivery_time_min = 20, delivery_fee = 2.0, min_order = 0.0))
                db.menuItemDao().insert(MenuItem(1, 1, "Noodles", "Fresh", 10.0, "Main", stock_count = 10))
                val sent = mutableListOf<Intent>()
                var failDelivery = true
                fun domain() = FoodDomainService(targetContext, db,
                    paymentDispatch = { _, intent -> sent += Intent(intent); !failDelivery },
                    effectDispatch = { if (failDelivery) error("injected notification failure") },
                    wakeDispatch = {})
                val request = PlaceOrderRequest(1, listOf(PlaceOrderItem(1, 2)), "Building A, room 201", "", "10086", 0)
                val first = domain().placeOrder(request, "food-create-once", "gui")
                check(first.status == "succeeded")
                check(db.orderDao().getAll().size == 1 && db.menuItemDao().getById(1)!!.stock_count == 8)
                check(db.foodOutboxDao().pending().isNotEmpty())
                val originalSummary = sent.last().getStringExtra(PaymentProtocol.EXTRA_ORDER_SUMMARY)
                val originalMerchant = sent.last().getStringExtra(PaymentProtocol.EXTRA_MERCHANT)
                val originalKey = sent.last().getStringExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY)
                db.openHelper.writableDatabase.execSQL("UPDATE restaurants SET name='Renamed Kitchen' WHERE restaurant_id=1")
                db.menuItemDao().update(db.menuItemDao().getById(1)!!.copy(price = 99.0))
                failDelivery = false
                val replay = domain().placeOrder(request, "food-create-once", "gui")
                check(replay.objectHandle == first.objectHandle && db.orderDao().getAll().size == 1)
                check(db.menuItemDao().getById(1)!!.stock_count == 8)
                check(sent.last().getStringExtra(PaymentProtocol.EXTRA_ORDER_SUMMARY) == originalSummary)
                check(sent.last().getStringExtra(PaymentProtocol.EXTRA_MERCHANT) == originalMerchant)
                check(sent.last().getStringExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY) == originalKey)
                check(db.foodOutboxDao().pending().isEmpty())
                checks.put("unknown_send_and_notification_failure_preserve_one_order_and_frozen_checkout")
                var order = db.orderDao().getByHandle(first.objectHandle)!!
                val locked = domain().updateDeliveryAddress(order.order_handle, order.resource_version, "Other address", "food-unpaid-address", "gui")
                check(locked.error == "unpaid_checkout_address_locked_cancel_and_reorder")
                check(db.orderDao().getByHandle(first.objectHandle)!!.delivery_address == request.deliveryAddress)
                checks.put("unpaid_checkout_cannot_silently_change_signed_details")
                fun callback(status: String, version: Long, payment: String = "") = PaymentProtocol.CallbackResult(
                    order.order_handle, "checkout-food-1", payment, status, order.total, version,
                    "receipt-food-$version", "callback-food-$version")
                check(domain().applyPaymentResult(callback("declined", 2)).status == "succeeded")
                order = db.orderDao().getByHandle(first.objectHandle)!!
                check(order.status == "pending_payment" && order.inventory_reserved && order.settled_amount == 0.0)
                check(db.menuItemDao().getById(1)!!.stock_count == 8)
                check(domain().applyPaymentResult(callback("paid", 3, "payment-food-1")).status == "succeeded")
                order = db.orderDao().getByHandle(first.objectHandle)!!
                check(order.status == "confirmed" && order.payment_result_version == 3L)
                val carrierOccurredAt = order.updated_at
                Thread.sleep(25) // A newer user edit arrives before the delayed carrier update.
                check(domain().updateDeliveryAddress(order.order_handle, order.resource_version, "Building A, lobby", "food-paid-address", "gui").status == "succeeded")
                order = db.orderDao().getByHandle(first.objectHandle)!!
                check(order.delivery_address == "Building A, lobby")
                check(db.appRuntimeStateDao().get("food_fulfillment_revision_v1:${order.order_handle}") != null)
                val editedAt = order.updated_at
                check(editedAt > carrierOccurredAt)
                val latePreparing = FoodWorldEvent(eventId = "late-carrier-preparing", eventType = "order_status_changed",
                    orderHandle = order.order_handle, status = "preparing", occurredAt = carrierOccurredAt)
                val preparing = domain().applyWorldEvent(latePreparing)
                check(preparing.status == "succeeded" && !preparing.duplicate)
                order = db.orderDao().getByHandle(first.objectHandle)!!
                check(order.status == "preparing" && order.delivery_address == "Building A, lobby")
                check(order.updated_at == editedAt && order.preparing_at == carrierOccurredAt)
                check(db.appRuntimeStateDao().get("world_event:late-carrier-preparing")!!.value == carrierOccurredAt.toString())
                check(domain().applyWorldEvent(latePreparing).duplicate)
                check(db.orderDao().getByHandle(first.objectHandle) == order)
                checks.put("late_carrier_event_preserves_newer_address_and_projection_time_and_original_occurrence")
                check(domain().cancelOrder(order.order_handle, order.resource_version, "food-cancel-paid", "gui").status == "succeeded")
                check(db.menuItemDao().getById(1)!!.stock_count == 10)
                check(sent.any { it.action == PaymentProtocol.ACTION_REFUND && it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == order.order_handle })
                check(domain().applyPaymentResult(callback("refunded", 4, "payment-food-1")).status == "succeeded")
                check(db.orderDao().getByHandle(first.objectHandle)!!.status == "refunded")
                checks.put("decline_retry_keeps_inventory_and_paid_cancel_has_durable_refund")
                val second = domain().placeOrder(request, "food-create-second", "gui")
                order = db.orderDao().getByHandle(second.objectHandle)!!
                db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_withdraw BEFORE INSERT ON app_runtime_state WHEN NEW.`key` LIKE 'food_withdraw_v1:%' BEGIN SELECT RAISE(ABORT, 'withdraw_outbox_failure'); END")
                check(runCatching { domain().cancelOrder(order.order_handle, order.resource_version, "food-withdraw-rollback", "gui") }.isFailure)
                check(db.orderDao().getByHandle(second.objectHandle)!!.status == "pending_payment" && db.menuItemDao().getById(1)!!.stock_count == 8)
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_withdraw")
                failDelivery = true
                domain().cancelOrder(order.order_handle, order.resource_version, "food-cancel-unpaid", "gui")
                val withdrawalKey = "food_withdraw_v1:${order.order_handle}"
                check(db.appRuntimeStateDao().get(withdrawalKey) != null)
                val wire = sent.last { it.action == PaymentProtocol.ACTION_WITHDRAW }
                check(wire.getStringExtra(PaymentProtocol.EXTRA_SOURCE_APP) == "com.dynamicworld.fooddelivery" && !wire.hasExtra(PaymentProtocol.EXTRA_AMOUNT))
                sent.clear()
                failDelivery = false
                domain().reconcilePaymentHandoffs()
                check(sent.single().action == PaymentProtocol.ACTION_WITHDRAW && sent.single().getStringExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY) == wire.getStringExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY))
                val ack = PaymentProtocol.WithdrawResult(order.order_handle, wire.getStringExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY)!!, "food-withdraw-receipt", "closed")
                check(!domain().ackCheckoutWithdrawal(ack.copy(idempotencyKey = "other-request")))
                check(db.appRuntimeStateDao().get(withdrawalKey) != null)
                check(domain().applyPaymentResult(PaymentProtocol.CallbackResult(order.order_handle, "checkout-food-2", "", "failed", order.total, 2, "failed-food-proof", "failed-food-callback")).status == "succeeded")
                check(db.appRuntimeStateDao().get(withdrawalKey) != null && db.orderDao().getByHandle(second.objectHandle)!!.settled_amount == 0.0)
                check(domain().ackCheckoutWithdrawal(ack) && db.appRuntimeStateDao().get(withdrawalKey) == null)
                check(!domain().ackCheckoutWithdrawal(ack))
                sent.clear()
                domain().reconcilePaymentHandoffs()
                check(sent.isEmpty() && db.appRuntimeStateDao().get("food_withdraw_ack_v1:${order.order_handle}") != null)
                checks.put("unpaid_cancel_withdrawal_is_atomic_retryable_and_requires_its_own_matching_ack")
                val released = db.menuItemDao().getById(1)!!.stock_count
                val late = PaymentProtocol.CallbackResult(order.order_handle, "checkout-food-2", "payment-food-2", "paid",
                    order.total, 3, "receipt-food-late", "callback-food-late")
                check(domain().applyPaymentResult(late).status == "succeeded")
                check(db.orderDao().getByHandle(second.objectHandle)!!.status == "cancelled")
                check(db.menuItemDao().getById(1)!!.stock_count == released)
                check(db.appRuntimeStateDao().get("food_refund_v1:${order.order_handle}") != null)
                checks.put("late_paid_callback_cannot_resurrect_cancelled_order_and_queues_compensation")
                val third = domain().placeOrder(request, "food-create-world-cancel", "gui")
                order = db.orderDao().getByHandle(third.objectHandle)!!
                check(domain().applyPaymentResult(PaymentProtocol.CallbackResult(order.order_handle, "checkout-food-3", "payment-food-3", "paid", order.total, 2, "paid-food-3", "paid-food-callback-3")).status == "succeeded")
                check(domain().applyWorldEvent(FoodWorldEvent("world-cancel-paid", "order_status_changed", orderHandle = order.order_handle,
                    status = "cancelled", reason = "Restaurant cannot fulfill", occurredAt = db.orderDao().getByHandle(third.objectHandle)!!.updated_at)).status == "succeeded")
                check(db.orderDao().getByHandle(third.objectHandle)!!.status == "cancelled")
                check(db.appRuntimeStateDao().get("food_refund_v1:${order.order_handle}") != null)
                check(sent.any { it.action == PaymentProtocol.ACTION_REFUND && it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == order.order_handle && it.getDoubleExtra(PaymentProtocol.EXTRA_AMOUNT, -1.0) == order.total })
                db.appRuntimeStateDao().delete("food_refund_v1:${order.order_handle}")
                domain().reconcilePaymentHandoffs()
                check(db.appRuntimeStateDao().get("food_refund_v1:${order.order_handle}") != null)
                checks.put("restaurant_cancellation_compensates_real_settlement_through_the_same_durable_refund_path")
                val fourth = domain().placeOrder(request, "food-create-world-unpaid", "gui")
                order = db.orderDao().getByHandle(fourth.objectHandle)!!
                check(domain().applyWorldEvent(FoodWorldEvent("world-cancel-unpaid", "order_status_changed", orderHandle = order.order_handle,
                    status = "cancelled", reason = "Restaurant cannot fulfill\u0000" + "x".repeat(600), occurredAt = order.updated_at)).status == "succeeded")
                val worldWire = sent.last { it.action == PaymentProtocol.ACTION_WITHDRAW && it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == order.order_handle }
                check(worldWire.getStringExtra(PaymentProtocol.EXTRA_REASON)!!.length <= 500 && '\u0000' !in worldWire.getStringExtra(PaymentProtocol.EXTRA_REASON)!!)
                check(db.orderDao().getByHandle(fourth.objectHandle)!!.status_reason.length > 600)
                db.appRuntimeStateDao().delete("food_withdraw_v1:${order.order_handle}")
                domain().reconcilePaymentHandoffs()
                val recoveredPayload = db.appRuntimeStateDao().get("food_withdraw_v1:${order.order_handle}")!!.value
                domain().reconcilePaymentHandoffs()
                check(db.appRuntimeStateDao().get("food_withdraw_v1:${order.order_handle}")!!.value == recoveredPayload)
                check(!db.appRuntimeStateDao().get("food_withdraw_v1:${order.order_handle}")!!.value.contains("\\u0000"))
                checks.put("restaurant_unpaid_cancel_closes_checkout_without_discarding_the_full_business_reason")
            }
            report.put("ok", true)
            finish(Activity.RESULT_OK, Bundle().apply { putString("food_commerce_report", report.toString()) })
        } catch (failure: Throwable) {
            report.put("ok", false).put("error", failure.stackTraceToString())
            finish(Activity.RESULT_CANCELED, Bundle().apply { putString("food_commerce_report", report.toString()) })
        } finally { db.close() }
    }
}
