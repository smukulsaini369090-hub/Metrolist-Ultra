/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.audio

/**
 * Pure-KMP immutable configuration snapshot for the mastering-grade 32-bit float
 * Crystal Clarity DSP engine (zero reverb, zero mud, distortion-free projection).
 * Ranges are clamped via [sanitized] so audio-thread code never consumes invalid values.
 */
data class CrystalClarityParams(
    val enabled: Boolean = false,
    val subSonicCutHz: Float = 36f,
    val mudCutHz: Float = 220f,
    val mudCutDb: Float = -2.2f,
    val mudCutQ: Float = 1.1f,
    val midPresenceHz: Float = 3100f,
    val midPresenceDb: Float = 3.2f,
    val midPresenceQ: Float = 0.95f,
    val sidePresenceDb: Float = 1.0f,
    val airShelfHz: Float = 10500f,
    val airShelfDb: Float = 2.2f,
    val deEsserMaxCutDb: Float = 3.5f,
    val makeupDriveDb: Float = 2.4f,
    val ceilingLinear: Float = 0.966f,
    val adaptiveDynamicsEnabled: Boolean = true,
    val speakerExcursionGuard: Boolean = false,
) {
    fun sanitized(): CrystalClarityParams =
        CrystalClarityParams(
            enabled = enabled,
            subSonicCutHz = subSonicCutHz.finiteOr(36f).coerceIn(MIN_SUB_SONIC_HZ, MAX_SUB_SONIC_HZ),
            mudCutHz = mudCutHz.finiteOr(220f).coerceIn(MIN_MUD_HZ, MAX_MUD_HZ),
            mudCutDb = mudCutDb.finiteOr(-2.2f).coerceIn(MIN_MUD_DB, MAX_MUD_DB),
            mudCutQ = mudCutQ.finiteOr(1.1f).coerceIn(0.5f, 4.0f),
            midPresenceHz = midPresenceHz.finiteOr(3100f).coerceIn(MIN_PRESENCE_HZ, MAX_PRESENCE_HZ),
            midPresenceDb = midPresenceDb.finiteOr(3.2f).coerceIn(0f, MAX_MID_PRESENCE_DB),
            midPresenceQ = midPresenceQ.finiteOr(0.95f).coerceIn(0.5f, 3.0f),
            sidePresenceDb = sidePresenceDb.finiteOr(1.0f).coerceIn(0f, MAX_SIDE_PRESENCE_DB),
            airShelfHz = airShelfHz.finiteOr(10500f).coerceIn(MIN_AIR_HZ, MAX_AIR_HZ),
            airShelfDb = airShelfDb.finiteOr(2.2f).coerceIn(0f, MAX_AIR_DB),
            deEsserMaxCutDb = deEsserMaxCutDb.finiteOr(3.5f).coerceIn(0f, MAX_DE_ESSER_CUT_DB),
            makeupDriveDb = makeupDriveDb.finiteOr(2.4f).coerceIn(0f, MAX_MAKEUP_DRIVE_DB),
            ceilingLinear = ceilingLinear.finiteOr(0.966f).coerceIn(0.5f, MAX_CEILING_LINEAR),
            adaptiveDynamicsEnabled = adaptiveDynamicsEnabled,
            speakerExcursionGuard = speakerExcursionGuard,
        )

    private fun Float.finiteOr(fallback: Float): Float = if (isFinite()) this else fallback

    companion object {
        val DISABLED = CrystalClarityParams(enabled = false)

        const val MIN_SUB_SONIC_HZ = 25f
        const val MAX_SUB_SONIC_HZ = 55f
        const val MIN_MUD_HZ = 160f
        const val MAX_MUD_HZ = 300f
        const val MIN_MUD_DB = -4.5f
        const val MAX_MUD_DB = 0f
        const val MIN_PRESENCE_HZ = 2200f
        const val MAX_PRESENCE_HZ = 4500f
        const val MAX_MID_PRESENCE_DB = 5.0f
        const val MAX_SIDE_PRESENCE_DB = 2.5f
        const val MIN_AIR_HZ = 8000f
        const val MAX_AIR_HZ = 14000f
        const val MAX_AIR_DB = 4.0f
        const val MAX_DE_ESSER_CUT_DB = 6.0f
        const val MAX_MAKEUP_DRIVE_DB = 4.5f
        const val MAX_CEILING_LINEAR = 0.966f
    }
}
