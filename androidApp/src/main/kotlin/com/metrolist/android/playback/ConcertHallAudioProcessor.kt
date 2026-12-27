/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.metrolist.shared.audio.ConcertHallParams
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

private const val MIN_SAMPLE_RATE = 8_000
private const val MAX_SAMPLE_RATE = 192_000
private const val BYPASS_EPSILON = 1e-6f
private const val DENORMAL_THRESHOLD = 1e-18f
private const val RAMP_DURATION_SECONDS = 0.025f
private const val COEFF_SMOOTH_TAU_SECONDS = 0.015f
private const val MAX_PRE_DELAY_SECONDS = 0.045f
private const val MAX_EARLY_SECONDS = 0.048f
private const val SOFT_CLIP_KNEE = 0.8912509f // -1.0 dBFS
private const val SOFT_CLIP_CEILING = 0.9660509f // -0.3 dBFS
private const val SOFT_CLIP_HEADROOM = SOFT_CLIP_CEILING - SOFT_CLIP_KNEE
private const val VOCAL_CENTER_SEND_SCALE = 0.82f
private const val EARLY_OUTPUT_SCALE = 1.25f
private const val FDN_EARLY_FEED_SCALE = 0.20f
private const val FDN_INJECTION_SCALE = 0.45f
private const val WET_BUS_MAKEUP_GAIN = 3.6f
private const val PCM16_INV = 1f / 32768f
private const val PCM16_SCALE = 32767f
private const val INV_SQRT_2 = 0.7071067811865476

private val EARLY_TAPS_LEFT_MS = floatArrayOf(12.7f, 17.9f, 23.3f, 29.3f, 34.7f, 40.9f)
private val EARLY_TAPS_RIGHT_MS = floatArrayOf(14.9f, 21.1f, 26.9f, 31.7f, 37.3f, 41.9f)
private val EARLY_TAP_GAINS = floatArrayOf(0.34f, 0.27f, 0.22f, 0.17f, 0.13f, 0.10f)

private val FDN_DELAYS_8CH_MS = doubleArrayOf(29.7, 37.1, 41.3, 46.7, 53.3, 61.1, 67.9, 73.7)
private val FDN_DELAYS_4CH_MS = doubleArrayOf(31.3, 43.1, 56.9, 69.1)

/**
 * In-house studio-grade 32-bit float Concert Hall DSP (`BaseAudioProcessor`).
 *
 * Acoustic topology:
 *  1. Wet-path 4th-order Linkwitz-Riley (`-24 dB/oct`) high-pass crossover (dry sub-bass & kicks stay 100% locked).
 *  2. Center-vocal protection + fractional linear-interpolated stereo pre-delay.
 *  3. 6 prime-ratio decorrelated stereo early reflections (`12–42 ms`).
 *  4. Adaptive unitary Hadamard FDN late reverb (`8-ch` on 64-bit, `4-ch` on 32-bit) with
 *     one-pole air damping low-pass filters inside each feedback line.
 *  5. De-zippered per-sample ramping (`~25 ms`) + bit-identical hard bypass when off.
 *  6. `-0.3 dBFS` true-peak soft-clip safety limiter on summed dry+wet output.
 *
 * Zero heap allocations occur inside [queueInput] once DSP buffers are lazily initialized.
 */
@OptIn(UnstableApi::class)
internal class ConcertHallAudioProcessor(
    requestedFdnChannels: Int = if (is64BitRuntime()) 8 else 4,
) : BaseAudioProcessor() {
    val fdnChannels: Int = if (requestedFdnChannels >= 8) 8 else 4

    @Volatile
    private var targetParams: ConcertHallParams = ConcertHallParams.DISABLED

    @Volatile
    var processedFrames: Long = 0L
        private set

    @Volatile
    var bypassedFrames: Long = 0L
        private set

    private var sampleRate = 0
    private var isFloatEncoding = false
    private var buffersAllocated = false

    // Parameter smoothers (updated per sample on audio thread; zero locks).
    private var wetRampStepPerSample = 0f
    private var coeffSmoothAlpha = 0f
    private var smoothedWetMix = 0f
    private var smoothedEarlyMix = 0.45f
    private var smoothedMidSideWidth = 1.08f
    private var smoothedPreDelaySamples = 0f
    private var smoothedDampingAlpha = 0f
    private var lastAppliedParams: ConcertHallParams? = null

    // Wet-path 4th-order Linkwitz-Riley (LR4, -24 dB/oct) HPF: two cascaded 2nd-order Butterworth stages.
    private var hpfB0 = 1f
    private var hpfB1 = 0f
    private var hpfB2 = 0f
    private var hpfA1 = 0f
    private var hpfA2 = 0f
    private var hpfZ1L = 0f
    private var hpfZ2L = 0f
    private var hpfZ1R = 0f
    private var hpfZ2R = 0f
    private var hpf2Z1L = 0f
    private var hpf2Z2L = 0f
    private var hpf2Z1R = 0f
    private var hpf2Z2R = 0f

    // Pre-delay stereo circular buffers.
    private var preDelayL = FloatArray(0)
    private var preDelayR = FloatArray(0)
    private var preDelayWriteIdx = 0

    // Early reflection stereo circular buffers and precomputed sample tap offsets.
    private var earlyBufL = FloatArray(0)
    private var earlyBufR = FloatArray(0)
    private var earlyWriteIdx = 0
    private val earlyTapSamplesL = IntArray(EARLY_TAPS_LEFT_MS.size)
    private val earlyTapSamplesR = IntArray(EARLY_TAPS_RIGHT_MS.size)

    // Hadamard FDN delay lines and states (all primitive arrays, zero allocations per block).
    private var fdnLines = Array(fdnChannels) { FloatArray(0) }
    private val fdnWriteIndices = IntArray(fdnChannels)
    private val fdnDecayGains = FloatArray(fdnChannels)
    private val fdnTargetDecayGains = FloatArray(fdnChannels)
    private val fdnLpStates = FloatArray(fdnChannels)
    private val fdnTempOut = FloatArray(fdnChannels)
    private val fdnTempMix = FloatArray(fdnChannels)
    private val fdnDelaySeconds = FloatArray(fdnChannels)

    private var targetPreDelaySamples = 0f
    private var targetDampingAlpha = 0f

    private var hadamardScale = if (fdnChannels == 8) (1.0 / sqrt(8.0)).toFloat() else 0.5f
    private var fdnOutputScale = if (fdnChannels == 8) (1.0 / sqrt(4.0)).toFloat() else (1.0 / sqrt(2.0)).toFloat()
    private var ditherState = 0x6D2B79F5

    fun updateParams(params: ConcertHallParams) {
        targetParams = params.sanitized()
    }

    fun diagnosticDetails(): Map<String, String> {
        val params = targetParams
        return mapOf(
            "hallEnabled" to params.enabled.toString(),
            "hallWetMix" to params.wetMix.toString(),
            "hallFdnCh" to fdnChannels.toString(),
            "hallProcessedFrames" to processedFrames.toString(),
            "hallBypassedFrames" to bypassedFrames.toString(),
        )
    }

    fun currentEstimatedMemoryBytes(): Long {
        if (!buffersAllocated) return 0L
        val preFloats = preDelayL.size.toLong() + preDelayR.size.toLong()
        val earlyFloats = earlyBufL.size.toLong() + earlyBufR.size.toLong()
        var fdnFloats = 0L
        for (i in 0 until fdnChannels) {
            fdnFloats += fdnLines[i].size.toLong()
        }
        return (preFloats + earlyFloats + fdnFloats) * 4L
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val validChannels = inputAudioFormat.channelCount == 2
        val validRate = inputAudioFormat.sampleRate in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE
        val validEncoding =
            inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT ||
                inputAudioFormat.encoding == C.ENCODING_PCM_16BIT
        if (!validChannels || !validRate || !validEncoding) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        val newRate = inputAudioFormat.sampleRate
        val rateChanged = newRate != sampleRate
        sampleRate = newRate
        isFloatEncoding = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        wetRampStepPerSample = ConcertHallParams.MAX_WET_MIX / (RAMP_DURATION_SECONDS * sampleRate).coerceAtLeast(1f)
        coeffSmoothAlpha = (1.0 - exp(-1.0 / (COEFF_SMOOTH_TAU_SECONDS * sampleRate))).toFloat()
        if (rateChanged) {
            // Release stale-rate buffers so they re-allocate lazily at the new sample rate when enabled.
            buffersAllocated = false
            clearBufferReferences()
            lastAppliedParams = null
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remainingBytes = inputBuffer.remaining()
        if (remainingBytes == 0) return

        val target = targetParams
        val targetWet = if (target.enabled) target.wetMix else 0f

        val frameBytes = if (isFloatEncoding) 8 else 4
        // Bit-exact hard bypass when disabled and smoothed wet gain has settled to zero.
        if (targetWet <= BYPASS_EPSILON && smoothedWetMix <= BYPASS_EPSILON) {
            smoothedWetMix = 0f
            bypassedFrames += remainingBytes / frameBytes
            val output = replaceOutputBuffer(remainingBytes)
            output.order(inputBuffer.order())
            output.put(inputBuffer)
            output.flip()
            return
        }

        if (!buffersAllocated) {
            allocateBuffers(sampleRate)
            syncTargets(target, snapImmediately = true)
            // Start wet gain at zero so enabling mid-track always ramps up clicklessly.
            smoothedWetMix = 0f
        } else if (lastAppliedParams != target) {
            syncTargets(target, snapImmediately = false)
        }

        val frameCount = remainingBytes / frameBytes
        if (frameCount <= 0) return
        processedFrames += frameCount
        val processBytes = frameCount * frameBytes

        val output = replaceOutputBuffer(processBytes)
        output.order(inputBuffer.order())

        for (frame in 0 until frameCount) {
            val dryL: Float
            val dryR: Float
            if (isFloatEncoding) {
                dryL = sanitizeFinite(inputBuffer.float)
                dryR = sanitizeFinite(inputBuffer.float)
            } else {
                dryL = inputBuffer.short * PCM16_INV
                dryR = inputBuffer.short * PCM16_INV
            }

            // Smooth parameters per sample to eliminate zipper noise & clicks on switches.
            smoothedWetMix = rampLinear(smoothedWetMix, targetWet, wetRampStepPerSample)
            smoothedEarlyMix += (target.earlyMix - smoothedEarlyMix) * coeffSmoothAlpha
            smoothedMidSideWidth += (target.midSideWidth - smoothedMidSideWidth) * coeffSmoothAlpha
            smoothedPreDelaySamples += (targetPreDelaySamples - smoothedPreDelaySamples) * coeffSmoothAlpha
            smoothedDampingAlpha += (targetDampingAlpha - smoothedDampingAlpha) * coeffSmoothAlpha
            for (i in 0 until fdnChannels) {
                fdnDecayGains[i] += (fdnTargetDecayGains[i] - fdnDecayGains[i]) * coeffSmoothAlpha
            }

            val wetSendL: Float
            val wetSendR: Float
            // 1. Wet-path 4th-order Linkwitz-Riley (-24 dB/oct) high-pass crossover (dry bass stays untouched).
            val hpf1L = hpfB0 * dryL + hpfZ1L
            hpfZ1L = flushDenormal(hpfB1 * dryL - hpfA1 * hpf1L + hpfZ2L)
            hpfZ2L = flushDenormal(hpfB2 * dryL - hpfA2 * hpf1L)
            val hpfL = hpfB0 * hpf1L + hpf2Z1L
            hpf2Z1L = flushDenormal(hpfB1 * hpf1L - hpfA1 * hpfL + hpf2Z2L)
            hpf2Z2L = flushDenormal(hpfB2 * hpf1L - hpfA2 * hpfL)

            val hpf1R = hpfB0 * dryR + hpfZ1R
            hpfZ1R = flushDenormal(hpfB1 * dryR - hpfA1 * hpf1R + hpfZ2R)
            hpfZ2R = flushDenormal(hpfB2 * dryR - hpfA2 * hpf1R)
            val hpfR = hpfB0 * hpf1R + hpf2Z1R
            hpf2Z1R = flushDenormal(hpfB1 * hpf1R - hpfA1 * hpfR + hpf2Z2R)
            hpf2Z2R = flushDenormal(hpfB2 * hpf1R - hpfA2 * hpfR)

            // 2. Center vocal anchor + subtle mid/side spread on reverb send only.
            val mid = 0.5f * (hpfL + hpfR) * VOCAL_CENTER_SEND_SCALE
            val side = 0.5f * (hpfL - hpfR) * smoothedMidSideWidth
            val sendL = mid + side
            val sendR = mid - side

            // 3. Fractional linear-interpolated pre-delay.
            val preLen = preDelayL.size
            preDelayL[preDelayWriteIdx] = sendL
            preDelayR[preDelayWriteIdx] = sendR
            val preReadL = readLinearInterpolated(preDelayL, preDelayWriteIdx, smoothedPreDelaySamples, preLen)
            val preReadR = readLinearInterpolated(preDelayR, preDelayWriteIdx, smoothedPreDelaySamples, preLen)
            preDelayWriteIdx = if (preDelayWriteIdx + 1 >= preLen) 0 else preDelayWriteIdx + 1

            // 4. 6 prime-ratio decorrelated stereo early reflections.
            val earlyLen = earlyBufL.size
            earlyBufL[earlyWriteIdx] = preReadL
            earlyBufR[earlyWriteIdx] = preReadR
            var earlySumL = 0f
            var earlySumR = 0f
            for (tap in 0 until EARLY_TAP_GAINS.size) {
                var idxL = earlyWriteIdx - earlyTapSamplesL[tap]
                if (idxL < 0) idxL += earlyLen
                var idxR = earlyWriteIdx - earlyTapSamplesR[tap]
                if (idxR < 0) idxR += earlyLen
                val gain = EARLY_TAP_GAINS[tap]
                earlySumL += earlyBufL[idxL] * gain
                earlySumR += earlyBufR[idxR] * gain
            }
            earlyWriteIdx = if (earlyWriteIdx + 1 >= earlyLen) 0 else earlyWriteIdx + 1
            val earlyOutL = (0.85f * earlySumL + 0.15f * earlySumR) * EARLY_OUTPUT_SCALE
            val earlyOutR = (0.85f * earlySumR + 0.15f * earlySumL) * EARLY_OUTPUT_SCALE

            // 5. Unitary Hadamard FDN late reverb with one-pole air damping inside feedback loops.
            val fdnInL = preReadL + earlyOutL * FDN_EARLY_FEED_SCALE
            val fdnInR = preReadR + earlyOutR * FDN_EARLY_FEED_SCALE
            for (ch in 0 until fdnChannels) {
                val line = fdnLines[ch]
                val readIdx = fdnWriteIndices[ch]
                val delayed = line[readIdx]
                val damped = flushDenormal((1f - smoothedDampingAlpha) * delayed + smoothedDampingAlpha * fdnLpStates[ch])
                fdnLpStates[ch] = damped
                fdnTempOut[ch] = damped * fdnDecayGains[ch]
                fdnTempMix[ch] = fdnTempOut[ch]
            }
            applyHadamardInPlace(fdnTempMix)

            var lateL = 0f
            var lateR = 0f
            for (ch in 0 until fdnChannels) {
                val injection =
                    when (ch and 3) {
                        0 -> fdnInL
                        1 -> fdnInR
                        2 -> -fdnInL
                        else -> -fdnInR
                    } * FDN_INJECTION_SCALE
                val line = fdnLines[ch]
                val writeIdx = fdnWriteIndices[ch]
                val nextSample = flushDenormal(sanitizeFinite(fdnTempMix[ch] + injection))
                line[writeIdx] = nextSample
                fdnWriteIndices[ch] = if (writeIdx + 1 >= line.size) 0 else writeIdx + 1

                val tap = fdnTempOut[ch]
                if ((ch and 1) == 0) {
                    lateL += if ((ch and 2) == 0) tap else -tap
                } else {
                    lateR += if ((ch and 2) == 0) tap else -tap
                }
            }
            lateL *= fdnOutputScale
            lateR *= fdnOutputScale

            val earlyBalance = smoothedEarlyMix
            val lateBalance = 1f - earlyBalance * 0.5f
            wetSendL = earlyOutL * earlyBalance + lateL * lateBalance
            wetSendR = earlyOutR * earlyBalance + lateR * lateBalance

            // 6. Sum dry + makeup-calibrated smoothed wet and apply -0.3 dBFS true-peak soft-clip limiter.
            val wetGain = smoothedWetMix * WET_BUS_MAKEUP_GAIN
            val outL = softLimit(dryL + wetSendL * wetGain)
            val outR = softLimit(dryR + wetSendR * wetGain)

            if (isFloatEncoding) {
                output.putFloat(outL)
                output.putFloat(outR)
            } else {
                output.putShort(floatToPcm16Dithered(outL))
                output.putShort(floatToPcm16Dithered(outR))
            }
        }
        output.flip()
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        zeroStates()
        smoothedWetMix = 0f
    }

    override fun onQueueEndOfStream() {
        // Deliberately emit zero extra tail frames so gapless playback and Automix remain sample-accurate.
    }

    override fun onReset() {
        buffersAllocated = false
        clearBufferReferences()
        lastAppliedParams = null
        smoothedWetMix = 0f
        hpfZ1L = 0f
        hpfZ2L = 0f
        hpfZ1R = 0f
        hpfZ2R = 0f
        hpf2Z1L = 0f
        hpf2Z2L = 0f
        hpf2Z1R = 0f
        hpf2Z2R = 0f
        sampleRate = 0
        isFloatEncoding = false
    }

    private fun allocateBuffers(rate: Int) {
        val preLen = ceil(rate * MAX_PRE_DELAY_SECONDS).toInt().coerceAtLeast(16) + 2
        preDelayL = FloatArray(preLen)
        preDelayR = FloatArray(preLen)
        preDelayWriteIdx = 0

        val earlyLen = ceil(rate * MAX_EARLY_SECONDS).toInt().coerceAtLeast(32) + 2
        earlyBufL = FloatArray(earlyLen)
        earlyBufR = FloatArray(earlyLen)
        earlyWriteIdx = 0
        for (i in EARLY_TAPS_LEFT_MS.indices) {
            earlyTapSamplesL[i] = ((EARLY_TAPS_LEFT_MS[i] * rate) / 1000f).roundToInt().coerceIn(1, earlyLen - 1)
            earlyTapSamplesR[i] = ((EARLY_TAPS_RIGHT_MS[i] * rate) / 1000f).roundToInt().coerceIn(1, earlyLen - 1)
        }

        val delayTable = if (fdnChannels == 8) FDN_DELAYS_8CH_MS else FDN_DELAYS_4CH_MS
        var prevPrime = 0
        fdnLines =
            Array(fdnChannels) { ch ->
                val rawSamples = ((delayTable[ch] * rate) / 1000.0).roundToInt().coerceAtLeast(32)
                var primeLen = nearestPrimeAtLeast(rawSamples)
                if (primeLen <= prevPrime) {
                    primeLen = nearestPrimeAtLeast(prevPrime + 7)
                }
                prevPrime = primeLen
                fdnDelaySeconds[ch] = primeLen.toFloat() / rate.toFloat()
                fdnWriteIndices[ch] = 0
                fdnLpStates[ch] = 0f
                FloatArray(primeLen)
            }
        buffersAllocated = true
    }

    private fun syncTargets(
        params: ConcertHallParams,
        snapImmediately: Boolean,
    ) {
        lastAppliedParams = params
        updateHpfCoefficients(params.bassCrossoverHz, sampleRate)

        targetPreDelaySamples =
            ((params.preDelayMs * sampleRate) / 1000f)
                .coerceIn(0f, (preDelayL.size - 2).coerceAtLeast(0).toFloat())

        val dampHz = params.dampingHz.coerceIn(1000f, sampleRate * 0.45f)
        targetDampingAlpha = exp(-2.0 * PI * dampHz / sampleRate).toFloat().coerceIn(0f, 0.985f)

        for (i in 0 until fdnChannels) {
            fdnTargetDecayGains[i] =
                10.0.pow(-3.0 * fdnDelaySeconds[i] / params.rt60Seconds.toDouble())
                    .toFloat()
                    .coerceIn(0f, 0.995f)
        }

        if (snapImmediately) {
            smoothedEarlyMix = params.earlyMix
            smoothedMidSideWidth = params.midSideWidth
            smoothedPreDelaySamples = targetPreDelaySamples
            smoothedDampingAlpha = targetDampingAlpha
            for (i in 0 until fdnChannels) {
                fdnDecayGains[i] = fdnTargetDecayGains[i]
            }
        }
    }

    private fun updateHpfCoefficients(
        cutoffHz: Float,
        rate: Int,
    ) {
        val safeCutoff = cutoffHz.coerceIn(40f, rate * 0.42f).toDouble()
        val w0 = 2.0 * PI * safeCutoff / rate.toDouble()
        val cosW0 = cos(w0)
        val sinW0 = sin(w0)
        val alpha = sinW0 / (2.0 * INV_SQRT_2)
        val a0 = 1.0 + alpha
        hpfB0 = (((1.0 + cosW0) * 0.5) / a0).toFloat()
        hpfB1 = (-(1.0 + cosW0) / a0).toFloat()
        hpfB2 = hpfB0
        hpfA1 = ((-2.0 * cosW0) / a0).toFloat()
        hpfA2 = ((1.0 - alpha) / a0).toFloat()
    }

    private fun applyHadamardInPlace(values: FloatArray) {
        var step = 1
        while (step < fdnChannels) {
            var i = 0
            while (i < fdnChannels) {
                for (j in i until i + step) {
                    val a = values[j]
                    val b = values[j + step]
                    values[j] = a + b
                    values[j + step] = a - b
                }
                i += step shl 1
            }
            step = step shl 1
        }
        val scale = hadamardScale
        for (i in 0 until fdnChannels) {
            values[i] *= scale
        }
    }

    private fun readLinearInterpolated(
        buffer: FloatArray,
        writeIdx: Int,
        delaySamples: Float,
        len: Int,
    ): Float {
        val clamped = delaySamples.coerceIn(0f, (len - 2).coerceAtLeast(0).toFloat())
        val intPart = clamped.toInt()
        val frac = clamped - intPart
        var idx0 = writeIdx - intPart
        if (idx0 < 0) idx0 += len
        var idx1 = idx0 - 1
        if (idx1 < 0) idx1 += len
        return buffer[idx0] * (1f - frac) + buffer[idx1] * frac
    }

    private fun zeroStates() {
        hpfZ1L = 0f
        hpfZ2L = 0f
        hpfZ1R = 0f
        hpfZ2R = 0f
        hpf2Z1L = 0f
        hpf2Z2L = 0f
        hpf2Z1R = 0f
        hpf2Z2R = 0f
        preDelayL.fill(0f)
        preDelayR.fill(0f)
        preDelayWriteIdx = 0
        earlyBufL.fill(0f)
        earlyBufR.fill(0f)
        earlyWriteIdx = 0
        for (i in 0 until fdnChannels) {
            fdnLines[i].fill(0f)
            fdnWriteIndices[i] = 0
            fdnLpStates[i] = 0f
        }
    }

    private fun clearBufferReferences() {
        preDelayL = FloatArray(0)
        preDelayR = FloatArray(0)
        earlyBufL = FloatArray(0)
        earlyBufR = FloatArray(0)
        for (i in 0 until fdnChannels) {
            fdnLines[i] = FloatArray(0)
            fdnWriteIndices[i] = 0
            fdnLpStates[i] = 0f
            fdnDecayGains[i] = 0f
            fdnTargetDecayGains[i] = 0f
            fdnDelaySeconds[i] = 0f
        }
    }

    private fun softLimit(sample: Float): Float {
        val x = sanitizeFinite(sample)
        val absX = abs(x)
        if (absX <= SOFT_CLIP_KNEE) return x
        val excess = (absX - SOFT_CLIP_KNEE) / SOFT_CLIP_HEADROOM
        val shaped = SOFT_CLIP_KNEE + SOFT_CLIP_HEADROOM * tanh(excess.toDouble()).toFloat()
        val clamped = shaped.coerceAtMost(SOFT_CLIP_CEILING)
        return if (x < 0f) -clamped else clamped
    }

    private fun floatToPcm16Dithered(sample: Float): Short {
        val r1 = nextUniformFloat()
        val r2 = nextUniformFloat()
        val tpdfLsb = (r1 - r2) // Triangular PDF in [-1, 1] LSB
        val scaled = sample * PCM16_SCALE + tpdfLsb
        return scaled.roundToInt().coerceIn(-32768, 32767).toShort()
    }

    private fun nextUniformFloat(): Float {
        var x = ditherState
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        ditherState = x
        return (x ushr 8) * (1f / 16_777_216f)
    }

    private fun rampLinear(
        current: Float,
        target: Float,
        step: Float,
    ): Float {
        val diff = target - current
        return when {
            abs(diff) <= step -> target
            diff > 0f -> current + step
            else -> current - step
        }
    }

    private fun flushDenormal(value: Float): Float = if (abs(value) < DENORMAL_THRESHOLD) 0f else value

    private fun sanitizeFinite(value: Float): Float = if (value.isFinite()) value else 0f

    private fun nearestPrimeAtLeast(start: Int): Int {
        var candidate = if (start <= 2) 2 else if ((start and 1) == 0) start + 1 else start
        while (!isPrime(candidate)) {
            candidate += 2
        }
        return candidate
    }

    private fun isPrime(n: Int): Boolean {
        if (n < 2) return false
        if (n == 2 || n == 3) return true
        if ((n and 1) == 0 || n % 3 == 0) return false
        var d = 5
        while (d * d <= n) {
            if (n % d == 0 || n % (d + 2) == 0) return false
            d += 6
        }
        return true
    }
}

private fun is64BitRuntime(): Boolean =
    runCatching {
        Build.SUPPORTED_64_BIT_ABIS?.isNotEmpty() == true
    }.getOrDefault(false)
