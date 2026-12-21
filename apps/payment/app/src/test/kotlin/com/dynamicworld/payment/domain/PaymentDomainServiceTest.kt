package com.dynamicworld.payment.domain

import com.dynamicworld.payment.database.entities.PaymentMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class PaymentDomainServiceTest {
    private val defaultMethod = PaymentMethod(
        id = 1,
        method_id = "pm_default",
        type = "visa",
        card_last4 = "4242",
        is_default = true,
    )
    private val alternateMethod = PaymentMethod(
        id = 2,
        method_id = "pm_alternate",
        type = "mastercard",
        card_last4 = "1111",
    )

    @Test
    fun `explicit method id selects only the exact method`() {
        val resolution = resolvePaymentMethod(
            "pm_alternate",
            listOf(defaultMethod, alternateMethod),
        ) as PaymentMethodResolution.Selected

        assertSame(alternateMethod, resolution.method)
    }

    @Test
    fun `blank explicit method id is rejected without fallback`() {
        assertRejected(
            "invalid_payment_method",
            resolvePaymentMethod("   ", listOf(defaultMethod)),
        )
    }

    @Test
    fun `unknown explicit method id is rejected without fallback`() {
        assertRejected(
            "unknown_payment_method",
            resolvePaymentMethod("pm_missing", listOf(defaultMethod)),
        )
    }

    @Test
    fun `null method id may select the default then first available method`() {
        val defaultResolution = resolvePaymentMethod(
            null,
            listOf(alternateMethod, defaultMethod),
        ) as PaymentMethodResolution.Selected
        val firstResolution = resolvePaymentMethod(
            null,
            listOf(alternateMethod),
        ) as PaymentMethodResolution.Selected

        assertSame(defaultMethod, defaultResolution.method)
        assertSame(alternateMethod, firstResolution.method)
    }

    @Test
    fun `ambiguous method rows are rejected fail closed`() {
        assertRejected(
            "ambiguous_payment_method",
            resolvePaymentMethod(
                "pm_alternate",
                listOf(alternateMethod, alternateMethod.copy(id = 3)),
            ),
        )
        assertRejected(
            "ambiguous_default_payment_method",
            resolvePaymentMethod(
                null,
                listOf(defaultMethod, defaultMethod.copy(id = 3, method_id = "pm_other")),
            ),
        )
    }

    @Test
    fun `default method decision carries exact old and new canonical rows`() {
        val decision = decideDefaultMethodChange(
            "pm_alternate",
            listOf(defaultMethod, alternateMethod),
        ) as DefaultMethodDecision.Change

        assertSame(defaultMethod, decision.previous)
        assertSame(alternateMethod, decision.selected)
    }

    @Test
    fun `default method decision replays and fails closed on ambiguity`() {
        assertSame(
            defaultMethod,
            (decideDefaultMethodChange("pm_default", listOf(defaultMethod))
                as DefaultMethodDecision.AlreadyDefault).selected,
        )
        assertEquals(
            "ambiguous_default_payment_method",
            (decideDefaultMethodChange(
                "pm_alternate",
                listOf(defaultMethod, alternateMethod, defaultMethod.copy(id = 3, method_id = "pm_other")),
            ) as DefaultMethodDecision.Rejected).code,
        )
    }

    private fun assertRejected(
        expectedCode: String,
        resolution: PaymentMethodResolution,
    ) {
        assertEquals(
            expectedCode,
            (resolution as PaymentMethodResolution.Rejected).code,
        )
    }
}
