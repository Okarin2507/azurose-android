package dev.okarin.azurose.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.okarin.azurose.media.PlaybackHub
import dev.okarin.azurose.ui.LocalPowerSaveMode
import dev.okarin.azurose.ui.theme.LocalMotionEnabled
import dev.okarin.azurose.ui.theme.tabular
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Material 3 Expressive wavy seek bar with `mm:ss` timestamps underneath.
 * The active track gently oscillates while playing and flattens smoothly when paused or scrubbing.
 * Reads [PlaybackHub] directly so only this composable reacts to position ticks.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SeekBar(
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    fallbackDurationMs: Long = 0L,
    trackKey: Any? = null,
) {
    val positionMs by PlaybackHub.positionMs.collectAsStateWithLifecycle()
    val reportedMs by PlaybackHub.durationMs.collectAsStateWithLifecycle()
    val isPlaying by PlaybackHub.isPlaying.collectAsStateWithLifecycle()
    val durationMs = if (reportedMs > 0) reportedMs else fallbackDurationMs
    val seek = rememberUpdatedState(onSeek)
    val duration = rememberUpdatedState(durationMs)

    // Fraction while the finger is down, held briefly after release until the player catches up.
    var held by remember { mutableStateOf<Float?>(null) }
    var dragging by remember { mutableStateOf(false) }
    val position = rememberUpdatedState(positionMs)

    // Clear scrub state if the track changes or duration becomes zero mid-drag (slider gets disabled).
    LaunchedEffect(trackKey, durationMs <= 0L) {
        dragging = false
        held = null
    }

    // After a release, keep the held fraction until the player catches up (or 800 ms pass). Keyed
    // on the hold only, so position ticks do not restart an effect while nothing is held.
    LaunchedEffect(held, dragging) {
        val h = held ?: return@LaunchedEffect
        if (dragging) return@LaunchedEffect
        withTimeoutOrNull(800) {
            snapshotFlow { position.value }.first { p ->
                val d = duration.value
                d > 0 && abs(p - h * d) < 1500
            }
        }
        held = null
    }

    // Formatting only changes once a second; position ticks keep repainting the bar, not re-laying text.
    val liveFraction = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val fraction = held ?: liveFraction
    val shownMs = if (held != null) (held!! * durationMs).toLong() else positionMs
    val shownSeconds = (shownMs / 1000).coerceAtLeast(0)
    val durationSeconds = (durationMs / 1000).coerceAtLeast(0)
    val shownLabel = remember(shownSeconds) { formatDuration(shownSeconds.toDouble()) }
    val durationLabel = remember(durationSeconds) { formatDuration(durationSeconds.toDouble()) }

    val motionEnabled = LocalMotionEnabled.current
    val powerSave = LocalPowerSaveMode.current
    val animateWave = isPlaying && LocalIsPlaying.current && !dragging && motionEnabled && !powerSave
    val waveAmp by animateFloatAsState(
        targetValue = if (animateWave) 1f else 0f,
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "seek-wave-amp",
    )
    var phase by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(animateWave) {
        if (animateWave) {
            var lastNanos = withFrameNanos { it }
            val twoPi = (2.0 * PI).toFloat()
            while (true) {
                withFrameNanos { now ->
                    val dt = ((now - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.1f)
                    lastNanos = now
                    phase = (phase + dt * 4.2f) % twoPi
                }
            }
        }
    }

    val interactionSource = remember { MutableInteractionSource() }
    val sliderState = remember { SliderState(value = fraction) }
    SideEffect {
        if (!dragging && sliderState.value != fraction) sliderState.value = fraction
    }

    val scheme = MaterialTheme.colorScheme
    val activeColor = scheme.primary
    val inactiveColor = scheme.surfaceContainerHighest
    val sliderColors = SliderDefaults.colors(
        thumbColor = activeColor,
        activeTrackColor = activeColor,
        inactiveTrackColor = inactiveColor,
    )
    val wavePath = remember { Path() }

    Column(modifier.fillMaxWidth()) {
        Slider(
            state = sliderState,
            onValueChange = { f ->
                val clamped = f.coerceIn(0f, 1f)
                dragging = true
                held = clamped
                sliderState.value = clamped
            },
            onValueChangeFinished = {
                val f = held ?: sliderState.value
                dragging = false
                if (duration.value > 0) seek.value((f * duration.value).toLong())
            },
            enabled = durationMs > 0,
            colors = sliderColors,
            interactionSource = interactionSource,
            modifier = Modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) {
                    contentDescription = "Playback position"
                    stateDescription = "${formatDuration(shownMs / 1000.0)} of ${formatDuration(durationMs / 1000.0)}"
                },
            thumb = {
                SliderDefaults.Thumb(
                    interactionSource = interactionSource,
                    colors = sliderColors,
                    enabled = durationMs > 0,
                    thumbSize = DpSize(4.dp, 28.dp),
                )
            },
            track = { state ->
                Canvas(Modifier.fillMaxWidth().height(16.dp)) {
                    val cy = size.height / 2f
                    val trackStroke = 4.dp.toPx()
                    val gap = 6.dp.toPx()
                    val stopRadius = 2.dp.toPx()
                    val thumbX = (size.width * state.coercedValueAsFraction).coerceIn(0f, size.width)
                    val activeEnd = (thumbX - gap).coerceAtLeast(0f)
                    val inactiveStart = (thumbX + gap).coerceAtMost(size.width)

                    if (size.width - inactiveStart > 1f) {
                        drawLine(
                            color = inactiveColor,
                            start = Offset(inactiveStart, cy),
                            end = Offset((size.width - stopRadius).coerceAtLeast(inactiveStart), cy),
                            strokeWidth = trackStroke,
                            cap = StrokeCap.Round,
                        )
                    }
                    if (thumbX < size.width - stopRadius * 2f) {
                        drawCircle(
                            color = activeColor,
                            radius = stopRadius,
                            center = Offset(size.width - stopRadius, cy),
                        )
                    }

                    if (activeEnd > 0.5f) {
                        val ampPx = 3.dp.toPx() * waveAmp
                        if (ampPx <= 0.15f) {
                            drawLine(
                                color = activeColor,
                                start = Offset(0f, cy),
                                end = Offset(activeEnd, cy),
                                strokeWidth = trackStroke,
                                cap = StrokeCap.Round,
                            )
                        } else {
                            val wavelengthPx = 24.dp.toPx()
                            val twoPi = (2.0 * PI).toFloat()
                            val stepPx = 2.dp.toPx().coerceAtLeast(2f)
                            val taperPx = 8.dp.toPx()
                            wavePath.rewind()
                            wavePath.moveTo(0f, cy)
                            var x = 0f
                            while (x < activeEnd) {
                                x = (x + stepPx).coerceAtMost(activeEnd)
                                val taper = minOf(x / taperPx, (activeEnd - x) / taperPx, 1f).coerceIn(0f, 1f)
                                val y = cy + sin(phase + (x / wavelengthPx) * twoPi) * ampPx * taper
                                wavePath.lineTo(x, y)
                            }
                            drawPath(
                                path = wavePath,
                                color = activeColor,
                                style = Stroke(width = trackStroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
                            )
                        }
                    }
                }
            },
        )
        val timeStyle = MaterialTheme.typography.labelMedium.tabular()
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                shownLabel,
                color = if (held != null) activeColor else scheme.onSurfaceVariant,
                style = timeStyle,
            )
            Text(
                durationLabel,
                color = scheme.onSurfaceVariant,
                style = timeStyle,
            )
        }
    }
}
