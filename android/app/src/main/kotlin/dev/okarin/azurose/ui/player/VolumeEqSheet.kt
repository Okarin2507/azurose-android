package dev.okarin.azurose.ui.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.okarin.azurose.media.PlaybackHub
import dev.okarin.azurose.media.UsbStatus
import dev.okarin.azurose.ui.CrossfadeControl
import dev.okarin.azurose.ui.LocalEnv
import dev.okarin.azurose.ui.PeqQuickControls
import dev.okarin.azurose.ui.ReplayGainControl
import dev.okarin.azurose.ui.UsbDacControl
import dev.okarin.azurose.ui.components.ControlSlider
import dev.okarin.azurose.ui.components.SectionTitle
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.Space
import dev.okarin.azurose.ui.theme.tabular
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Material 3 bottom sheet opened from the player: DAC hardware volume (when Direct USB owns the DAC)
 * or system media volume on top, with Parametric EQ, ReplayGain, Crossfade, and USB DAC controls below.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VolumeEqSheet(onDismiss: () -> Unit) {
    val env = LocalEnv.current
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val usb by PlaybackHub.usb.collectAsStateWithLifecycle()
    val usbVol by PlaybackHub.usbVolume.collectAsStateWithLifecycle()
    val directOwned = usb is UsbStatus.Active || usb is UsbStatus.Ready

    val audio = remember(context) { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val max = remember(audio) { audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }
    val scope = rememberCoroutineScope()
    var volume by remember { mutableIntStateOf(audio.getStreamVolume(AudioManager.STREAM_MUSIC)) }
    var hwSlider by remember { mutableFloatStateOf(usbVol?.normalized ?: 0.5f) }
    var systemDragging by remember { mutableStateOf(false) }
    var usbDragging by remember { mutableStateOf(false) }
    var systemWrite by remember { mutableStateOf<Job?>(null) }
    var usbWrite by remember { mutableStateOf<Job?>(null) }

    fun writeSystemVolume(level: Int) {
        try {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0)
        } catch (_: SecurityException) {
            // Some devices refuse while Do Not Disturb is on; the slider re-syncs on reopen.
        }
    }

    fun scheduleSystemVolume(level: Int) {
        systemWrite?.cancel()
        systemWrite = scope.launch {
            delay(60)
            writeSystemVolume(level)
        }
    }

    fun scheduleUsbVolume(normalized: Float) {
        usbWrite?.cancel()
        usbWrite = scope.launch {
            delay(60)
            env.playback.setUsbVolume(normalized)
        }
    }

    // Dragging owns the slider: hardware / system echoes must not fight the local draft.
    LaunchedEffect(audio) {
        val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (!systemDragging) volume = current
    }
    LaunchedEffect(usbVol?.normalized) {
        val current = usbVol?.normalized ?: return@LaunchedEffect
        if (!usbDragging) hwSlider = current
    }
    // Re-read when the sheet opens, and follow the hardware volume keys while it is showing.
    DisposableEffect(context, audio) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!systemDragging) volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            }
        }
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                if (!systemDragging) volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            }
        }
        context.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer)
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter("android.media.VOLUME_CHANGED_ACTION"),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        onDispose {
            context.contentResolver.unregisterContentObserver(observer)
            context.unregisterReceiver(receiver)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = Space.Gutter)
                .padding(bottom = Space.Xl),
            verticalArrangement = Arrangement.spacedBy(Space.M),
        ) {
            if (directOwned) {
                val hw = usbVol
                if (hw != null) {
                    SectionTitle("DAC hardware volume")
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.S)) {
                        Icon(
                            if (hwSlider <= 0.001f) AppIcons.VolumeOff else AppIcons.VolumeUp,
                            contentDescription = null,
                            tint = scheme.primary,
                            modifier = Modifier.size(Dimens.IconMd),
                        )
                        ControlSlider(
                            value = hwSlider,
                            onValueChange = { v ->
                                usbDragging = true
                                hwSlider = v
                                // FFI / AudioManager writes are throttled; the release commits at once.
                                scheduleUsbVolume(v)
                            },
                            valueRange = 0f..1f,
                            onValueChangeFinished = {
                                usbDragging = false
                                usbWrite?.cancel()
                                env.playback.setUsbVolume(hwSlider)
                            },
                            modifier = Modifier
                                .weight(1f)
                                .semantics { contentDescription = "DAC hardware volume" },
                        )
                        Text(
                            String.format(Locale.US, "%.1f dB", hw.userDb),
                            modifier = Modifier.widthIn(min = 60.dp),
                            color = scheme.primary,
                            style = MaterialTheme.typography.labelLarge.tabular(),
                            textAlign = TextAlign.End,
                        )
                    }
                    if (kotlin.math.abs(hw.replayGainDb) > 0.01f) {
                        Text(
                            String.format(
                                Locale.US,
                                "HW ReplayGain %+.1f dB -> effective %.1f dB · PCM bit-perfect",
                                hw.replayGainDb,
                                hw.currentDb,
                            ),
                            color = scheme.tertiary,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Text(
                        "Direct DAC hardware volume; PCM stays bit-perfect.",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    SectionTitle("DAC output · fixed level")
                    Text(
                        "No DAC hardware volume. Adjust level on the DAC.",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            } else {
                SectionTitle("Volume")
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.S)) {
                    Icon(
                        if (volume == 0) AppIcons.VolumeOff else AppIcons.VolumeUp,
                        contentDescription = null,
                        tint = scheme.primary,
                        modifier = Modifier.size(Dimens.IconMd),
                    )
                    ControlSlider(
                        value = volume.toFloat(),
                        onValueChange = { v ->
                            val level = v.roundToInt().coerceIn(0, max)
                            if (level != volume) {
                                systemDragging = true
                                volume = level
                                scheduleSystemVolume(level)
                            }
                        },
                        valueRange = 0f..max.toFloat(),
                        steps = (max - 1).coerceAtLeast(0),
                        onValueChangeFinished = {
                            systemDragging = false
                            systemWrite?.cancel()
                            writeSystemVolume(volume)
                        },
                        modifier = Modifier
                            .weight(1f)
                            .semantics { contentDescription = "Media volume" },
                    )
                    Text(
                        "${volume * 100 / max}%",
                        modifier = Modifier.widthIn(min = 44.dp),
                        color = scheme.onSurface,
                        style = MaterialTheme.typography.labelLarge.tabular(),
                        textAlign = TextAlign.End,
                    )
                }
            }
            HorizontalDivider(color = scheme.outlineVariant)
            SectionTitle("Parametric EQ")
            PeqQuickControls(
                onOpenFullEditor = {
                    onDismiss()
                    env.nav.openEqualizer()
                },
            )
            HorizontalDivider(color = scheme.outlineVariant)
            SectionTitle("Audio")
            ReplayGainControl()
            HorizontalDivider(color = scheme.outlineVariant)
            CrossfadeControl()
            HorizontalDivider(color = scheme.outlineVariant)
            UsbDacControl()
        }
    }
}
