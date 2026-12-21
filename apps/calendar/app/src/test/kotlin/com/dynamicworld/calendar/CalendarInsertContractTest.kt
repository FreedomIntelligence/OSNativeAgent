package com.dynamicworld.calendar

import org.junit.Assert.assertEquals
import org.junit.Test

class CalendarInsertContractTest {
    @Test
    fun `known app and stable source item survive public handoff normalization`() {
        val source = CalendarInsertContract.normalizeSourceApp(" Messages ")

        assertEquals("messages", source)
        assertEquals(
            "sms_vendor_visit_final",
            CalendarInsertContract.normalizeSourceReference(" sms_vendor_visit_final ", source),
        )
    }

    @Test
    fun `unknown app cannot attach a source identity`() {
        val source = CalendarInsertContract.normalizeSourceApp("com.example.spoof")

        assertEquals("manual", source)
        assertEquals(
            "",
            CalendarInsertContract.normalizeSourceReference("sms_vendor_visit_final", source),
        )
    }

    @Test
    fun `unsafe or oversized source references are dropped`() {
        val source = CalendarInsertContract.normalizeSourceApp("sms")

        assertEquals("", CalendarInsertContract.normalizeSourceReference("../../events/1", source))
        assertEquals("", CalendarInsertContract.normalizeSourceReference("x".repeat(161), source))
    }
}
