/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import com.metrolist.shared.audio.AudioRouteCategory
import com.metrolist.shared.audio.DeviceSubType
import com.metrolist.shared.audio.buildStableDeviceKey
import com.metrolist.shared.audio.classifyDeviceSubType
import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceSubTypeClassifierTest {
    @Test
    fun headphonesAlwaysWinOverCarOrSoundbarBrandNames() {
        val cases =
            listOf(
                "Bose QC45",
                "Bose QuietComfort",
                "Bose QuietComfort Ultra",
                "Bose NC 700",
                "boAt Nirvana Ion",
                "boAt Airdopes 141",
                "boAt Rockerz 255 Pro+",
                "AirPods Pro",
                "Galaxy Buds2 Pro",
                "Sony WH-1000XM5",
                "Sony WF-1000XM4",
                "OnePlus Buds 3",
                "JBL TWS Headphones",
                "Generic Headset",
            )
        for (name in cases) {
            assertEquals(
                "Expected BT_HEADPHONES for '$name'",
                DeviceSubType.BT_HEADPHONES,
                classifyDeviceSubType(AudioRouteCategory.BLUETOOTH, name),
            )
        }
    }

    @Test
    fun highConfidenceBtCarAndSoundbarMatchStrictTokensOnly() {
        assertEquals(
            DeviceSubType.BT_CAR_HIGH_CONF,
            classifyDeviceSubType(AudioRouteCategory.BLUETOOTH, "Maruti Suzuki SmartPlay"),
        )
        assertEquals(
            DeviceSubType.BT_CAR_HIGH_CONF,
            classifyDeviceSubType(AudioRouteCategory.BLUETOOTH, "Hyundai Car Audio"),
        )
        assertEquals(
            DeviceSubType.BT_CAR_HIGH_CONF,
            classifyDeviceSubType(AudioRouteCategory.BLUETOOTH, "Kia Seltos BT"),
        )
        assertEquals(
            DeviceSubType.BT_CAR_HIGH_CONF,
            classifyDeviceSubType(AudioRouteCategory.BLUETOOTH, "Ford SYNC 3"),
        )
        assertEquals(
            DeviceSubType.BT_SOUNDBAR_HIGH_CONF,
            classifyDeviceSubType(AudioRouteCategory.BLUETOOTH, "JBL Bar 500"),
        )
        assertEquals(
            DeviceSubType.BT_SOUNDBAR_HIGH_CONF,
            classifyDeviceSubType(AudioRouteCategory.BLUETOOTH, "Bose Smart Soundbar 600"),
        )
        assertEquals(
            DeviceSubType.BT_SOUNDBAR_HIGH_CONF,
            classifyDeviceSubType(AudioRouteCategory.BLUETOOTH, "Samsung HW-Q990C"),
        )
        assertEquals(
            DeviceSubType.BT_SOUNDBAR_HIGH_CONF,
            classifyDeviceSubType(AudioRouteCategory.BLUETOOTH, "Harman Kardon Aura Studio"),
        )
    }

    @Test
    fun ambiguousOrGenericBluetoothFallsBackSafelyToBtGeneric() {
        for (name in listOf("Bluetooth", "BT", "BT-5.3", "", "BT-Speaker-X1", "Harman Test", "Bose X", "MY-AUDIO-99")) {
            assertEquals(
                "Expected BT_GENERIC for '$name'",
                DeviceSubType.BT_GENERIC,
                classifyDeviceSubType(AudioRouteCategory.BLUETOOTH, name),
            )
        }
    }

    @Test
    fun speakerMonoVsStereoAndStableKeysWork() {
        assertEquals(DeviceSubType.SPEAKER_STEREO, classifyDeviceSubType(AudioRouteCategory.SPEAKER, "Pixel", speakerIsMono = false))
        assertEquals(DeviceSubType.SPEAKER_MONO, classifyDeviceSubType(AudioRouteCategory.SPEAKER, "Phone", speakerIsMono = true))
        assertEquals("SPEAKER:default", buildStableDeviceKey(AudioRouteCategory.SPEAKER, "Pixel 10a"))
        assertEquals("BLUETOOTH:default", buildStableDeviceKey(AudioRouteCategory.BLUETOOTH, "   "))
        assertEquals("BLUETOOTH:sony wh-1000xm5", buildStableDeviceKey(AudioRouteCategory.BLUETOOTH, "  Sony  WH-1000XM5 "))
        assertEquals(40, buildStableDeviceKey(AudioRouteCategory.BLUETOOTH, "a".repeat(60)).substringAfter(':').length)
    }
}
