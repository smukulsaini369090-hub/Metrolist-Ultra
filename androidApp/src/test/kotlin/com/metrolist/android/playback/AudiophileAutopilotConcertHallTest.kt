/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import com.metrolist.shared.audio.ActiveAudioRoute
import com.metrolist.shared.audio.AudioRouteCategory
import com.metrolist.shared.audio.AudiophileAutopilot
import com.metrolist.shared.audio.AudiophileAutopilotState
import com.metrolist.shared.audio.AutopilotDecision
import com.metrolist.shared.audio.ConcertHallParams
import com.metrolist.shared.audio.SongAcousticProfile
import com.metrolist.shared.settings.StudioDspPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudiophileAutopilotConcertHallTest {
    private fun route(category: AudioRouteCategory): ActiveAudioRoute =
        ActiveAudioRoute(category = category, label = category.name, deviceKey = category.name)

    @Test
    fun autoModeAppliesLockedSixRouteConcertHallMatrix() {
        // v3.1 mandate: Car & Soundbar give top-most Auto priority to Crystal Clarity (Concert Hall hard-bypassed).
        val car = AudiophileAutopilot.computeDecision(route(AudioRouteCategory.CAR_AUTO), SongAcousticProfile.STUDIO_BALANCED)
        assertTrue(car.crystalClarityParams.enabled)
        assertFalse(car.dspEnabled)
        assertEquals(ConcertHallParams.DISABLED, car.concertHallParams)

        val bt = AudiophileAutopilot.computeDecision(route(AudioRouteCategory.BLUETOOTH), SongAcousticProfile.STUDIO_BALANCED)
        assertFalse(bt.crystalClarityParams.enabled)
        assertEquals(
            ConcertHallParams(
                enabled = true,
                wetMix = 0.09f,
                bassCrossoverHz = 160f,
                preDelayMs = 22f,
                rt60Seconds = 1.1f,
                dampingHz = 7000f,
                earlyMix = 0.45f,
            ),
            bt.concertHallParams,
        )

        // Lossless on Bluetooth keeps hardware EQ flat (dspEnabled = false) while keeping subtle hall depth.
        val btLossless = AudiophileAutopilot.computeDecision(route(AudioRouteCategory.BLUETOOTH), SongAcousticProfile.LOSSLESS_MASTER)
        assertFalse(btLossless.dspEnabled)
        assertTrue(btLossless.concertHallParams.enabled)
        assertEquals(0.09f, btLossless.concertHallParams.wetMix, 1e-5f)

        val wiredBalanced = AudiophileAutopilot.computeDecision(route(AudioRouteCategory.WIRED), SongAcousticProfile.STUDIO_BALANCED)
        assertFalse(wiredBalanced.pureDirect)
        assertEquals(
            ConcertHallParams(
                enabled = true,
                wetMix = 0.08f,
                bassCrossoverHz = 160f,
                preDelayMs = 20f,
                rt60Seconds = 1.0f,
                dampingHz = 7200f,
                earlyMix = 0.45f,
            ),
            wiredBalanced.concertHallParams,
        )

        // Wired lossless/live engages Pure Direct and hard-bypasses Concert Hall.
        val wiredLossless = AudiophileAutopilot.computeDecision(route(AudioRouteCategory.WIRED), SongAcousticProfile.LOSSLESS_MASTER)
        assertTrue(wiredLossless.pureDirect)
        assertEquals(ConcertHallParams.DISABLED, wiredLossless.concertHallParams)

        val speaker = AudiophileAutopilot.computeDecision(route(AudioRouteCategory.SPEAKER), SongAcousticProfile.STUDIO_BALANCED)
        assertEquals(
            ConcertHallParams(
                enabled = true,
                wetMix = 0.06f,
                bassCrossoverHz = 200f,
                preDelayMs = 18f,
                rt60Seconds = 0.6f,
                dampingHz = 6200f,
                earlyMix = 0.70f,
            ),
            speaker.concertHallParams,
        )

        val homeAudio = AudiophileAutopilot.computeDecision(route(AudioRouteCategory.HOME_AUDIO), SongAcousticProfile.STUDIO_BALANCED)
        assertTrue(homeAudio.crystalClarityParams.enabled)
        assertFalse(homeAudio.pureDirect)
        assertEquals(ConcertHallParams.DISABLED, homeAudio.concertHallParams)

        val usbDac = AudiophileAutopilot.computeDecision(route(AudioRouteCategory.USB_DAC), SongAcousticProfile.STUDIO_BALANCED)
        assertTrue(usbDac.pureDirect)
        assertFalse(usbDac.crystalClarityParams.enabled)
        assertEquals(ConcertHallParams.DISABLED, usbDac.concertHallParams)
    }

    @Test
    fun globalHardBypassesForceDisabledForPodcastAndPureDirect() {
        for (category in AudioRouteCategory.entries) {
            val activeRoute = route(category)
            val podcastDecision = AudiophileAutopilot.computeDecision(activeRoute, SongAcousticProfile.PODCAST_SPEECH)
            assertEquals("Podcast must disable hall on $category", ConcertHallParams.DISABLED, podcastDecision.concertHallParams)

            for (preset in StudioDspPreset.entries) {
                for (isAuto in listOf(false, true)) {
                    val pureDirectHall =
                        AudiophileAutopilot.resolveConcertHallParams(
                            route = activeRoute,
                            songProfile = SongAcousticProfile.STUDIO_BALANCED,
                            pureDirect = true,
                            dspEnabled = true,
                            preset = preset,
                            isAutoMode = isAuto,
                        )
                    assertEquals(
                        "Pure Direct must bypass hall on $category/$preset/auto=$isAuto",
                        ConcertHallParams.DISABLED,
                        pureDirectHall,
                    )

                    val podcastHall =
                        AudiophileAutopilot.resolveConcertHallParams(
                            route = activeRoute,
                            songProfile = SongAcousticProfile.PODCAST_SPEECH,
                            pureDirect = false,
                            dspEnabled = true,
                            preset = preset,
                            isAutoMode = isAuto,
                        )
                    assertEquals(
                        "Podcast must bypass hall on $category/$preset/auto=$isAuto",
                        ConcertHallParams.DISABLED,
                        podcastHall,
                    )
                }
            }
        }
    }

    @Test
    fun explicitConcertHallAppliesFlagshipAndRouteSafetyCaps() {
        val flagshipExpected =
            ConcertHallParams(
                enabled = true,
                wetMix = 0.16f,
                bassCrossoverHz = 165f,
                preDelayMs = 22f,
                rt60Seconds = 1.4f,
                dampingHz = 6500f,
                earlyMix = 0.45f,
                midSideWidth = 1.12f,
            )

        for (category in listOf(AudioRouteCategory.BLUETOOTH, AudioRouteCategory.WIRED, AudioRouteCategory.HOME_AUDIO, AudioRouteCategory.USB_DAC)) {
            val params =
                AudiophileAutopilot.resolveConcertHallParams(
                    route = route(category),
                    songProfile = SongAcousticProfile.STUDIO_BALANCED,
                    pureDirect = false,
                    dspEnabled = true,
                    preset = StudioDspPreset.CONCERT_HALL,
                    isAutoMode = false,
                )
            assertEquals("Flagship hall mismatch on $category", flagshipExpected, params)
        }

        val speakerHall =
            AudiophileAutopilot.resolveConcertHallParams(
                route = route(AudioRouteCategory.SPEAKER),
                songProfile = SongAcousticProfile.STUDIO_BALANCED,
                pureDirect = false,
                dspEnabled = true,
                preset = StudioDspPreset.CONCERT_HALL,
                isAutoMode = false,
            )
        assertEquals(0.10f, speakerHall.wetMix, 1e-5f)
        assertEquals(195f, speakerHall.bassCrossoverHz, 1e-5f)
        assertEquals(0.85f, speakerHall.rt60Seconds, 1e-5f)
        assertEquals(1.12f, speakerHall.midSideWidth, 1e-5f)

        val carHall =
            AudiophileAutopilot.resolveConcertHallParams(
                route = route(AudioRouteCategory.CAR_AUTO),
                songProfile = SongAcousticProfile.STUDIO_BALANCED,
                pureDirect = false,
                dspEnabled = true,
                preset = StudioDspPreset.CONCERT_HALL,
                isAutoMode = false,
            )
        assertEquals(0.14f, carHall.wetMix, 1e-5f)
        assertEquals(180f, carHall.bassCrossoverHz, 1e-5f)
        assertEquals(1.1f, carHall.rt60Seconds, 1e-5f)
        assertEquals(1.12f, carHall.midSideWidth, 1e-5f)

        // Still bypassed whenever Pure Direct is ON or DSP toggle is OFF.
        assertEquals(
            ConcertHallParams.DISABLED,
            AudiophileAutopilot.resolveConcertHallParams(
                route = route(AudioRouteCategory.BLUETOOTH),
                songProfile = SongAcousticProfile.STUDIO_BALANCED,
                pureDirect = false,
                dspEnabled = false,
                preset = StudioDspPreset.CONCERT_HALL,
                isAutoMode = false,
            ),
        )
    }

    @Test
    fun nonHallManualProfilesAlwaysStayPurelyDry() {
        val dryPresets =
            listOf(
                StudioDspPreset.REFERENCE_FLAT,
                StudioDspPreset.STUDIO_VOCAL_CLARITY,
                StudioDspPreset.DEEP_SUB_BASS,
                StudioDspPreset.CAR_CABIN,
                StudioDspPreset.CUSTOM,
            )
        for (category in AudioRouteCategory.entries) {
            for (preset in dryPresets) {
                val params =
                    AudiophileAutopilot.resolveConcertHallParams(
                        route = route(category),
                        songProfile = SongAcousticProfile.STUDIO_BALANCED,
                        pureDirect = false,
                        dspEnabled = true,
                        preset = preset,
                        isAutoMode = false,
                    )
                assertEquals("Preset $preset must stay dry on $category", ConcertHallParams.DISABLED, params)
            }
        }
    }

    @Test
    fun usbBitPerfectEligibilityRequiresUnitySpeedAndPitch() {
        val usbDecision = AutopilotDecision(pureDirect = true, dspEnabled = false, preset = StudioDspPreset.REFERENCE_FLAT)
        val usbRoute = route(AudioRouteCategory.USB_DAC)

        val eligible =
            AudiophileAutopilotState(
                activeRoute = usbRoute,
                decision = usbDecision,
                playbackSpeed = 1f,
                playbackPitch = 1f,
            )
        assertTrue(eligible.isBitPerfectEligible)

        val speedChanged = eligible.copy(playbackSpeed = 1.25f)
        assertFalse(speedChanged.isBitPerfectEligible)

        val pitchChanged = eligible.copy(playbackPitch = 0.95f)
        assertFalse(pitchChanged.isBitPerfectEligible)

        val bluetooth = eligible.copy(activeRoute = route(AudioRouteCategory.BLUETOOTH))
        assertFalse(bluetooth.isBitPerfectEligible)

        val directOff = eligible.copy(decision = usbDecision.copy(pureDirect = false))
        assertFalse(directOff.isBitPerfectEligible)
    }
}
