package dev.okarin.azurose.ui.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.okarin.azurose.media.PlaybackHub
import dev.okarin.azurose.ui.LocalEnv
import dev.okarin.azurose.ui.UiEnv
import dev.okarin.azurose.ui.components.ConfirmDialog
import dev.okarin.azurose.ui.components.Cover
import dev.okarin.azurose.ui.components.EmptyMessage
import dev.okarin.azurose.ui.components.LocalIsPlaying
import dev.okarin.azurose.ui.components.formatDuration
import dev.okarin.azurose.ui.components.stableKeys
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.io
import dev.okarin.azurose.ui.motion.PulseDot
import dev.okarin.azurose.ui.theme.Alpha
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.Space
import dev.okarin.azurose.ui.theme.tabular
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import uniffi.azurose_ffi.PlayerState
import uniffi.azurose_ffi.TrackInfo

private const val PAGE = 100
private const val LEAD = 20
private const val NEAR_EDGE = 8
private val RowHeight = 64.dp

private class QueueWindow(val start: Int, val items: List<TrackInfo>)

/**
 * The play order around the current track, paged and reorderable via long-press drag.
 */
@Composable
fun QueuePanel(modifier: Modifier = Modifier, active: Boolean = true) {
    val state by PlaybackHub.state.collectAsStateWithLifecycle()
    val s = state
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        color = scheme.surface.copy(alpha = Alpha.Scrim),
        border = BorderStroke(Dimens.Stroke, scheme.outlineVariant),
    ) {
        if (s == null || s.queueLen == 0u) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { EmptyMessage("Queue is empty") }
        } else {
            QueueContent(s, active, Modifier.fillMaxSize())
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun QueueContent(s: PlayerState, active: Boolean, modifier: Modifier) {
    val env = LocalEnv.current
    val scheme = MaterialTheme.colorScheme
    val total = s.queueLen.toInt()
    val revision = s.revision

    val latestTotal by rememberUpdatedState(total)
    val latestIndex by rememberUpdatedState(s.index)
    val latestRevision by rememberUpdatedState(revision)

    var window by remember { mutableStateOf(QueueWindow(0, emptyList())) }
    // The current index after a just-committed drag, until the real state catches up.
    var optimisticIndex by remember { mutableStateOf<Int?>(null) }
    var ready by remember { mutableStateOf(false) }
    var showClear by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    // Moves the item at [from] to [to] (both play-order positions) and mirrors it in the loaded
    // window right away; shared by drag-and-drop and the accessibility "move" actions.
    fun commitMove(from: Int, to: Int) {
        env.playback.moveItem(from, to)
        val w = window
        val lf = from - w.start
        val lt = to - w.start
        if (lf in w.items.indices && lt in w.items.indices) {
            val list = w.items.toMutableList()
            list.add(lt, list.removeAt(lf))
            window = QueueWindow(w.start, list)
            val cur = optimisticIndex ?: latestIndex
            optimisticIndex = when {
                from == cur -> to
                from < cur && to >= cur -> cur - 1
                from > cur && to <= cur -> cur + 1
                else -> cur
            }
        }
    }

    val drag = rememberDragReorderState(
        listState = listState,
        baseIndex = { window.start },
        onCommit = { from, to -> commitMove(from, to) },
    )

    // (Re)load on every queue or track change, keeping what the user is looking at.
    LaunchedEffect(revision, active) {
        if (!active) return@LaunchedEffect
        // The positions the drag started from no longer mean the same tracks.
        if (drag.isDragging) drag.cancel()
        val cur = window
        val t = latestTotal
        var start = 0
        var end = 0
        if (cur.items.isNotEmpty() && cur.start < t) {
            val first = listState.firstVisibleItemIndex
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: first
            start = max(cur.start, cur.start + first - PAGE / 2)
            end = min(min(t, cur.start + cur.items.size), cur.start + last + PAGE / 2 + 1)
        }
        if (end <= start) {
            start = max(0, min(latestIndex - LEAD, t - 1))
            end = min(t, start + PAGE)
        }
        val page = loadPage(env, start, end - start)
        if (!page.isNullOrEmpty()) {
            window = QueueWindow(start, page)
            optimisticIndex = null
        }
    }

    // First paint: put the current track near the top once the first page is laid out.
    LaunchedEffect(Unit) {
        snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > 0 }
        val w = window
        listState.scrollToItem(max(0, latestIndex - w.start - 1))
        ready = true
    }

    // Extend the window when the user scrolls near either edge.
    LaunchedEffect(listState) {
        snapshotFlow {
            if (!ready) {
                null
            } else {
                val first = listState.firstVisibleItemIndex
                val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: first
                Triple(window, first, last)
            }
        }.collect { snap ->
            if (snap == null) return@collect
            val (w, first, last) = snap
            if (w.items.isEmpty()) return@collect
            val rev = latestRevision
            if (first < NEAR_EDGE && w.start > 0) {
                val newStart = max(0, w.start - PAGE)
                val page = loadPage(env, newStart, w.start - newStart)
                val now = window
                if (!page.isNullOrEmpty() && rev == latestRevision && now.start == w.start) {
                    window = QueueWindow(newStart, page + now.items)
                }
            } else if (last >= w.items.size - NEAR_EDGE && w.start + w.items.size < latestTotal) {
                val end = w.start + w.items.size
                val page = loadPage(env, end, min(PAGE, latestTotal - end))
                val now = window
                if (!page.isNullOrEmpty() && rev == latestRevision && now.start == w.start && now.items.size == w.items.size) {
                    window = QueueWindow(w.start, now.items + page)
                }
            }
        }
    }

    // Follow the playing track when it moves off screen while the user was looking at it.
    var lastIndex by remember { mutableIntStateOf(s.index) }
    LaunchedEffect(s.index) {
        val prev = lastIndex
        lastIndex = s.index
        if (prev == s.index || drag.isDragging) return@LaunchedEffect
        val w = window
        val visible = listState.layoutInfo.visibleItemsInfo
        val prevShown = visible.any { w.start + it.index == prev }
        val nowShown = visible.any { w.start + it.index == s.index }
        val local = s.index - w.start
        if (prevShown && !nowShown && local in w.items.indices) listState.scrollToItem(max(0, local - 1))
    }

    val w = window
    val currentIndex = optimisticIndex ?: s.index
    val handLen = s.handLen.toInt()

    Column(modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = Space.L, end = Space.Xs, top = Space.Xs, bottom = Space.Xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.S),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "Up next · ${currentIndex + 1} / $total",
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.titleSmall.tabular(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (handLen > 0) {
                    Text(
                        "$handLen queued manually",
                        color = scheme.tertiary,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                    )
                }
            }
            IconButton(onClick = { showClear = true }) {
                Icon(AppIcons.Delete, "Clear queue", tint = scheme.error, modifier = Modifier.size(Dimens.IconMd))
            }
        }
        HorizontalDivider(color = scheme.outlineVariant)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (w.items.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    LoadingIndicator()
                }
            } else {
                val itemKeys = remember(w.items) { stableKeys(w.items.map { "q:${it.id}" }) }
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize().dragReorder(drag)) {
                    itemsIndexed(w.items, key = { i, _ -> itemKeys[i] }, contentType = { _, _ -> "queue-row" }) { i, track ->
                        val position = w.start + i
                        val key = itemKeys[i]
                        val dragging = drag.isDragging
                        val indicator = when {
                            !dragging || position != drag.targetIndex || position == drag.fromIndex -> 0
                            drag.targetIndex < drag.fromIndex -> -1
                            else -> 1
                        }
                        QueueRow(
                            position = position,
                            track = track,
                            isCurrent = position == currentIndex,
                            isHand = position > currentIndex && position <= currentIndex + handLen,
                            indicator = indicator,
                            placeholder = dragging && drag.draggedKey == key,
                            ghost = false,
                            onClick = { env.playback.jumpTo(position) },
                            onRemove = { env.playback.removeAt(position) },
                            onMoveBy = { delta ->
                                val to = position + delta
                                if (to in 0 until total) commitMove(position, to)
                            },
                            canMoveUp = position > 0,
                            canMoveDown = position < total - 1,
                            pulse = active,
                        )
                    }
                }
                if (drag.isDragging) {
                    val draggedKey = drag.draggedKey
                    val ghostTrack = remember(draggedKey, w) { w.items.getOrNull(drag.fromIndex - w.start) }
                    if (ghostTrack != null) {
                        QueueRow(
                            position = drag.fromIndex,
                            track = ghostTrack,
                            isCurrent = drag.fromIndex == currentIndex,
                            isHand = false,
                            indicator = 0,
                            placeholder = false,
                            ghost = true,
                            onClick = {},
                            onRemove = {},
                            modifier = Modifier.offset { IntOffset(0, drag.ghostTop.roundToInt()) },
                        )
                    }
                }
            }
        }
    }

    if (showClear) {
        ConfirmDialog(
            message = "Clear the whole queue? Playback will stop.",
            confirmLabel = "Clear",
            onConfirm = {
                showClear = false
                env.playback.clearQueue()
            },
            onDismiss = { showClear = false },
        )
    }
}

@Composable
private fun QueueRow(
    position: Int,
    track: TrackInfo,
    isCurrent: Boolean,
    isHand: Boolean,
    indicator: Int,
    placeholder: Boolean,
    ghost: Boolean,
    onClick: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    onMoveBy: (delta: Int) -> Unit = {},
    canMoveUp: Boolean = false,
    canMoveDown: Boolean = false,
    pulse: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    val accent = scheme.primary
    val lineSoft = scheme.outlineVariant
    val handBar = scheme.tertiary
    val rowShape = MaterialTheme.shapes.medium
    val currentTitleColor = if (isCurrent) scheme.onSecondaryContainer else scheme.onSurface
    val metaColor = if (isCurrent) scheme.onSecondaryContainer.copy(alpha = 0.8f) else scheme.onSurfaceVariant

    Row(
        modifier
            .fillMaxWidth()
            .then(
                if (isCurrent) {
                    // Mark the current row with an inset rounded secondary-container fill, like TrackRow.
                    Modifier
                        .padding(horizontal = Space.S, vertical = Space.Xxs)
                        .clip(rowShape)
                        .background(scheme.secondaryContainer, rowShape)
                } else {
                    Modifier
                },
            )
            .then(
                if (ghost) Modifier else Modifier.semantics {
                    // Reordering by dragging has no TalkBack equivalent: offer it as actions.
                    customActions = buildList {
                        if (canMoveUp) add(CustomAccessibilityAction("Move up") { onMoveBy(-1); true })
                        if (canMoveDown) add(CustomAccessibilityAction("Move down") { onMoveBy(1); true })
                    }
                },
            )
            .height(RowHeight)
            .alpha(if (placeholder) 0.28f else 1f)
            .then(if (ghost) Modifier.background(scheme.surfaceContainerHigh, rowShape).border(Dimens.Stroke, accent, rowShape) else Modifier)
            .drawBehind {
                val hair = Dimens.Stroke.toPx()
                drawRect(lineSoft, topLeft = Offset(0f, size.height - hair), size = Size(size.width, hair))
                if (isHand) drawRect(handBar, size = Size(Dimens.Rule.toPx(), size.height))
                val bar = Dimens.Rule.toPx()
                if (indicator < 0) drawRect(accent, size = Size(size.width, bar))
                else if (indicator > 0) drawRect(accent, topLeft = Offset(0f, size.height - bar), size = Size(size.width, bar))
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .clickable(enabled = !ghost, role = Role.Button, onClick = onClick)
                .padding(start = if (isCurrent) Space.S else Space.M),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.M),
        ) {
            if (isCurrent) {
                Box(
                    Modifier.widthIn(min = Space.Xxl).semantics { contentDescription = "Now playing, ${position + 1}" },
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    // The pulsing dot replaces the position, like TrackRow; it still reads as the position.
                    PulseDot(scheme.onSecondaryContainer, size = 6.dp, active = LocalIsPlaying.current && pulse && !ghost)
                }
            } else {
                Text(
                    "${position + 1}",
                    modifier = Modifier.widthIn(min = Space.Xxl),
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    textAlign = TextAlign.End,
                    maxLines = 1,
                )
            }
            Cover(track.thumbPath, size = Dimens.ThumbSm)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.Xxs)) {
                Text(
                    track.title,
                    color = currentTitleColor,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    track.artist,
                    color = metaColor,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                formatDuration(track.durationSecs),
                color = metaColor,
                style = MaterialTheme.typography.labelMedium.tabular(),
                maxLines = 1,
            )
        }
        Box(
            Modifier.size(Dimens.Touch),
            contentAlignment = Alignment.Center,
        ) {
            Icon(AppIcons.DragHandle, "Hold and drag to reorder", tint = metaColor, modifier = Modifier.size(Dimens.IconMd))
        }
        IconButton(
            onClick = onRemove,
            enabled = !ghost,
            modifier = Modifier.size(Dimens.Touch),
        ) {
            Icon(AppIcons.Close, "Remove from queue", tint = metaColor, modifier = Modifier.size(Dimens.IconSm))
        }
    }
}

private suspend fun loadPage(env: UiEnv, start: Int, count: Int): List<TrackInfo>? {
    if (count <= 0 || start < 0) return emptyList()
    return try {
        io { env.player.queuePage(start.toUInt(), count.toUInt()) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}
