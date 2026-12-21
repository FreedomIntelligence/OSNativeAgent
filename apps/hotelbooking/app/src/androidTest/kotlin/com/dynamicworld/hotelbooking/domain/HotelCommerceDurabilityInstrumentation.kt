package com.dynamicworld.hotelbooking.domain

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import androidx.room.Room
import com.dynamicworld.hotelbooking.database.AppDatabase
import com.dynamicworld.hotelbooking.database.entities.AppRuntimeState
import com.dynamicworld.hotelbooking.database.entities.Hotel
import com.dynamicworld.hotelbooking.database.entities.RoomOffer
import com.dynamicworld.hotelbooking.database.entities.RoomNightInventory
import com.dynamicworld.paymentprotocol.PaymentProtocol
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/** Real Room, fake only transport boundaries; never creates a real charge or modifies product inventory. */
class HotelCommerceDurabilityInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val report = JSONObject().put("model_calls", 0)
        val checks = JSONArray(); report.put("checks", checks)
        val db = Room.inMemoryDatabaseBuilder(targetContext, AppDatabase::class.java).build()
        try {
            runBlocking {
                val now = System.currentTimeMillis()
                val date = LocalDate.now().plusDays(30)
                db.appRuntimeStateDao().insert(AppRuntimeState("episode_id", "hotel-durability-fixture"))
                db.appRuntimeStateDao().insert(AppRuntimeState("logical_time_ms", now.toString()))
                db.hotelDao().insert(Hotel(1, "Original Hotel", "Beijing", 4.5, 100.0, "[]", 4, true))
                db.roomOfferDao().insert(RoomOffer("room-fixture", 1, "Twin", "Twin beds", 2, 100.0, 4,
                    true, "Flexible", "Breakfast", "", updated_at = now))
                db.roomNightInventoryDao().upsert(RoomNightInventory("room-fixture", date.toString(), 100.0, 4, 4, updated_at = now))
                val sent = mutableListOf<Intent>()
                var failDelivery = true
                var onDispatch: ((Intent) -> Unit)? = null
                fun domain() = HotelBookingDomainService(targetContext, db,
                    paymentDispatch = { _, intent -> sent += Intent(intent); onDispatch?.invoke(intent); !failDelivery },
                    effectDispatch = { if (failDelivery) error("injected notification failure") }, evaluateAlerts = {})
                val request = CreateBookingRequest(1, "room-fixture", "Alice", "10086", "alice@example.test",
                    date.toString(), date.plusDays(1).toString(), 1, 1)
                val first = domain().createBooking(request, "hotel-create-once", "gui")
                check(first.status == "succeeded")
                check(db.bookingDao().getAll().size == 1)
                check(db.roomNightInventoryDao().getRange("room-fixture", date.toString(), date.plusDays(1).toString()).single().available_units == 3)
                val summary = sent.last().getStringExtra(PaymentProtocol.EXTRA_ORDER_SUMMARY)
                val merchant = sent.last().getStringExtra(PaymentProtocol.EXTRA_MERCHANT)
                db.hotelDao().update(db.hotelDao().getById(1)!!.copy(name = "Renamed Hotel"))
                failDelivery = false
                check(domain().createBooking(request, "hotel-create-once", "gui").bookingId == first.bookingId)
                check(db.bookingDao().getAll().size == 1)
                check(sent.last().getStringExtra(PaymentProtocol.EXTRA_ORDER_SUMMARY) == summary)
                check(sent.last().getStringExtra(PaymentProtocol.EXTRA_MERCHANT) == merchant)
                check(db.hotelOutboxDao().pending().isEmpty())
                checks.put("shared_domain_replay_preserves_one_reservation_and_frozen_checkout")
                var booking = db.bookingDao().getByHandle(first.handle)!!
                fun callback(status: String, version: Long, payment: String = "") = PaymentProtocol.CallbackResult(
                    booking.order_handle, "checkout-hotel-1", payment, status, booking.total_price, version,
                    "receipt-hotel-$version", "callback-hotel-$version")
                check(domain().applyPaymentResult(callback("declined", 2)).status == "succeeded")
                booking = db.bookingDao().getByHandle(first.handle)!!
                check(booking.status == "pending_payment" && booking.inventory_reserved && booking.settled_amount == 0.0)
                check(domain().applyPaymentResult(callback("paid", 3, "payment-hotel-1")).status == "succeeded")
                booking = db.bookingDao().getByHandle(first.handle)!!
                check(booking.status == "paid" && booking.payment_result_version == 3L)
                val quote = domain().cancellationQuote(booking.order_handle)!!
                val guard = HotelCancellationGuard(quote.quoteId, quote.refundableAmountMinor, quote.cancellationFeeMinor, quote.currency, quote.quoteExpiresAt)
                check(domain().cancelBooking(booking.order_handle, booking.resource_version, guard, "hotel-cancel-paid", "gui").status == "succeeded")
                check(db.bookingDao().getByHandle(first.handle)!!.status == "refund_pending")
                check(sent.any { it.action == PaymentProtocol.ACTION_REFUND && it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == booking.order_handle })
                check(domain().applyPaymentResult(callback("refunded", 4, "payment-hotel-1")).status == "succeeded")
                check(db.bookingDao().getByHandle(first.handle)!!.status == "refunded")
                checks.put("decline_retry_preserves_room_and_paid_cancel_persists_refund")
                val second = domain().createBooking(request, "hotel-create-second", "gui")
                booking = db.bookingDao().getByHandle(second.handle)!!
                val cancelQuote = domain().cancellationQuote(booking.order_handle)!!
                check(cancelQuote.refundableAmountMinor == 0L && cancelQuote.cancellationFeeMinor == 0L)
                val cancelGuard = HotelCancellationGuard(cancelQuote.quoteId, cancelQuote.refundableAmountMinor,
                    cancelQuote.cancellationFeeMinor, cancelQuote.currency, cancelQuote.quoteExpiresAt)
                check(domain().cancelBooking(booking.order_handle, booking.resource_version, cancelGuard, "hotel-cancel-unpaid", "gui").status == "succeeded")
                check(sent.any { it.action == PaymentProtocol.ACTION_WITHDRAW &&
                    it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == booking.order_handle }) {
                    "Cancelled unpaid hotel checkout was not withdrawn from Payments"
                }
                val withdrawKey = "hotel_withdraw_v1:${booking.order_handle}"
                check(db.appRuntimeStateDao().get(withdrawKey) != null)
                sent.clear()
                failDelivery = true
                domain().reconcilePaymentHandoffs()
                check(sent.any { it.action == PaymentProtocol.ACTION_WITHDRAW })
                check(sent.none { it.action == PaymentProtocol.ACTION_INITIATE &&
                    it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == booking.order_handle })
                check(db.appRuntimeStateDao().get(withdrawKey) != null)
                failDelivery = false
                val beforeClosure = db.bookingDao().getByHandle(second.handle)!!
                val closed = PaymentProtocol.CallbackResult(booking.order_handle, "checkout-hotel-2", "", "expired",
                    booking.total_price, 2, "receipt-hotel-closed", "callback-hotel-closed")
                check(domain().applyPaymentResult(closed).status == "succeeded")
                check(db.bookingDao().getByHandle(second.handle)!!.status == "cancelled")
                check(db.bookingDao().getByHandle(second.handle)!!.settled_amount == 0.0)
                check(db.appRuntimeStateDao().get(withdrawKey) != null) // financial receipt is not WITHDRAW ACK
                check(!domain().ackCheckoutWithdrawal(PaymentProtocol.WithdrawResult(
                    booking.order_handle, "wrong-request", "withdraw-proof", "closed")))
                val ack = PaymentProtocol.WithdrawResult(booking.order_handle,
                    "hotel-withdraw:${booking.order_handle}", "withdraw-proof", "closed")
                check(domain().ackCheckoutWithdrawal(ack))
                check(!domain().ackCheckoutWithdrawal(ack))
                check(db.appRuntimeStateDao().get(withdrawKey) == null)
                sent.clear(); domain().reconcilePaymentHandoffs()
                check(sent.none { it.action == PaymentProtocol.ACTION_WITHDRAW &&
                    it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == booking.order_handle })
                check(db.bookingDao().getByHandle(second.handle)!!.resource_version == beforeClosure.resource_version + 1)
                checks.put("unpaid_cancel_persists_withdrawal_until_matching_independent_ack_and_keeps_cancelled")
                val free = db.roomNightInventoryDao().getRange("room-fixture", date.toString(), date.plusDays(1).toString()).single().available_units
                val late = PaymentProtocol.CallbackResult(booking.order_handle, "checkout-hotel-2", "payment-hotel-2", "paid",
                    booking.total_price, 3, "receipt-hotel-late", "callback-hotel-late")
                check(domain().applyPaymentResult(late).status == "succeeded")
                check(db.bookingDao().getByHandle(second.handle)!!.status == "refund_pending")
                check(!db.bookingDao().getByHandle(second.handle)!!.inventory_reserved)
                check(db.roomNightInventoryDao().getRange("room-fixture", date.toString(), date.plusDays(1).toString()).single().available_units == free)
                check(db.appRuntimeStateDao().get("hotel_refund_v1:${booking.order_handle}") != null)
                checks.put("late_payment_does_not_reopen_cancelled_booking_and_has_compensation")

                val third = domain().createBooking(request, "hotel-create-world-cancel", "gui")
                booking = db.bookingDao().getByHandle(third.handle)!!
                check(domain().changeBookingStatus(third.handle, "cancelled", booking.resource_version,
                    "hotel-world-cancel", "world").status == "succeeded")
                check(db.appRuntimeStateDao().get("hotel_withdraw_v1:${third.handle}") != null)
                // Simulate a pre-WITHDRAW-version cancellation still carrying its frozen INITIATE.
                db.appRuntimeStateDao().delete("hotel_withdraw_v1:${third.handle}")
                sent.clear(); domain().reconcilePaymentHandoffs()
                check(sent.any { it.action == PaymentProtocol.ACTION_WITHDRAW &&
                    it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == third.handle })
                check(sent.none { it.action == PaymentProtocol.ACTION_INITIATE &&
                    it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == third.handle })
                check(db.bookingDao().getByHandle(third.handle)!!.status == "cancelled")
                checks.put("world_cancel_and_legacy_closed_checkout_recovery_withdraw_without_reopening")

                // RESET can replay the same episode name. An old recovery must not
                // continue dispatching after either persistent or in-process generation changes.
                domain().createBooking(request, "hotel-generation-pending-one", "gui")
                domain().createBooking(request, "hotel-generation-pending-two", "gui")
                sent.clear()
                db.appRuntimeStateDao().insert(AppRuntimeState("reset_in_progress", "1"))
                domain().reconcilePaymentHandoffs()
                check(sent.isEmpty())
                db.appRuntimeStateDao().delete("reset_in_progress")
                onDispatch = {
                    if (sent.size == 1) runBlocking {
                        db.appRuntimeStateDao().insert(AppRuntimeState("reset_generation", "new-generation-same-episode"))
                    }
                }
                domain().reconcilePaymentHandoffs()
                check(sent.size == 1) { "Recovery continued after same-episode persistent RESET generation changed" }
                onDispatch = null
                sent.clear()
                onDispatch = {
                    if (sent.size == 1) {
                        val token = System.nanoTime()
                        HotelResetGate.beginReset(token)
                        HotelResetGate.completeReset(token)
                    }
                }
                domain().reconcilePaymentHandoffs()
                check(sent.size == 1) { "Recovery continued after in-process RESET generation changed" }
                onDispatch = null
                sent.clear()
                domain().reconcilePaymentHandoffs()
                check(sent.any { it.action == PaymentProtocol.ACTION_INITIATE })
                checks.put("recovery_stops_for_reset_fence_or_same_episode_persistent_and_process_generation_change")
            }
            report.put("ok", true)
            finish(Activity.RESULT_OK, Bundle().apply { putString("hotel_commerce_report", report.toString()) })
        } catch (failure: Throwable) {
            report.put("ok", false).put("error", failure.stackTraceToString())
            finish(Activity.RESULT_CANCELED, Bundle().apply { putString("hotel_commerce_report", report.toString()) })
        } finally { db.close() }
    }
}
