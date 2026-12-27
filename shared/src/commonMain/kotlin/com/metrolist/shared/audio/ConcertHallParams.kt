/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.audio

/**
 * Pure-KMP immutable configuration snapshot for the in-house 32-bit float Concert Hall DSP.
 * Ranges are clamped via [sanitized] so audio-thread code never consumes invalid parameters.
 */
data class ConcertHallParams(
    val enabled: Boolean = false,
    val wetMix: Float = 0f,
    val bassCrossoverHz: Float = 165f,
    val preDelayMs: Float = 20f,
    val rt60Seconds: Float = 1.1f,
    val dampingHz: Float = 6800f,
    val earlyMix: Float = 0.45f,
    val midSideWidth: Float = 1.08f,
) {
    fun sanitized(): ConcertHallParams =
        ConcertHallParams(
            enabled = enabled && wetMix > 0f,
            wetMix = wetMix.finiteOr(0f).coerceIn(MIN_WET_MIX, MAX_WET_MIX),
            bassCrossoverHz = bassCrossoverHz.finiteOr(165f).coerceIn(MIN_CROSSOVER_HZ, MAX_CROSSOVER_HZ),
            preDelayMs = preDelayMs.finiteOr(20f).coerceIn(MIN_PRE_DELAY_MS, MAX_PRE_DELAY_MS),
            rt60Seconds = rt60Seconds.finiteOr(1.1f).coerceIn(MIN_RT60_SECONDS, MAX_RT60_SECONDS),
            dampingHz = dampingHz.finiteOr(6800f).coerceIn(MIN_DAMPING_HZ, MAX_DAMPING_HZ),
            earlyMix = earlyMix.finiteOr(0.45f).coerceIn(0f, 1f),
            midSideWidth = midSideWidth.finiteOr(1.08f).coerceIn(MIN_MID_SIDE_WIDTH, MAX_MID_SIDE_WIDTH),
        )

    private fun Float.finiteOr(fallback: Float): Float = if (isFinite()) this else fallback

    companion object {
        val DISABLED = ConcertHallParams(enabled = false, wetMix = 0f)

        const val MIN_WET_MIX = 0f
        const val MAX_WET_MIX = 0.25f
        const val MIN_CROSSOVER_HZ = 120f
        const val MAX_CROSSOVER_HZ = 250f
        const val MIN_PRE_DELAY_MS = 0f
        const val MAX_PRE_DELAY_MS = 40f
        const val MIN_RT60_SECONDS = 0.3f
        const val MAX_RT60_SECONDS = 2.0f
        const val MIN_DAMPING_HZ = 3000f
        const val MAX_DAMPING_HZ = 12000f
        const val MIN_MID_SIDE_WIDTH = 0.5f
        const val MAX_MID_SIDE_WIDTH = 1.5f
    }
}
