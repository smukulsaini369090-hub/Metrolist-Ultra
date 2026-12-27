/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.metrolist.shared.audio.Bs2bParams
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tanh

private const val MIN_SAMPLE_RATE = 8_000
private const val MAX_SAMPLE_RATE = 192_000
private const val BYPASS_EPSILON = 1e-6f
private const val DENORMAL_THRESHOLD = 1e-18f
private const val RAMP_DURATION_SECONDS = 0.025f
private const val MAX_DELAY_SECONDS = 0.00040f // 400 us max ITD buffer
private const val SOFT_CLIP_KNEE = 0.8912509f // -1.0 dBFS
private const val SOFT_CLIP_CEILING = 0.9660509f // -0.3 dBFS
private const val SOFT_CLIP_HEADROOM = SOFT_CLIP_CEILING - SOFT_CLIP_KNEE
private const val PCM16_INV = 1f / 32768f
private const val PCM16_SCALE = 32767f

/**
 * Classic Jan Meier / Bauer Stereophonic-to-Binaural (BS2B) headphone crossfeed DSP
 * implemented in Mid/Side domain with ITD strictly on the Side crossfeed path:
 *  - `mid = 0.5 * (L + R)` passes **100% untouched (0.000 dB tonal error on center vocals)**.
 *  - `side = 0.5 * (L - R)` attenuates extreme low-frequency separation via a 1-pole LPF
 *    (`700 Hz` / `4.5 dB`) with a subtle `260 us` ITD delay, yielding speaker-like naturalness
 *    on headphones/earbuds with zero mono comb filtering.
 *
 * Zero heap allocations occur inside [queueInput] once lazily initialized.
 */
@OptIn(UnstableApi::class)
internal class Bs2bCrossfeedAudioProcessor : BaseAudioProcessor() {
    @Volatile
    private var targetParams: Bs2bParams = Bs2bParams.DISABLED

    @Volatile
    var processedFrames: Long = 0L
        private set

    @Volatile
    var bypassedFrames: Long = 0L
        private set

    private var sampleRate = 0
    private var isFloatEncoding = false
    private var buffersAllocated = false
    private var lastAppliedParams: Bs2bParams? = null

    private var mixRampStep = 0f
    private var smoothedMix = 0f

    // 1-pole LPF coefficient & complementary crossfeed ratio c = k / (1 + k) applied to Side only.
    private var lpAlpha = 0f
    private var sideCrossRatio = 0f
    private var lpStateSide = 0f

    // Subtle ITD circular delay buffer for Side crossfeed only (lazy primitive FloatArray).
    private var delayBufSide = FloatArray(0)
    private var delayWriteIdx = 0
    private var delaySamples = 0
    private var ditherState = 0x3C6EF372

    fun updateParams(params: Bs2bParams) {
        targetParams = params.sanitized()
    }

    fun diagnosticDetails(): Map<String, String> {
        val p = targetParams
        return mapOf(
            "bs2bEnabled" to p.enabled.toString(),
            "bs2bCutoffHz" to p.cutoffHz.toString(),
            "bs2bFeedDb" to p.feedLevelDb.toString(),
            "bs2bProcessedFrames" to processedFrames.toString(),
            "bs2bBypassedFrames" to bypassedFrames.toString(),
        )
    }

    fun currentEstimatedMemoryBytes(): Long = if (buffersAllocated) delayBufSide.size.toLong() * 4L else 0L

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
        mixRampStep = 1f / (RAMP_DURATION_SECONDS * sampleRate).coerceAtLeast(1f)
        if (rateChanged) {
            buffersAllocated = false
            delayBufSide = FloatArray(0)
            lastAppliedParams = null
            lpStateSide = 0f
            delayWriteIdx = 0
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remainingBytes = inputBuffer.remaining()
        if (remainingBytes == 0) return

        val frameBytes = if (isFloatEncoding) 8 else 4
        val target = targetParams
        val targetMix = if (target.enabled) 1f else 0f

        if (targetMix <= BYPASS_EPSILON && smoothedMix <= BYPASS_EPSILON) {
            smoothedMix = 0f
            bypassedFrames += remainingBytes / frameBytes
            val output = replaceOutputBuffer(remainingBytes)
            output.order(inputBuffer.order())
            output.put(inputBuffer)
            output.flip()
            return
        }

        if (!buffersAllocated) {
            val len = ((sampleRate * MAX_DELAY_SECONDS) + 4f).roundToInt().coerceAtLeast(8)
            delayBufSide = FloatArray(len)
            delayWriteIdx = 0
            lpStateSide = 0f
            smoothedMix = 0f
            syncCoefficients(target, sampleRate, len)
            buffersAllocated = true
        } else if (lastAppliedParams != target) {
            syncCoefficients(target, sampleRate, delayBufSide.size)
        }

        val frameCount = remainingBytes / frameBytes
        if (frameCount <= 0) return
        processedFrames += frameCount
        val output = replaceOutputBuffer(frameCount * frameBytes)
        output.order(inputBuffer.order())

        val len = delayBufSide.size
        val twoC = sideCrossRatio
        val a = lpAlpha
        val oneMinusA = 1f - a
        val dSamples = delaySamples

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

            smoothedMix = rampLinear(smoothedMix, targetMix, mixRampStep)

            val mid = 0.5f * (dryL + dryR)
            val side = 0.5f * (dryL - dryR)
            val lpSide = flushDenormal(oneMinusA * side + a * lpStateSide)
            lpStateSide = lpSide
            val sideFeed = lpSide * twoC

            delayBufSide[delayWriteIdx] = sideFeed
            var readIdx = delayWriteIdx - dSamples
            if (readIdx < 0) readIdx += len
            val delayedSideFeed = delayBufSide[readIdx]
            delayWriteIdx = if (delayWriteIdx + 1 >= len) 0 else delayWriteIdx + 1

            val wetSide = side - delayedSideFeed
            val wetL = mid + wetSide
            val wetR = mid - wetSide

            val outL = softLimit(dryL + (wetL - dryL) * smoothedMix)
            val outR = softLimit(dryR + (wetR - dryR) * smoothedMix)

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
        delayBufSide.fill(0f)
        delayWriteIdx = 0
        lpStateSide = 0f
        smoothedMix = 0f
    }

    override fun onQueueEndOfStream() {
        // Emit zero extra frames for sample-accurate gapless playback.
    }

    override fun onReset() {
        buffersAllocated = false
        delayBufSide = FloatArray(0)
        delayWriteIdx = 0
        lpStateSide = 0f
        lastAppliedParams = null
        smoothedMix = 0f
        sampleRate = 0
        isFloatEncoding = false
    }

    private fun syncCoefficients(
        params: Bs2bParams,
        rate: Int,
        bufferLen: Int,
    ) {
        lastAppliedParams = params
        val safeCutoff = params.cutoffHz.toDouble().coerceIn(200.0, rate * 0.42)
        lpAlpha = exp(-2.0 * PI * safeCutoff / rate).toFloat().coerceIn(0f, 0.995f)
        val k = 10.0.pow(-params.feedLevelDb / 20.0)
        sideCrossRatio = ((2.0 * k) / (1.0 + k)).toFloat()
        delaySamples = ((params.delayUs * 1e-6f) * rate).roundToInt().coerceIn(1, (bufferLen - 1).coerceAtLeast(1))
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
        val scaled = sample * PCM16_SCALE + (r1 - r2)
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
}
