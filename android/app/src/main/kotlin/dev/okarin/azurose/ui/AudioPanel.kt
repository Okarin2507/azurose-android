package dev.okarin.azurose.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.okarin.azurose.media.BatteryOptimization
import dev.okarin.azurose.media.PlaybackHub
import dev.okarin.azurose.media.UsbDsdMode
import dev.okarin.azurose.media.UsbStatus
import dev.okarin.azurose.media.dsd.Dsd
import dev.okarin.azurose.ui.components.AppFilterChip
import dev.okarin.azurose.ui.components.AppOutlinedButton
import dev.okarin.azurose.ui.components.ControlSlider
import dev.okarin.azurose.ui.components.PrimaryButton
import dev.okarin.azurose.ui.components.SegmentedOptionsRow
import dev.okarin.azurose.ui.components.TonalButton
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.screens.Caption
import dev.okarin.azurose.ui.screens.SettingLabel
import dev.okarin.azurose.ui.screens.ToggleRow
import dev.okarin.azurose.ui.theme.Space
import dev.okarin.azurose.ui.theme.tabular
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import uniffi.azurose_ffi.UsbDsdTransport
import uniffi.azurose_ffi.UsbHardwareVolumeDto

/** ReplayGain mode picker (Off / Track / Album). */
@Composable
fun ReplayGainControl() {
    val env = LocalEnv.current
    val settings by env.library.settings.collectAsStateWithLifecycle()
    val s = settings ?: return
    Column(verticalArrangement = Arrangement.spacedBy(Space.S)) {
        SettingLabel("ReplayGain")
        SegmentedOptionsRow(
            options = listOf("no" to "Off", "track" to "Track", "album" to "Album"),
            selected = s.replayGain,
            onSelect = { env.library.setReplayGain(it) },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** Crossfade length 0..12 s (0 = off); applied when the slider is released. */
@Composable
fun CrossfadeControl() {
    val env = LocalEnv.current
    val scheme = MaterialTheme.colorScheme
    val settings by env.library.settings.collectAsStateWithLifecycle()
    val s = settings ?: return
    var seconds by remember(s.crossfadeSeconds) { mutableFloatStateOf(s.crossfadeSeconds.toFloat()) }
    val value = seconds.roundToInt().coerceIn(0, 12)

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.Xxs)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SettingLabel("Crossfade", Modifier.weight(1f))
            Text(
                if (value == 0) "Off" else "$value s",
                color = if (value == 0) scheme.onSurfaceVariant else scheme.primary,
                style = MaterialTheme.typography.labelLarge.tabular(),
            )
        }
        ControlSlider(
            value = seconds,
            onValueChange = { seconds = it },
            valueRange = 0f..12f,
            steps = 11,
            onValueChangeFinished = {
                val chosen = seconds.roundToInt().coerceIn(0, 12)
                env.library.setCrossfadeSeconds(chosen)
            },
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "Crossfade duration" },
        )
        Caption("Gapless albums stay untouched; off in Direct USB.")
    }
}

/** Direct USB DAC bit-perfect toggle and hardware status readout. */
@Composable
fun UsbDacControl() {
    val env = LocalEnv.current
    val scheme = MaterialTheme.colorScheme
    val settings by env.library.settings.collectAsStateWithLifecycle()
    val usb by PlaybackHub.usb.collectAsStateWithLifecycle()
    val usbVol by PlaybackHub.usbVolume.collectAsStateWithLifecycle()
    val s = settings ?: return

    Column(verticalArrangement = Arrangement.spacedBy(Space.S)) {
        ToggleRow(
            "Direct USB DAC",
            s.usbBitPerfect,
            { env.library.setUsbBitPerfect(it) },
            caption = "Bit-perfect UAC1/UAC2 output. ReplayGain via DAC hardware.",
        )
        Text(
            usbLabel(usb, usbVol, s.replayGain),
            color = when (usb) {
                is UsbStatus.Active -> scheme.primary
                is UsbStatus.Ready, is UsbStatus.PermissionRequired, is UsbStatus.UnsupportedRate -> scheme.tertiary
                is UsbStatus.Failed -> scheme.error
                else -> scheme.onSurfaceVariant
            },
            style = MaterialTheme.typography.bodyMedium,
        )
        if (usb is UsbStatus.PermissionRequired) {
            PrimaryButton(
                "Grant USB access",
                onClick = { env.playback.requestUsbPermission() },
            )
        }
        usbNote(usb, usbVol)?.let {
            Text(it, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        if (s.usbBitPerfect) UsbAdvancedSettings(s.usbDsdMode, s.usbWarmupMs, s.usbKeepAlive)
    }
}

/** Shared output controls for Settings → General → Audio. */
@Composable
fun AudioOutputSettings(onOpenEqualizer: (() -> Unit)? = null) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(Space.M)) {
        if (onOpenEqualizer != null) {
            TonalButton(
                "Open parametric EQ",
                onClick = onOpenEqualizer,
                modifier = Modifier.fillMaxWidth(),
                icon = AppIcons.Tune,
            )
            HorizontalDivider(color = scheme.outlineVariant)
        }
        ReplayGainControl()
        HorizontalDivider(color = scheme.outlineVariant)
        UsbDacControl()
        HorizontalDivider(color = scheme.outlineVariant)
        CrossfadeControl()
    }
}

@Composable
private fun UsbAdvancedSettings(dsdMode: String, warmupMs: Int, keepAlive: Boolean) {
    val env = LocalEnv.current
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    var batteryUnrestricted by remember { mutableStateOf(BatteryOptimization.isIgnoring(context)) }
    // Coming back from the system battery screen: show the new state.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        batteryUnrestricted = BatteryOptimization.isIgnoring(context)
    }

    SettingLabel("DSD output")
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Space.S),
    ) {
        listOf(
            UsbDsdMode.AUTO to "Auto",
            UsbDsdMode.NATIVE to "Native",
            UsbDsdMode.DOP to "DoP",
            UsbDsdMode.PCM to "PCM",
        ).forEach { (mode, label) ->
            AppFilterChip(label, selected = dsdMode == mode.key, onClick = { env.library.setUsbDsdMode(mode.key) })
        }
    }
    Text(
        when (UsbDsdMode.parse(dsdMode)) {
            UsbDsdMode.AUTO -> "Native DSD when the DAC has it, otherwise decoded to PCM."
            UsbDsdMode.NATIVE -> "Native DSD only; DACs without it get PCM."
            UsbDsdMode.DOP -> "DSD over PCM. Only for DACs that support DoP: others play it as noise."
            UsbDsdMode.PCM -> "Always decode DSD to PCM at a rate the DAC runs natively."
        },
        color = scheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )

    SettingLabel("Start-up silence")
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Space.S),
    ) {
        listOf(0 to "Off", 150 to "150 ms", 300 to "300 ms", 500 to "500 ms", 1000 to "1 s").forEach { (ms, label) ->
            AppFilterChip(label, selected = warmupMs == ms, onClick = { env.library.setUsbWarmupMs(ms) })
        }
    }
    Text(
        "Silence sent while the DAC locks to a new rate, so it does not swallow the first notes. " +
            "The DAC is also muted during the switch to avoid clicks. DSD uses twice as long.",
        color = scheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )

    ToggleRow(
        "Background keep-alive",
        keepAlive,
        { env.library.setUsbKeepAlive(it) },
        caption = "Inaudible system audio while Direct USB plays, so the phone does not kill or throttle playback.",
    )
    if (!batteryUnrestricted) {
        Text(
            "Battery optimization is on for Azurose: it may stop playback with the screen off. " +
                (BatteryOptimization.oemHint() ?: "Set battery usage to Unrestricted."),
            color = scheme.tertiary,
            style = MaterialTheme.typography.bodySmall,
        )
        AppOutlinedButton("Battery settings", onClick = { BatteryOptimization.openSettings(context) })
    }
}

private fun rateLabel(rateHz: Int): String = if (Dsd.isDsdRate(rateHz)) Dsd.label(rateHz) else formatKhz(rateHz)
private fun formatKhz(rateHz: Int): String =
    if (rateHz % 1000 == 0) "${rateHz / 1000} kHz" else "%.1f kHz".format(Locale.US, rateHz / 1000.0)

private fun usbLabel(status: UsbStatus, usbVol: UsbHardwareVolumeDto?, rgMode: String): String {
    val sep = " · "
    return when (status) {
        UsbStatus.Off -> "USB: Off"
        UsbStatus.NoDevice -> "USB: No DAC connected"
        is UsbStatus.PermissionRequired -> "USB: ${status.device}${sep}Permission required"
        is UsbStatus.Ready ->
            "USB: ${status.uacVersion} Direct ready$sep${status.device}${sep}Waiting for playback"
        is UsbStatus.Active -> {
            val fb = if (status.hasFeedback) "+FB" else ""
            val dspNote = when {
                usbVol == null -> "PEQ/ReplayGain bypassed"
                abs(usbVol.replayGainDb) > 0.01f ->
                    "PEQ bypassed${sep}RG ${String.format(Locale.US, "%+.1f dB", usbVol.replayGainDb)} HW"
                rgMode != "no" -> "PEQ bypassed${sep}RG via DAC HW"
                else -> "PEQ bypassed"
            }
            val rate = formatKhz(status.sampleRate)
            val bits = "${status.bitResolution}-bit"
            val format = when (status.dsdTransport) {
                UsbDsdTransport.NATIVE -> "Native ${Dsd.label(status.dsdRate)}"
                UsbDsdTransport.DOP -> "DoP ${Dsd.label(status.dsdRate)} @ $rate"
                null -> "$rate$sep$bits"
            }
            "USB: Bit-perfect (${status.uacVersion} ${status.syncMode}$fb)$sep${status.device}$sep$format$sep$dspNote"
        }
        is UsbStatus.UnsupportedRate -> {
            val rate = rateLabel(status.trackRate)
            "USB: ${status.device}$sep$rate not supported by DAC${sep}System output"
        }
        is UsbStatus.Failed -> "USB: Failed$sep${status.reason}"
    }
}

private fun usbNote(status: UsbStatus, usbVol: UsbHardwareVolumeDto?): String? = when (status) {
    is UsbStatus.PermissionRequired -> "Allow USB access to claim the DAC directly."
    is UsbStatus.Ready -> {
        val rates = status.supportedRates.takeIf { it.isNotEmpty() }?.joinToString(", ") { formatKhz(it) }
        rates?.let { "DAC rates: $it." }
    }
    is UsbStatus.Active ->
        if (usbVol != null) {
            "AudioFlinger bypassed. Volume & ReplayGain via DAC hardware."
        } else {
            "AudioFlinger bypassed. Fixed DAC level (ReplayGain off)."
        }
    is UsbStatus.UnsupportedRate -> {
        val rates = status.supportedRates.takeIf { it.isNotEmpty() }?.joinToString(", ") { formatKhz(it) } ?: "unknown"
        "${rateLabel(status.trackRate)} unsupported by DAC ($rates). Using system output."
    }
    else -> null
}
