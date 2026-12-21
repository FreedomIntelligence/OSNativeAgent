package org.osnative.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrightnessScaleTest {
    @Test fun `native actions and World use the same public slider scale`() {
        val cases = listOf(Triple(0, 1, 0), Triple(10, 2, 11), Triple(20, 4, 19),
            Triple(30, 9, 31), Triple(50, 22, 50), Triple(70, 53, 70),
            Triple(80, 88, 80), Triple(100, 255, 100))
        for ((percent, raw, displayed) in cases) {
            assertEquals(raw, BrightnessScale.sliderPercentToRaw(percent))
            assertEquals(displayed, BrightnessScale.rawToSliderPercent(raw))
        }
        // The old linear conversion made a nominal 50% action display ~87%.
        assertTrue(BrightnessScale.rawToSliderPercent(127) > 80)
    }

    @Test fun `readback matches independently observed API37 Settings percentages`() {
        for ((raw, visible) in listOf(8 to 29, 9 to 31, 21 to 49, 22 to 50, 87 to 80, 88 to 80)) {
            assertEquals(visible, BrightnessScale.rawToSliderPercent(raw))
        }
        assertEquals(0, BrightnessScale.rawToSliderPercent(0))
    }

    @Test fun `conversion is monotonic and stays in Android setting bounds`() {
        val raw = (0..100).map(BrightnessScale::sliderPercentToRaw)
        assertTrue(raw.all { it in 0..255 })
        assertTrue(raw.zipWithNext().all { (a, b) -> a <= b })
    }
}
