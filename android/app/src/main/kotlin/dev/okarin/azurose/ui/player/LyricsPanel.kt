package dev.okarin.azurose.ui.player

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.okarin.azurose.media.PlaybackHub
import dev.okarin.azurose.storage.ContentResolverOpener
import dev.okarin.azurose.ui.LocalEnv
import dev.okarin.azurose.ui.components.EmptyMessage
import dev.okarin.azurose.ui.components.LocalIsPlaying
import dev.okarin.azurose.ui.components.LyricPickerSheet
import dev.okarin.azurose.ui.components.PrimaryButton
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.io
import dev.okarin.azurose.ui.theme.Alpha
import dev.okarin.azurose.ui.theme.Space
import dev.okarin.azurose.ui.theme.withAlpha
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import uniffi.azurose_ffi.LyricLineInfo
import uniffi.azurose_ffi.TrackInfo

/** How long after the user lets go of the list the view starts following playback again. */
private const val RESUME_FOLLOW_MS = 3_000L

private fun lyricsSourceLabel(source: String): String = when (source.uppercase()) {
    "LRC" -> "Sidecar LRC"
    "TAG" -> "Embedded tag"
    "CACHE" -> "Cached"
    else -> source.lowercase().replaceFirstChar { it.uppercase() }
}

private sealed interface LyricsLoad {
    data object Loading : LyricsLoad
    data object None : LyricsLoad
    class Ready(val lines: List<LyricLineInfo>, val synced: Boolean, val source: String) : LyricsLoad
}

/**
 * Lyrics for [track]: synced lines follow playback (tap a line to seek), plain lyrics scroll.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LyricsPanel(track: TrackInfo, modifier: Modifier = Modifier, active: Boolean = true) {
    val env = LocalEnv.current
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    var reloadTick by remember(track.id) { mutableIntStateOf(0) }
    var showPicker by remember(track.id) { mutableStateOf(false) }

    val load by produceState<LyricsLoad>(LyricsLoad.Loading, track.id, reloadTick) {
        value = LyricsLoad.Loading
        val info = try {
            io { env.engine.lyrics(track.id, ContentResolverOpener(resolver)) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        value = when {
            info == null || info.lines.isEmpty() -> LyricsLoad.None
            info.synced -> {
                val timed = info.lines.filter { it.timeS >= 0.0 }
                if (timed.isEmpty()) LyricsLoad.Ready(info.lines, false, info.source)
                else LyricsLoad.Ready(timed, true, info.source)
            }
            else -> LyricsLoad.Ready(info.lines, false, info.source)
        }
    }

    Box(modifier.fillMaxSize()) {
        when (val l = load) {
            LyricsLoad.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                LoadingIndicator()
            }
            LyricsLoad.None -> Column(
                Modifier.fillMaxSize().padding(horizontal = Space.Xxl),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Space.M, Alignment.CenterVertically),
            ) {
                EmptyMessage("No lyrics found")
                PrimaryButton(
                    "Search online",
                    onClick = { showPicker = true },
                    icon = AppIcons.Download,
                )
                Text(
                    "Searches LRCLIB, NetEase, KuGou and Lyrics.ovh and caches the result locally.",
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                )
            }
            is LyricsLoad.Ready -> Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = Space.Xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.Xs),
                ) {
                    Text(
                        "${lyricsSourceLabel(l.source)} · ${if (l.synced) "Synced" else "Plain"}",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Spacer(Modifier.weight(1f))
                    if (l.source.equals("CACHE", ignoreCase = true)) {
                        TextButton(
                            onClick = {
                                scope.launch {
                                    io { env.engine.clearCachedLyrics(track.id) }
                                    reloadTick++
                                }
                            },
                        ) {
                            Text("Reset", color = scheme.onSurfaceVariant)
                        }
                    }
                    TextButton(onClick = { showPicker = true }) {
                        Text("Search online", color = scheme.tertiary)
                    }
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    androidx.compose.runtime.key(track.id, reloadTick) {
                        if (l.synced) SyncedLyrics(l.lines, active = active) else PlainLyrics(l.lines)
                    }
                }
            }
        }
    }

    if (showPicker) {
        LyricPickerSheet(
            track = track,
            onDismiss = { showPicker = false },
            onSaved = { reloadTick++ },
        )
    }
}

private fun Modifier.softVerticalFade(): Modifier =
    this
        .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
        .drawWithCache {
            val mask = if (size.height <= 0f) {
                null
            } else {
                val topEnd = (Space.L.toPx() / size.height).coerceIn(0f, 0.25f)
                val botStart = (1f - 28.dp.toPx() / size.height).coerceIn(0.7f, 1f)
                Brush.verticalGradient(
                    0f to Color.Transparent,
                    topEnd to Color.Black,
                    botStart to Color.Black,
                    1f to Color.Transparent,
                )
            }
            onDrawWithContent {
                drawContent()
                if (mask != null) drawRect(brush = mask, blendMode = BlendMode.DstIn)
            }
        }

@Composable
private fun PlainLyrics(lines: List<LyricLineInfo>) {
    val scheme = MaterialTheme.colorScheme
    LazyColumn(
        Modifier.fillMaxSize().softVerticalFade(),
        contentPadding = PaddingValues(vertical = Space.Xl),
    ) {
        itemsIndexed(lines, key = { i, _ -> i }, contentType = { _, _ -> "lyric" }) { _, line ->
            if (line.text.isBlank()) {
                Spacer(Modifier.height(Space.L))
            } else {
                Text(
                    line.text,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    color = scheme.onSurface.withAlpha(0.90f),
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
        }
    }
}

private fun currentLineIndex(lines: List<LyricLineInfo>, positionMs: Long): Int {
    var lo = 0
    var hi = lines.size - 1
    var found = -1
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        if (lines[mid].timeS * 1000.0 <= positionMs) {
            found = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    return found
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SyncedLyrics(lines: List<LyricLineInfo>, active: Boolean) {
    val env = LocalEnv.current
    val isPlaying = LocalIsPlaying.current
    val resumed = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.RESUMED)
    val playerOpen = env.nav.playerOpen
    // Lyrics only need to move while they can be seen: active tab, foregrounded, player open.
    val visible = active && resumed && playerOpen
    val listState = rememberLazyListState()
    val scheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme

    // Playback position for the highlight. While playing and visible, a 150 ms ticker drives it;
    // paused or seeking, the position flow reports the change. Never both at once.
    var positionMs by remember { mutableLongStateOf(PlaybackHub.estimatedPositionMs()) }
    LaunchedEffect(isPlaying, visible) {
        if (!visible) return@LaunchedEffect
        positionMs = PlaybackHub.estimatedPositionMs()
        if (isPlaying) {
            while (isActive) {
                delay(150)
                positionMs = PlaybackHub.estimatedPositionMs()
            }
        } else {
            PlaybackHub.positionMs.collect { positionMs = PlaybackHub.estimatedPositionMs() }
        }
    }
    val current by remember(lines) { derivedStateOf { currentLineIndex(lines, positionMs) } }

    // Auto-follow: pauses while the user drags or flings, resumes a few seconds after they let go.
    var following by remember { mutableStateOf(true) }
    var autoScrolling by remember { mutableStateOf(false) }
    var firstScroll by remember { mutableStateOf(true) }
    LaunchedEffect(listState) {
        // A touch on the list always wins, even while our own scroll animation is still running.
        listState.interactionSource.interactions.collect { if (it is DragInteraction.Start) following = false }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collectLatest { scrolling ->
            if (scrolling) {
                if (!autoScrolling) following = false
            } else if (!following) {
                delay(RESUME_FOLLOW_MS)
                following = true
            }
        }
    }
    var wasVisible by remember { mutableStateOf(true) }
    LaunchedEffect(current, following, visible) {
        if (!visible) {
            wasVisible = false
            return@LaunchedEffect
        }
        if (!following || current < 0) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo.viewportSize.height }.first { it > 0 }
        val offset = -(listState.layoutInfo.viewportSize.height / 3)
        autoScrolling = true
        try {
            // The first jump, and the one after coming back into view, must not animate.
            if (firstScroll || !wasVisible) {
                firstScroll = false
                wasVisible = true
                listState.scrollToItem(current, offset)
            } else {
                listState.animateScrollToItem(current, offset)
            }
        } finally {
            autoScrolling = false
        }
    }

    val activeColor = scheme.primary
    val pillBaseColor = scheme.onSurface.withAlpha(0.08f)

    // Instrumental gaps (before first line or blank LRC lines) have no active marker so it fades out.
    val markedIndex = if (current in lines.indices && lines[current].text.isNotBlank()) current else -1
    var displayIndex by remember { mutableIntStateOf(markedIndex) }
    val markerAlpha = remember { Animatable(if (markedIndex >= 0) 1f else 0f) }
    val glideOffsetY = remember { Animatable(0f) }
    val markerHeight = remember { Animatable(0f) }
    val spatialSpec = motionScheme.defaultSpatialSpec<Float>()
    val effectsSpec = motionScheme.defaultEffectsSpec<Float>()
    val colorSpec = motionScheme.defaultEffectsSpec<Color>()

    LaunchedEffect(markedIndex, spatialSpec, effectsSpec) {
        if (markedIndex < 0) {
            markerAlpha.animateTo(0f, effectsSpec)
            return@LaunchedEffect
        }
        val prevIdx = displayIndex
        val visibleItems = listState.layoutInfo.visibleItemsInfo
        val prevItem = visibleItems.firstOrNull { it.index == prevIdx }
        val nextItem = visibleItems.firstOrNull { it.index == markedIndex }
        val canGlide = markerAlpha.value > 0.05f && prevItem != null && nextItem != null && prevIdx != markedIndex
        displayIndex = markedIndex
        if (canGlide) {
            val deltaY = (prevItem.offset - nextItem.offset).toFloat()
            val startH = if (markerHeight.value > 1f) markerHeight.value else prevItem.size.toFloat()
            glideOffsetY.snapTo(deltaY)
            markerHeight.snapTo(startH)
            launch { glideOffsetY.animateTo(0f, spatialSpec) }
            launch { markerHeight.animateTo(nextItem.size.toFloat(), spatialSpec) }
            launch { markerAlpha.animateTo(1f, effectsSpec) }
        } else {
            glideOffsetY.snapTo(0f)
            markerHeight.snapTo(nextItem?.size?.toFloat() ?: 0f)
            markerAlpha.animateTo(1f, effectsSpec)
        }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .softVerticalFade()
            .drawBehind {
                val a = markerAlpha.value.coerceIn(0f, 1f)
                if (a <= 0.005f) return@drawBehind
                val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == displayIndex } ?: return@drawBehind
                val topY = (item.offset + listState.layoutInfo.beforeContentPadding).toFloat() + glideOffsetY.value
                val h = (if (markerHeight.value > 1f) markerHeight.value else item.size.toFloat()).coerceAtLeast(1f)
                val corner = 12.dp.toPx()
                clipRect {
                    drawRoundRect(
                        color = pillBaseColor.copy(alpha = pillBaseColor.alpha * a),
                        topLeft = Offset(0f, topY),
                        size = Size(size.width, h),
                        cornerRadius = CornerRadius(corner, corner),
                    )
                    // Gliding musical note mark.
                    val noteColor = activeColor.copy(alpha = a)
                    val cx = 12.dp.toPx()
                    val cy = topY + h / 2f
                    val headW = 6.dp.toPx()
                    val headH = 4.5.dp.toPx()
                    val stemX = cx + headW * 0.36f
                    val stemTop = cy - 7.dp.toPx()
                    rotate(-22f, pivot = Offset(cx, cy + 2.dp.toPx())) {
                        drawOval(
                            color = noteColor,
                            topLeft = Offset(cx - headW / 2f, cy + 2.dp.toPx() - headH / 2f),
                            size = Size(headW, headH),
                        )
                    }
                    drawLine(
                        color = noteColor,
                        start = Offset(stemX, cy + 1.5.dp.toPx()),
                        end = Offset(stemX, stemTop),
                        strokeWidth = 1.6.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                    drawLine(
                        color = noteColor,
                        start = Offset(stemX, stemTop),
                        end = Offset(stemX + 3.5.dp.toPx(), stemTop + 2.5.dp.toPx()),
                        strokeWidth = 1.6.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }
            },
        contentPadding = PaddingValues(top = Space.Xl, bottom = 180.dp),
    ) {
        itemsIndexed(lines, key = { i, _ -> i }, contentType = { _, _ -> "lyric" }) { i, line ->
            val cur = current
            val isMarked = i == markedIndex
            val targetColor = when {
                isMarked -> activeColor
                // Sung lines stay muted while remaining readable on the dark artwork backdrop.
                i < cur -> scheme.onSurface.withAlpha(Alpha.Muted)
                else -> scheme.onSurface.withAlpha(0.75f)
            }
            val color by animateColorAsState(
                targetValue = targetColor,
                animationSpec = colorSpec,
                label = "lyric-color",
            )
            Text(
                line.text.ifBlank { "·" },
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.medium)
                    .clickable {
                        positionMs = (line.timeS * 1000.0).toLong()
                        following = true
                        env.playback.seekTo((line.timeS * 1000).toLong())
                    }
                    .padding(start = 26.dp, end = Space.S, top = Space.M, bottom = Space.M),
                color = color,
                style = when {
                    isMarked -> MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                    i > cur -> MaterialTheme.typography.titleMedium
                    else -> MaterialTheme.typography.bodyLarge
                },
            )
        }
    }
}
