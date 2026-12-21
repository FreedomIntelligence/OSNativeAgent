package com.dynamicworld.fooddelivery.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FoodOrderPolicyTest {
    @Test
    fun `only adjacent forward transitions are legal`() {
        assertTrue(FoodOrderPolicy.canTransition("pending_payment", "confirmed"))
        assertTrue(FoodOrderPolicy.canTransition("confirmed", "preparing"))
        assertTrue(FoodOrderPolicy.canTransition("preparing", "out_for_delivery"))
        assertTrue(FoodOrderPolicy.canTransition("out_for_delivery", "delivered"))
        assertFalse(FoodOrderPolicy.canTransition("confirmed", "delivered"))
        assertFalse(FoodOrderPolicy.canTransition("preparing", "confirmed"))
    }

    @Test
    fun `cancellation closes only revocable phases`() {
        assertTrue(FoodOrderPolicy.canCancel("pending_payment"))
        assertTrue(FoodOrderPolicy.canCancel("confirmed"))
        assertTrue(FoodOrderPolicy.canCancel("preparing"))
        assertFalse(FoodOrderPolicy.canCancel("out_for_delivery"))
        assertFalse(FoodOrderPolicy.canCancel("delivered"))
        assertFalse(FoodOrderPolicy.canCancel("cancelled"))
    }

    @Test
    fun `android alarm deadlines derive from committed phase time`() {
        assertEquals(120_000L, FoodOrderPolicy.nextTransitionAt("confirmed", 0L))
        assertEquals(240_000L, FoodOrderPolicy.nextTransitionAt("preparing", 0L))
        assertEquals(480_000L, FoodOrderPolicy.nextTransitionAt("out_for_delivery", 0L))
        assertNull(FoodOrderPolicy.nextTransitionAt("pending_payment", 0L))
        assertNull(FoodOrderPolicy.nextTransitionAt("delivered", 0L))
    }

    @Test
    fun `logical deadline is mapped to a wall delay instead of the scenario epoch`() {
        val logicalNow = 1_799_650_800_000L
        val logicalDeadline = logicalNow + 240_000L
        val wallNow = 1_800_000_000_000L

        assertEquals(
            wallNow + 240_000L,
            FoodLogicalClockPolicy.wallAlarmTrigger(
                logicalNow,
                logicalDeadline,
                wallNow,
                scenarioControlled = false,
            ),
        )
    }

    @Test
    fun `overdue logical deadline requests an immediate bounded wall wake`() {
        val logicalNow = 1_799_650_800_000L
        val wallNow = 1_800_000_000_000L

        assertEquals(
            wallNow + 1_000L,
            FoodLogicalClockPolicy.wallAlarmTrigger(
                logicalNow,
                logicalNow - 1L,
                wallNow,
                scenarioControlled = false,
            ),
        )
        assertNull(
            FoodLogicalClockPolicy.wallAlarmTrigger(
                logicalNow,
                null,
                wallNow,
                scenarioControlled = false,
            )
        )
    }

    @Test
    fun `scenario controlled clock cancels real Android alarms`() {
        assertNull(
            FoodLogicalClockPolicy.wallAlarmTrigger(
                logicalNow = 1_799_650_800_000L,
                logicalDeadline = 1_799_651_040_000L,
                wallNow = 1_800_000_000_000L,
                scenarioControlled = true,
            )
        )
    }
}
