/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import com.metrolist.shared.audio.CrystalClarityParams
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
import kotlin.random.Random

class CrystalClarityAudioProcessorTest {
    private val carParams =
        CrystalClarityParams(
            enabled = true,
            subSonicCutHz = 40f,
            mudCutHz = 210f,
            mudCutDb = -3.0f,
            mudCutQ = 1.1f,
            midPresenceHz = 3200f,
            midPresenceDb = 3.6f,
            midPresenceQ = 0.95f,
            sidePresenceDb = 1.0f,
            airShelfHz = 10500f,
            airShelfDb = 2.4f,
            deEsserMaxCutDb = 3.5f,
            makeupDriveDb = 3.0f,
            ceilingLinear = 0.966f,
        )

    @Test
    fun bypassedProcessorIsBitExactForFloatAndPcm16() {
        for (encoding in listOf(C.ENCODING_PCM_FLOAT, C.ENCODING_PCM_16BIT)) {
            val processor = CrystalClarityAudioProcessor()
            processor.updateParams(CrystalClarityParams.DISABLED)
            val format = AudioProcessor.AudioFormat(48_000, 2, encoding)
            assertEquals(format, processor.configure(format))
            processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

            val samples = generateSineStereo(frameCount = 2048, sampleRate = 48_000, freqHz = 440.0, amp = 0.6f)
            val inputBytes = encodeToBytes(samples, encoding)
            val outBytes = processWhole(processor, inputBytes)

            assertArrayEquals("Encoding=$encoding bypass must be bit-identical", inputBytes, outBytes)
            assertEquals("Lazy init must keep bypassed memory at 0 bytes", 0L, processor.currentEstimatedMemoryBytes())
            assertEquals(2048L, processor.bypassedFrames)
            assertEquals(0L, processor.processedFrames)
            processor.reset()
        }
    }

    @Test
    fun stabilityAndPeakCeilingHoldAcrossRatesAndEncodings() {
        val rates = listOf(44_100, 48_000, 96_000)
        val encodings = listOf(C.ENCODING_PCM_FLOAT, C.ENCODING_PCM_16BIT)

        for (rate in rates) {
            for (encoding in encodings) {
                val processor = CrystalClarityAudioProcessor()
                processor.updateParams(carParams.copy(makeupDriveDb = 4.5f, midPresenceDb = 5.0f))
                val format = AudioProcessor.AudioFormat(rate, 2, encoding)
                assertEquals(format, processor.configure(format))
                processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

                val frames = rate / 5
                val impulse = FloatArray(frames * 2).apply { this[0] = 1f; this[1] = 1f }
                val sweep = generateLinearSweepStereo(frames, rate, startHz = 20.0, endHz = 18_000.0, amp = 1.0f)
                val noise = generateWhiteNoiseStereo(frames, seed = 99, amp = 1.0f)

                for (signal in listOf(impulse, sweep, noise)) {
                    val out = decodeFromBytes(processWhole(processor, encodeToBytes(signal, encoding)), encoding)
                    assertEquals(signal.size, out.size)
                    for (sample in out) {
                        assertTrue("Non-finite sample at rate=$rate enc=$encoding", sample.isFinite())
                        val limit = if (encoding == C.ENCODING_PCM_FLOAT) 0.97f else 1.0f
                        assertTrue("Peak exceeded ceiling ($sample > $limit) at rate=$rate enc=$encoding", abs(sample) <= limit)
                    }
                }
                assertTrue(processor.currentEstimatedMemoryBytes() > 0L)
                processor.reset()
            }
        }
    }

    @Test
    fun acousticProofConfirmsVocalLiftSubSonicCutAndDeEsserAction() {
        val rate = 48_000
        val eqOnly = carParams.copy(makeupDriveDb = 0f, deEsserMaxCutDb = 0f, adaptiveDynamicsEnabled = false)

        val rmsMud = measureSteadyRms(rate, freqHz = 210.0, amp = 0.2f, params = eqOnly)
        val rmsVocal = measureSteadyRms(rate, freqHz = 3200.0, amp = 0.2f, params = eqOnly)
        val vocalVsMudDb = 20.0 * log10(rmsVocal / rmsMud.coerceAtLeast(1e-12))

        val rmsSub = measureSteadyRms(rate, freqHz = 25.0, amp = 0.2f, params = eqOnly)
        val rmsKick = measureSteadyRms(rate, freqHz = 80.0, amp = 0.2f, params = eqOnly)
        val subCutRelativeToKickDb = 20.0 * log10(rmsKick / rmsSub.coerceAtLeast(1e-12))

        val flatHigh = carParams.copy(makeupDriveDb = 0f, midPresenceDb = 0f, sidePresenceDb = 0f, airShelfDb = 0f, mudCutDb = 0f, adaptiveDynamicsEnabled = false)
        val rmsNoDeEss = measureSteadyRms(rate, freqHz = 6800.0, amp = 0.5f, params = flatHigh.copy(deEsserMaxCutDb = 0f))
        val rmsWithDeEss = measureSteadyRms(rate, freqHz = 6800.0, amp = 0.5f, params = flatHigh.copy(deEsserMaxCutDb = 3.5f))
        val deEsserCutDb = 20.0 * log10(rmsNoDeEss / rmsWithDeEss.coerceAtLeast(1e-12))

        println(
            "CrystalClarity metrics: 3.2kHz vocal vs 210Hz mud=+%.2f dB, 25Hz sub cut vs 80Hz=-%.2f dB, 6.8kHz de-esser=-%.2f dB"
                .format(vocalVsMudDb, subCutRelativeToKickDb, deEsserCutDb),
        )
        println(
            "CrystalClarity memory footprint: 48kHz=${estimateMemoryBytes(rate)} B",
        )

        assertTrue("Expected vocal lift over mud >= 5.0 dB (got $vocalVsMudDb dB)", vocalVsMudDb >= 5.0)
        assertTrue("Expected 25Hz sub-sonic attenuation vs 80Hz >= 7.0 dB (got $subCutRelativeToKickDb dB)", subCutRelativeToKickDb >= 7.0)
        assertTrue("Expected 6.8kHz de-esser cut >= 1.5 dB (got $deEsserCutDb dB)", deEsserCutDb >= 1.5)
    }

    @Test
    fun frameCountIsInvariantAndFlushClearsFilterState() {
        val processor = CrystalClarityAudioProcessor()
        processor.updateParams(carParams)
        processor.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val totalFrames = 10_000
        var producedBytes = 0
        var offset = 0
        while (offset < totalFrames) {
            val count = minOf(1_024, totalFrames - offset)
            val chunk = generateSineStereo(count, 48_000, 1000.0, 0.4f)
            val input = ByteBuffer.wrap(encodeToBytes(chunk, C.ENCODING_PCM_FLOAT)).order(ByteOrder.nativeOrder())
            processor.queueInput(input)
            producedBytes += drainOutput(processor).size
            offset += count
        }
        processor.queueEndOfStream()
        producedBytes += drainOutput(processor).size
        assertTrue(processor.isEnded)
        assertEquals(totalFrames * 8, producedBytes)
        assertEquals(totalFrames.toLong(), processor.processedFrames)

        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val silence = FloatArray(4096 * 2)
        val afterFlush = decodeFromBytes(processWhole(processor, encodeToBytes(silence, C.ENCODING_PCM_FLOAT)), C.ENCODING_PCM_FLOAT)
        assertEquals("Flush must leave zero residual filter tail", 0f, afterFlush.maxOfOrNull { abs(it) } ?: 0f, 0f)
        processor.reset()
    }

    @Test
    fun enableAndDisableTransitionsAreClickFree() {
        val rate = 48_000
        val processor = CrystalClarityAudioProcessor()
        processor.configure(AudioProcessor.AudioFormat(rate, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val blockFrames = 256
        val outputs = ArrayList<Float>(rate)
        var phase = 0.0
        val inc = 2.0 * PI * 440.0 / rate
        val totalBlocks = (rate * 0.35f).toInt() / blockFrames

        for (b in 0 until totalBlocks) {
            when (b) {
                0 -> processor.updateParams(CrystalClarityParams.DISABLED)
                16 -> processor.updateParams(carParams)
                42 -> processor.updateParams(CrystalClarityParams.DISABLED)
            }
            val block = FloatArray(blockFrames * 2)
            for (f in 0 until blockFrames) {
                val s = (sin(phase) * 0.45).toFloat()
                block[f * 2] = s
                block[f * 2 + 1] = s
                phase += inc
            }
            val out = decodeFromBytes(processWhole(processor, encodeToBytes(block, C.ENCODING_PCM_FLOAT)), C.ENCODING_PCM_FLOAT)
            for (v in out) outputs += v
        }

        var maxDeltaL = 0f
        var maxDeltaR = 0f
        for (i in 1 until outputs.size / 2) {
            maxDeltaL = maxOf(maxDeltaL, abs(outputs[i * 2] - outputs[(i - 1) * 2]))
            maxDeltaR = maxOf(maxDeltaR, abs(outputs[i * 2 + 1] - outputs[(i - 1) * 2 + 1]))
        }
        println("CrystalClarity max transition sample-to-sample delta: L=$maxDeltaL, R=$maxDeltaR")
        assertTrue("Detected click on L ($maxDeltaL)", maxDeltaL < 0.15f)
        assertTrue("Detected click on R ($maxDeltaR)", maxDeltaR < 0.15f)
        processor.reset()
    }

    @Test
    fun songAdaptiveRmsTrimsLoudAndQuietMastersWithinStrictBounds() {
        val rate = 48_000
        val frames = rate * 4 // 4 seconds (> 2.6x tau = 1.5s) so slow tracker converges cleanly

        val loudProc = CrystalClarityAudioProcessor()
        loudProc.updateParams(carParams.copy(adaptiveDynamicsEnabled = true))
        loudProc.configure(AudioProcessor.AudioFormat(rate, 2, C.ENCODING_PCM_FLOAT))
        loudProc.flush(AudioProcessor.StreamMetadata.DEFAULT)
        // Hot -6 dBFS RMS sine (amp ~ 0.71)
        val loud = generateSineStereo(frames, rate, 1000.0, 0.71f)
        processWhole(loudProc, encodeToBytes(loud, C.ENCODING_PCM_FLOAT))
        val loudTrim = loudProc.adaptiveDriveTrimDb
        loudProc.reset()

        val quietProc = CrystalClarityAudioProcessor()
        quietProc.updateParams(carParams.copy(adaptiveDynamicsEnabled = true))
        quietProc.configure(AudioProcessor.AudioFormat(rate, 2, C.ENCODING_PCM_FLOAT))
        quietProc.flush(AudioProcessor.StreamMetadata.DEFAULT)
        // Quiet -22 dBFS RMS sine (amp ~ 0.112)
        val quiet = generateSineStereo(frames, rate, 1000.0, 0.112f)
        processWhole(quietProc, encodeToBytes(quiet, C.ENCODING_PCM_FLOAT))
        val quietTrim = quietProc.adaptiveDriveTrimDb
        quietProc.reset()

        println("Song-adaptive 1.5s RMS drive trim: loud(-6dBFS)=%.2f dB, quiet(-22dBFS)=+%.2f dB".format(loudTrim, quietTrim))
        assertTrue("Loud master must trim down in [-1.5, -0.3] dB (got $loudTrim dB)", loudTrim in -1.5f..-0.3f)
        assertTrue("Quiet master must open up in [0.3, 1.5] dB (got $quietTrim dB)", quietTrim in 0.3f..1.5f)
    }

    @Test
    fun silenceFreezesAdaptationSpeakerExcursionShavesBassAndFlushResets() {
        val rate = 48_000
        val processor = CrystalClarityAudioProcessor()
        processor.updateParams(carParams.copy(adaptiveDynamicsEnabled = true, speakerExcursionGuard = true))
        processor.configure(AudioProcessor.AudioFormat(rate, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        // Sub-threshold digital silence (-65 dBFS ~ amp 0.00056) must freeze adaptation completely at 0 dB.
        val nearSilence = generateSineStereo(rate * 2, rate, 1000.0, 0.0005f)
        processWhole(processor, encodeToBytes(nearSilence, C.ENCODING_PCM_FLOAT))
        assertEquals("Silence below -55 dBFS must freeze drive trim at 0 dB", 0f, processor.adaptiveDriveTrimDb, 0f)
        assertEquals("Silence below -55 dBFS must freeze mud tilt at 0 dB", 0f, processor.adaptiveMudTiltDb, 0f)
        assertEquals("Silence below -55 dBFS must freeze excursion cut at 0 dB", 0f, processor.speakerExcursionCutDb, 0f)

        // Sustained loud 65 Hz bass triggers speaker excursion guard (<= 1.2 dB).
        val loudBass = generateSineStereo(rate * 3, rate, 65.0, 0.7f)
        processWhole(processor, encodeToBytes(loudBass, C.ENCODING_PCM_FLOAT))
        val excCut = processor.speakerExcursionCutDb
        println("Speaker 65 Hz excursion guard cut: -%.2f dB".format(excCut))
        assertTrue("Speaker excursion guard must shave sustained 65 Hz bass in (0.1, 1.2] dB (got $excCut dB)", excCut in 0.1f..1.2f)

        // Flush must reset every adaptive follower back to neutral 0 dB.
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        assertEquals(0f, processor.adaptiveDriveTrimDb, 0f)
        assertEquals(0f, processor.adaptiveMudTiltDb, 0f)
        assertEquals(0f, processor.speakerExcursionCutDb, 0f)
        processor.reset()
    }

    @Test
    fun unsupportedFormatsReturnNotSetSafely() {
        val processor = CrystalClarityAudioProcessor()
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, processor.configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_FLOAT)))
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, processor.configure(AudioProcessor.AudioFormat(4_000, 2, C.ENCODING_PCM_FLOAT)))
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, processor.configure(AudioProcessor.AudioFormat(384_000, 2, C.ENCODING_PCM_FLOAT)))
    }

    private fun measureSteadyRms(
        sampleRate: Int,
        freqHz: Double,
        amp: Float,
        params: CrystalClarityParams,
    ): Double {
        val processor = CrystalClarityAudioProcessor()
        processor.updateParams(params)
        processor.configure(AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val frames = sampleRate / 2
        val input = generateSineStereo(frames, sampleRate, freqHz, amp)
        val output = decodeFromBytes(processWhole(processor, encodeToBytes(input, C.ENCODING_PCM_FLOAT)), C.ENCODING_PCM_FLOAT)
        processor.reset()

        val skip = (sampleRate / 4) * 2
        var sumSq = 0.0
        for (i in skip until output.size) sumSq += output[i].toDouble() * output[i].toDouble()
        return sqrt(sumSq / (output.size - skip).coerceAtLeast(1))
    }

    private fun estimateMemoryBytes(sampleRate: Int): Long {
        val processor = CrystalClarityAudioProcessor()
        processor.updateParams(carParams)
        processor.configure(AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        processWhole(processor, encodeToBytes(FloatArray(128 * 2), C.ENCODING_PCM_FLOAT))
        return processor.currentEstimatedMemoryBytes().also { processor.reset() }
    }

    private fun processWhole(
        processor: CrystalClarityAudioProcessor,
        bytes: ByteArray,
    ): ByteArray {
        val chunks = ArrayList<ByteArray>()
        var offset = 0
        while (offset < bytes.size) {
            val len = minOf(4096, bytes.size - offset)
            val input = ByteBuffer.allocateDirect(len).order(ByteOrder.nativeOrder())
            input.put(bytes, offset, len)
            input.flip()
            processor.queueInput(input)
            val chunk = drainOutput(processor)
            if (chunk.isNotEmpty()) chunks += chunk
            offset += len
        }
        val out = ByteArray(chunks.sumOf { it.size })
        var pos = 0
        for (c in chunks) {
            System.arraycopy(c, 0, out, pos, c.size)
            pos += c.size
        }
        return out
    }

    private fun drainOutput(processor: AudioProcessor): ByteArray {
        val buf = processor.output
        val rem = buf.remaining()
        if (rem == 0) return ByteArray(0)
        return ByteArray(rem).also { buf.get(it) }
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

    private fun decodeFromBytes(
        bytes: ByteArray,
        encoding: Int,
    ): FloatArray {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder())
        return if (encoding == C.ENCODING_PCM_FLOAT) FloatArray(bytes.size / 4) { bb.float } else FloatArray(bytes.size / 2) { bb.short / 32768f }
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

    private fun generateLinearSweepStereo(
        frameCount: Int,
        sampleRate: Int,
        startHz: Double,
        endHz: Double,
        amp: Float,
    ): FloatArray {
        val out = FloatArray(frameCount * 2)
        var phase = 0.0
        val denom = frameCount.coerceAtLeast(1).toDouble()
        for (i in 0 until frameCount) {
            val freq = startHz + (endHz - startHz) * (i / denom)
            phase += 2.0 * PI * freq / sampleRate
            val s = (sin(phase) * amp).toFloat()
            out[i * 2] = s
            out[i * 2 + 1] = s
        }
        return out
    }

    private fun generateWhiteNoiseStereo(
        frameCount: Int,
        seed: Int,
        amp: Float,
    ): FloatArray {
        val rng = Random(seed)
        return FloatArray(frameCount * 2) { (rng.nextFloat() * 2f - 1f) * amp }
    }
}
