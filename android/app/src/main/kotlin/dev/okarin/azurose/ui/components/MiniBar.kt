package dev.okarin.azurose.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.okarin.azurose.media.PlaybackHub
import dev.okarin.azurose.ui.LocalEnv
import dev.okarin.azurose.ui.LocalPowerSaveMode
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.LocalMotionEnabled
import dev.okarin.azurose.ui.theme.Space
import kotlin.math.abs

/**
 * Floating Material 3 mini-player card above the navigation bar: cover, title/artist, favorite
 * toggle, skip next, morphing play/pause button, and a thin M3 progress indicator along the bottom.
 * Tap or swipe up expands; swipe left/right skips tracks.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MiniBar(onExpand: () -> Unit, modifier: Modifier = Modifier) {
    val env = LocalEnv.current
    val state by PlaybackHub.state.collectAsStateWithLifecycle()
    // The real state for the play/pause button; the shell's LocalIsPlaying (false while
    // backgrounded or covered by the player) only gates the decorative marquee.
    val isPlaying by PlaybackHub.isPlaying.collectAsStateWithLifecycle()
    val powerSave = LocalPowerSaveMode.current
    val motionEnabled = LocalMotionEnabled.current
    val marqueeActive = LocalIsPlaying.current && motionEnabled && !powerSave
    // Position/duration are read inside the LinearProgressIndicator progress lambda only so ticks do not recompose MiniBar.
    // Collection stops with the lifecycle, and the read is skipped while a full-screen overlay covers the bar.
    val positionMs = PlaybackHub.positionMs.collectAsStateWithLifecycle()
    val durationMs = PlaybackHub.durationMs.collectAsStateWithLifecycle()

    val density = LocalDensity.current
    val threshold = with(density) { 64.dp.toPx() }
    val upThreshold = with(density) { 48.dp.toPx() }
    val maxNudgePx = with(density) { 28.dp.toPx() }
    val expand = rememberUpdatedState(onExpand)

    var dragNudgeX by remember { mutableFloatStateOf(0f) }
    val animatedNudgeX by animateFloatAsState(
        targetValue = if (powerSave || !motionEnabled) 0f else dragNudgeX,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "minibar-nudge",
    )
    val track = state?.current ?: return
    val likedState = LocalLikedIds.current
    val liked by remember(track.id, likedState) { derivedStateOf { track.id in likedState.value } }
    val canNext = state?.canNext == true
    val scheme = MaterialTheme.colorScheme

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Space.M, vertical = Space.S)
            .semantics {
                // Swipe gestures have no TalkBack equivalent: expose them as actions.
                customActions = listOf(
                    CustomAccessibilityAction("Expand player") { expand.value(); true },
                    CustomAccessibilityAction("Next track") { env.playback.next(); true },
                    CustomAccessibilityAction("Previous track") { env.playback.previous(); true },
                )
            }
            .pointerInput(threshold, upThreshold, maxNudgePx) {
                var totalX = 0f
                var totalY = 0f
                detectDragGestures(
                    onDragStart = { totalX = 0f; totalY = 0f; dragNudgeX = 0f },
                    onDragCancel = { totalX = 0f; totalY = 0f; dragNudgeX = 0f },
                    onDragEnd = {
                        when {
                            abs(totalX) >= abs(totalY) && totalX <= -threshold -> env.playback.next()
                            abs(totalX) >= abs(totalY) && totalX >= threshold -> env.playback.previous()
                            totalY < -upThreshold && abs(totalY) > abs(totalX) -> expand.value()
                        }
                        totalX = 0f
                        totalY = 0f
                        dragNudgeX = 0f
                    },
                    onDrag = { change, amount ->
                        change.consume()
                        totalX += amount.x
                        totalY += amount.y
                        dragNudgeX = if (abs(totalX) >= abs(totalY)) {
                            (totalX * 0.25f).coerceIn(-maxNudgePx, maxNudgePx)
                        } else {
                            0f
                        }
                    },
                )
            },
        shape = MaterialTheme.shapes.large,
        color = scheme.surfaceContainerHigh,
        tonalElevation = 3.dp,
        shadowElevation = 2.dp,
    ) {
        Column(Modifier.clickable(role = Role.Button, onClick = { expand.value() })) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .graphicsLayer { translationX = animatedNudgeX }
                    .padding(start = Space.M, end = Space.S, top = Space.S, bottom = Space.S),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.M),
            ) {
                Cover(track.thumbPath, size = Dimens.ThumbSm)
                // The marquee animation only runs while playing, visible and not in battery saver.
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.Xxs)) {
                    Text(
                        track.title,
                        modifier = Modifier.fillMaxWidth().marqueeWhile(marqueeActive),
                        color = scheme.onSurface,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        softWrap = false,
                        overflow = if (marqueeActive) TextOverflow.Clip else TextOverflow.Ellipsis,
                    )
                    Text(
                        track.artist,
                        modifier = Modifier.fillMaxWidth().marqueeWhile(marqueeActive),
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        softWrap = false,
                        overflow = if (marqueeActive) TextOverflow.Clip else TextOverflow.Ellipsis,
                    )
                }
                IconToggleButton(
                    checked = liked,
                    onCheckedChange = { env.collections.setLiked(track.id, it) },
                    modifier = Modifier.size(Dimens.Touch),
                ) {
                    Icon(
                        if (liked) AppIcons.Favorite else AppIcons.FavoriteBorder,
                        contentDescription = "Like",
                        tint = if (liked) scheme.error else scheme.onSurfaceVariant,
                        modifier = Modifier.size(Dimens.IconMd),
                    )
                }
                IconButton(
                    onClick = { env.playback.next() },
                    enabled = canNext,
                    modifier = Modifier.size(Dimens.Touch),
                ) {
                    Icon(
                        AppIcons.SkipNext,
                        contentDescription = "Next track",
                        modifier = Modifier.size(Dimens.IconMd),
                    )
                }
                PlayPauseButton(
                    playing = isPlaying,
                    onClick = { env.playback.togglePlay() },
                    size = Dimens.Touch,
                    iconSize = Dimens.IconMd,
                )
            }
            LinearProgressIndicator(
                progress = {
                    if (env.nav.playerOpen) 0f else {
                        val d = durationMs.value
                        if (d > 0) (positionMs.value.toFloat() / d).coerceIn(0f, 1f) else 0f
                    }
                },
                modifier = Modifier.fillMaxWidth().height(3.dp),
                color = scheme.primary,
                trackColor = scheme.surfaceContainerHighest,
                strokeCap = StrokeCap.Butt,
                gapSize = 0.dp,
                drawStopIndicator = {},
            )
        }
    }
}

private fun Modifier.marqueeWhile(enabled: Boolean): Modifier =
    if (enabled) basicMarquee(iterations = Int.MAX_VALUE) else this
