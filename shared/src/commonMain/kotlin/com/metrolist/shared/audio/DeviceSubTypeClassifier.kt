/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.audio

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

enum class DeviceSubType {
    CAR_ANDROID_AUTO,
    BT_CAR_HIGH_CONF,
    BT_SOUNDBAR_HIGH_CONF,
    BT_HEADPHONES,
    WIRED_HEADPHONES,
    HOME_AUDIO_ARC,
    USB_DAC,
    SPEAKER_STEREO,
    SPEAKER_MONO,
    BT_GENERIC,
}

enum class DeviceAudioChoice {
    AUTO,
    CRYSTAL_ON,
    CRYSTAL_OFF,
    CONCERT_HALL,
    PURE_DIRECT,
    FLAT,
    VOCAL,
    BASS,
}

@Serializable
data class DeviceAudioMemoryEntry(
    val key: String,
    val choice: String,
)

private val HEADPHONE_REGEX =
    Regex(
        """(\b(buds\w*|airpods\w*|galaxy\s+buds\w*|pods\w*|ear|earbuds?\w*|earphones?\w*|headphones?\w*|headset\w*|quietcomfort|qc35|qc45|nc\s*700|tws|airdopes\w*|nirvana\w*|rockerz\w*|neckband|iem|xm[3456])\b|\bw[hf]-)""",
        RegexOption.IGNORE_CASE,
    )

private val BT_CAR_REGEX =
    Regex(
        """\b(car\s+audio|carplay|android\s+auto|handsfree\s+link|myford|ford\s+sync|uconnect|mychevy|hyundai|maruti|suzuki|tata|mahindra|kia|honda|toyota|skoda|volkswagen|mg\s+motor|bmw|mercedes|audi|nissan|renault)\b""",
        RegexOption.IGNORE_CASE,
    )

private val BT_SOUNDBAR_REGEX =
    Regex(
        """(\b(soundbar|sound\s+bar|bose\s+soundbar|bose\s+smart|jbl\s+bar|lg\s+sn\w*|lg\s+sp\w*|lg\s+s\d\w*|hw-[qsb]\w*|sonos|ht-[sa]\w*|harman\s+kardon\s+soundsticks|harman\s+kardon\s+aura|marshall|partybox|boombox|home\s+theater|avr|bar\s+1000)\b|\bsony\s+ht-|\bbar\s+[59]\.)""",
        RegexOption.IGNORE_CASE,
    )

private val WHITESPACE_REGEX = Regex("""\s+""")
private val CONTROL_CHARS_REGEX = Regex("""[\u0000-\u001F\u007F]""")

fun defaultSubTypeForCategory(category: AudioRouteCategory): DeviceSubType =
    when (category) {
        AudioRouteCategory.CAR_AUTO -> DeviceSubType.CAR_ANDROID_AUTO
        AudioRouteCategory.HOME_AUDIO -> DeviceSubType.HOME_AUDIO_ARC
        AudioRouteCategory.USB_DAC -> DeviceSubType.USB_DAC
        AudioRouteCategory.WIRED -> DeviceSubType.WIRED_HEADPHONES
        AudioRouteCategory.SPEAKER -> DeviceSubType.SPEAKER_STEREO
        AudioRouteCategory.BLUETOOTH -> DeviceSubType.BT_GENERIC
    }

/**
 * Pure-KMP zero-permission device sub-type classifier.
 *
 * Strict Bluetooth precedence prevents misclassifying headphones as speakers/cars:
 *  1. Headphone allow-list / block-list FIRST (e.g. "Bose QC45" -> BT_HEADPHONES).
 *  2. High-confidence BT Car tokens SECOND (never bare "bose"/"harman").
 *  3. High-confidence BT Soundbar / speaker tokens THIRD.
 *  4. Ambiguous/blank names safely fall back to BT_GENERIC.
 */
fun classifyDeviceSubType(
    category: AudioRouteCategory,
    rawProductName: String,
    speakerIsMono: Boolean = false,
): DeviceSubType =
    when (category) {
        AudioRouteCategory.CAR_AUTO -> DeviceSubType.CAR_ANDROID_AUTO
        AudioRouteCategory.HOME_AUDIO -> DeviceSubType.HOME_AUDIO_ARC
        AudioRouteCategory.USB_DAC -> DeviceSubType.USB_DAC
        AudioRouteCategory.WIRED -> DeviceSubType.WIRED_HEADPHONES
        AudioRouteCategory.SPEAKER -> if (speakerIsMono) DeviceSubType.SPEAKER_MONO else DeviceSubType.SPEAKER_STEREO
        AudioRouteCategory.BLUETOOTH -> {
            val clean = normalizeDeviceName(rawProductName)
            when {
                clean.isBlank() -> DeviceSubType.BT_GENERIC
                HEADPHONE_REGEX.containsMatchIn(clean) -> DeviceSubType.BT_HEADPHONES
                BT_CAR_REGEX.containsMatchIn(clean) -> DeviceSubType.BT_CAR_HIGH_CONF
                BT_SOUNDBAR_REGEX.containsMatchIn(clean) -> DeviceSubType.BT_SOUNDBAR_HIGH_CONF
                else -> DeviceSubType.BT_GENERIC
            }
        }
    }

fun normalizeDeviceName(rawProductName: String): String =
    rawProductName
        .replace(CONTROL_CHARS_REGEX, " ")
        .trim()
        .lowercase()
        .replace(WHITESPACE_REGEX, " ")

/**
 * Produces a stable, reconnect-safe device key without ever using ephemeral `AudioDeviceInfo.id`.
 */
fun buildStableDeviceKey(
    category: AudioRouteCategory,
    rawProductName: String,
): String {
    if (category == AudioRouteCategory.SPEAKER) return "${category.name}:default"
    val normalized = normalizeDeviceName(rawProductName).take(MAX_DEVICE_KEY_NAME_LEN).trim()
    return if (normalized.isNotBlank()) {
        "${category.name}:$normalized"
    } else {
        "${category.name}:default"
    }
}

private const val MAX_DEVICE_KEY_NAME_LEN = 40
const val MAX_DEVICE_MEMORY_ENTRIES = 32

private val deviceMemoryJson =
    Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

/**
 * Pure-KMP LRU-capped (max 32 entries) per-device audio preference store serialized as JSON
 * inside DataStore (zero Room migrations). Oldest entry sits at index 0; most-recently-used at the end.
 */
object DeviceAudioMemoryStore {
    fun decode(rawJson: String): List<DeviceAudioMemoryEntry> {
        if (rawJson.isBlank()) return emptyList()
        return runCatching {
            deviceMemoryJson
                .decodeFromString<List<DeviceAudioMemoryEntry>>(rawJson)
                .filter { entry ->
                    entry.key.isNotBlank() && DeviceAudioChoice.entries.any { it.name == entry.choice }
                }.takeLast(MAX_DEVICE_MEMORY_ENTRIES)
        }.getOrDefault(emptyList())
    }

    fun encode(entries: List<DeviceAudioMemoryEntry>): String =
        runCatching {
            deviceMemoryJson.encodeToString(entries.takeLast(MAX_DEVICE_MEMORY_ENTRIES))
        }.getOrDefault("[]")

    fun lookup(
        rawJson: String,
        deviceKey: String,
    ): DeviceAudioChoice? {
        if (deviceKey.isBlank()) return null
        val match = decode(rawJson).lastOrNull { it.key == deviceKey } ?: return null
        return DeviceAudioChoice.entries.firstOrNull { it.name == match.choice }
    }

    fun upsert(
        rawJson: String,
        deviceKey: String,
        choice: DeviceAudioChoice,
        maxEntries: Int = MAX_DEVICE_MEMORY_ENTRIES,
    ): String {
        if (deviceKey.isBlank()) return rawJson
        val limit = maxEntries.coerceAtLeast(1)
        val filtered = decode(rawJson).filterNot { it.key == deviceKey }.toMutableList()
        filtered.add(DeviceAudioMemoryEntry(key = deviceKey, choice = choice.name))
        val trimmed = if (filtered.size > limit) filtered.takeLast(limit) else filtered
        return encode(trimmed)
    }
}
