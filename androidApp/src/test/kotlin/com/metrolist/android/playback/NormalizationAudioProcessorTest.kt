/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class NormalizationAudioProcessorTest {
    @Test
    fun unityGainPassesThroughBitIdenticallyForFloatAndPcm16() {
        for (encoding in listOf(C.ENCODING_PCM_FLOAT, C.ENCODING_PCM_16BIT)) {
            val processor = NormalizationAudioProcessor { 1f }
            val format = AudioProcessor.AudioFormat(48_000, 2, encoding)
            assertEquals(format, processor.configure(format))
            processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
            processor.refreshGain()

            val samples = floatArrayOf(0f, 0.25f, -0.5f, 0.8f, -0.9f, 0.1f, -0.1f, 0.4f)
            val inputBytes = encodeToBytes(samples, encoding)
            val outBytes = processWhole(processor, inputBytes)

            assertArrayEquals("Encoding=$encoding unity must be bit-identical", inputBytes, outBytes)
            processor.reset()
        }
    }

    @Test
    fun floatAttenuationAndSoftLimitedBoostStayBoundedAndFinite() {
        val atten = NormalizationAudioProcessor { 0.5f }
        atten.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        atten.flush(AudioProcessor.StreamMetadata.DEFAULT)
        atten.refreshGain()

        val inSamples = floatArrayOf(0.8f, -0.8f, 0.4f, -0.4f)
        val attenOut = decodeFloats(processWhole(atten, encodeToBytes(inSamples, C.ENCODING_PCM_FLOAT)))
        assertEquals(0.4f, attenOut[0], 1e-5f)
        assertEquals(-0.4f, attenOut[1], 1e-5f)
        atten.reset()

        val boost = NormalizationAudioProcessor { 2.0f }
        boost.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        boost.flush(AudioProcessor.StreamMetadata.DEFAULT)
        boost.refreshGain()

        val hotSamples = floatArrayOf(0.8f, -0.8f, 0.2f, Float.NaN)
        val boostOut = decodeFloats(processWhole(boost, encodeToBytes(hotSamples, C.ENCODING_PCM_FLOAT)))
        assertTrue("Soft-limited hot boost must stay <= 1.0f (got ${boostOut[0]})", boostOut[0] in 0.9f..1.0f)
        assertTrue("Negative boost must stay >= -1.0f", boostOut[1] in -1.0f..-0.9f)
        assertEquals(0.4f, boostOut[2], 1e-5f)
        assertEquals(0f, boostOut[3], 0f)
        assertTrue(boostOut.all { it.isFinite() && abs(it) <= 1f })
        boost.reset()
    }

    @Test
    fun unsupportedEncodingReturnsNotSet() {
        val processor = NormalizationAudioProcessor { 1f }
        assertEquals(
            AudioProcessor.AudioFormat.NOT_SET,
            processor.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_24BIT)),
        )
    }

    private fun processWhole(
        processor: NormalizationAudioProcessor,
        bytes: ByteArray,
    ): ByteArray {
        val bb = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        bb.put(bytes)
        bb.flip()
        processor.queueInput(bb)
        val out = processor.output
        return ByteArray(out.remaining()).also { out.get(it) }
    }

    private fun encodeToBytes(
        samples: FloatArray,
        encoding: Int,
    ): ByteArray {
        val bb = ByteBuffer.allocate(samples.size * if (encoding == C.ENCODING_PCM_FLOAT) 4 else 2).order(ByteOrder.nativeOrder())
        for (s in samples) {
            if (encoding == C.ENCODING_PCM_FLOAT) bb.putFloat(s) else bb.putShort((s.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        }
        return bb.array()
    }

    private fun decodeFloats(bytes: ByteArray): FloatArray {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder())
        return FloatArray(bytes.size / 4) { bb.float }
    }
}
