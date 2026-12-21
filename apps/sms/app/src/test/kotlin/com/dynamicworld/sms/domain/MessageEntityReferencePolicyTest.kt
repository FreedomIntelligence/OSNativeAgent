package com.dynamicworld.sms.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class MessageEntityReferencePolicyTest {
    @Test
    fun `stable synthetic entity reference is retained`() {
        assertEquals(
            "commitment_vendor_visit_2027_08_08",
            MessageEntityReferencePolicy.normalize(" commitment_vendor_visit_2027_08_08 "),
        )
    }

    @Test
    fun `path-like and oversized references are removed`() {
        assertEquals("", MessageEntityReferencePolicy.normalize("../../private"))
        assertEquals("", MessageEntityReferencePolicy.normalize("x".repeat(161)))
    }
}
