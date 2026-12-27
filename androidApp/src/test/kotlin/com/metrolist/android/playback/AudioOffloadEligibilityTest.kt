/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import com.metrolist.shared.equalizer.EqualizerConfiguration
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioOffloadEligibilityTest {
    private val identityEq = EqualizerConfiguration(profile = null, preampDb = 0.0)

    private fun baseline(
        concertHallActive: Boolean = false,
        crystalClarityActive: Boolean = false,
        bs2bActive: Boolean = false,
    ): AudioOffloadEligibility =
        AudioOffloadEligibility(
            equalizer = identityEq,
            normalizationGain = 1f,
            skipSilence = false,
            speed = 1f,
            pitch = 1f,
            crossfade = false,
            meterActive = false,
            audioResourceAvailable = true,
            outputFailed = false,
            pureDirectMode = false,
            studioDspEnabled = false,
            concertHallActive = concertHallActive,
            crystalClarityActive = crystalClarityActive,
            bs2bActive = bs2bActive,
        )

    @Test
    fun concertHallActiveStrictlyDisablesAudioOffload() {
        assertTrue("Baseline dry stream should be offload-eligible", baseline(concertHallActive = false).canOffload)
        assertFalse("Active Concert Hall must disable offload so DSP cannot be bypassed", baseline(concertHallActive = true).canOffload)
    }

    @Test
    fun crystalClarityActiveStrictlyDisablesAudioOffload() {
        assertFalse("Active Crystal Clarity must disable offload so DSP cannot be bypassed", baseline(crystalClarityActive = true).canOffload)
    }

    @Test
    fun bs2bActiveStrictlyDisablesAudioOffload() {
        assertTrue("Baseline without BS2B should be offload-eligible", baseline(bs2bActive = false).canOffload)
        assertFalse("Active BS2B must disable offload so crossfeed cannot be bypassed", baseline(bs2bActive = true).canOffload)
    }

    @Test
    fun otherIneligibleFlagsStillBlockOffload() {
        assertFalse(baseline().copy(audioResourceAvailable = false).canOffload)
        assertFalse(baseline().copy(outputFailed = true).canOffload)
        assertFalse(baseline().copy(pureDirectMode = true).canOffload)
        assertFalse(baseline().copy(studioDspEnabled = true).canOffload)
        assertFalse(baseline().copy(normalizationGain = 1.2f).canOffload)
        assertFalse(baseline().copy(skipSilence = true).canOffload)
        assertFalse(baseline().copy(speed = 1.1f).canOffload)
        assertFalse(baseline().copy(pitch = 0.9f).canOffload)
        assertFalse(baseline().copy(crossfade = true).canOffload)
        assertFalse(baseline().copy(meterActive = true).canOffload)
    }
}
