package com.dynamicworld.systemstate

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Converts between Android Settings' perceptual brightness slider and the
 * integer SCREEN_BRIGHTNESS value used by this benchmark emulator.
 *
 * The transfer function mirrors AOSP BrightnessUtils' HLG mapping. Public
 * agent/user percentages therefore mean the visible Settings slider position,
 * not a linear percentage of the raw 0..255 setting.
 */
object AndroidBrightnessScale {
    const val SEMANTICS = "android_settings_perceptual_hlg"
    const val MIN_RAW = 0
    const val MAX_RAW = 255

    private const val R = 0.5
    private const val A = 0.17883277
    private const val B = 0.28466892
    private const val C = 0.55991073
    private const val NORMALIZED_LINEAR_RANGE = 12.0

    fun sliderPercentToRaw(levelPercent: Int): Int {
        require(levelPercent in 0..100) { "levelPercent must be in 0..100" }
        val gamma = levelPercent / 100.0
        val normalizedLinear = if (gamma <= R) {
            val ratio = gamma / R
            ratio * ratio
        } else {
            exp((gamma - C) / A) + B
        }
        return (
            normalizedLinear.coerceIn(0.0, NORMALIZED_LINEAR_RANGE) /
                NORMALIZED_LINEAR_RANGE * MAX_RAW
            ).roundToInt().coerceIn(MIN_RAW, MAX_RAW)
    }

    fun rawToSliderPercent(rawLevel: Int): Int {
        require(rawLevel in MIN_RAW..MAX_RAW) { "rawLevel must be in $MIN_RAW..$MAX_RAW" }
        val normalizedLinear = rawLevel / MAX_RAW.toDouble() * NORMALIZED_LINEAR_RANGE
        val gamma = if (normalizedLinear <= 1.0) {
            sqrt(normalizedLinear) * R
        } else {
            A * ln(normalizedLinear - B) + C
        }
        return (gamma.coerceIn(0.0, 1.0) * 100.0).roundToInt().coerceIn(0, 100)
    }
}
