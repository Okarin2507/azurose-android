package dev.okarin.azurose.media

import android.content.Context
import android.os.Handler
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import dev.okarin.azurose.media.dsd.DsdExtractorsFactory
import dev.okarin.azurose.media.dsd.DsdPcmAudioRenderer
import uniffi.azurose_ffi.dsdPcmRate as rustDsdPcmRate

/**
 * An ExoPlayer with its own PEQ and ReplayGain processors (processors cannot be shared between sinks).
 * [usbDirect]: true when backed by [UsbDirectAudioSink] (userspace UAC1/UAC2 bit-perfect driver,
 * bypassing Android's AudioFlinger, mixer, PEQ and ReplayGain completely).
 */
class PlayerHandle(
    val exo: ExoPlayer,
    val parametricEq: ParametricEqAudioProcessor,
    val replayGain: ReplayGainAudioProcessor,
    val usbDirect: Boolean,
)

/**
 * Builds the music players. A Direct USB player swaps the sink for [UsbDirectAudioSink] so
 * bit-perfect PCM goes straight to our Rust USBFS driver.
 */
@UnstableApi
class PlayerFactory(private val context: Context) {

    fun create(
        handlesAudioFocus: Boolean,
        usbDirectSink: AudioSink? = null,
        dsdPcmRate: (dsdRate: Int, channels: Int) -> Int = ::defaultDsdPcmRate,
    ): PlayerHandle {
        val parametricEq = ParametricEqAudioProcessor()
        val replayGain = ReplayGainAudioProcessor()
        val isUsbDirect = usbDirectSink != null
        val renderers = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = usbDirectSink ?: DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf(parametricEq, replayGain))
                .build()

            // MediaCodecAudioRenderer (from super) takes DSD first when the sink accepts it directly
            // (codec bypass); otherwise the DSD -> PCM renderer, bound to the same sink, decodes it.
            override fun buildAudioRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink,
                eventHandler: Handler,
                eventListener: AudioRendererEventListener,
                out: ArrayList<Renderer>,
            ) {
                super.buildAudioRenderers(
                    context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
                    audioSink, eventHandler, eventListener, out,
                )
                out.add(DsdPcmAudioRenderer(eventHandler, eventListener, audioSink, dsdPcmRate))
            }
        }
        val player = ExoPlayer.Builder(context, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(context, DsdExtractorsFactory()))
            .setAudioAttributes(MUSIC, handlesAudioFocus)
            // When our USB driver claims the DAC, Linux detaches snd-usb-audio which makes Android
            // broadcast AUDIO_BECOMING_NOISY; Direct USB handles physical unplug via UsbManager
            // ACTION_USB_DEVICE_DETACHED instead. Every other connect/disconnect pause (both modes)
            // comes from AudioRouteWatcher in PlaybackCoordinator.
            .setHandleAudioBecomingNoisy(!isUsbDirect)
            .setWakeMode(C.WAKE_MODE_LOCAL) // keep the CPU awake with the screen off
            .build()
        return PlayerHandle(player, parametricEq, replayGain, isUsbDirect)
    }

    companion object {
        val MUSIC: AudioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
    }
}

/** Cap for DSD -> PCM decoding: keeps DSD's ultrasonic noise out of the output (DSD64 -> 176.4 kHz). */
private const val DSD_PCM_MAX_RATE = 176_400u

/** The PCM rate DSD is decoded to for AudioFlinger outputs; 0 when the DSD rate is unsupported. */
@Suppress("UNUSED_PARAMETER")
fun defaultDsdPcmRate(dsdRate: Int, channels: Int): Int =
    if (dsdRate <= 0) 0 else rustDsdPcmRate(dsdRate.toUInt(), DSD_PCM_MAX_RATE, emptyList()).toInt()
