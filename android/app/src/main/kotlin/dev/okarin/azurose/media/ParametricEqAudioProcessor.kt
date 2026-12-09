package dev.okarin.azurose.media

import android.annotation.SuppressLint
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt
import uniffi.azurose_ffi.PeqBandDto
import uniffi.azurose_ffi.PeqFilterTypeDto

data class PeqConfig(
    val enabled: Boolean = false,
    val effectivePreampDb: Double = 0.0,
    val bands: List<PeqBandDto> = emptyList(),
)

/**
 * Real-time double-precision biquad Parametric EQ processor for standard (AudioFlinger) playback.
 * Uses Transposed Direct Form II (TDF-II) filters with RBJ Audio EQ Cookbook coefficients matching
 * `azurose-core::peq`. Bypassed in Direct USB bit-perfect mode.
 */
@OptIn(UnstableApi::class)
class ParametricEqAudioProcessor : BaseAudioProcessor() {
    @Volatile
    private var pendingConfig: PeqConfig = PeqConfig()

    private var appliedConfig: PeqConfig? = null
    private var configuredRate: Int = 0
    private var configuredChannels: Int = 0

    private var activeCount: Int = 0
    private var preampLinear: Double = 1.0
    private var b0 = DoubleArray(0)
    private var b1 = DoubleArray(0)
    private var b2 = DoubleArray(0)
    private var a1 = DoubleArray(0)
    private var a2 = DoubleArray(0)

    private var z1 = DoubleArray(0)
    private var z2 = DoubleArray(0)
    private var stateChannels: Int = 0

    fun setConfig(config: PeqConfig) {
        if (config != pendingConfig) {
            pendingConfig = config
        }
    }

    @SuppressLint("SwitchIntDef")
    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.sampleRate <= 0 || inputAudioFormat.channelCount <= 0) {
            return AudioFormat.NOT_SET
        }
        return when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT,
            C.ENCODING_PCM_24BIT,
            C.ENCODING_PCM_32BIT,
            C.ENCODING_PCM_FLOAT -> inputAudioFormat
            else -> AudioFormat.NOT_SET
        }
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        z1.fill(0.0)
        z2.fill(0.0)
    }

    override fun onReset() {
        appliedConfig = null
        configuredRate = 0
        configuredChannels = 0
        activeCount = 0
        stateChannels = 0
        preampLinear = 1.0
        b0 = DoubleArray(0)
        b1 = DoubleArray(0)
        b2 = DoubleArray(0)
        a1 = DoubleArray(0)
        a2 = DoubleArray(0)
        z1 = DoubleArray(0)
        z2 = DoubleArray(0)
    }

    @SuppressLint("SwitchIntDef")
    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return

        val cfg = pendingConfig
        val rate = inputAudioFormat.sampleRate
        val channels = inputAudioFormat.channelCount
        if (cfg != appliedConfig || rate != configuredRate || channels != configuredChannels) {
            rebuildCoeffs(cfg, rate, channels)
        }

        val out = replaceOutputBuffer(size)
        val preampDb = if (cfg.effectivePreampDb.isFinite()) cfg.effectivePreampDb.coerceIn(-24.0, 12.0) else 0.0
        if (!cfg.enabled || (activeCount == 0 && abs(preampDb) < 1e-4)) {
            out.put(inputBuffer)
            out.flip()
            return
        }

        val src = inputBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        out.order(ByteOrder.LITTLE_ENDIAN)
        val frameBytes = inputAudioFormat.bytesPerFrame.coerceAtLeast(1)

        when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT -> while (src.remaining() >= frameBytes) {
                for (ch in 0 until channels) {
                    val s = processSample(src.short.toDouble(), ch, channels)
                    out.putShort(s.roundToInt().coerceIn(-32_768, 32_767).toShort())
                }
            }
            C.ENCODING_PCM_24BIT -> while (src.remaining() >= frameBytes) {
                for (ch in 0 until channels) {
                    val byte0 = src.get().toInt() and 0xFF
                    val byte1 = src.get().toInt() and 0xFF
                    val byte2 = src.get().toInt() // sign-carrying MSB
                    val sample = ((byte2 shl 16) or (byte1 shl 8) or byte0).toDouble()
                    val scaled = processSample(sample, ch, channels)
                        .roundToInt()
                        .coerceIn(-8_388_608, 8_388_607)
                    out.put(scaled.toByte())
                    out.put((scaled shr 8).toByte())
                    out.put((scaled shr 16).toByte())
                }
            }
            C.ENCODING_PCM_32BIT -> while (src.remaining() >= frameBytes) {
                for (ch in 0 until channels) {
                    val s = processSample(src.int.toDouble(), ch, channels)
                    val scaled = s.roundToLong().coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                    out.putInt(scaled)
                }
            }
            C.ENCODING_PCM_FLOAT -> while (src.remaining() >= frameBytes) {
                for (ch in 0 until channels) {
                    val f = processSample(src.float.toDouble(), ch, channels).toFloat()
                    out.putFloat(if (f.isFinite()) f else 0f)
                }
            }
        }
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    private fun processSample(input: Double, channel: Int, channels: Int): Double {
        var x = input * preampLinear
        val count = activeCount
        for (band in 0 until count) {
            val idx = band * channels + channel
            val y = b0[band] * x + z1[idx]
            val nz1 = b1[band] * x - a1[band] * y + z2[idx]
            val nz2 = b2[band] * x - a2[band] * y
            z1[idx] = if (nz1.isFinite()) nz1 else 0.0
            z2[idx] = if (nz2.isFinite()) nz2 else 0.0
            x = y
        }
        return if (x.isFinite()) x else 0.0
    }

    private fun rebuildCoeffs(cfg: PeqConfig, sampleRate: Int, channels: Int) {
        val rateChanged = sampleRate != configuredRate || channels != configuredChannels
        appliedConfig = cfg
        configuredRate = sampleRate
        configuredChannels = channels

        if (!cfg.enabled || sampleRate <= 0 || channels <= 0) {
            activeCount = 0
            preampLinear = 1.0
            z1.fill(0.0)
            z2.fill(0.0)
            return
        }

        val preampDb = if (cfg.effectivePreampDb.isFinite()) cfg.effectivePreampDb.coerceIn(-24.0, 12.0) else 0.0
        preampLinear = 10.0.pow(preampDb / 20.0)

        val fs = sampleRate.toDouble()
        val maxBands = minOf(cfg.bands.size, MAX_BANDS)
        val tmpB0 = DoubleArray(maxBands)
        val tmpB1 = DoubleArray(maxBands)
        val tmpB2 = DoubleArray(maxBands)
        val tmpA1 = DoubleArray(maxBands)
        val tmpA2 = DoubleArray(maxBands)
        var count = 0

        for (i in 0 until maxBands) {
            val band = cfg.bands[i]
            if (!band.enabled) continue
            val freq = if (band.freqHz.isFinite()) band.freqHz.coerceIn(20.0, 20_000.0) else 1000.0
            if (freq >= fs * 0.495) continue

            val usesGain = band.filterType == PeqFilterTypeDto.PK ||
                band.filterType == PeqFilterTypeDto.LS ||
                band.filterType == PeqFilterTypeDto.HS
            val gain = if (!usesGain) 0.0 else if (band.gainDb.isFinite()) band.gainDb.coerceIn(-24.0, 24.0) else 0.0
            if (usesGain && abs(gain) < 1e-4) continue

            val defaultQ = if (band.filterType == PeqFilterTypeDto.PK) 1.0 else 0.707
            val q = if (band.q.isFinite()) band.q.coerceIn(0.1, 20.0) else defaultQ

            val w0 = 2.0 * PI * freq / fs
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)
            val alpha = sinW0 / (2.0 * q)

            val rawB0: Double
            val rawB1: Double
            val rawB2: Double
            val rawA0: Double
            val rawA1: Double
            val rawA2: Double

            when (band.filterType) {
                PeqFilterTypeDto.PK -> {
                    val a = 10.0.pow(gain / 40.0)
                    rawB0 = 1.0 + alpha * a
                    rawB1 = -2.0 * cosW0
                    rawB2 = 1.0 - alpha * a
                    rawA0 = 1.0 + alpha / a
                    rawA1 = -2.0 * cosW0
                    rawA2 = 1.0 - alpha / a
                }
                PeqFilterTypeDto.LS -> {
                    val a = 10.0.pow(gain / 40.0)
                    val beta = 2.0 * sqrt(a) * alpha
                    rawB0 = a * ((a + 1.0) - (a - 1.0) * cosW0 + beta)
                    rawB1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cosW0)
                    rawB2 = a * ((a + 1.0) - (a - 1.0) * cosW0 - beta)
                    rawA0 = (a + 1.0) + (a - 1.0) * cosW0 + beta
                    rawA1 = -2.0 * ((a - 1.0) + (a + 1.0) * cosW0)
                    rawA2 = (a + 1.0) + (a - 1.0) * cosW0 - beta
                }
                PeqFilterTypeDto.HS -> {
                    val a = 10.0.pow(gain / 40.0)
                    val beta = 2.0 * sqrt(a) * alpha
                    rawB0 = a * ((a + 1.0) + (a - 1.0) * cosW0 + beta)
                    rawB1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0)
                    rawB2 = a * ((a + 1.0) + (a - 1.0) * cosW0 - beta)
                    rawA0 = (a + 1.0) - (a - 1.0) * cosW0 + beta
                    rawA1 = 2.0 * ((a - 1.0) - (a + 1.0) * cosW0)
                    rawA2 = (a + 1.0) - (a - 1.0) * cosW0 - beta
                }
                PeqFilterTypeDto.LP -> {
                    val half = (1.0 - cosW0) * 0.5
                    rawB0 = half
                    rawB1 = 1.0 - cosW0
                    rawB2 = half
                    rawA0 = 1.0 + alpha
                    rawA1 = -2.0 * cosW0
                    rawA2 = 1.0 - alpha
                }
                PeqFilterTypeDto.HP -> {
                    val half = (1.0 + cosW0) * 0.5
                    rawB0 = half
                    rawB1 = -(1.0 + cosW0)
                    rawB2 = half
                    rawA0 = 1.0 + alpha
                    rawA1 = -2.0 * cosW0
                    rawA2 = 1.0 - alpha
                }
            }

            if (!rawA0.isFinite() || abs(rawA0) < 1e-18) continue
            val invA0 = 1.0 / rawA0
            tmpB0[count] = rawB0 * invA0
            tmpB1[count] = rawB1 * invA0
            tmpB2[count] = rawB2 * invA0
            tmpA1[count] = rawA1 * invA0
            tmpA2[count] = rawA2 * invA0
            count++
        }

        val countChanged = count != activeCount || channels != stateChannels
        activeCount = count
        b0 = tmpB0
        b1 = tmpB1
        b2 = tmpB2
        a1 = tmpA1
        a2 = tmpA2

        val needed = count * channels
        if (z1.size != needed) {
            z1 = DoubleArray(needed)
            z2 = DoubleArray(needed)
            stateChannels = channels
        } else if (rateChanged || countChanged) {
            z1.fill(0.0)
            z2.fill(0.0)
            stateChannels = channels
        }
    }

    private companion object {
        const val MAX_BANDS = 32
    }
}
