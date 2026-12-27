/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import com.metrolist.shared.youtube.playback.AudioStreamCandidate
import com.metrolist.shared.youtube.playback.audioStreamTierRank
import com.metrolist.shared.youtube.playback.selectBestAudioStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioStreamQualitySelectorTest {
    private fun candidate(
        itag: Int?,
        mimeType: String?,
        codecs: String?,
        bitrate: Int?,
        isDrm: Boolean = false,
        urlPresent: Boolean = true,
    ) = AudioStreamCandidate(
        itag = itag,
        mimeType = mimeType,
        codecs = codecs,
        bitrate = bitrate,
        isDrm = isDrm,
        urlPresent = urlPresent,
    )

    @Test
    fun prefersOpus774AndAac141OverOpus251AndAac140() {
        val aac140 = candidate(140, "audio/mp4", "mp4a.40.2", 129_000)
        val opus251 = candidate(251, "audio/webm", "opus", 160_000)
        val aac141 = candidate(141, "audio/mp4", "mp4a.40.2", 256_000)
        val opus774 = candidate(774, "audio/webm", "opus", 256_000)

        assertEquals(opus774, selectBestAudioStream(listOf(aac140, opus251, aac141, opus774)) { it })
        assertEquals(aac141, selectBestAudioStream(listOf(aac140, opus251, aac141)) { it })
        assertEquals(opus251, selectBestAudioStream(listOf(aac140, opus251)) { it })
        assertEquals(aac140, selectBestAudioStream(listOf(aac140)) { it })
    }

    @Test
    fun picksHighestBitrateWithinSameTier() {
        val opusLow = candidate(251, "audio/webm", "opus", 128_000)
        val opusHigh = candidate(251, "audio/webm", "opus", 164_000)
        assertEquals(opusHigh, selectBestAudioStream(listOf(opusLow, opusHigh)) { it })
        assertEquals(opusHigh, selectBestAudioStream(listOf(opusHigh, opusLow)) { it })
    }

    @Test
    fun rejectsDrmAndMissingUrlCandidates() {
        val drm774 = candidate(774, "audio/webm", "opus", 256_000, isDrm = true)
        val empty141 = candidate(141, "audio/mp4", "mp4a.40.2", 256_000, urlPresent = false)
        val clean140 = candidate(140, "audio/mp4", "mp4a.40.2", 128_000)

        assertEquals(0, audioStreamTierRank(drm774))
        assertEquals(0, audioStreamTierRank(empty141))
        assertEquals(clean140, selectBestAudioStream(listOf(drm774, empty141, clean140)) { it })
        assertNull(selectBestAudioStream(listOf(drm774, empty141)) { it })
    }

    @Test
    fun fallsBackToBestOtherNonDrmStreamByBitrateAndCodec() {
        val otherAac = candidate(139, "audio/mp4", "mp4a.40.2", 64_000)
        val otherOpus = candidate(250, "audio/webm", "opus", 64_000)
        assertEquals(otherOpus, selectBestAudioStream(listOf(otherAac, otherOpus)) { it })
    }
}
