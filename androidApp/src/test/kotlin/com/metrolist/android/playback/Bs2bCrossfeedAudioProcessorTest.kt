/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import com.metrolist.shared.audio.Bs2bParams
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

class Bs2bCrossfeedAudioProcessorTest {
    @Test
    fun bypassedProcessorIsBitExactAndAllocatesZeroBytes() {
        for (encoding in listOf(C.ENCODING_PCM_FLOAT, C.ENCODING_PCM_16BIT)) {
            val processor = Bs2bCrossfeedAudioProcessor()
            processor.updateParams(Bs2bParams.DISABLED)
            val format = AudioProcessor.AudioFormat(48_000, 2, encoding)
            assertEquals(format, processor.configure(format))
            processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

            val samples = generateHardLeftSine(frameCount = 2048, sampleRate = 48_000, freqHz = 300.0, amp = 0.5f)
            val inputBytes = encodeToBytes(samples, encoding)
            val outputBytes = processWhole(processor, inputBytes)

            assertArrayEquals("Encoding=$encoding bypass must be bit-identical", inputBytes, outputBytes)
            assertEquals(0L, processor.currentEstimatedMemoryBytes())
            assertEquals(2048L, processor.bypassedFrames)
            assertEquals(0L, processor.processedFrames)
            processor.reset()
        }
    }

    @Test
    fun hardPannedLowFreqCrossfeedsWhileHighFreqStaysSeparated() {
        val rate = 48_000
        val low = measureRightCrossfeedDb(rate, freqHz = 150.0)
        val high = measureRightCrossfeedDb(rate, freqHz = 8_000.0)

        println(
            "BS2B hard-left crossfeed into R: 150Hz=%.2f dB, 8kHz=%.2f dB, mem=${estimateMemoryBytes(rate)} B"
                .format(low, high),
        )
        assertTrue("150 Hz low-end must crossfeed clearly into opposite ear (> -14 dB, got $low dB)", low > -14.0)
        assertTrue("8 kHz highs must remain separated (< -22 dB, got $high dB)", high < -22.0)
        assertTrue("Low crossfeed must exceed high crossfeed by >= 10 dB", (low - high) >= 10.0)
    }

    @Test
    fun centerMonoVocalRemainsTonallyFlatAndFlushClearsTail() {
        val rate = 48_000
        val processor = Bs2bCrossfeedAudioProcessor()
        processor.updateParams(Bs2bParams.HEADPHONE_SUBTLE)
        processor.configure(AudioProcessor.AudioFormat(rate, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val frames = 16_000
        val mono = FloatArray(frames * 2)
        val inc = 2.0 * PI * 1000.0 / rate
        for (i in 0 until frames) {
            val s = (sin(i * inc) * 0.4).toFloat()
            mono[i * 2] = s
            mono[i * 2 + 1] = s
        }
        val out = decodeFloats(processWhole(processor, encodeToBytes(mono, C.ENCODING_PCM_FLOAT)))
        assertEquals(mono.size, out.size)
        val inRms = channelRms(mono, channel = 0, skipFrames = 4000)
        val outRms = channelRms(out, channel = 0, skipFrames = 4000)
        val errorDb = abs(20.0 * log10(outRms / inRms))
        println("BS2B center mono tonal error @ 1kHz: %.3f dB".format(errorDb))
        assertTrue("Center vocal must stay flat within 0.5 dB (got $errorDb dB)", errorDb < 0.5)

        processor.queueEndOfStream()
        assertTrue(processor.isEnded)

        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val silence = FloatArray(2048 * 2)
        val residual = decodeFloats(processWhole(processor, encodeToBytes(silence, C.ENCODING_PCM_FLOAT)))
        assertEquals(0f, residual.maxOfOrNull { abs(it) } ?: 0f, 0f)
        processor.reset()
    }

    @Test
    fun unsupportedFormatsReturnNotSetSafely() {
        val processor = Bs2bCrossfeedAudioProcessor()
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, processor.configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_FLOAT)))
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, processor.configure(AudioProcessor.AudioFormat(4_000, 2, C.ENCODING_PCM_FLOAT)))
    }

    private fun measureRightCrossfeedDb(
        sampleRate: Int,
        freqHz: Double,
    ): Double {
        val processor = Bs2bCrossfeedAudioProcessor()
        processor.updateParams(Bs2bParams.HEADPHONE_SUBTLE)
        processor.configure(AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val frames = sampleRate / 2
        val input = generateHardLeftSine(frames, sampleRate, freqHz, amp = 0.5f)
        val output = decodeFloats(processWhole(processor, encodeToBytes(input, C.ENCODING_PCM_FLOAT)))
        processor.reset()

        val lRms = channelRms(input, channel = 0, skipFrames = sampleRate / 4)
        val rRms = channelRms(output, channel = 1, skipFrames = sampleRate / 4)
        return 20.0 * log10(rRms / lRms.coerceAtLeast(1e-12))
    }

    private fun estimateMemoryBytes(sampleRate: Int): Long {
        val processor = Bs2bCrossfeedAudioProcessor()
        processor.updateParams(Bs2bParams.HEADPHONE_SUBTLE)
        processor.configure(AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        processWhole(processor, encodeToBytes(FloatArray(64 * 2), C.ENCODING_PCM_FLOAT))
        return processor.currentEstimatedMemoryBytes().also { processor.reset() }
    }

    private fun channelRms(
        stereo: FloatArray,
        channel: Int,
        skipFrames: Int,
    ): Double {
        var sumSq = 0.0
        var count = 0
        var frame = skipFrames
        while (frame * 2 + channel < stereo.size) {
            val s = stereo[frame * 2 + channel].toDouble()
            sumSq += s * s
            count++
            frame++
        }
        return sqrt(sumSq / count.coerceAtLeast(1))
    }

    private fun generateHardLeftSine(
        frameCount: Int,
        sampleRate: Int,
        freqHz: Double,
        amp: Float,
    ): FloatArray {
        val out = FloatArray(frameCount * 2)
        val inc = 2.0 * PI * freqHz / sampleRate
        for (i in 0 until frameCount) {
            out[i * 2] = (sin(i * inc) * amp).toFloat()
            out[i * 2 + 1] = 0f
        }
        return out
    }

    private fun processWhole(
        processor: Bs2bCrossfeedAudioProcessor,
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
