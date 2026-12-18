package org.osnative.agent.core

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Public Android Settings slider scale, matching osnativeworld.brightness. */
object BrightnessScale {
    private const val A = 0.17883277
    private const val B = 0.28466892
    private const val C = 0.55991073

    fun sliderPercentToRaw(percent: Int): Int {
        require(percent in 0..100)
        val gamma = percent / 100.0
        val linearHlg = if (gamma <= 0.5) (gamma / 0.5) * (gamma / 0.5)
            else exp((gamma - C) / A) + B
        // BrightnessSynchronizer: active-display int [1,255] -> float [0,1].
        return (linearHlg.coerceIn(0.0, 12.0) / 12.0 * 254.0 + 1.0).roundToInt()
    }

    fun rawToSliderPercent(raw: Int): Int {
        require(raw in 0..255)
        val linearHlg = (raw - 1).coerceAtLeast(0) * 12.0 / 254.0
        val gamma = if (linearHlg <= 1.0) sqrt(linearHlg) * 0.5
            else A * ln(linearHlg - B) + C
        return (gamma.coerceIn(0.0, 1.0) * 100.0).roundToInt()
    }
}
