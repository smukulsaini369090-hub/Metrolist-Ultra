/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import com.metrolist.shared.audio.ConcertHallParams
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

class ConcertHallAudioProcessorTest {
    private val flagshipParams =
        ConcertHallParams(
            enabled = true,
            wetMix = 0.16f,
            bassCrossoverHz = 180f,
            preDelayMs = 22f,
            rt60Seconds = 1.4f,
            dampingHz = 6500f,
            earlyMix = 0.45f,
            midSideWidth = 1.1f,
        )

    @Test
    fun bypassedProcessorIsBitExactForFloatAndPcm16() {
        for (encoding in listOf(C.ENCODING_PCM_FLOAT, C.ENCODING_PCM_16BIT)) {
            val processor = ConcertHallAudioProcessor(requestedFdnChannels = 8)
            processor.updateParams(ConcertHallParams.DISABLED)
            val format = AudioProcessor.AudioFormat(48_000, 2, encoding)
            assertEquals(format, processor.configure(format))
            processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

            val samples = generateSineStereo(frameCount = 2048, sampleRate = 48_000, freqHz = 440.0, amp = 0.6f)
            val inputBytes = encodeToBytes(samples, encoding)
            val outBytes = processWhole(processor, inputBytes)

            assertArrayEquals("Encoding=$encoding bypass must be bit-identical", inputBytes, outBytes)
            assertEquals("Lazy allocation must keep bypassed memory at 0 bytes", 0L, processor.currentEstimatedMemoryBytes())
            processor.reset()
        }
    }

    @Test
    fun stabilityAndPeakCeilingHoldAcrossRatesEncodingsAndFdnModes() {
        val rates = listOf(44_100, 48_000, 96_000)
        val fdnModes = listOf(4, 8)
        val encodings = listOf(C.ENCODING_PCM_FLOAT, C.ENCODING_PCM_16BIT)

        for (rate in rates) {
            for (fdn in fdnModes) {
                for (encoding in encodings) {
                    val processor = ConcertHallAudioProcessor(requestedFdnChannels = fdn)
                    processor.updateParams(flagshipParams.copy(wetMix = 0.25f))
                    val format = AudioProcessor.AudioFormat(rate, 2, encoding)
                    assertEquals(format, processor.configure(format))
                    processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

                    val frames = rate / 5 // 200 ms per test signal
                    val impulse = FloatArray(frames * 2).apply { this[0] = 1f; this[1] = 1f }
                    val sweep = generateLinearSweepStereo(frames, rate, startHz = 30.0, endHz = 18_000.0, amp = 0.98f)
                    val noise = generateWhiteNoiseStereo(frames, seed = 42, amp = 1.0f)

                    for (signal in listOf(impulse, sweep, noise)) {
                        val out = decodeFromBytes(processWhole(processor, encodeToBytes(signal, encoding)), encoding)
                        assertEquals("Frame count mismatch", signal.size, out.size)
                        for (sample in out) {
                            assertTrue("Non-finite sample at rate=$rate fdn=$fdn enc=$encoding", sample.isFinite())
                            val limit = if (encoding == C.ENCODING_PCM_FLOAT) 0.97f else 1.0f
                            assertTrue(
                                "Peak exceeded ceiling ($sample > $limit) at rate=$rate fdn=$fdn enc=$encoding",
                                abs(sample) <= limit,
                            )
                        }
                    }
                    assertTrue("Buffers should be allocated when enabled", processor.currentEstimatedMemoryBytes() > 0L)
                    processor.reset()
                }
            }
        }
    }

    @Test
    fun bassCrossoverAttenuates60HzWetTailByAtLeast14dBRelativeTo1kHz() {
        val sampleRate = 48_000
        val tailAttenuation8ch = measureWetTailAttenuationDb(fdnChannels = 8, sampleRate = sampleRate)
        val tailAttenuation4ch = measureWetTailAttenuationDb(fdnChannels = 4, sampleRate = sampleRate)

        println(
            "ConcertHall dry-bass attenuation (60 Hz vs 1 kHz, 180 Hz HPF): " +
                "8ch=%.2f dB, 4ch=%.2f dB".format(tailAttenuation8ch, tailAttenuation4ch),
        )
        assertTrue("8ch 60 Hz wet tail must attenuate >= 14 dB (got $tailAttenuation8ch dB)", tailAttenuation8ch >= 14.0)
        assertTrue("4ch 60 Hz wet tail must attenuate >= 14 dB (got $tailAttenuation4ch dB)", tailAttenuation4ch >= 14.0)

        val mem8 = estimateMemoryBytes(fdnChannels = 8, sampleRate = 48_000)
        val mem4 = estimateMemoryBytes(fdnChannels = 4, sampleRate = 48_000)
        val mem8At192 = estimateMemoryBytes(fdnChannels = 8, sampleRate = 192_000)
        println(
            "ConcertHall memory footprint: 48kHz 8ch=${mem8 / 1024} KB, " +
                "48kHz 4ch=${mem4 / 1024} KB, 192kHz 8ch=${mem8At192 / 1024} KB",
        )
    }

    @Test
    fun frameCountIsStrictlyInvariantAcrossQueueEndOfStream() {
        val processor = ConcertHallAudioProcessor(requestedFdnChannels = 8)
        processor.updateParams(flagshipParams)
        val format = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)
        processor.configure(format)
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val totalFrames = 12_345
        val chunkFrames = 1_024
        var producedBytes = 0
        var offset = 0
        while (offset < totalFrames) {
            val count = minOf(chunkFrames, totalFrames - offset)
            val chunk = generateSineStereo(count, 48_000, 1000.0, 0.5f)
            val input = ByteBuffer.wrap(encodeToBytes(chunk, C.ENCODING_PCM_FLOAT)).order(ByteOrder.nativeOrder())
            processor.queueInput(input)
            producedBytes += drainOutput(processor).size
            offset += count
        }
        processor.queueEndOfStream()
        producedBytes += drainOutput(processor).size
        assertTrue(processor.isEnded)
        assertEquals(totalFrames * 8, producedBytes)
        processor.reset()
    }

    @Test
    fun onFlushClearsAllDelayLinesWithZeroResidualTailBleed() {
        val processor = ConcertHallAudioProcessor(requestedFdnChannels = 8)
        processor.updateParams(flagshipParams)
        val format = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)
        processor.configure(format)
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val loudTone = generateSineStereo(frameCount = 24_000, sampleRate = 48_000, freqHz = 1000.0, amp = 0.8f)
        processWhole(processor, encodeToBytes(loudTone, C.ENCODING_PCM_FLOAT))

        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val silence = FloatArray(16_000 * 2)
        val afterFlush = decodeFromBytes(processWhole(processor, encodeToBytes(silence, C.ENCODING_PCM_FLOAT)), C.ENCODING_PCM_FLOAT)
        val maxResidual = afterFlush.maxOfOrNull { abs(it) } ?: 0f
        assertEquals("Flush must leave zero residual reverb tail bleed", 0f, maxResidual, 0f)
        processor.reset()
    }

    @Test
    fun enableAndDisableTransitionsAreClickFree() {
        val sampleRate = 48_000
        val processor = ConcertHallAudioProcessor(requestedFdnChannels = 8)
        val format = AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT)
        processor.configure(format)
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val blockFrames = 256
        val outputSamples = ArrayList<Float>(sampleRate * 2)
        var phase = 0.0
        val phaseInc = 2.0 * PI * 440.0 / sampleRate

        // 0..100ms off, 100..250ms on, 250..400ms off
        val totalBlocks = (sampleRate * 0.4f).toInt() / blockFrames
        for (b in 0 until totalBlocks) {
            when (b) {
                0 -> processor.updateParams(ConcertHallParams.DISABLED)
                18 -> processor.updateParams(flagshipParams)
                47 -> processor.updateParams(ConcertHallParams.DISABLED)
            }
            val block = FloatArray(blockFrames * 2)
            for (f in 0 until blockFrames) {
                val s = (sin(phase) * 0.5).toFloat()
                block[f * 2] = s
                block[f * 2 + 1] = s
                phase += phaseInc
            }
            val out = decodeFromBytes(processWhole(processor, encodeToBytes(block, C.ENCODING_PCM_FLOAT)), C.ENCODING_PCM_FLOAT)
            for (v in out) outputSamples += v
        }

        var maxDeltaL = 0f
        var maxDeltaR = 0f
        val frames = outputSamples.size / 2
        for (i in 1 until frames) {
            val dL = abs(outputSamples[i * 2] - outputSamples[(i - 1) * 2])
            val dR = abs(outputSamples[i * 2 + 1] - outputSamples[(i - 1) * 2 + 1])
            if (dL > maxDeltaL) maxDeltaL = dL
            if (dR > maxDeltaR) maxDeltaR = dR
        }
        println("ConcertHall max transition sample-to-sample delta: L=$maxDeltaL, R=$maxDeltaR")
        assertTrue("Detected click/discontinuity on L ($maxDeltaL)", maxDeltaL < 0.15f)
        assertTrue("Detected click/discontinuity on R ($maxDeltaR)", maxDeltaR < 0.15f)
        processor.reset()
    }

    @Test
    fun wetToDryRatioIsClearlyAudibleAcrossRoutesAndFdnModes() {
        val sampleRate = 48_000
        val autoSpeaker =
            ConcertHallParams(
                enabled = true,
                wetMix = 0.06f,
                bassCrossoverHz = 200f,
                preDelayMs = 18f,
                rt60Seconds = 0.6f,
                dampingHz = 6200f,
                earlyMix = 0.70f,
            )
        val flagshipHall =
            flagshipParams.copy(
                wetMix = 0.16f,
                bassCrossoverHz = 165f,
                rt60Seconds = 1.4f,
                earlyMix = 0.45f,
                midSideWidth = 1.12f,
            )

        for (fdn in listOf(8, 4)) {
            val autoSpkrDb = measureWetOverDryDb(fdn, sampleRate, autoSpeaker)
            val flagshipDb = measureWetOverDryDb(fdn, sampleRate, flagshipHall)
            println(
                "ConcertHall audible wet/dry (${fdn}ch): " +
                    "Auto SPEAKER=%.2f dB, Flagship Hall=%.2f dB".format(autoSpkrDb, flagshipDb),
            )
            assertTrue("Auto SPEAKER ${fdn}ch wet/dry must be audible in [-26, -19] dB (got $autoSpkrDb dB)", autoSpkrDb in -26.0..-19.0)
            assertTrue("Flagship Hall ${fdn}ch wet/dry must be lush in [-17, -11] dB (got $flagshipDb dB)", flagshipDb in -17.0..-11.0)
        }
    }

    @Test
    fun unsupportedFormatsReturnNotSetSafely() {
        val processor = ConcertHallAudioProcessor(requestedFdnChannels = 8)
        assertEquals(
            AudioProcessor.AudioFormat.NOT_SET,
            processor.configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_FLOAT)),
        )
        assertEquals(
            AudioProcessor.AudioFormat.NOT_SET,
            processor.configure(AudioProcessor.AudioFormat(4_000, 2, C.ENCODING_PCM_FLOAT)),
        )
        assertEquals(
            AudioProcessor.AudioFormat.NOT_SET,
            processor.configure(AudioProcessor.AudioFormat(384_000, 2, C.ENCODING_PCM_FLOAT)),
        )
        assertEquals(
            AudioProcessor.AudioFormat.NOT_SET,
            processor.configure(AudioProcessor.AudioFormat(48_000, 6, C.ENCODING_PCM_FLOAT)),
        )
    }

    private fun measureWetOverDryDb(
        fdnChannels: Int,
        sampleRate: Int,
        params: ConcertHallParams,
    ): Double {
        val processor = ConcertHallAudioProcessor(requestedFdnChannels = fdnChannels)
        processor.updateParams(params)
        processor.configure(AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val rng = Random(123)
        val frames = (sampleRate * 0.8).toInt()
        val dry = FloatArray(frames * 2)
        var filtered = 0f
        for (i in 0 until frames) {
            val white = (rng.nextFloat() * 2f - 1f) * 0.35f
            filtered = 0.7f * filtered + 0.3f * white
            dry[i * 2] = filtered
            dry[i * 2 + 1] = filtered
        }
        val processed = decodeFromBytes(processWhole(processor, encodeToBytes(dry, C.ENCODING_PCM_FLOAT)), C.ENCODING_PCM_FLOAT)
        assertTrue("processedFrames must be > 0", processor.processedFrames == frames.toLong())
        assertEquals("bypassedFrames must stay 0 when enabled", 0L, processor.bypassedFrames)
        processor.reset()

        val skipSamples = (sampleRate / 4) * 2
        var drySq = 0.0
        var wetSq = 0.0
        for (i in skipSamples until dry.size) {
            val d = dry[i].toDouble()
            val w = processed[i].toDouble() - d
            drySq += d * d
            wetSq += w * w
        }
        val count = (dry.size - skipSamples).coerceAtLeast(1)
        val dryRms = sqrt(drySq / count)
        val wetRms = sqrt(wetSq / count)
        return 20.0 * log10(wetRms / dryRms.coerceAtLeast(1e-12))
    }

    private fun measureWetTailAttenuationDb(
        fdnChannels: Int,
        sampleRate: Int,
    ): Double {
        val rmsLow = measureTailRms(fdnChannels, sampleRate, freqHz = 60.0)
        val rmsMid = measureTailRms(fdnChannels, sampleRate, freqHz = 1000.0)
        assertTrue("1 kHz wet tail should be audible (got $rmsMid)", rmsMid > 1e-4)
        return 20.0 * log10(rmsMid / rmsLow.coerceAtLeast(1e-12))
    }

    private fun measureTailRms(
        fdnChannels: Int,
        sampleRate: Int,
        freqHz: Double,
    ): Double {
        val processor = ConcertHallAudioProcessor(requestedFdnChannels = fdnChannels)
        processor.updateParams(flagshipParams.copy(wetMix = 0.20f, bassCrossoverHz = 180f))
        processor.configure(AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val tone = generateSineStereo(frameCount = sampleRate / 2, sampleRate = sampleRate, freqHz = freqHz, amp = 0.5f)
        processWhole(processor, encodeToBytes(tone, C.ENCODING_PCM_FLOAT))

        val silence = FloatArray((sampleRate * 0.3).toInt() * 2)
        val tail = decodeFromBytes(processWhole(processor, encodeToBytes(silence, C.ENCODING_PCM_FLOAT)), C.ENCODING_PCM_FLOAT)
        processor.reset()

        var sumSq = 0.0
        for (s in tail) sumSq += s.toDouble() * s.toDouble()
        return sqrt(sumSq / tail.size.coerceAtLeast(1))
    }

    private fun estimateMemoryBytes(
        fdnChannels: Int,
        sampleRate: Int,
    ): Long {
        val processor = ConcertHallAudioProcessor(requestedFdnChannels = fdnChannels)
        processor.updateParams(flagshipParams)
        processor.configure(AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val tiny = FloatArray(128 * 2)
        processWhole(processor, encodeToBytes(tiny, C.ENCODING_PCM_FLOAT))
        return processor.currentEstimatedMemoryBytes().also { processor.reset() }
    }

    private fun processWhole(
        processor: ConcertHallAudioProcessor,
        bytes: ByteArray,
    ): ByteArray {
        val outChunks = ArrayList<ByteArray>()
        val chunkSize = 4096
        var offset = 0
        while (offset < bytes.size) {
            val len = minOf(chunkSize, bytes.size - offset)
            val input = ByteBuffer.allocateDirect(len).order(ByteOrder.nativeOrder())
            input.put(bytes, offset, len)
            input.flip()
            processor.queueInput(input)
            val chunk = drainOutput(processor)
            if (chunk.isNotEmpty()) outChunks += chunk
            offset += len
        }
        val total = outChunks.sumOf { it.size }
        val result = ByteArray(total)
        var pos = 0
        for (chunk in outChunks) {
            System.arraycopy(chunk, 0, result, pos, chunk.size)
            pos += chunk.size
        }
        return result
    }

    private fun drainOutput(processor: AudioProcessor): ByteArray {
        val buffer = processor.output
        val remaining = buffer.remaining()
        if (remaining == 0) return ByteArray(0)
        val out = ByteArray(remaining)
        buffer.get(out)
        return out
    }

    private fun encodeToBytes(
        samples: FloatArray,
        encoding: Int,
    ): ByteArray {
        val bytesPerSample = if (encoding == C.ENCODING_PCM_FLOAT) 4 else 2
        val bb = ByteBuffer.allocate(samples.size * bytesPerSample).order(ByteOrder.nativeOrder())
        for (s in samples) {
            if (encoding == C.ENCODING_PCM_FLOAT) {
                bb.putFloat(s)
            } else {
                bb.putShort((s.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
            }
        }
        return bb.array()
    }

    private fun decodeFromBytes(
        bytes: ByteArray,
        encoding: Int,
    ): FloatArray {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder())
        return if (encoding == C.ENCODING_PCM_FLOAT) {
            FloatArray(bytes.size / 4) { bb.float }
        } else {
            FloatArray(bytes.size / 2) { bb.short / 32768f }
        }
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
            val t = i / denom
            val freq = startHz + (endHz - startHz) * t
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
