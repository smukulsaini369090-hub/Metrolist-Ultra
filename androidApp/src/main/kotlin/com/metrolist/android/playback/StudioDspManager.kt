/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.audiofx.DynamicsProcessing
import android.os.Build
import com.metrolist.shared.audio.AudioRouteCategory
import com.metrolist.shared.audio.AudiophileAutopilot
import com.metrolist.shared.audio.SongAcousticProfile
import com.metrolist.shared.equalizer.EqualizerProfiles
import com.metrolist.shared.settings.StudioDspPreset
import timber.log.Timber
import kotlin.math.abs
import kotlin.math.ln

private const val TAG = "StudioDspManager"
private const val DSP_PRIORITY = 0
private const val PRE_EQ_BAND_COUNT = 10
private const val MBC_BAND_COUNT = 3
private const val LIMITER_ATTACK_MS = 1.5f
private const val LIMITER_RELEASE_MS = 60f
private const val LIMITER_RATIO = 10f
private const val LIMITER_THRESHOLD_DB = -0.3f
private const val LIMITER_SUB_BASS_THRESHOLD_DB = -0.6f
private const val LIMITER_CONCERT_HALL_CEILING_DB = -0.1f
private const val MAX_DSP_GAIN_DB = 15f
private const val MIN_DSP_GAIN_DB = -15f

private val ISO_BAND_FREQUENCIES_HZ =
    floatArrayOf(31.25f, 62.5f, 125f, 250f, 500f, 1_000f, 2_000f, 4_000f, 8_000f, 16_000f)
private val ISO_BAND_CUTOFFS_HZ =
    floatArrayOf(44f, 88f, 177f, 355f, 710f, 1_420f, 2_840f, 5_680f, 11_360f, 20_000f)
private val MBC_CUTOFFS_HZ = floatArrayOf(180f, 2_400f, 20_000f)

// Universal non-harsh curves tuned across phones, tablets, BT earbuds, soundbars, and cars.
private val VOCAL_CLARITY_GAINS_DB = floatArrayOf(-0.5f, -0.5f, 0f, -1.0f, 0.5f, 0.8f, 1.2f, 1.2f, 0.8f, 0.8f)
private val DEEP_SUB_BASS_GAINS_DB = floatArrayOf(3.5f, 3.0f, 1.2f, -0.8f, 0f, 0f, 0f, 0.3f, 0.6f, 0.4f)
private val CAR_CABIN_GAINS_DB = floatArrayOf(1.5f, 1.8f, 0.5f, -0.8f, 0.2f, 0.6f, 1.2f, 1.0f, 0.6f, 0.5f)
private val CONCERT_HALL_GAINS_DB = floatArrayOf(0.4f, 0.3f, 0f, -0.6f, 0f, 0.4f, 0.8f, 0.6f, 0.4f, 0.3f)
private val CONCERT_HALL_CAR_GAINS_DB = floatArrayOf(0.8f, 0.8f, -0.2f, -1.0f, 0.2f, 0.6f, 1.0f, 0.8f, 0.5f, 0.3f)
private val FLAT_GAINS_DB = FloatArray(PRE_EQ_BAND_COUNT)

/**
 * Studio-grade parametric DSP controller backed by Android's native [DynamicsProcessing] (API 28+).
 * Provides a 10-band Pre-EQ, 3-band Multi-Band Compressor, and Peak Limiter attached directly to
 * ExoPlayer's `audioSessionId`, plus Android 14+ USB DAC bit-perfect mixer negotiation when Pure Direct is on.
 */
internal class StudioDspManager(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)

    private var activeSessionId: Int = 0
    private var dynamicsProcessing: DynamicsProcessing? = null
    private var unavailableForSessionId: Int? = null
    private var preferredBitPerfectDevice: AudioDeviceInfo? = null
    private var preferredBitPerfectAttributes: AudioAttributes? = null

    fun attachToSession(
        audioSessionId: Int,
        sampleRateHz: Int? = null,
    ) {
        val normalized = audioSessionId.coerceAtLeast(0)
        if (normalized == activeSessionId && (dynamicsProcessing != null || unavailableForSessionId == normalized)) {
            applyCurrentSettings(sampleRateHz)
            return
        }
        releaseEffect()
        activeSessionId = normalized
        unavailableForSessionId = null
        val canAttachEffect =
            normalized > 0 &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                !AudiophileAutopilot.effectivePureDirect() &&
                AudiophileAutopilot.effectiveDspEnabled()
        if (canAttachEffect) {
            createEffect(normalized)
        }
        applyCurrentSettings(sampleRateHz)
    }

    fun applyCurrentSettings(sampleRateHz: Int? = null) {
        val pureDirect = AudiophileAutopilot.effectivePureDirect()
        val bitPerfectEligible = AudiophileAutopilot.effectiveBitPerfectEligible()
        val dspEnabled = !pureDirect && AudiophileAutopilot.effectiveDspEnabled()
        val preset = AudiophileAutopilot.effectivePreset()
        val concertHallActive = AudiophileAutopilot.effectiveConcertHallParams().enabled
        val crystalActive = AudiophileAutopilot.effectiveCrystalClarityParams().enabled

        if (crystalActive) {
            // Crystal Clarity owns 100% of EQ, de-essing, and -0.3 dBFS peak limiting in 32-bit float.
            updateUsbBitPerfectRouting(false, sampleRateHz)
            releaseEffect()
            Timber.tag(TAG).d("applyDSP bypassed hardware DynamicsProcessing while Crystal Clarity is active")
            return
        }

        updateUsbBitPerfectRouting(bitPerfectEligible, sampleRateHz)
        Timber.tag(TAG).d(
            "applyDSP pureDirect=%b bitPerfect=%b dspEnabled=%b preset=%s hall=%b route=%s rate=%s",
            pureDirect,
            bitPerfectEligible,
            dspEnabled,
            preset,
            concertHallActive,
            AudiophileAutopilot.state.value.activeRoute.category,
            sampleRateHz?.toString() ?: "auto",
        )

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (!dspEnabled) {
            releaseEffect()
            return
        }
        if (activeSessionId > 0 && unavailableForSessionId == activeSessionId) {
            return
        }
        val fx = dynamicsProcessing
        if (fx == null) {
            if (activeSessionId > 0) {
                createEffect(activeSessionId)
            } else {
                return
            }
        }
        val activeFx = dynamicsProcessing ?: return
        try {
            val gains = resolveGains(preset)
            val preEq =
                DynamicsProcessing.Eq(true, true, PRE_EQ_BAND_COUNT).apply {
                    for (i in 0 until PRE_EQ_BAND_COUNT) {
                        getBand(i).apply {
                            isEnabled = true
                            cutoffFrequency = ISO_BAND_CUTOFFS_HZ[i]
                            gain = gains[i].coerceIn(MIN_DSP_GAIN_DB, MAX_DSP_GAIN_DB)
                        }
                    }
                }
            activeFx.setPreEqAllChannelsTo(preEq)

            // Keep music dynamically uncompressed; reserve gentle MBC strictly for spoken podcasts.
            val enableMbc = AudiophileAutopilot.state.value.songProfile == SongAcousticProfile.PODCAST_SPEECH
            val mbc =
                DynamicsProcessing.Mbc(true, enableMbc, MBC_BAND_COUNT).apply {
                    for (i in 0 until MBC_BAND_COUNT) {
                        getBand(i).apply {
                            isEnabled = enableMbc
                            cutoffFrequency = MBC_CUTOFFS_HZ[i]
                            attackTime = if (i == 0) 12f else 6f
                            releaseTime = if (i == 0) 120f else 80f
                            ratio = 1.35f
                            threshold = -18f
                            kneeWidth = 6f
                            noiseGateThreshold = -72f
                            expanderRatio = 1f
                            preGain = 0f
                            postGain = 0f
                        }
                    }
                }
            activeFx.setMbcAllChannelsTo(mbc)

            // Raise emergency limiter ceiling to -0.1 dBFS while Concert Hall runs its own -0.3 dBFS soft limiter.
            val limiterThreshold =
                when {
                    concertHallActive -> LIMITER_CONCERT_HALL_CEILING_DB
                    preset == StudioDspPreset.DEEP_SUB_BASS -> LIMITER_SUB_BASS_THRESHOLD_DB
                    else -> LIMITER_THRESHOLD_DB
                }
            val limiter =
                DynamicsProcessing.Limiter(
                    true,
                    true,
                    0,
                    LIMITER_ATTACK_MS,
                    LIMITER_RELEASE_MS,
                    LIMITER_RATIO,
                    limiterThreshold,
                    0f,
                )
            activeFx.setLimiterAllChannelsTo(limiter)
            activeFx.enabled = true
        } catch (error: IllegalArgumentException) {
            markSessionUnavailableAndRelease(error)
        } catch (error: UnsupportedOperationException) {
            markSessionUnavailableAndRelease(error)
        } catch (error: RuntimeException) {
            markSessionUnavailableAndRelease(error)
        }
    }

    fun release() {
        releaseEffect()
        clearPreferredBitPerfectRouting()
        activeSessionId = 0
        unavailableForSessionId = null
    }

    private fun markSessionUnavailableAndRelease(error: Throwable) {
        if (unavailableForSessionId != activeSessionId) {
            unavailableForSessionId = activeSessionId
            Timber.tag(TAG).w(error, "DynamicsProcessing rejected by OEM HAL for sessionId=%d; degrading silently", activeSessionId)
        }
        releaseEffect()
    }

    private fun createEffect(sessionId: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (unavailableForSessionId == sessionId) return
        try {
            val config =
                DynamicsProcessing.Config
                    .Builder(
                        DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                        2,
                        true,
                        PRE_EQ_BAND_COUNT,
                        true,
                        MBC_BAND_COUNT,
                        false,
                        0,
                        true,
                    ).build()
            dynamicsProcessing = DynamicsProcessing(DSP_PRIORITY, sessionId, config)
        } catch (error: IllegalArgumentException) {
            dynamicsProcessing = null
            unavailableForSessionId = sessionId
            Timber.tag(TAG).w(error, "DynamicsProcessing unavailable for sessionId=%d", sessionId)
        } catch (error: UnsupportedOperationException) {
            dynamicsProcessing = null
            unavailableForSessionId = sessionId
            Timber.tag(TAG).w(error, "DynamicsProcessing unsupported for sessionId=%d", sessionId)
        } catch (error: RuntimeException) {
            dynamicsProcessing = null
            unavailableForSessionId = sessionId
            Timber.tag(TAG).w(error, "DynamicsProcessing failed on OEM HAL for sessionId=%d", sessionId)
        }
    }

    private fun releaseEffect() {
        val fx = dynamicsProcessing ?: return
        dynamicsProcessing = null
        try {
            fx.enabled = false
            fx.release()
        } catch (error: IllegalArgumentException) {
            Timber.tag(TAG).d(error, "Error disabling/releasing DynamicsProcessing")
        } catch (error: UnsupportedOperationException) {
            Timber.tag(TAG).d(error, "Error disabling/releasing DynamicsProcessing")
        } catch (error: RuntimeException) {
            Timber.tag(TAG).d(error, "Error disabling/releasing DynamicsProcessing")
        }
    }

    private fun resolveGains(preset: StudioDspPreset): FloatArray =
        when (preset) {
            StudioDspPreset.REFERENCE_FLAT -> FLAT_GAINS_DB
            StudioDspPreset.STUDIO_VOCAL_CLARITY -> VOCAL_CLARITY_GAINS_DB
            StudioDspPreset.DEEP_SUB_BASS -> DEEP_SUB_BASS_GAINS_DB
            StudioDspPreset.CAR_CABIN -> CAR_CABIN_GAINS_DB
            StudioDspPreset.CONCERT_HALL ->
                if (AudiophileAutopilot.state.value.activeRoute.category == AudioRouteCategory.CAR_AUTO) {
                    CONCERT_HALL_CAR_GAINS_DB
                } else {
                    CONCERT_HALL_GAINS_DB
                }
            StudioDspPreset.CUSTOM -> readCustomTenBandGains()
        }

    private fun readCustomTenBandGains(): FloatArray {
        val profile = EqualizerProfiles.selectedConfiguration.profile ?: return FLAT_GAINS_DB
        val activeBands = profile.bands.filter { it.enabled && it.frequency > 0.0 }
        if (activeBands.isEmpty()) return FLAT_GAINS_DB
        val preamp = (profile.preamp + (EqualizerProfiles.selectedConfiguration.preampDb)).toFloat()
        return FloatArray(PRE_EQ_BAND_COUNT) { idx ->
            val targetFreq = ISO_BAND_FREQUENCIES_HZ[idx].toDouble()
            val targetLog = ln(targetFreq)
            val nearest =
                activeBands.minByOrNull { abs(ln(it.frequency) - targetLog) }
            val gain = (nearest?.gain?.toFloat() ?: 0f) + preamp
            gain.coerceIn(MIN_DSP_GAIN_DB, MAX_DSP_GAIN_DB)
        }
    }

    private var preferredBitPerfectSampleRate: Int? = null

    private fun updateUsbBitPerfectRouting(
        bitPerfectEligible: Boolean,
        sampleRateHz: Int?,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            AudiophileAutopilot.updateUsbBitPerfectActive(false)
            return
        }
        val manager =
            audioManager ?: run {
                AudiophileAutopilot.updateUsbBitPerfectActive(false)
                return
            }
        if (!bitPerfectEligible) {
            clearPreferredBitPerfectRouting()
            return
        }
        runCatching {
            val usbOutput =
                manager
                    .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
            if (usbOutput == null) {
                clearPreferredBitPerfectRouting()
                return@runCatching
            }
            val targetRate = sampleRateHz?.takeIf { it > 0 }
            if (preferredBitPerfectDevice?.id == usbOutput.id &&
                (targetRate == null || preferredBitPerfectSampleRate == targetRate)
            ) {
                AudiophileAutopilot.updateUsbBitPerfectActive(true)
                return@runCatching
            }
            val attrs =
                AudioAttributes
                    .Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            val supportedBitPerfect =
                manager
                    .getSupportedMixerAttributes(usbOutput)
                    .filter { it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT }
            val bitPerfectMixer =
                targetRate?.let { rate ->
                    supportedBitPerfect.firstOrNull { it.format.sampleRate == rate }
                } ?: supportedBitPerfect.firstOrNull()
            if (bitPerfectMixer != null) {
                clearPreferredBitPerfectRouting()
                if (manager.setPreferredMixerAttributes(attrs, usbOutput, bitPerfectMixer)) {
                    preferredBitPerfectDevice = usbOutput
                    preferredBitPerfectAttributes = attrs
                    preferredBitPerfectSampleRate = bitPerfectMixer.format.sampleRate
                    AudiophileAutopilot.updateUsbBitPerfectActive(true)
                    Timber.tag(TAG).i(
                        "Enabled bit-perfect USB DAC mixer on %s (%d Hz)",
                        usbOutput.productName,
                        bitPerfectMixer.format.sampleRate,
                    )
                } else {
                    AudiophileAutopilot.updateUsbBitPerfectActive(false)
                }
            } else {
                clearPreferredBitPerfectRouting()
            }
        }.onFailure { error ->
            AudiophileAutopilot.updateUsbBitPerfectActive(false)
            Timber.tag(TAG).d(error, "Bit-perfect USB mixer negotiation skipped")
        }
    }

    private fun clearPreferredBitPerfectRouting() {
        AudiophileAutopilot.updateUsbBitPerfectActive(false)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val device = preferredBitPerfectDevice ?: return
        val attrs = preferredBitPerfectAttributes ?: return
        preferredBitPerfectDevice = null
        preferredBitPerfectAttributes = null
        preferredBitPerfectSampleRate = null
        runCatching {
            audioManager?.clearPreferredMixerAttributes(attrs, device)
        }.onFailure { error ->
            Timber.tag(TAG).d(error, "Failed to clear preferred USB mixer attributes")
        }
    }
}
