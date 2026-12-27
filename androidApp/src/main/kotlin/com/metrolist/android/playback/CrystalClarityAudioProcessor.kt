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
import com.metrolist.shared.audio.CrystalClarityParams
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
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
private const val INV_SQRT_2 = 0.7071067811865476
private const val AIR_SHELF_SLOPE = 0.85
private const val SIDE_AIR_SCALE = 0.65f
private const val DE_ESSER_CENTER_HZ = 6_800.0
private const val DE_ESSER_Q = 2.0
private const val DE_ESSER_THRESHOLD = 0.14f // ~ -17 dBFS band trigger
private const val DE_ESSER_ATTACK_SECONDS = 0.002
private const val DE_ESSER_RELEASE_SECONDS = 0.045
private const val DE_ESSER_RATIO_SLOPE = 0.65f
private const val LIMITER_ATTACK_SECONDS = 0.0005
private const val LIMITER_RELEASE_SECONDS = 0.065
private const val ADAPTIVE_RMS_TAU_SECONDS = 1.5
private const val EXCURSION_TAU_SECONDS = 0.8
private const val SILENCE_FREEZE_POWER = 3.1622777e-6f // -55 dBFS
private const val ADAPTIVE_REF_RMS_DB = -14.0f
private const val ADAPTIVE_DRIVE_SLOPE = 0.25f
private const val ADAPTIVE_DRIVE_MIN_DB = -1.5f
private const val ADAPTIVE_DRIVE_MAX_DB = 1.5f
private const val ADAPTIVE_MUD_MIN_DB = -1.0f
private const val ADAPTIVE_MUD_MAX_DB = 0.5f
private const val ADAPTIVE_LOW_MID_HZ = 300.0
private const val EXCURSION_CENTER_HZ = 70.0
private const val EXCURSION_Q = 1.2
private const val EXCURSION_THRESHOLD_DB = -16.0f
private const val EXCURSION_MAX_CUT_DB = 1.2f
private const val SOFT_CLIP_KNEE_RATIO = 0.922571f // ~ -0.7 dB relative to ceiling
private const val PCM16_INV = 1f / 32768f
private const val PCM16_SCALE = 32767f

/**
 * Mastering-grade 32-bit float Crystal Clarity DSP (`BaseAudioProcessor`).
 *
 * 5-stage zero-reverb clarity topology:
 *  1. Sub-sonic headroom HPF (2nd-order Butterworth @ `25–55 Hz`).
 *  2. Low-mid mud scrubber (peaking cut @ `160–300 Hz`).
 *  3. Mid/Side surgical vocal focus & crystal air (Mid presence + shelf, subtle Side sparkle).
 *  4. Dynamic split-band anti-harshness de-esser (`6.8 kHz` BP sidechain + envelope follower).
 *  5. Clean loudness maximizer (`0..+4.5 dB` drive) into fast-attack limiter + soft-clip safety ceiling.
 *
 * Zero heap allocations occur inside [queueInput]; state is lazily initialized on first enable.
 */
@OptIn(UnstableApi::class)
internal class CrystalClarityAudioProcessor : BaseAudioProcessor() {
    @Volatile
    private var targetParams: CrystalClarityParams = CrystalClarityParams.DISABLED

    @Volatile
    var processedFrames: Long = 0L
        private set

    @Volatile
    var bypassedFrames: Long = 0L
        private set

    @Volatile
    var adaptiveDriveTrimDb: Float = 0f
        private set

    @Volatile
    var adaptiveMudTiltDb: Float = 0f
        private set

    @Volatile
    var speakerExcursionCutDb: Float = 0f
        private set

    private var sampleRate = 0
    private var isFloatEncoding = false
    private var stateInitialized = false
    private var lastAppliedParams: CrystalClarityParams? = null

    private var mixRampStep = 0f
    private var smoothedMix = 0f
    private var deEsserAttackCoeff = 0f
    private var deEsserReleaseCoeff = 0f
    private var limiterAttackCoeff = 0f
    private var limiterReleaseCoeff = 0f
    private var deEsserMaxCutDb = 0f
    private var makeupLinear = 1f
    private var ceilingLinear = CrystalClarityParams.MAX_CEILING_LINEAR
    private var softClipKnee = CrystalClarityParams.MAX_CEILING_LINEAR * SOFT_CLIP_KNEE_RATIO

    // Stage 1: Sub-sonic Butterworth HPF (L/R).
    private var subB0 = 1f
    private var subB1 = 0f
    private var subB2 = 0f
    private var subA1 = 0f
    private var subA2 = 0f
    private var subZ1L = 0f
    private var subZ2L = 0f
    private var subZ1R = 0f
    private var subZ2R = 0f

    // Stage 2: Low-mid mud scrubber peaking EQ (L/R).
    private var mudB0 = 1f
    private var mudB1 = 0f
    private var mudB2 = 0f
    private var mudA1 = 0f
    private var mudA2 = 0f
    private var mudZ1L = 0f
    private var mudZ2L = 0f
    private var mudZ1R = 0f
    private var mudZ2R = 0f

    // Stage 3a: Mid presence peaking EQ & air shelf.
    private var midPresB0 = 1f
    private var midPresB1 = 0f
    private var midPresB2 = 0f
    private var midPresA1 = 0f
    private var midPresA2 = 0f
    private var midPresZ1 = 0f
    private var midPresZ2 = 0f

    private var midAirB0 = 1f
    private var midAirB1 = 0f
    private var midAirB2 = 0f
    private var midAirA1 = 0f
    private var midAirA2 = 0f
    private var midAirZ1 = 0f
    private var midAirZ2 = 0f

    // Stage 3b: Side presence peaking EQ & air shelf.
    private var sidePresB0 = 1f
    private var sidePresB1 = 0f
    private var sidePresB2 = 0f
    private var sidePresA1 = 0f
    private var sidePresA2 = 0f
    private var sidePresZ1 = 0f
    private var sidePresZ2 = 0f

    private var sideAirB0 = 1f
    private var sideAirB1 = 0f
    private var sideAirB2 = 0f
    private var sideAirA1 = 0f
    private var sideAirA2 = 0f
    private var sideAirZ1 = 0f
    private var sideAirZ2 = 0f

    // Stage 4: Dynamic split-band de-esser (6.8 kHz bandpass + envelope).
    private var deB0 = 0f
    private var deB1 = 0f
    private var deB2 = 0f
    private var deA1 = 0f
    private var deA2 = 0f
    private var deZ1L = 0f
    private var deZ2L = 0f
    private var deZ1R = 0f
    private var deZ2R = 0f
    private var deEnv = 0f

    // Stage 5: Stereo-linked loudness limiter state.
    private var limiterEnv = 0f
    private var ditherState = 0x51F15E3D

    // Slow 1.5s RMS song-adaptive tracker + low-mid ratio tilt (frozen below -55 dBFS).
    private var adaptiveDynamicsEnabled = true
    private var speakerExcursionGuard = false
    private var adaptiveAlpha = 0f
    private var excursionAlpha = 0f
    private var lowMidLpAlpha = 0f
    private var slowRmsPower = 0f
    private var slowLowMidPower = 0f
    private var lowMidLpL = 0f
    private var lowMidLpR = 0f
    private var adaptivePowerInitialized = false
    private var currentDriveTrimDb = 0f
    private var currentMudTiltDb = 0f
    private var currentExcursionCutDb = 0f
    private var adaptiveUpdateCounter = 0
    private var currentAdaptiveMakeupLinear = 1f
    private var currentMudTiltSubScale = 0f
    private var currentExcursionSubScale = 0f

    // Speaker excursion guard bandpass (70 Hz, Q = 1.2) + 0.8s sustained power tracker.
    private var excB0 = 0f
    private var excB1 = 0f
    private var excB2 = 0f
    private var excA1 = 0f
    private var excA2 = 0f
    private var excZ1L = 0f
    private var excZ2L = 0f
    private var excZ1R = 0f
    private var excZ2R = 0f
    private var excursionPower = 0f

    fun updateParams(params: CrystalClarityParams) {
        targetParams = params.sanitized()
    }

    fun diagnosticDetails(): Map<String, String> {
        val p = targetParams
        return mapOf(
            "crystalEnabled" to p.enabled.toString(),
            "crystalMidDb" to p.midPresenceDb.toString(),
            "crystalDriveDb" to p.makeupDriveDb.toString(),
            "crystalDriveTrimDb" to adaptiveDriveTrimDb.toString(),
            "crystalMudTiltDb" to adaptiveMudTiltDb.toString(),
            "crystalExcursionCutDb" to speakerExcursionCutDb.toString(),
            "crystalProcessedFrames" to processedFrames.toString(),
            "crystalBypassedFrames" to bypassedFrames.toString(),
        )
    }

    fun currentEstimatedMemoryBytes(): Long = if (stateInitialized) ESTIMATED_STATE_BYTES else 0L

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
        deEsserAttackCoeff = exp(-1.0 / (DE_ESSER_ATTACK_SECONDS * sampleRate)).toFloat()
        deEsserReleaseCoeff = exp(-1.0 / (DE_ESSER_RELEASE_SECONDS * sampleRate)).toFloat()
        limiterAttackCoeff = exp(-1.0 / (LIMITER_ATTACK_SECONDS * sampleRate)).toFloat()
        limiterReleaseCoeff = exp(-1.0 / (LIMITER_RELEASE_SECONDS * sampleRate)).toFloat()
        adaptiveAlpha = exp(-1.0 / (ADAPTIVE_RMS_TAU_SECONDS * sampleRate)).toFloat()
        excursionAlpha = exp(-1.0 / (EXCURSION_TAU_SECONDS * sampleRate)).toFloat()
        lowMidLpAlpha = exp(-2.0 * PI * ADAPTIVE_LOW_MID_HZ / sampleRate).toFloat().coerceIn(0f, 0.999f)
        if (rateChanged) {
            stateInitialized = false
            lastAppliedParams = null
            zeroFilterAndEnvelopeStates()
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remainingBytes = inputBuffer.remaining()
        if (remainingBytes == 0) return

        val frameBytes = if (isFloatEncoding) 8 else 4
        val target = targetParams
        val targetMix = if (target.enabled) 1f else 0f

        // Bit-exact hard bypass when disabled and crossfade ramp has settled to zero.
        if (targetMix <= BYPASS_EPSILON && smoothedMix <= BYPASS_EPSILON) {
            smoothedMix = 0f
            bypassedFrames += remainingBytes / frameBytes
            val output = replaceOutputBuffer(remainingBytes)
            output.order(inputBuffer.order())
            output.put(inputBuffer)
            output.flip()
            return
        }

        if (!stateInitialized) {
            syncCoefficients(target, sampleRate)
            zeroFilterAndEnvelopeStates()
            smoothedMix = 0f
            stateInitialized = true
        } else if (lastAppliedParams != target) {
            syncCoefficients(target, sampleRate)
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

            smoothedMix = rampLinear(smoothedMix, targetMix, mixRampStep)

            // Stage 1: Sub-sonic headroom HPF (eliminates excursion waste below 25–55 Hz).
            val s1L = subB0 * dryL + subZ1L
            subZ1L = flushDenormal(subB1 * dryL - subA1 * s1L + subZ2L)
            subZ2L = flushDenormal(subB2 * dryL - subA2 * s1L)

            val s1R = subB0 * dryR + subZ1R
            subZ1R = flushDenormal(subB1 * dryR - subA1 * s1R + subZ2R)
            subZ2R = flushDenormal(subB2 * dryR - subA2 * s1R)

            // Stage 2: Low-mid mud scrubber (peaking cut @ 160–300 Hz).
            val s2L = mudB0 * s1L + mudZ1L
            mudZ1L = flushDenormal(mudB1 * s1L - mudA1 * s2L + mudZ2L)
            mudZ2L = flushDenormal(mudB2 * s1L - mudA2 * s2L)

            val s2R = mudB0 * s1R + mudZ1R
            mudZ1R = flushDenormal(mudB1 * s1R - mudA1 * s2R + mudZ2R)
            mudZ2R = flushDenormal(mudB2 * s1R - mudA2 * s2R)

            // Stage 3: Mid/Side surgical vocal focus & crystal air.
            val midIn = 0.5f * (s2L + s2R)
            val sideIn = 0.5f * (s2L - s2R)

            val midP = midPresB0 * midIn + midPresZ1
            midPresZ1 = flushDenormal(midPresB1 * midIn - midPresA1 * midP + midPresZ2)
            midPresZ2 = flushDenormal(midPresB2 * midIn - midPresA2 * midP)

            val midOut = midAirB0 * midP + midAirZ1
            midAirZ1 = flushDenormal(midAirB1 * midP - midAirA1 * midOut + midAirZ2)
            midAirZ2 = flushDenormal(midAirB2 * midP - midAirA2 * midOut)

            val sideP = sidePresB0 * sideIn + sidePresZ1
            sidePresZ1 = flushDenormal(sidePresB1 * sideIn - sidePresA1 * sideP + sidePresZ2)
            sidePresZ2 = flushDenormal(sidePresB2 * sideIn - sidePresA2 * sideP)

            val sideOut = sideAirB0 * sideP + sideAirZ1
            sideAirZ1 = flushDenormal(sideAirB1 * sideP - sideAirA1 * sideOut + sideAirZ2)
            sideAirZ2 = flushDenormal(sideAirB2 * sideP - sideAirA2 * sideOut)

            var procL = midOut + sideOut
            var procR = midOut - sideOut

            // Stage 4: Dynamic split-band anti-harshness de-esser (6.8 kHz).
            if (deEsserMaxCutDb > 0f) {
                val sibL = deB0 * procL + deZ1L
                deZ1L = flushDenormal(deB1 * procL - deA1 * sibL + deZ2L)
                deZ2L = flushDenormal(deB2 * procL - deA2 * sibL)

                val sibR = deB0 * procR + deZ1R
                deZ1R = flushDenormal(deB1 * procR - deA1 * sibR + deZ2R)
                deZ2R = flushDenormal(deB2 * procR - deA2 * sibR)

                val sibPeak = max(abs(sibL), abs(sibR))
                val coeff = if (sibPeak > deEnv) deEsserAttackCoeff else deEsserReleaseCoeff
                deEnv = flushDenormal(coeff * deEnv + (1f - coeff) * sibPeak)

                if (deEnv > DE_ESSER_THRESHOLD) {
                    val overDb = 20f * log10((deEnv / DE_ESSER_THRESHOLD).coerceAtLeast(1f))
                    val cutDb = (overDb * DE_ESSER_RATIO_SLOPE).coerceIn(0f, deEsserMaxCutDb)
                    val bandGain = 10.0.pow((-cutDb / 20f).toDouble()).toFloat()
                    val subtract = 1f - bandGain
                    procL -= sibL * subtract
                    procR -= sibR * subtract
                }
            }

            // Stage 4.5: Slow 1.5s RMS song-adaptive dynamics + 70 Hz speaker excursion guard (zero pumping).
            val framePower = 0.5f * (procL * procL + procR * procR)
            val isAboveSilenceFloor = framePower > SILENCE_FREEZE_POWER
            val oneMinusLp = 1f - lowMidLpAlpha
            lowMidLpL = flushDenormal(oneMinusLp * procL + lowMidLpAlpha * lowMidLpL)
            lowMidLpR = flushDenormal(oneMinusLp * procR + lowMidLpAlpha * lowMidLpR)

            if (adaptiveDynamicsEnabled && isAboveSilenceFloor) {
                val lowMidInstPower = 0.5f * (lowMidLpL * lowMidLpL + lowMidLpR * lowMidLpR)
                if (!adaptivePowerInitialized) {
                    slowRmsPower = framePower
                    slowLowMidPower = lowMidInstPower
                    adaptivePowerInitialized = true
                } else {
                    slowRmsPower = flushDenormal(adaptiveAlpha * slowRmsPower + (1f - adaptiveAlpha) * framePower)
                    slowLowMidPower = flushDenormal(adaptiveAlpha * slowLowMidPower + (1f - adaptiveAlpha) * lowMidInstPower)
                }
            }

            if (speakerExcursionGuard) {
                val subL = excB0 * procL + excZ1L
                excZ1L = flushDenormal(excB1 * procL - excA1 * subL + excZ2L)
                excZ2L = flushDenormal(excB2 * procL - excA2 * subL)

                val subR = excB0 * procR + excZ1R
                excZ1R = flushDenormal(excB1 * procR - excA1 * subR + excZ2R)
                excZ2R = flushDenormal(excB2 * procR - excA2 * subR)

                if (isAboveSilenceFloor) {
                    val subPower = 0.5f * (subL * subL + subR * subR)
                    excursionPower = flushDenormal(excursionAlpha * excursionPower + (1f - excursionAlpha) * subPower)
                }
                if (currentExcursionSubScale != 0f) {
                    procL -= subL * currentExcursionSubScale
                    procR -= subR * currentExcursionSubScale
                }
            }

            if (adaptiveDynamicsEnabled && currentMudTiltSubScale != 0f) {
                procL -= lowMidLpL * currentMudTiltSubScale
                procR -= lowMidLpR * currentMudTiltSubScale
            }

            adaptiveUpdateCounter++
            if (adaptiveUpdateCounter >= ADAPTIVE_UPDATE_INTERVAL_FRAMES) {
                adaptiveUpdateCounter = 0
                refreshAdaptiveTargets()
            }

            // Stage 5: Clean loudness maximizer into fast-attack limiter + soft-clip safety ceiling.
            val effectiveMakeup = if (adaptiveDynamicsEnabled) currentAdaptiveMakeupLinear else makeupLinear
            val drivenL = procL * effectiveMakeup
            val drivenR = procR * effectiveMakeup
            val absPeak = max(abs(drivenL), abs(drivenR))
            val limCoeff = if (absPeak > limiterEnv) limiterAttackCoeff else limiterReleaseCoeff
            limiterEnv = flushDenormal(limCoeff * limiterEnv + (1f - limCoeff) * absPeak)
            val limGain = if (limiterEnv > ceilingLinear) ceilingLinear / limiterEnv else 1f
            val wetL = softLimit(drivenL * limGain)
            val wetR = softLimit(drivenR * limGain)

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
        zeroFilterAndEnvelopeStates()
        smoothedMix = 0f
    }

    override fun onQueueEndOfStream() {
        // Deliberately emit zero extra frames for sample-accurate gapless playback.
    }

    override fun onReset() {
        stateInitialized = false
        lastAppliedParams = null
        zeroFilterAndEnvelopeStates()
        smoothedMix = 0f
        sampleRate = 0
        isFloatEncoding = false
    }

    private fun syncCoefficients(
        params: CrystalClarityParams,
        rate: Int,
    ) {
        lastAppliedParams = params
        deEsserMaxCutDb = params.deEsserMaxCutDb
        adaptiveDynamicsEnabled = params.adaptiveDynamicsEnabled
        speakerExcursionGuard = params.speakerExcursionGuard
        makeupLinear = 10.0.pow(params.makeupDriveDb / 20.0).toFloat()
        currentAdaptiveMakeupLinear = 10.0.pow((params.makeupDriveDb + currentDriveTrimDb) / 20.0).toFloat()
        ceilingLinear = params.ceilingLinear.coerceIn(0.5f, CrystalClarityParams.MAX_CEILING_LINEAR)
        softClipKnee = ceilingLinear * SOFT_CLIP_KNEE_RATIO

        setButterworthHpf(params.subSonicCutHz.toDouble(), rate)
        setMudPeaking(params.mudCutHz.toDouble(), params.mudCutDb.toDouble(), params.mudCutQ.toDouble(), rate)
        setMidPresencePeaking(params.midPresenceHz.toDouble(), params.midPresenceDb.toDouble(), params.midPresenceQ.toDouble(), rate)
        setSidePresencePeaking(params.midPresenceHz.toDouble(), params.sidePresenceDb.toDouble(), params.midPresenceQ.toDouble(), rate)
        setMidAirShelf(params.airShelfHz.toDouble(), params.airShelfDb.toDouble(), rate)
        setSideAirShelf(params.airShelfHz.toDouble(), (params.airShelfDb * SIDE_AIR_SCALE).toDouble(), rate)
        setDeEsserBandpass(rate)
        setExcursionBandpass(rate)
    }

    private fun setExcursionBandpass(rate: Int) {
        val safeHz = EXCURSION_CENTER_HZ.coerceIn(45.0, rate * 0.4)
        val w0 = 2.0 * PI * safeHz / rate
        val cosW0 = cos(w0)
        val alpha = sin(w0) / (2.0 * EXCURSION_Q)
        val a0 = 1.0 + alpha
        excB0 = (alpha / a0).toFloat()
        excB1 = 0f
        excB2 = (-alpha / a0).toFloat()
        excA1 = ((-2.0 * cosW0) / a0).toFloat()
        excA2 = ((1.0 - alpha) / a0).toFloat()
    }

    private fun refreshAdaptiveTargets() {
        if (adaptiveDynamicsEnabled && adaptivePowerInitialized && slowRmsPower > SILENCE_FREEZE_POWER) {
            val rmsDb = (10.0 * log10(slowRmsPower.toDouble())).toFloat()
            val desiredDriveTrim = ((ADAPTIVE_REF_RMS_DB - rmsDb) * ADAPTIVE_DRIVE_SLOPE)
                .coerceIn(ADAPTIVE_DRIVE_MIN_DB, ADAPTIVE_DRIVE_MAX_DB)
            currentDriveTrimDb += (desiredDriveTrim - currentDriveTrimDb) * 0.15f
            adaptiveDriveTrimDb = currentDriveTrimDb
            val baseDriveDb = lastAppliedParams?.makeupDriveDb ?: 0f
            currentAdaptiveMakeupLinear = 10.0.pow((baseDriveDb + currentDriveTrimDb) / 20.0).toFloat()

            val ratioDb = (10.0 * log10((slowLowMidPower / slowRmsPower).coerceAtLeast(1e-6f).toDouble())).toFloat()
            val desiredMudTilt =
                when {
                    ratioDb > -3.0f -> (-(ratioDb + 3.0f) * 0.25f).coerceIn(ADAPTIVE_MUD_MIN_DB, 0f)
                    ratioDb < -10.0f -> ((-10.0f - ratioDb) * 0.10f).coerceIn(0f, ADAPTIVE_MUD_MAX_DB)
                    else -> 0f
                }
            currentMudTiltDb += (desiredMudTilt - currentMudTiltDb) * 0.15f
            adaptiveMudTiltDb = currentMudTiltDb
            val mudGainLinear = 10.0.pow(currentMudTiltDb / 20.0).toFloat()
            currentMudTiltSubScale = 1f - mudGainLinear
        }

        if (speakerExcursionGuard && excursionPower > SILENCE_FREEZE_POWER) {
            val subDb = (10.0 * log10(excursionPower.toDouble())).toFloat()
            val desiredCut =
                if (subDb > EXCURSION_THRESHOLD_DB) {
                    ((subDb - EXCURSION_THRESHOLD_DB) * 0.20f).coerceIn(0f, EXCURSION_MAX_CUT_DB)
                } else {
                    0f
                }
            currentExcursionCutDb += (desiredCut - currentExcursionCutDb) * 0.20f
            speakerExcursionCutDb = currentExcursionCutDb
            currentExcursionSubScale = 1f - 10.0.pow((-currentExcursionCutDb / 20.0)).toFloat()
        } else {
            currentExcursionCutDb = 0f
            speakerExcursionCutDb = 0f
            currentExcursionSubScale = 0f
        }
    }

    private fun setButterworthHpf(
        cutoffHz: Double,
        rate: Int,
    ) {
        val safeHz = cutoffHz.coerceIn(20.0, rate * 0.42)
        val w0 = 2.0 * PI * safeHz / rate
        val cosW0 = cos(w0)
        val sinW0 = sin(w0)
        val alpha = sinW0 / (2.0 * INV_SQRT_2)
        val a0 = 1.0 + alpha
        subB0 = (((1.0 + cosW0) * 0.5) / a0).toFloat()
        subB1 = (-(1.0 + cosW0) / a0).toFloat()
        subB2 = subB0
        subA1 = ((-2.0 * cosW0) / a0).toFloat()
        subA2 = ((1.0 - alpha) / a0).toFloat()
    }

    private fun setMudPeaking(
        freqHz: Double,
        gainDb: Double,
        q: Double,
        rate: Int,
    ) {
        val safeHz = freqHz.coerceIn(60.0, rate * 0.42)
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * safeHz / rate
        val cosW0 = cos(w0)
        val alpha = sin(w0) / (2.0 * q)
        val a0 = 1.0 + alpha / a
        mudB0 = ((1.0 + alpha * a) / a0).toFloat()
        mudB1 = ((-2.0 * cosW0) / a0).toFloat()
        mudB2 = ((1.0 - alpha * a) / a0).toFloat()
        mudA1 = ((-2.0 * cosW0) / a0).toFloat()
        mudA2 = ((1.0 - alpha / a) / a0).toFloat()
    }

    private fun setMidPresencePeaking(
        freqHz: Double,
        gainDb: Double,
        q: Double,
        rate: Int,
    ) {
        val safeHz = freqHz.coerceIn(200.0, rate * 0.44)
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * safeHz / rate
        val cosW0 = cos(w0)
        val alpha = sin(w0) / (2.0 * q)
        val a0 = 1.0 + alpha / a
        midPresB0 = ((1.0 + alpha * a) / a0).toFloat()
        midPresB1 = ((-2.0 * cosW0) / a0).toFloat()
        midPresB2 = ((1.0 - alpha * a) / a0).toFloat()
        midPresA1 = ((-2.0 * cosW0) / a0).toFloat()
        midPresA2 = ((1.0 - alpha / a) / a0).toFloat()
    }

    private fun setSidePresencePeaking(
        freqHz: Double,
        gainDb: Double,
        q: Double,
        rate: Int,
    ) {
        val safeHz = freqHz.coerceIn(200.0, rate * 0.44)
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * safeHz / rate
        val cosW0 = cos(w0)
        val alpha = sin(w0) / (2.0 * q)
        val a0 = 1.0 + alpha / a
        sidePresB0 = ((1.0 + alpha * a) / a0).toFloat()
        sidePresB1 = ((-2.0 * cosW0) / a0).toFloat()
        sidePresB2 = ((1.0 - alpha * a) / a0).toFloat()
        sidePresA1 = ((-2.0 * cosW0) / a0).toFloat()
        sidePresA2 = ((1.0 - alpha / a) / a0).toFloat()
    }

    private fun setMidAirShelf(
        freqHz: Double,
        gainDb: Double,
        rate: Int,
    ) {
        val safeHz = freqHz.coerceIn(1000.0, rate * 0.45)
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * safeHz / rate
        val cosW0 = cos(w0)
        val sinW0 = sin(w0)
        val alpha = (sinW0 * 0.5) * sqrt((a + 1.0 / a) * (1.0 / AIR_SHELF_SLOPE - 1.0) + 2.0)
        val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
        val a0 = (a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha
        midAirB0 = ((a * ((a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha)) / a0).toFloat()
        midAirB1 = ((-2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0)) / a0).toFloat()
        midAirB2 = ((a * ((a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha)) / a0).toFloat()
        midAirA1 = ((2.0 * ((a - 1.0) - (a + 1.0) * cosW0)) / a0).toFloat()
        midAirA2 = (((a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha) / a0).toFloat()
    }

    private fun setSideAirShelf(
        freqHz: Double,
        gainDb: Double,
        rate: Int,
    ) {
        val safeHz = freqHz.coerceIn(1000.0, rate * 0.45)
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * safeHz / rate
        val cosW0 = cos(w0)
        val sinW0 = sin(w0)
        val alpha = (sinW0 * 0.5) * sqrt((a + 1.0 / a) * (1.0 / AIR_SHELF_SLOPE - 1.0) + 2.0)
        val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
        val a0 = (a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha
        sideAirB0 = ((a * ((a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha)) / a0).toFloat()
        sideAirB1 = ((-2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0)) / a0).toFloat()
        sideAirB2 = ((a * ((a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha)) / a0).toFloat()
        sideAirA1 = ((2.0 * ((a - 1.0) - (a + 1.0) * cosW0)) / a0).toFloat()
        sideAirA2 = (((a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha) / a0).toFloat()
    }

    private fun setDeEsserBandpass(rate: Int) {
        val safeHz = DE_ESSER_CENTER_HZ.coerceIn(2_000.0, rate * 0.44)
        val w0 = 2.0 * PI * safeHz / rate
        val cosW0 = cos(w0)
        val alpha = sin(w0) / (2.0 * DE_ESSER_Q)
        val a0 = 1.0 + alpha
        deB0 = (alpha / a0).toFloat()
        deB1 = 0f
        deB2 = (-alpha / a0).toFloat()
        deA1 = ((-2.0 * cosW0) / a0).toFloat()
        deA2 = ((1.0 - alpha) / a0).toFloat()
    }

    private fun zeroFilterAndEnvelopeStates() {
        subZ1L = 0f
        subZ2L = 0f
        subZ1R = 0f
        subZ2R = 0f
        mudZ1L = 0f
        mudZ2L = 0f
        mudZ1R = 0f
        mudZ2R = 0f
        midPresZ1 = 0f
        midPresZ2 = 0f
        midAirZ1 = 0f
        midAirZ2 = 0f
        sidePresZ1 = 0f
        sidePresZ2 = 0f
        sideAirZ1 = 0f
        sideAirZ2 = 0f
        deZ1L = 0f
        deZ2L = 0f
        deZ1R = 0f
        deZ2R = 0f
        deEnv = 0f
        limiterEnv = 0f
        slowRmsPower = 0f
        slowLowMidPower = 0f
        lowMidLpL = 0f
        lowMidLpR = 0f
        adaptivePowerInitialized = false
        currentDriveTrimDb = 0f
        currentMudTiltDb = 0f
        currentExcursionCutDb = 0f
        adaptiveDriveTrimDb = 0f
        adaptiveMudTiltDb = 0f
        speakerExcursionCutDb = 0f
        currentAdaptiveMakeupLinear = makeupLinear
        currentMudTiltSubScale = 0f
        currentExcursionSubScale = 0f
        adaptiveUpdateCounter = 0
        excZ1L = 0f
        excZ2L = 0f
        excZ1R = 0f
        excZ2R = 0f
        excursionPower = 0f
    }

    private fun softLimit(sample: Float): Float {
        val x = sanitizeFinite(sample)
        val absX = abs(x)
        if (absX <= softClipKnee) return x
        val headroom = (ceilingLinear - softClipKnee).coerceAtLeast(1e-4f)
        val excess = (absX - softClipKnee) / headroom
        val shaped = softClipKnee + headroom * tanh(excess.toDouble()).toFloat()
        val clamped = shaped.coerceAtMost(ceilingLinear)
        return if (x < 0f) -clamped else clamped
    }

    private fun floatToPcm16Dithered(sample: Float): Short {
        val r1 = nextUniformFloat()
        val r2 = nextUniformFloat()
        val tpdfLsb = r1 - r2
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

    private companion object {
        // Primitive filter coefficients & states only (zero delay buffers).
        const val ESTIMATED_STATE_BYTES = 448L
        const val ADAPTIVE_UPDATE_INTERVAL_FRAMES = 64
    }
}
