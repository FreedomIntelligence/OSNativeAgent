package com.dynamicworld.ticketbooking.domain

import com.dynamicworld.ticketbooking.database.entities.TicketOrder
import com.dynamicworld.paymentprotocol.PaymentProtocol
import java.math.BigDecimal
import java.math.RoundingMode

/** Independent financial legs preserve the identity and history of each charge. */
internal data class TicketSettlementLeg(
    val handle: String,
    val chargedMinor: Long,
    val refundedMinor: Long = 0,
    val checkoutId: String = "",
    val paymentId: String = "",
    val callbackVersion: Long = 0,
)

internal data class TicketRefundLeg(val handle: String, val amountMinor: Long, val acknowledged: Boolean = false)

internal data class TicketCancellationSettlement(val id: String, val orderId: String, val refunds: List<TicketRefundLeg>, val receiptIds: List<String> = emptyList())

internal data class TicketRebookingRevision(
    val id: String,
    val caseId: String,
    val orderId: String,
    val original: TicketOrder,
    val replacement: TicketOrder,
    val differenceMinor: Long,
    val paymentHandle: String,
    val state: String,
    val refunds: List<TicketRefundLeg> = emptyList(),
    val receiptIds: List<String> = emptyList(),
    /** A withdrawn supplement is refunded independently of the original paid ticket. */
    val compensationLeg: TicketSettlementLeg? = null,
)

internal fun ticketMinor(value: Double): Long {
    require(value.isFinite() && value >= 0) { "invalid_amount" }
    val decimal = BigDecimal.valueOf(value)
    val rounded = decimal.setScale(2, RoundingMode.HALF_UP)
    require(decimal.subtract(rounded).abs() <= BigDecimal("0.0000001")) { "invalid_minor_amount" }
    return rounded.movePointRight(2).longValueExact()
}

internal fun allocateTicketRefund(legs: List<TicketSettlementLeg>, amount: Long): List<TicketRefundLeg> {
    require(amount >= 0) { "invalid_refund_amount" }
    var left = amount
    val result = mutableListOf<TicketRefundLeg>()
    for (leg in legs.asReversed()) {
        require(leg.chargedMinor >= leg.refundedMinor && leg.refundedMinor >= 0) { "invalid_settlement_ledger" }
        val refund = minOf(left, leg.chargedMinor - leg.refundedMinor)
        if (refund > 0) result += TicketRefundLeg(leg.handle, refund)
        left -= refund
    }
    require(left == 0L) { "refund_exceeds_settlement" }
    return result
}

internal fun revisionRefundRequest(revision: TicketRebookingRevision, leg: TicketRefundLeg) = PaymentProtocol.RefundRequest(
    idempotencyKey = "ticket-adjustment:${revision.id}:${leg.handle}",
    sourceApp = "com.dynamicworld.ticketbooking",
    orderHandle = leg.handle,
    amount = leg.amountMinor / 100.0,
    reason = "Rebooking fare difference ${revision.original.trip_id} to ${revision.replacement.trip_id}",
    adjustmentId = revision.id,
)
