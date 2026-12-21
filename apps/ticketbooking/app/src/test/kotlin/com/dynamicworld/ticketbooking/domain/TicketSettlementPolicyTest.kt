package com.dynamicworld.ticketbooking.domain

import org.junit.Assert.*
import org.junit.Test

class TicketSettlementPolicyTest {
    @Test fun refundsUseUnrefundedLegsWithoutLosingOriginalCharges() {
        val legs = listOf(TicketSettlementLeg("original", 17600, 1600), TicketSettlementLeg("supplement", 4400))
        assertEquals(listOf(TicketRefundLeg("supplement", 4400), TicketRefundLeg("original", 16000)), allocateTicketRefund(legs, 20400))
        assertEquals(listOf(TicketRefundLeg("supplement", 3000)), allocateTicketRefund(legs, 3000))
    }
    @Test fun repeatedNegativeAdjustmentsNeverExceedSettlement() {
        assertThrows(IllegalArgumentException::class.java) { allocateTicketRefund(listOf(TicketSettlementLeg("original", 17600, 1600)), 16001) }
        assertThrows(IllegalArgumentException::class.java) { allocateTicketRefund(listOf(TicketSettlementLeg("broken", 1, 2)), 1) }
    }
    @Test fun moneyRejectsSubCentValuesAndNonfiniteValues() {
        assertEquals(17600L, ticketMinor(176.00000000000003))
        for (value in listOf(1.001, Double.NaN, Double.POSITIVE_INFINITY, -1.0))
            assertThrows(IllegalArgumentException::class.java) { ticketMinor(value) }
    }
}
