/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import com.metrolist.shared.equalizer.EqualizerConfiguration
import com.metrolist.shared.equalizer.EqualizerProfile
import com.metrolist.shared.equalizer.ParametricEqBand
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class EqualizerAudioProcessorTest {
    private val identityConfig = EqualizerConfiguration(profile = null, preampDb = 0.0)

    @Test
    fun unityFloatAndPcm16BypassBitIdentically() {
        for (encoding in listOf(C.ENCODING_PCM_FLOAT, C.ENCODING_PCM_16BIT)) {
            val processor = EqualizerAudioProcessor { identityConfig }
            val format = AudioProcessor.AudioFormat(48_000, 2, encoding)
            assertEquals(format, processor.configure(format))
            processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

            val input = generateSineStereo(frameCount = 1024, sampleRate = 48_000, freqHz = 1000.0, amp = 0.5f)
            val inputBytes = encodeToBytes(input, encoding)
            val outputBytes = processWhole(processor, inputBytes)

            assertArrayEquals("Encoding=$encoding unity bypass must be bit-identical", inputBytes, outputBytes)
            processor.reset()
        }
    }

    @Test
    fun floatEqBoostsTargetBandWithoutNaNOrClipping() {
        val boostedProfile =
            EqualizerProfile(
                id = "test-boost",
                name = "Test Boost",
                preamp = 0.0,
                bands =
                    listOf(
                        ParametricEqBand(
                            frequency = 1000.0,
                            gain = 6.0,
                            q = 1.0,
                            enabled = true,
                        ),
                    ),
            )
        val processor = EqualizerAudioProcessor { EqualizerConfiguration(profile = boostedProfile, preampDb = 0.0) }
        val format = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)
        assertEquals(format, processor.configure(format))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val signal = generateSineStereo(frameCount = 12_000, sampleRate = 48_000, freqHz = 1000.0, amp = 0.25f)
        val out = decodeFloats(processWhole(processor, encodeToBytes(signal, C.ENCODING_PCM_FLOAT)))

        assertEquals(signal.size, out.size)
        val inRms = rms(signal, skip = 4000)
        val outRms = rms(out, skip = 4000)
        val boostDb = 20.0 * log10(outRms / inRms)
        println("Float EQ 1kHz +6dB measured boost: +%.2f dB".format(boostDb))
        assertTrue("Expected ~+6 dB boost on 32-bit float path (got $boostDb dB)", boostDb in 4.5..7.0)
        assertTrue(out.all { it.isFinite() && abs(it) <= 1.0f })
        processor.reset()
    }

    @Test
    fun unsupportedEncodingReturnsNotSet() {
        val processor = EqualizerAudioProcessor { identityConfig }
        assertEquals(
            AudioProcessor.AudioFormat.NOT_SET,
            processor.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_24BIT)),
        )
    }

    private fun processWhole(
        processor: EqualizerAudioProcessor,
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

    private fun generateSineStereo(
        frameCount: Int,
        sampleRate: Int,
        freqHz: Double,
        amp: Float,
    ): FloatArray {
        val out = FloatArray(frameCount * 2)
        val inc = 2.0 * PI * freqHz / sampleRate
        var phase = 0.0
        for (i in 0 until frameCount) {
            val s = (sin(phase) * amp).toFloat()
            out[i * 2] = s
            out[i * 2 + 1] = s
            phase += inc
        }
        return out
    }

    private fun rms(
        samples: FloatArray,
        skip: Int,
    ): Double {
        var sumSq = 0.0
        for (i in skip until samples.size) sumSq += samples[i].toDouble() * samples[i].toDouble()
        return sqrt(sumSq / (samples.size - skip).coerceAtLeast(1))
    }
}
