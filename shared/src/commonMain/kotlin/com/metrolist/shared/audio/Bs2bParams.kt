/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.audio

/**
 * Pure-KMP immutable configuration snapshot for the BS2B (Bauer Stereophonic-to-Binaural)
 * headphone crossfeed DSP. Strictly headphone/earbud only (bypassed on all speaker, car,
 * soundbar, USB Bit-Perfect, and Concert Hall routes).
 */
data class Bs2bParams(
    val enabled: Boolean = false,
    val cutoffHz: Float = 700f,
    val feedLevelDb: Float = 4.5f,
    val delayUs: Float = 260f,
) {
    fun sanitized(): Bs2bParams =
        Bs2bParams(
            enabled = enabled,
            cutoffHz = cutoffHz.finiteOr(700f).coerceIn(MIN_CUTOFF_HZ, MAX_CUTOFF_HZ),
            feedLevelDb = feedLevelDb.finiteOr(4.5f).coerceIn(MIN_FEED_DB, MAX_FEED_DB),
            delayUs = delayUs.finiteOr(260f).coerceIn(MIN_DELAY_US, MAX_DELAY_US),
        )

    private fun Float.finiteOr(fallback: Float): Float = if (isFinite()) this else fallback

    companion object {
        val DISABLED = Bs2bParams(enabled = false)
        val HEADPHONE_SUBTLE =
            Bs2bParams(
                enabled = true,
                cutoffHz = 700f,
                feedLevelDb = 4.5f,
                delayUs = 260f,
            )

        const val MIN_CUTOFF_HZ = 500f
        const val MAX_CUTOFF_HZ = 1000f
        const val MIN_FEED_DB = 1.5f
        const val MAX_FEED_DB = 9.5f
        const val MIN_DELAY_US = 150f
        const val MAX_DELAY_US = 350f
    }
}
