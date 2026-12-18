package com.dynamicworld.payment.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CommandReceiverTest {
    private val validMethod = MethodData(
        methodId = "pm_default",
        type = "visa",
        cardLast4 = "4242",
        isDefault = true,
    )
    private val validPending = PendingData(
        sourceApp = "com.dynamicworld.shopping",
        orderHandle = "order-1",
        merchant = "Shopping Market",
        amount = 44.99,
    )
    private val validSettled = SettledPaymentData(
        sourceApp = "com.dynamicworld.shopping",
        orderHandle = "order-paid-1",
        merchant = "Shopping Market",
        amount = 39.99,
        methodId = "pm_default",
        createdAt = 1_000L,
    )

    @Test
    fun `valid seed uses the Android deterministic fallbacks`() {
        val normalized = validateAndNormalizePaymentSeed(
            seed(
                methods = listOf(validMethod.copy(methodId = null)),
                pending = listOf(validPending),
            )
        )

        assertEquals("pm_1", normalized.paymentMethods.single().methodId)
        assertEquals(
            "seed:task-a:1",
            normalized.pendingPayments.single().idempotencyKey,
        )
        assertEquals(
            "checkout_88c635b6c1b2c8d5ef5d6556",
            normalized.pendingPayments.single().checkoutId,
        )
    }

    @Test
    fun `strict JSON parsing accepts the canonical seed shape`() {
        val normalized = parseAndNormalizePaymentSeed(
            """
            {
              "taskId": "task-a",
              "episodeId": "episode-a",
              "scenarioTimeMs": 1799650800000,
              "initialState": {
                "payment_methods": [
                  {
                    "type": "visa",
                    "card_last4": "4242",
                    "is_default": true
                  }
                ],
                "pending_payments": []
              }
            }
            """.trimIndent(),
        )

        assertEquals("pm_1", normalized.paymentMethods.single().methodId)
        assertEquals(1_799_650_800_000L, normalized.scenarioTimeMs)
    }

    @Test
    fun `settled history receives deterministic checkout payment and receipt identities`() {
        val normalized = validateAndNormalizePaymentSeed(
            seed(settled = listOf(validSettled))
        )

        val settled = normalized.settledPayments.single()
        assertEquals("seed:settled:task-a:1", settled.idempotencyKey)
        assertEquals(
            "checkout_492c445b84cb0311a1118017",
            settled.checkoutId,
        )
        assertEquals(
            "payment_5a96511302fa54e79822461e",
            settled.paymentId,
        )
        assertEquals("receipt_seed_initiate_checkout_492c445b84cb0311a1118017", settled.initiateReceiptId)
        assertEquals("receipt_seed_confirm_payment_5a96511302fa54e79822461e", settled.confirmReceiptId)
    }

    @Test
    fun `settled history is strict and references a seeded payment method`() {
        assertInvalid(
            "method_id does not identify a seeded payment method",
            seed(settled = listOf(validSettled.copy(methodId = "pm_missing"))),
        )
        assertInvalid(
            "duplicate checkout_id",
            seed(
                pending = listOf(validPending.copy(checkoutId = "checkout_same")),
                settled = listOf(validSettled.copy(checkoutId = "checkout_same")),
            ),
        )
        assertInvalid(
            "created_at must be a non-negative integer",
            seed(settled = listOf(validSettled.copy(createdAt = -1L))),
        )
        assertInvalidJson(
            "settled_payments[0].amount must be numeric",
            validJson(
                "\"settled_payments\":[{" +
                    "\"source_app\":\"com.dynamicworld.shopping\"," +
                    "\"order_handle\":\"order-paid-1\"," +
                    "\"merchant\":\"Shopping Market\"," +
                    "\"amount\":\"39.99\",\"method_id\":\"pm_default\"}]"
            ),
        )
    }

    @Test
    fun `blank and duplicate effective method ids are rejected`() {
        assertInvalid(
            "method_id must be non-blank",
            seed(methods = listOf(validMethod.copy(methodId = "   "))),
        )
        assertInvalid(
            "duplicate payment method_id: pm_2",
            seed(
                methods = listOf(
                    validMethod.copy(methodId = "pm_2"),
                    validMethod.copy(methodId = null, isDefault = false),
                )
            ),
        )
    }

    @Test
    fun `multiple default methods are rejected`() {
        assertInvalid(
            "at most one default method",
            seed(
                methods = listOf(
                    validMethod,
                    validMethod.copy(methodId = "pm_other"),
                )
            ),
        )
    }

    @Test
    fun `null and blank required fields are rejected`() {
        assertInvalid("seed must be an object", null)
        assertInvalid(
            "initialState is required",
            TaskSeed(
                taskId = "task-a",
                episodeId = "episode-a",
                scenarioTimeMs = SCENARIO_TIME_MS,
            ),
        )
        assertInvalid(
            "scenarioTimeMs is required",
            seed().copy(scenarioTimeMs = null),
        )
        assertInvalid(
            "scenarioTimeMs must be positive",
            seed().copy(scenarioTimeMs = 0L),
        )
        assertInvalid(
            "type is required",
            seed(methods = listOf(validMethod.copy(type = null))),
        )
        assertInvalid(
            "card_last4 must be non-blank",
            seed(methods = listOf(validMethod.copy(cardLast4 = ""))),
        )
        assertInvalid(
            "merchant is required",
            seed(pending = listOf(validPending.copy(merchant = null))),
        )
        assertInvalid(
            "merchant must be non-blank",
            seed(pending = listOf(validPending.copy(merchant = " "))),
        )
        assertInvalid(
            "amount is required",
            seed(pending = listOf(validPending.copy(amount = null))),
        )
        assertInvalid(
            "taskId must be non-blank",
            seed().copy(taskId = " "),
        )
    }

    @Test
    fun `null collection members and duplicate pending identities are rejected`() {
        assertInvalid(
            "payment_methods[0] must be an object",
            seed(methods = listOf(null)),
        )
        assertInvalid(
            "duplicate pending payment idempotency_key",
            seed(
                pending = listOf(
                    validPending.copy(idempotencyKey = "same"),
                    validPending.copy(idempotencyKey = "same", checkoutId = "checkout-2"),
                )
            ),
        )
        assertInvalid(
            "duplicate pending payment checkout_id",
            seed(
                pending = listOf(
                    validPending.copy(
                        idempotencyKey = "first",
                        checkoutId = "checkout-same",
                    ),
                    validPending.copy(
                        idempotencyKey = "second",
                        checkoutId = "checkout-same",
                    ),
                )
            ),
        )
    }

    @Test
    fun `invalid payment values are rejected before fingerprinting`() {
        assertInvalid(
            "amount must be finite and positive",
            seed(pending = listOf(validPending.copy(amount = Double.NaN))),
        )
        assertInvalid(
            "typical_amount must be finite and non-negative",
            seed(pending = listOf(validPending.copy(typicalAmount = -1.0))),
        )
        assertInvalid(
            "status is invalid",
            seed(pending = listOf(validPending.copy(status = "unknown"))),
        )
        assertInvalid(
            "next_attempt_outcome is invalid",
            seed(pending = listOf(validPending.copy(nextAttemptOutcome = "maybe"))),
        )
        assertInvalid(
            "expires_at cannot be negative",
            seed(pending = listOf(validPending.copy(expiresAt = -1))),
        )
    }

    @Test
    fun `strict JSON parsing rejects coercions unknown fields and malformed shapes`() {
        assertInvalidJson("seed JSON is malformed", "{")
        assertInvalidJson("seed must be an object", "[]")
        assertInvalidJson(
            "taskId must be a string",
            """{"taskId":7,"episodeId":"episode-a","initialState":{}}""",
        )
        assertInvalidJson(
            "payment_methods must be an array",
            validJson("\"payment_methods\":{}"),
        )
        assertInvalidJson(
            "payment_methods[0].type must be a string",
            validJson("\"payment_methods\":[{\"type\":7,\"card_last4\":\"4242\"}]"),
        )
        assertInvalidJson(
            "payment_methods[0].is_default must be a boolean",
            validJson(
                "\"payment_methods\":[{" +
                    "\"type\":\"visa\",\"card_last4\":\"4242\",\"is_default\":1}]"
            ),
        )
        assertInvalidJson(
            "pending_payments[0].amount must be numeric",
            validJson(
                "\"pending_payments\":[{\"merchant\":\"Store\",\"amount\":\"44.99\"}]"
            ),
        )
        assertInvalidJson(
            "pending_payments[0].expires_at must be an integer",
            validJson(
                "\"pending_payments\":[{" +
                    "\"merchant\":\"Store\",\"amount\":44.99,\"expires_at\":1.5}]"
            ),
        )
        assertInvalidJson(
            "unsupported fields",
            validJson("\"unexpected\":true"),
        )
    }

    private fun seed(
        methods: List<MethodData?> = listOf(validMethod),
        pending: List<PendingData?> = emptyList(),
        settled: List<SettledPaymentData?> = emptyList(),
    ) = TaskSeed(
        taskId = "task-a",
        episodeId = "episode-a",
        scenarioTimeMs = SCENARIO_TIME_MS,
        initialState = InitialState(
            paymentMethods = methods,
            pendingPayments = pending,
            settledPayments = settled,
        ),
    )

    private fun assertInvalid(expectedMessage: String, seed: TaskSeed?) {
        try {
            validateAndNormalizePaymentSeed(seed)
            fail("Expected invalid Payment RESET seed: $expectedMessage")
        } catch (error: IllegalArgumentException) {
            assertTrue(
                "Expected '${error.message}' to contain '$expectedMessage'",
                error.message.orEmpty().contains(expectedMessage),
            )
        }
    }

    private fun validJson(initialStateFields: String) =
        """{"taskId":"task-a","episodeId":"episode-a","scenarioTimeMs":$SCENARIO_TIME_MS,"initialState":{$initialStateFields}}"""

    private fun assertInvalidJson(expectedMessage: String, rawJson: String) {
        try {
            parseAndNormalizePaymentSeed(rawJson)
            fail("Expected invalid Payment RESET JSON: $expectedMessage")
        } catch (error: IllegalArgumentException) {
            assertTrue(
                "Expected '${error.message}' to contain '$expectedMessage'",
                error.message.orEmpty().contains(expectedMessage),
            )
        }
    }

    companion object {
        private const val SCENARIO_TIME_MS = 1_799_650_800_000L
    }
}
