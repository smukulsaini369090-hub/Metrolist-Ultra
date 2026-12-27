/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.youtube.playback

import com.metrolist.innertubex.extraction.ExtractedStream

internal const val ITAG_OPUS_HIGH_256 = 774
internal const val ITAG_AAC_HIGH_256 = 141
internal const val ITAG_OPUS_STD_160 = 251
internal const val ITAG_AAC_STD_128 = 140

internal const val AUDIO_TIER_PREMIUM_HIGH = 4
internal const val AUDIO_TIER_OPUS_HIGH = 3
internal const val AUDIO_TIER_AAC_STANDARD = 2
internal const val AUDIO_TIER_OTHER = 1

/**
 * Pure-KMP representation of a native audio stream candidate for deterministic quality tie-breaking.
 */
data class AudioStreamCandidate(
    val itag: Int?,
    val mimeType: String?,
    val codecs: String?,
    val bitrate: Int?,
    val isDrm: Boolean = false,
    val urlPresent: Boolean = true,
)

/**
 * Maps an [ExtractedStream] to its real server-reported [AudioStreamCandidate] without fake upscaling.
 */
fun ExtractedStream.toAudioStreamCandidate(): AudioStreamCandidate {
    val sabr = sabrBootstrap
    val effectiveItag = itag.takeIf { it > 0 } ?: sabr?.audioFormat?.itag?.takeIf { it > 0 }
    val effectiveBitrate = bitrate?.takeIf { it > 0 }
    val effectiveMime = mimeType ?: sabr?.mimeType
    return AudioStreamCandidate(
        itag = effectiveItag,
        mimeType = effectiveMime,
        codecs = codecs,
        bitrate = effectiveBitrate,
        isDrm = false,
        urlPresent = audioUrl.isNotBlank() || sabr != null,
    )
}

/**
 * Deterministic native audio tier rank:
 *  - Tier 4: Opus `774` / AAC `141` (256 kbps native)
 *  - Tier 3: Opus `251` (highest bitrate wins)
 *  - Tier 2: AAC `140` (fallback)
 *  - Tier 1: Other non-DRM audio streams
 *  - Tier 0: DRM or missing URL (never selected)
 */
fun audioStreamTierRank(candidate: AudioStreamCandidate): Int {
    if (candidate.isDrm || !candidate.urlPresent) return 0
    return when (candidate.itag) {
        ITAG_OPUS_HIGH_256, ITAG_AAC_HIGH_256 -> AUDIO_TIER_PREMIUM_HIGH
        ITAG_OPUS_STD_160 -> AUDIO_TIER_OPUS_HIGH
        ITAG_AAC_STD_128 -> AUDIO_TIER_AAC_STANDARD
        else -> AUDIO_TIER_OTHER
    }
}

private fun codecTieRank(candidate: AudioStreamCandidate): Int {
    val codec = candidate.codecs.orEmpty().lowercase()
    val mime = candidate.mimeType.orEmpty().lowercase()
    return when {
        "opus" in codec || "webm" in mime -> 2
        "mp4a" in codec || "aac" in codec || "mp4" in mime -> 1
        else -> 0
    }
}

private fun itagTieRank(itag: Int?): Int =
    when (itag) {
        ITAG_OPUS_HIGH_256 -> 4
        ITAG_AAC_HIGH_256 -> 3
        ITAG_OPUS_STD_160 -> 2
        ITAG_AAC_STD_128 -> 1
        else -> 0
    }

/**
 * Selects the highest-quality non-DRM audio stream from [items] using:
 *  1. Native tier (`774` / `141` -> `251` -> `140` -> other)
 *  2. Highest real server-reported bitrate within the tier
 *  3. Codec efficiency tie-break (Opus > AAC > other)
 *  4. Itag tie-break (`774` > `141` > `251` > `140`)
 */
fun <T> selectBestAudioStream(
    items: List<T>,
    toCandidate: (T) -> AudioStreamCandidate,
): T? {
    var bestItem: T? = null
    var bestCandidate: AudioStreamCandidate? = null
    for (item in items) {
        val candidate = toCandidate(item)
        if (audioStreamTierRank(candidate) == 0) continue
        if (bestCandidate == null || compareAudioCandidates(candidate, bestCandidate) > 0) {
            bestItem = item
            bestCandidate = candidate
        }
    }
    return bestItem
}

internal fun compareAudioCandidates(
    a: AudioStreamCandidate,
    b: AudioStreamCandidate,
): Int {
    val tierDiff = audioStreamTierRank(a).compareTo(audioStreamTierRank(b))
    if (tierDiff != 0) return tierDiff
    val bitrateDiff = (a.bitrate ?: 0).compareTo(b.bitrate ?: 0)
    if (bitrateDiff != 0) return bitrateDiff
    val codecDiff = codecTieRank(a).compareTo(codecTieRank(b))
    if (codecDiff != 0) return codecDiff
    return itagTieRank(a.itag).compareTo(itagTieRank(b.itag))
}
