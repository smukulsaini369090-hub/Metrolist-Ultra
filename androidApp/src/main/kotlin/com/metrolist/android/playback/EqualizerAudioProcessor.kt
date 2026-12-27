package com.metrolist.android.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.metrolist.shared.equalizer.AudioSpectrumMeter
import com.metrolist.shared.equalizer.EqualizerConfiguration
import com.metrolist.shared.equalizer.EqualizerProfile
import com.metrolist.shared.equalizer.EqualizerProfiles
import com.metrolist.shared.equalizer.MAX_AUDIO_BOOST_DB
import com.metrolist.shared.equalizer.MIN_AUDIO_PREAMP_DB
import com.metrolist.shared.equalizer.ParametricEqualizer
import java.nio.ByteBuffer

/** Supports both 32-bit float and 16-bit PCM while bypassing unsupported formats cleanly. */
@OptIn(UnstableApi::class)
internal class EqualizerAudioProcessor(
    private val configuration: () -> EqualizerConfiguration = { EqualizerProfiles.configuration },
) : BaseAudioProcessor() {
    constructor(outputBoostDb: () -> Float, activeProfile: () -> EqualizerProfile?) :
        this({ EqualizerConfiguration(activeProfile(), outputBoostDb().toDouble()) })

    private var equalizer: ParametricEqualizer? = null
    private var samples = ShortArray(0)
    private var floatSamples = FloatArray(0)
    private var isFloatEncoding = false
    private var pendingInput = AudioProcessor.EMPTY_BUFFER
    private var pendingOutput = AudioProcessor.EMPTY_BUFFER
    private val passthrough = PassthroughView()

    @Volatile private var configuredFormat = AudioProcessor.AudioFormat.NOT_SET

    @Volatile private var gainReductionDb = 0f

    fun diagnosticDetails(): Map<String, String> =
        mapOf(
            "eqSampleRate" to configuredFormat.sampleRate.toString(),
            "eqChannels" to configuredFormat.channelCount.toString(),
            "eqEncoding" to configuredFormat.encoding.toString(),
            "eqGainReductionDb" to gainReductionDb.toString(),
        )

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        configuredFormat = inputAudioFormat
        val validEncoding =
            inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT ||
                inputAudioFormat.encoding == C.ENCODING_PCM_16BIT
        if (!validEncoding || inputAudioFormat.channelCount <= 0 || inputAudioFormat.sampleRate <= 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        isFloatEncoding = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        equalizer = ParametricEqualizer(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (pendingOutput.hasRemaining()) return
        if (pendingInput !== AudioProcessor.EMPTY_BUFFER) {
            pendingInput.position(pendingInput.limit())
            pendingInput = AudioProcessor.EMPTY_BUFFER
            pendingOutput = AudioProcessor.EMPTY_BUFFER
        }
        val size = inputBuffer.remaining()
        if (size == 0) return
        val eq = equalizer
        val current = configuration()
        eq?.update(current.profile)
        val boostDb = current.preampDb.coerceIn(MIN_AUDIO_PREAMP_DB, MAX_AUDIO_BOOST_DB)

        if (isFloatEncoding) {
            val count = size / 4
            if (count <= 0) return
            val bypassCandidate = (eq == null || eq.canBypassUnityFloat(boostDb)) && !AudioSpectrumMeter.hasConsumers.value
            if (bypassCandidate && allFloatInUnitRange(inputBuffer, count)) {
                gainReductionDb = 0f
                pendingInput = inputBuffer
                pendingOutput = passthrough.of(inputBuffer)
                return
            }
            if (floatSamples.size < count) floatSamples = FloatArray(count)
            val output = replaceOutputBuffer(count * 4)
            output.order(inputBuffer.order())
            inputBuffer.asFloatBuffer().get(floatSamples, 0, count)
            inputBuffer.position(inputBuffer.limit())
            if (eq != null) {
                eq.processPcmFloat(floatSamples, count, boostDb)
            }
            val currentGr = eq?.gainReductionDb?.toFloat() ?: 0f
            gainReductionDb = currentGr
            AudioSpectrumMeter.accept(
                floatSamples,
                count,
                inputAudioFormat.channelCount,
                inputAudioFormat.sampleRate,
                currentGr,
            )
            output.asFloatBuffer().put(floatSamples, 0, count)
            output.position(count * 4)
            output.flip()
            return
        }

        if ((eq == null || eq.canBypassPcm16(boostDb)) && !AudioSpectrumMeter.hasConsumers.value) {
            gainReductionDb = 0f
            pendingInput = inputBuffer
            pendingOutput = passthrough.of(inputBuffer)
            return
        }
        val output = replaceOutputBuffer(size)
        val count = size / 2
        if (samples.size < count) samples = ShortArray(count)
        // Media3 PCM buffers use native byte order, which the short views inherit.
        inputBuffer.asShortBuffer().get(samples, 0, count)
        inputBuffer.position(inputBuffer.limit())
        if (eq != null) {
            eq.processPcm16(samples, count, boostDb)
        }
        gainReductionDb = eq?.gainReductionDb?.toFloat() ?: 0f
        AudioSpectrumMeter.accept(
            samples,
            count,
            inputAudioFormat.channelCount,
            inputAudioFormat.sampleRate,
            gainReductionDb,
        )
        output.asShortBuffer().put(samples, 0, count)
        output.position(count * 2)
        output.flip()
    }

    private fun allFloatInUnitRange(
        buffer: ByteBuffer,
        count: Int,
    ): Boolean {
        val base = buffer.position()
        for (i in 0 until count) {
            val s = buffer.getFloat(base + i * 4)
            if (!s.isFinite() || s !in -1f..1f) return false
        }
        return true
    }

    override fun getOutput(): ByteBuffer {
        if (pendingInput !== AudioProcessor.EMPTY_BUFFER) {
            super.getOutput()
            return pendingOutput
        }
        return super.getOutput()
    }

    override fun isEnded(): Boolean = super.isEnded() && !pendingOutput.hasRemaining()

    override fun onQueueEndOfStream() {
        if (!pendingOutput.hasRemaining() && pendingInput !== AudioProcessor.EMPTY_BUFFER) {
            pendingInput.position(pendingInput.limit())
            pendingInput = AudioProcessor.EMPTY_BUFFER
            pendingOutput = AudioProcessor.EMPTY_BUFFER
        }
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        pendingInput = AudioProcessor.EMPTY_BUFFER
        pendingOutput = AudioProcessor.EMPTY_BUFFER
        equalizer?.reset()
    }

    override fun onReset() {
        pendingInput = AudioProcessor.EMPTY_BUFFER
        pendingOutput = AudioProcessor.EMPTY_BUFFER
        passthrough.reset()
        equalizer = null
        configuredFormat = AudioProcessor.AudioFormat.NOT_SET
        gainReductionDb = 0f
    }
}
