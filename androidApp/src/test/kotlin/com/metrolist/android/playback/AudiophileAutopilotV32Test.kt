/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import com.metrolist.shared.audio.ActiveAudioRoute
import com.metrolist.shared.audio.AudioRouteCategory
import com.metrolist.shared.audio.AudiophileAutopilot
import com.metrolist.shared.audio.Bs2bParams
import com.metrolist.shared.audio.ConcertHallParams
import com.metrolist.shared.audio.DeviceAudioChoice
import com.metrolist.shared.audio.DeviceAudioMemoryStore
import com.metrolist.shared.audio.DeviceSubType
import com.metrolist.shared.audio.MAX_DEVICE_MEMORY_ENTRIES
import com.metrolist.shared.audio.SongAcousticProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudiophileAutopilotV32Test {
    @Test
    fun bs2bStrictlyRequiresVerifiedHeadphonesDryOrCrystalAndNonPodcast() {
        val allowed = listOf(DeviceSubType.BT_HEADPHONES, DeviceSubType.WIRED_HEADPHONES)
        for (subType in DeviceSubType.entries) {
            val dry = AudiophileAutopilot.resolveBs2bParams(subType, pureDirect = false, concertHallActive = false, songProfile = SongAcousticProfile.STUDIO_BALANCED)
            if (subType in allowed) {
                assertEquals("BS2B should be ON for dry/Crystal $subType", Bs2bParams.HEADPHONE_SUBTLE, dry)
            } else {
                assertEquals("BS2B MUST be OFF for $subType", Bs2bParams.DISABLED, dry)
            }

            // Hard-bypass whenever Concert Hall is ON, Pure Direct is ON, or content is PODCAST_SPEECH.
            assertEquals(
                Bs2bParams.DISABLED,
                AudiophileAutopilot.resolveBs2bParams(subType, pureDirect = false, concertHallActive = true, songProfile = SongAcousticProfile.STUDIO_BALANCED),
            )
            assertEquals(
                Bs2bParams.DISABLED,
                AudiophileAutopilot.resolveBs2bParams(subType, pureDirect = true, concertHallActive = false, songProfile = SongAcousticProfile.STUDIO_BALANCED),
            )
            assertEquals(
                Bs2bParams.DISABLED,
                AudiophileAutopilot.resolveBs2bParams(subType, pureDirect = false, concertHallActive = false, songProfile = SongAcousticProfile.PODCAST_SPEECH),
            )
        }
    }

    @Test
    fun highConfidenceBtCarAndSoundbarAutoDefaultToCrystalClarity() {
        val btCar =
            ActiveAudioRoute(
                category = AudioRouteCategory.BLUETOOTH,
                label = "Maruti Suzuki SmartPlay",
                subType = DeviceSubType.BT_CAR_HIGH_CONF,
            )
        val carDecision = AudiophileAutopilot.computeDecision(btCar, SongAcousticProfile.STUDIO_BALANCED)
        assertTrue(carDecision.crystalClarityParams.enabled)
        assertEquals(ConcertHallParams.DISABLED, carDecision.concertHallParams)
        assertEquals(Bs2bParams.DISABLED, carDecision.bs2bParams)

        val btBar =
            ActiveAudioRoute(
                category = AudioRouteCategory.BLUETOOTH,
                label = "Samsung HW-Q990C",
                subType = DeviceSubType.BT_SOUNDBAR_HIGH_CONF,
            )
        val barDecision = AudiophileAutopilot.computeDecision(btBar, SongAcousticProfile.STUDIO_BALANCED)
        assertTrue(barDecision.crystalClarityParams.enabled)
        assertEquals(ConcertHallParams.DISABLED, barDecision.concertHallParams)
        assertEquals(Bs2bParams.DISABLED, barDecision.bs2bParams)

        val btGeneric =
            ActiveAudioRoute(
                category = AudioRouteCategory.BLUETOOTH,
                label = "Bluetooth",
                subType = DeviceSubType.BT_GENERIC,
            )
        val genericDecision = AudiophileAutopilot.computeDecision(btGeneric, SongAcousticProfile.STUDIO_BALANCED)
        assertFalse(genericDecision.crystalClarityParams.enabled)
        assertEquals(Bs2bParams.DISABLED, genericDecision.bs2bParams)

        val speakerMono =
            ActiveAudioRoute(
                category = AudioRouteCategory.SPEAKER,
                label = "Mono",
                subType = DeviceSubType.SPEAKER_MONO,
            )
        val monoCrystal =
            AudiophileAutopilot.resolveCrystalClarityParams(
                route = speakerMono,
                songProfile = SongAcousticProfile.STUDIO_BALANCED,
                crystalOverride = AudiophileAutopilot.CRYSTAL_OVERRIDE_ON,
                isAutoMode = true,
            )
        assertTrue(monoCrystal.speakerExcursionGuard)
        assertEquals(0f, monoCrystal.sidePresenceDb, 0f)
    }

    @Test
    fun lru32DeviceMemoryEvictsOldestRestoresReconnectAndSurvivesCorruptJson() {
        var json = ""
        for (i in 1..33) {
            json = DeviceAudioMemoryStore.upsert(json, "BLUETOOTH:dev-$i", DeviceAudioChoice.CRYSTAL_ON)
        }
        val entries = DeviceAudioMemoryStore.decode(json)
        assertEquals(MAX_DEVICE_MEMORY_ENTRIES, entries.size)
        assertNull("Oldest entry dev-1 must be evicted at 33rd device", DeviceAudioMemoryStore.lookup(json, "BLUETOOTH:dev-1"))
        assertEquals(DeviceAudioChoice.CRYSTAL_ON, DeviceAudioMemoryStore.lookup(json, "BLUETOOTH:dev-2"))
        assertEquals(DeviceAudioChoice.CRYSTAL_ON, DeviceAudioMemoryStore.lookup(json, "BLUETOOTH:dev-33"))

        // Re-touching dev-2 refreshes its recency so dev-3 becomes oldest and gets evicted next.
        json = DeviceAudioMemoryStore.upsert(json, "BLUETOOTH:dev-2", DeviceAudioChoice.CONCERT_HALL)
        json = DeviceAudioMemoryStore.upsert(json, "BLUETOOTH:dev-34", DeviceAudioChoice.PURE_DIRECT)
        assertEquals(DeviceAudioChoice.CONCERT_HALL, DeviceAudioMemoryStore.lookup(json, "BLUETOOTH:dev-2"))
        assertNull("dev-3 should be evicted after dev-2 refresh", DeviceAudioMemoryStore.lookup(json, "BLUETOOTH:dev-3"))
        assertEquals(DeviceAudioChoice.PURE_DIRECT, DeviceAudioMemoryStore.lookup(json, "BLUETOOTH:dev-34"))

        // Corrupt JSON recovers cleanly with zero crash.
        assertTrue(DeviceAudioMemoryStore.decode("{not-valid-json").isEmpty())
        assertNull(DeviceAudioMemoryStore.lookup("{not-valid-json", "BLUETOOTH:dev-2"))
    }
}
