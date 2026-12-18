package com.dynamicworld.ticketbooking

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import androidx.room.Room
import com.dynamicworld.paymentprotocol.PaymentProtocol
import com.dynamicworld.ticketbooking.database.TicketDatabase
import com.dynamicworld.ticketbooking.database.entities.*
import com.dynamicworld.ticketbooking.domain.*
import kotlinx.coroutines.runBlocking

/** Real Room revision/settlement tests with an unavailable/restarted Android handoff. */
class CommerceReliabilityInstrumentation : Instrumentation() {
    private var checks = 0
    private fun expect(condition: Boolean, message: () -> Any = { "Expectation failed" }) {
        check(condition, message)
        checks += 1
    }
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = Bundle()
        val db = Room.inMemoryDatabaseBuilder(targetContext, TicketDatabase::class.java).build()
        val alerts = com.dynamicworld.pricealerts.PriceAlerts(targetContext, TicketAlertSource(targetContext, db), "ticket_commerce_probe.db")
        var code = Activity.RESULT_OK
        try {
            runBlocking {
                alerts.reset()
                val now = System.currentTimeMillis()
                TicketResetGate.abortReset("commerce_probe")
                db.appRuntimeStateDao().insert(AppRuntimeState("reset_generation", "commerce_probe"))
                db.appRuntimeStateDao().insert(AppRuntimeState("logical_time_ms", now.toString()))
                fun trip(id: String, price: Double, cancelled: Boolean = false) = Trip(id, "flight", "Probe Air", "Origin", "Destination", now + 86400000,
                    now + 90000000, 60, "economy", price, seats_left = 9,
                    service_status = if (cancelled) "cancelled" else "scheduled", last_updated_at = now)
                val original = trip("probe-original", 176.0, true)
                val higher = trip("probe-higher", 220.0)
                val lower = trip("probe-lower", 160.0)
                listOf(original, higher, lower).forEach(db.tripDao()::insert)
                val baseHandle = "probe_order_handle"
                val baseCheckout = "probe_base_checkout"
                val basePayment = PaymentProtocol.paymentId(baseCheckout)
                val order = TicketOrder("probe-order", original.trip_id, "flight", "Probe Air", "Origin", "Destination", original.depart_ts,
                    "economy", 176.0, status = "paid", order_handle = baseHandle, checkout_id = baseCheckout,
                    payment_id = basePayment, payment_receipt_id = "base_paid", payment_result_version = 1,
                    settled_amount = 176.0, journey_status = "disrupted", created_at = now, updated_at = now)
                db.ticketOrderDao().insert(order)
                db.disruptionCaseDao().insert(DisruptionCase("probe-case-1", order.order_id, original.trip_id, "Cancelled", 1, opened_at = now, updated_at = now))
                val sent = mutableListOf<Intent>()
                val offline = TicketDomainService(targetContext, db, alerts) { _, intent -> sent += Intent(intent); false }
                val selected = offline.acceptRebooking(order.order_id, "probe-case-1", higher.trip_id, "gui")
                expect(selected.accepted)
                expect(db.ticketOrderDao().getById(order.order_id)!!.trip_id == original.trip_id)
                expect(db.ticketOrderDao().getById(order.order_id)!!.price == 176.0)
                expect(db.tripDao().getById(higher.trip_id)!!.seats_left == 8)
                val first = sent.last { it.action == PaymentProtocol.ACTION_INITIATE }
                expect(first.getDoubleExtra(PaymentProtocol.EXTRA_AMOUNT, -1.0) == 44.0)
                expect(first.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) != baseHandle)
                val resumed = TicketDomainService(targetContext, db, alerts) { _, intent -> sent += Intent(intent); true }
                resumed.reconcilePaymentHandoffs()
                val retry = sent.last { it.action == PaymentProtocol.ACTION_INITIATE }
                expect(first.extras.toString() == retry.extras.toString()) { "Recovery changed committed checkout payload" }
                fun callback(handle: String, checkout: String, status: String, amount: Double, version: Long, receipt: String, adjustment: String = "") = PaymentProtocol.CallbackResult(
                    handle, checkout, PaymentProtocol.paymentId(checkout), status, amount, version, receipt,
                    PaymentProtocol.callbackIdempotencyKey(PaymentProtocol.paymentId(checkout), version, status), adjustment)
                val adjustmentHandle = first.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE)!!
                val adjustmentCheckout = PaymentProtocol.checkoutId(targetContext.packageName, first.getStringExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY)!!)
                val paid = callback(adjustmentHandle, adjustmentCheckout, "paid", 44.0, 1, "supplement_paid")
                expect(resumed.applyPaymentResult(paid).accepted)
                val rebooked = db.ticketOrderDao().getById(order.order_id)!!
                expect(rebooked.trip_id == higher.trip_id && rebooked.price == 220.0 && rebooked.status == "paid")
                expect(rebooked.checkout_id == baseCheckout && rebooked.payment_receipt_id == "base_paid")
                expect(resumed.applyPaymentResult(paid).duplicate)
                expect(db.tripDao().getById(higher.trip_id)!!.seats_left == 8)
                // A second, cheaper replacement refunds the supplementary leg first, then part of the original.
                db.tripDao().update(db.tripDao().getById(higher.trip_id)!!.copy(service_status = "cancelled"))
                db.disruptionCaseDao().insert(DisruptionCase("probe-case-2", order.order_id, higher.trip_id, "Cancelled", 2, opened_at = now, updated_at = now))
                sent.clear()
                expect(resumed.acceptRebooking(order.order_id, "probe-case-2", lower.trip_id, "gui").accepted)
                val refunds = sent.filter { it.action == PaymentProtocol.ACTION_REFUND }
                expect(refunds.size == 2)
                expect(refunds.sumOf { it.getDoubleExtra(PaymentProtocol.EXTRA_AMOUNT, 0.0) } == 60.0)
                val revisionId = refunds.first().getStringExtra(PaymentProtocol.EXTRA_ADJUSTMENT_ID)!!
                expect(resumed.applyPaymentResult(callback(adjustmentHandle, adjustmentCheckout, "refunded", 44.0, 2, "refund44", revisionId)).accepted)
                expect(db.ticketOrderDao().getById(order.order_id)!!.trip_id == higher.trip_id)
                expect(resumed.applyPaymentResult(callback(baseHandle, baseCheckout, "partially_refunded", 16.0, 2, "refund16", revisionId)).accepted)
                val cheaper = db.ticketOrderDao().getById(order.order_id)!!
                expect(cheaper.trip_id == lower.trip_id && cheaper.price == 160.0 && cheaper.status == "paid")
                sent.clear()
                expect(resumed.cancelOrder(order.order_id, "gui").accepted)
                val cancellation = sent.filter { it.action == PaymentProtocol.ACTION_REFUND }
                expect(cancellation.size == 1 && cancellation.single().getDoubleExtra(PaymentProtocol.EXTRA_AMOUNT, 0.0) == 160.0)
                val cancelId = cancellation.single().getStringExtra(PaymentProtocol.EXTRA_ADJUSTMENT_ID)!!
                val cancelled = callback(baseHandle, baseCheckout, "refunded", 160.0, 3, "refund160", cancelId)
                expect(resumed.applyPaymentResult(cancelled).accepted)
                expect(db.ticketOrderDao().getById(order.order_id)!!.status == "refunded")
                expect(resumed.applyPaymentResult(cancelled).duplicate)
                expect(db.tripDao().getById(lower.trip_id)!!.seats_left == 9)
                val equalTrip = trip("probe-equal", 176.0)
                db.tripDao().insert(equalTrip)
                val equalOrder = order.copy(order_id = "probe-equal-order", order_handle = "probe_equal_handle")
                db.ticketOrderDao().insert(equalOrder)
                db.disruptionCaseDao().insert(DisruptionCase("probe-equal-case", equalOrder.order_id, original.trip_id, "Cancelled", 1, opened_at = now, updated_at = now))
                sent.clear()
                expect(resumed.acceptRebooking(equalOrder.order_id, "probe-equal-case", equalTrip.trip_id, "gui").accepted)
                expect(db.ticketOrderDao().getById(equalOrder.order_id)!!.trip_id == equalTrip.trip_id)
                expect(sent.none { it.action == PaymentProtocol.ACTION_INITIATE || it.action == PaymentProtocol.ACTION_REFUND })
                expect(resumed.acceptRebooking(equalOrder.order_id, "probe-equal-case", equalTrip.trip_id, "gui").duplicate)
                expect(db.tripDao().getById(equalTrip.trip_id)!!.seats_left == 8)
                // Abandon an unpaid supplement, then accept its late payment only as a refund obligation.
                val lateTrip = trip("probe-late-replacement", 226.0)
                db.tripDao().insert(lateTrip)
                val lateOrder = order.copy(order_id = "probe-late-order", order_handle = "probe_late_handle", checkout_id = "probe_late_checkout", payment_id = PaymentProtocol.paymentId("probe_late_checkout"))
                db.ticketOrderDao().insert(lateOrder)
                db.disruptionCaseDao().insert(DisruptionCase("probe-late-case", lateOrder.order_id, original.trip_id, "Cancelled", 1, opened_at = now, updated_at = now))
                sent.clear()
                expect(resumed.acceptRebooking(lateOrder.order_id, "probe-late-case", lateTrip.trip_id, "gui").accepted)
                val lateRequest = sent.last { it.action == PaymentProtocol.ACTION_INITIATE }
                expect(resumed.cancelOrder(lateOrder.order_id, "gui").accepted)
                expect(db.tripDao().getById(lateTrip.trip_id)!!.seats_left == 9)
                val lateHandle = lateRequest.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE)!!
                val lateCheckout = PaymentProtocol.checkoutId(targetContext.packageName, lateRequest.getStringExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY)!!)
                expect(resumed.applyPaymentResult(callback(lateHandle, lateCheckout, "paid", 50.0, 2, "late_paid")).accepted)
                expect(db.ticketOrderDao().getById(lateOrder.order_id)!!.trip_id == original.trip_id)
                expect(db.tripDao().getById(lateTrip.trip_id)!!.seats_left == 9)
                val lateCancelId = "cancel_${lateOrder.order_id}"
                expect(resumed.applyPaymentResult(callback(lateOrder.order_handle, lateOrder.checkout_id, "refunded", 176.0, 2, "late_base_refund", lateCancelId)).accepted)
                expect(db.ticketOrderDao().getById(lateOrder.order_id)!!.status == "refund_pending")
                expect(resumed.applyPaymentResult(callback(lateHandle, lateCheckout, "refunded", 50.0, 3, "late_supplement_refund", lateCancelId)).accepted)
                expect(db.ticketOrderDao().getById(lateOrder.order_id)!!.status == "refunded")
                // Rejected cancellation must leave an unresolved supplement intact.
                // Normal returns from Room.withTransaction commit, so observing only
                // accepted=false would miss a cancelled revision and released seats.
                for (rejection in listOf("departed", "arrived", "non_refundable")) {
                    val probeOriginal = trip("probe-reject-$rejection-original", 176.0,
                        cancelled = rejection != "non_refundable")
                    val probeReplacement = trip("probe-reject-$rejection-replacement", 220.0)
                    db.tripDao().insert(probeOriginal)
                    db.tripDao().insert(probeReplacement)
                    val probeOrder = order.copy(
                        order_id = "probe-reject-$rejection-order",
                        trip_id = probeOriginal.trip_id,
                        order_handle = "probe_reject_${rejection}_handle",
                        checkout_id = "probe_reject_${rejection}_checkout",
                        payment_id = PaymentProtocol.paymentId("probe_reject_${rejection}_checkout"),
                        journey_status = if (rejection == "non_refundable") "upcoming" else "disrupted",
                        fare_quote_json = if (rejection == "non_refundable") FlightFarePolicy.json(
                            FlightFarePolicy.quote(probeOriginal, "basic", listOf("included"), "none")) else "",
                    )
                    val probeCase = DisruptionCase("probe-reject-$rejection-case", probeOrder.order_id,
                        probeOriginal.trip_id, "Review replacement", 1, opened_at = now, updated_at = now)
                    db.ticketOrderDao().insert(probeOrder)
                    db.disruptionCaseDao().insert(probeCase)
                    sent.clear()
                    expect(resumed.acceptRebooking(probeOrder.order_id, probeCase.case_id,
                        probeReplacement.trip_id, "gui").accepted)
                    expect(db.ticketOrderDao().getById(probeOrder.order_id)!!.status == "rebooking_pending")
                    expect(db.tripDao().getById(probeReplacement.trip_id)!!.seats_left == 8)
                    if (rejection != "non_refundable") {
                        db.tripDao().update(probeOriginal.copy(service_status = rejection))
                    }
                    val beforeOrder = db.ticketOrderDao().getById(probeOrder.order_id)
                    val beforeTrips = db.tripDao().getAll().associateBy { it.trip_id }
                    val beforeState = db.appRuntimeStateDao().getAll().associate { it.key to it.value }
                    val beforeCases = db.disruptionCaseDao().getAll().associateBy { it.case_id }
                    val beforeAudit = db.auditEventDao().getAll()
                    sent.clear()
                    repeat(2) {
                        val rejected = resumed.cancelOrder(probeOrder.order_id, "gui")
                        expect(!rejected.accepted && !rejected.changed && !rejected.duplicate)
                        expect(rejected.error == if (rejection == "non_refundable") "fare_non_refundable" else "journey_started")
                        expect(rejected.order == beforeOrder) { "Rejected cancellation exposed an uncommitted order snapshot" }
                        expect(db.ticketOrderDao().getById(probeOrder.order_id) == beforeOrder)
                        expect(db.tripDao().getAll().associateBy { trip -> trip.trip_id } == beforeTrips) {
                            "Rejected $rejection cancellation changed inventory"
                        }
                        expect(db.appRuntimeStateDao().getAll().associate { row -> row.key to row.value } == beforeState) {
                            "Rejected $rejection cancellation changed revision, settlement, or checkout state"
                        }
                        expect(db.disruptionCaseDao().getAll().associateBy { case -> case.case_id } == beforeCases)
                        expect(db.auditEventDao().getAll() == beforeAudit)
                        expect(sent.isEmpty()) { "Rejected cancellation emitted a payment/refund handoff" }
                    }
                }
                // Carrier cancellation closes only unpaid reservations. The durable
                // withdrawal must survive a lost Android dispatch and a process restart.
                fun pendingTicket(suffix: String): Pair<Trip, TicketOrder> {
                    val service = trip("probe-withdraw-$suffix-trip", 88.0).copy(mode = "train")
                    val pending = order.copy(order_id = "probe-withdraw-$suffix-order", trip_id = service.trip_id,
                        mode = "train", price = 88.0, unit_price = 88.0, status = "pending_payment",
                        order_handle = "probe_withdraw_${suffix}_handle", checkout_id = "", payment_id = "",
                        payment_receipt_id = "", payment_result_version = 0, payment_result_idempotency_key = "",
                        settled_amount = 0.0, journey_status = "upcoming", fare_quote_json = "")
                    db.tripDao().insert(service)
                    db.ticketOrderDao().insert(pending)
                    return service to pending
                }
                fun carrierCancel(service: Trip, suffix: String) = TicketWorldEvent(
                    eventId = "probe-withdraw-$suffix-event", tripId = service.trip_id, status = "cancelled",
                    occurredAt = now, reason = "Carrier cancelled this service")
                val (unpaidTrip, unpaidOrder) = pendingTicket("closed")
                sent.clear()
                val longReason = "Carrier disruption: " + "details ".repeat(100) + "\u0000"
                val closeEvent = carrierCancel(unpaidTrip, "closed").copy(reason = longReason)
                expect(offline.applyWorldEvent(closeEvent).accepted)
                expect(db.ticketOrderDao().getById(unpaidOrder.order_id)!!.status == "cancelled")
                expect(db.tripDao().getById(unpaidTrip.trip_id)!!.seats_left == unpaidTrip.seats_left)
                expect(db.disruptionCaseDao().getLatestForOrder(unpaidOrder.order_id) == null)
                val withdrawal = sent.last { it.action == PaymentProtocol.ACTION_WITHDRAW &&
                    it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == unpaidOrder.order_handle }
                expect(db.tripDao().getById(unpaidTrip.trip_id)!!.status_reason == longReason)
                expect(withdrawal.getStringExtra(PaymentProtocol.EXTRA_REASON)!!.length <= 500)
                expect(!withdrawal.getStringExtra(PaymentProtocol.EXTRA_REASON)!!.contains('\u0000'))
                expect(!withdrawal.hasExtra(PaymentProtocol.EXTRA_AMOUNT)) { "Withdrawal pretended to refund money" }
                expect(db.appRuntimeStateDao().get("ticket_withdraw_v1:${unpaidOrder.order_handle}") != null)
                sent.clear()
                resumed.reconcilePaymentHandoffs()
                val recoveredWithdrawal = sent.last { it.action == PaymentProtocol.ACTION_WITHDRAW &&
                    it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == unpaidOrder.order_handle }
                expect(withdrawal.extras.toString() == recoveredWithdrawal.extras.toString())
                expect(sent.none { it.action == PaymentProtocol.ACTION_INITIATE &&
                    it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == unpaidOrder.order_handle })
                val withdrawKey = recoveredWithdrawal.getStringExtra(PaymentProtocol.EXTRA_IDEMPOTENCY_KEY)!!
                expect(!resumed.ackCheckoutWithdrawal(PaymentProtocol.WithdrawResult(unpaidOrder.order_handle,
                    "wrong-request", "withdraw-proof", "closed")))
                expect(resumed.ackCheckoutWithdrawal(PaymentProtocol.WithdrawResult(unpaidOrder.order_handle,
                    withdrawKey, "withdraw-proof", "closed")))
                expect(db.appRuntimeStateDao().get("ticket_withdraw_v1:${unpaidOrder.order_handle}") == null)
                expect(resumed.reviewPaymentHandle(unpaidOrder.order_id) == null)
                val closedProof = callback(unpaidOrder.order_handle, "probe-withdraw-closed-checkout", "failed", 88.0, 2, "withdraw-closed-result")
                expect(resumed.applyPaymentResult(closedProof).accepted)
                expect(resumed.applyPaymentResult(closedProof).duplicate)
                expect(db.ticketOrderDao().getById(unpaidOrder.order_id)!!.settled_amount == 0.0)
                expect(db.tripDao().getById(unpaidTrip.trip_id)!!.seats_left == unpaidTrip.seats_left)
                expect(resumed.applyWorldEvent(closeEvent).duplicate)
                expect(db.appRuntimeStateDao().get("ticket_withdraw_v1:${unpaidOrder.order_handle}") == null)

                // A confirmation already in flight can arrive after the carrier
                // cancellation. Keep the journey closed and compensate exactly once.
                val (raceTrip, raceOrder) = pendingTicket("race")
                val raceEvent = carrierCancel(raceTrip, "race")
                expect(offline.applyWorldEvent(raceEvent).accepted)
                sent.clear()
                val latePaid = callback(raceOrder.order_handle, "probe-withdraw-race-checkout", "paid", 88.0, 1, "withdraw-late-paid")
                expect(resumed.applyPaymentResult(latePaid).accepted)
                expect(resumed.ackCheckoutWithdrawal(PaymentProtocol.WithdrawResult(raceOrder.order_handle,
                    "ticket-withdraw:${raceOrder.order_handle}", "withdraw-race-proof", "already_paid")))
                expect(db.ticketOrderDao().getById(raceOrder.order_id)!!.status == "refund_pending")
                expect(db.ticketOrderDao().getById(raceOrder.order_id)!!.journey_status == "disrupted")
                val refund = sent.last { it.action == PaymentProtocol.ACTION_REFUND &&
                    it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == raceOrder.order_handle }
                expect(refund.getDoubleExtra(PaymentProtocol.EXTRA_AMOUNT, 0.0) == 88.0)
                val refundRow = db.appRuntimeStateDao().get("ticket_cancellation_v1:${raceOrder.order_id}")!!
                expect(resumed.applyPaymentResult(latePaid).duplicate)
                expect(resumed.applyWorldEvent(raceEvent).duplicate)
                expect(db.appRuntimeStateDao().get("ticket_cancellation_v1:${raceOrder.order_id}") == refundRow)
                val raceRefund = callback(raceOrder.order_handle, "probe-withdraw-race-checkout", "refunded", 88.0, 2,
                    "withdraw-race-refund", refund.getStringExtra(PaymentProtocol.EXTRA_ADJUSTMENT_ID)!!)
                expect(resumed.applyPaymentResult(raceRefund).accepted)
                expect(resumed.applyPaymentResult(raceRefund).duplicate)
                expect(db.ticketOrderDao().getById(raceOrder.order_id)!!.status == "refunded")
                sent.clear()
                resumed.reconcilePaymentHandoffs()
                expect(sent.none { it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == raceOrder.order_handle })

                // Current carrier truth also governs a callback when a pending
                // snapshot predates reconciliation; it cannot resurrect a service.
                val (currentTrip, currentOrder) = pendingTicket("current")
                db.tripDao().update(currentTrip.copy(service_status = "cancelled"))
                expect(resumed.applyPaymentResult(callback(currentOrder.order_handle, "probe-withdraw-current-checkout",
                    "paid", 88.0, 1, "withdraw-current-paid")).accepted)
                expect(db.ticketOrderDao().getById(currentOrder.order_id)!!.status == "refund_pending")

                val (settledTrip, settledOrder) = pendingTicket("settled")
                expect(resumed.applyPaymentResult(callback(settledOrder.order_handle, "probe-withdraw-settled-checkout",
                    "paid", 88.0, 1, "withdraw-already-paid")).accepted)
                sent.clear()
                expect(resumed.applyWorldEvent(carrierCancel(settledTrip, "settled")).accepted)
                expect(db.ticketOrderDao().getById(settledOrder.order_id)!!.status == "paid")
                expect(db.ticketOrderDao().getById(settledOrder.order_id)!!.journey_status == "disrupted")
                expect(db.disruptionCaseDao().getLatestForOrder(settledOrder.order_id)?.status == "open")
                expect(sent.none { it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == settledOrder.order_handle })
                fun revisionFixture(suffix: String, replacementPrice: Double): Triple<TicketOrder, DisruptionCase, Trip> {
                    val source = trip("probe-revision-$suffix-original", 176.0, true)
                    val replacement = trip("probe-revision-$suffix-replacement", replacementPrice)
                    db.tripDao().insert(source)
                    db.tripDao().insert(replacement)
                    val paidOrder = order.copy(order_id = "probe-revision-$suffix-order", trip_id = source.trip_id,
                        order_handle = "probe_revision_${suffix}_handle", checkout_id = "probe-revision-$suffix-checkout",
                        payment_id = PaymentProtocol.paymentId("probe-revision-$suffix-checkout"))
                    val case = DisruptionCase("probe-revision-$suffix-case", paidOrder.order_id, source.trip_id,
                        "Carrier cancelled", 1, opened_at = now, updated_at = now)
                    db.ticketOrderDao().insert(paidOrder)
                    db.disruptionCaseDao().insert(case)
                    return Triple(paidOrder, case, replacement)
                }
                fun revision(caseId: String) = com.google.gson.Gson().fromJson(
                    db.appRuntimeStateDao().get("ticket_rebooking_v1:$caseId")!!.value, TicketRebookingRevision::class.java)
                val (replacementOrder, replacementCase, replacementTrip) = revisionFixture("withdraw", 220.0)
                sent.clear()
                expect(offline.acceptRebooking(replacementOrder.order_id, replacementCase.case_id, replacementTrip.trip_id, "gui").accepted)
                val replacementRevision = revision(replacementCase.case_id)
                val replacementCheckout = PaymentProtocol.checkoutId(targetContext.packageName, "ticket-adjustment:${replacementRevision.id}")
                val replacementCancelled = carrierCancel(replacementTrip, "replacement")
                expect(offline.applyWorldEvent(replacementCancelled).accepted)
                expect(revision(replacementCase.case_id).state == "withdrawn")
                expect(db.ticketOrderDao().getById(replacementOrder.order_id)!!.trip_id == replacementOrder.trip_id)
                expect(db.ticketOrderDao().getById(replacementOrder.order_id)!!.status == "paid")
                expect(db.disruptionCaseDao().getById(replacementCase.case_id)!!.status == "open")
                expect(sent.any { it.action == PaymentProtocol.ACTION_WITHDRAW && it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == replacementRevision.paymentHandle })
                val stateBeforeRejectedRetry = db.appRuntimeStateDao().getAll().associate { it.key to it.value }
                expect(!resumed.acceptRebooking(replacementOrder.order_id, replacementCase.case_id, replacementTrip.trip_id, "gui").accepted)
                expect(db.appRuntimeStateDao().getAll().associate { it.key to it.value } == stateBeforeRejectedRetry)
                expect(db.appRuntimeStateDao().get("ticket_rebooking_history_v1:${replacementRevision.id}") == null)
                val replacementLatePaid = callback(replacementRevision.paymentHandle, replacementCheckout, "paid", 44.0, 1, "replacement-late-paid")
                sent.clear()
                expect(resumed.applyPaymentResult(replacementLatePaid).accepted)
                expect(resumed.applyPaymentResult(replacementLatePaid).duplicate)
                expect(revision(replacementCase.case_id).compensationLeg!!.chargedMinor == 4400L)
                expect(db.ticketOrderDao().getById(replacementOrder.order_id)!!.trip_id == replacementOrder.trip_id)
                expect(db.ticketOrderDao().getById(replacementOrder.order_id)!!.status == "paid")
                val replacementRefund = sent.last { it.action == PaymentProtocol.ACTION_REFUND && it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == replacementRevision.paymentHandle }
                expect(replacementRefund.getDoubleExtra(PaymentProtocol.EXTRA_AMOUNT, 0.0) == 44.0)
                expect(resumed.applyWorldEvent(replacementCancelled).duplicate)
                expect(resumed.ackCheckoutWithdrawal(PaymentProtocol.WithdrawResult(replacementRevision.paymentHandle,
                    "ticket-withdraw:${replacementRevision.paymentHandle}", "replacement-withdraw-proof", "already_paid")))
                // A new revision must not overwrite the old supplement's eventual refund proof.
                val nextReplacement = trip("probe-revision-next-replacement", 230.0)
                db.tripDao().insert(nextReplacement)
                expect(resumed.acceptRebooking(replacementOrder.order_id, replacementCase.case_id, nextReplacement.trip_id, "gui").accepted)
                val nextRevision = revision(replacementCase.case_id)
                expect(nextRevision.id != replacementRevision.id && nextRevision.differenceMinor == 5400L)
                val replacementRefundProof = callback(replacementRevision.paymentHandle, replacementCheckout, "refunded", 44.0, 2,
                    "replacement-late-refunded", replacementRevision.id)
                expect(resumed.applyPaymentResult(replacementRefundProof).accepted)
                expect(resumed.applyPaymentResult(replacementRefundProof).duplicate)
                expect(revision(replacementCase.case_id).id == nextRevision.id)
                val oldRevision = com.google.gson.Gson().fromJson(db.appRuntimeStateDao().get("ticket_rebooking_history_v1:${replacementRevision.id}")!!.value, TicketRebookingRevision::class.java)
                expect(oldRevision.compensationLeg!!.refundedMinor == 4400L && oldRevision.refunds.all { it.acknowledged })
                sent.clear()
                expect(resumed.cancelOrder(replacementOrder.order_id, "gui").accepted)
                expect(sent.any { it.action == PaymentProtocol.ACTION_WITHDRAW && it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == nextRevision.paymentHandle })
                expect(sent.filter { it.action == PaymentProtocol.ACTION_REFUND && it.getStringExtra(PaymentProtocol.EXTRA_ADJUSTMENT_ID) == "cancel_${replacementOrder.order_id}" }
                    .sumOf { it.getDoubleExtra(PaymentProtocol.EXTRA_AMOUNT, 0.0) } == 176.0) { "Withdrawn supplement was included in original-ticket refund twice" }
                val nextCheckout = PaymentProtocol.checkoutId(targetContext.packageName, "ticket-adjustment:${nextRevision.id}")
                expect(resumed.applyPaymentResult(callback(nextRevision.paymentHandle, nextCheckout, "paid", 54.0, 1, "cancelled-next-paid")).accepted)
                val finalCancellation = com.google.gson.Gson().fromJson(db.appRuntimeStateDao().get("ticket_cancellation_v1:${replacementOrder.order_id}")!!.value, TicketCancellationSettlement::class.java)
                expect(finalCancellation.refunds.sumOf { it.amountMinor } == 23000L)
                expect(finalCancellation.refunds.none { it.handle == replacementRevision.paymentHandle })

                // A cheaper replacement can disappear after its real refund is
                // committed. Keep the original itinerary and proof, then stop
                // automatic settlement with an explicit review state.
                val (cheaperOrder, cheaperCase, cheaperTrip) = revisionFixture("refund-conflict", 160.0)
                sent.clear()
                expect(resumed.acceptRebooking(cheaperOrder.order_id, cheaperCase.case_id, cheaperTrip.trip_id, "gui").accepted)
                val cheaperRevision = revision(cheaperCase.case_id)
                expect(cheaperRevision.state == "awaiting_refund")
                expect(resumed.applyWorldEvent(carrierCancel(cheaperTrip, "cheaper-replacement")).accepted)
                val cheaperRefundProof = callback(cheaperOrder.order_handle, cheaperOrder.checkout_id, "partially_refunded", 16.0, 2,
                    "cheaper-refund-after-cancel", cheaperRevision.id)
                expect(resumed.applyPaymentResult(cheaperRefundProof).accepted)
                expect(resumed.applyPaymentResult(cheaperRefundProof).duplicate)
                val attention = db.ticketOrderDao().getById(cheaperOrder.order_id)!!
                expect(attention.trip_id == cheaperOrder.trip_id && attention.status == "rebooking_attention")
                expect(revision(cheaperCase.case_id).state == "unavailable_after_refund")
                expect(revision(cheaperCase.case_id).refunds.all { it.acknowledged })
                expect(db.disruptionCaseDao().getById(cheaperCase.case_id)!!.status == "settlement_attention")
                val attentionBefore = db.appRuntimeStateDao().getAll().associate { it.key to it.value }
                expect(!resumed.cancelOrder(cheaperOrder.order_id, "gui").accepted)
                expect(db.appRuntimeStateDao().getAll().associate { it.key to it.value } == attentionBefore)
                sent.clear()
                resumed.reconcilePaymentHandoffs()
                expect(sent.none { it.getStringExtra(PaymentProtocol.EXTRA_ORDER_HANDLE) == cheaperOrder.order_handle })
                result.putString("case_groups", "positive revision, handoff recovery, negative multi-leg refund, cancellation, duplicate callback, cancelled-supplement compensation, rejected pending cancellation is read-only, carrier withdrawal, late-paid compensation, replacement withdrawal/history recovery and cancellation, refund-after-replacement-cancellation attention state")
            }
            result.putInt("checks", checks)
            result.putString("commerce_reliability", "passed")
        } catch (error: Throwable) {
            result.putString("commerce_reliability", "failed")
            result.putString("error", error.stackTraceToString())
            code = Activity.RESULT_CANCELED
        } finally {
            listOf("probe_order_handle", "probe_late_handle").forEach { targetContext.getSystemService(android.app.NotificationManager::class.java).cancel(it.hashCode() and 0x7fffffff) }
            db.close()
        }
        finish(code, result)
    }
}
