package dev.okarin.azurose.ui.screens

import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.okarin.azurose.media.PlaybackHub
import dev.okarin.azurose.media.UsbStatus
import dev.okarin.azurose.ui.LocalEnv
import dev.okarin.azurose.ui.LocalPowerSaveMode
import dev.okarin.azurose.ui.components.Cover
import dev.okarin.azurose.ui.components.LocalLikedIds
import dev.okarin.azurose.ui.components.MetadataBadge
import dev.okarin.azurose.ui.components.PlayPauseButton
import dev.okarin.azurose.ui.components.SeekBar
import dev.okarin.azurose.ui.components.SegmentedOptionsRow
import dev.okarin.azurose.ui.components.TrackActionSheet
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.nav.Route
import dev.okarin.azurose.ui.player.LyricsPanel
import dev.okarin.azurose.ui.player.PlayerBackdrop
import dev.okarin.azurose.ui.player.QueuePanel
import dev.okarin.azurose.ui.player.VolumeEqSheet
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.LocalMotionEnabled
import dev.okarin.azurose.ui.theme.OverArtwork
import dev.okarin.azurose.ui.theme.Space
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import uniffi.azurose_ffi.TrackInfo

private val ShortScreen = 640.dp

private enum class PlayerTab(val label: String) {
    Cover("Cover"),
    Lyrics("Lyrics"),
    Queue("Queue"),
}

/**
 * Full-screen Material 3 Expressive player overlay over a blurred-cover backdrop.
 * The shell flips `nav.playerOpen` for the chevron, drag-dismiss, and system back alike.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun NowPlayingScreen(onClose: () -> Unit, onDragProgress: (Boolean) -> Unit = {}) {
    val env = LocalEnv.current
    val state by PlaybackHub.state.collectAsStateWithLifecycle()
    val track = state?.current
    LaunchedEffect(track == null) { if (track == null) onClose() }

    var tabIndex by rememberSaveable { mutableIntStateOf(0) }
    val tab = PlayerTab.entries[tabIndex.coerceIn(0, PlayerTab.entries.lastIndex)]
    var isDragging by remember { mutableStateOf(false) }
    var dismissed by remember { mutableStateOf(false) }
    var dragPx by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(env.nav.playerOpen) {
        if (env.nav.playerOpen) {
            isDragging = false
            dismissed = false
            dragPx = 0f
        }
    }
    val motionEnabled = LocalMotionEnabled.current
    val powerSave = LocalPowerSaveMode.current
    val springBackSpec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    val animatedOffset by animateFloatAsState(
        targetValue = if (isDragging || dismissed) dragPx else 0f,
        animationSpec = if (isDragging || dismissed || !motionEnabled || powerSave) snap() else springBackSpec,
        label = "player-drag-offset",
    )
    val density = LocalDensity.current
    val dismissThresholdPx = with(density) { 108.dp.toPx() }
    val dismissVelocityPx = with(density) { 450.dp.toPx() }
    val onCloseLatest = rememberUpdatedState(onClose)
    val dragProgressLatest = rememberUpdatedState(onDragProgress)
    LaunchedEffect(animatedOffset > 0f) { dragProgressLatest.value(animatedOffset > 0f) }
    DisposableEffect(Unit) { onDispose { dragProgressLatest.value(false) } }
    val dragState = rememberDraggableState { dy -> dragPx = (dragPx + dy).coerceAtLeast(0f) }
    val barDragModifier = Modifier.draggable(
        state = dragState,
        orientation = Orientation.Vertical,
        onDragStarted = {
            dragPx = animatedOffset
            isDragging = true
        },
        onDragStopped = { velocity ->
            if (dragPx >= dismissThresholdPx || velocity >= dismissVelocityPx) {
                dismissed = true
                isDragging = false
                onCloseLatest.value()
            } else {
                isDragging = false
                dragPx = 0f
            }
        },
    )

    OverArtwork {
        val scheme = MaterialTheme.colorScheme
        Box(
            Modifier
                .fillMaxSize()
                .offset { IntOffset(0, animatedOffset.roundToInt()) }
                .background(scheme.background)
                // Swallow touches so nothing underneath the overlay reacts.
                .pointerInput(Unit) { detectTapGestures { } },
        ) {
            if (track == null) return@Box
            PlayerBackdrop(coverPath = track.thumbPath ?: track.fullPath, fullyOpen = env.nav.playerOpen)
            BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                val onTab: (PlayerTab) -> Unit = { tabIndex = it.ordinal }
                if (maxWidth > maxHeight) {
                    val compactControls = maxWidth / 2 < 380.dp
                    Row(Modifier.fillMaxSize()) {
                        Column(Modifier.weight(1f).fillMaxHeight()) {
                            Box(
                                Modifier.weight(1f).fillMaxWidth().padding(horizontal = Space.Gutter, vertical = Space.S),
                                contentAlignment = Alignment.Center,
                            ) { TabPanel(tab, track) }
                            TabChips(
                                tab,
                                onTab,
                                Modifier.fillMaxWidth().padding(horizontal = Space.Gutter, vertical = Space.S),
                            )
                        }
                        Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState())) {
                            TopBar(track, onClose, barDragModifier)
                            Spacer(Modifier.height(Space.S))
                            Controls(
                                track = track,
                                shuffle = state?.shuffle == true,
                                repeat = state?.repeat ?: 0,
                                crossfade = state?.crossfadeApplies == true,
                                compact = compactControls,
                                onClose = onClose,
                            )
                        }
                    }
                } else {
                    val compactControls = maxHeight < ShortScreen || maxWidth < 380.dp
                    Column(Modifier.fillMaxSize()) {
                        TopBar(track, onClose, barDragModifier)
                        Box(
                            Modifier.weight(1f).fillMaxWidth().padding(horizontal = Space.Xl, vertical = Space.Xs),
                            contentAlignment = Alignment.Center,
                        ) { TabPanel(tab, track) }
                        TabChips(
                            tab,
                            onTab,
                            Modifier.fillMaxWidth().padding(horizontal = Space.Xl, vertical = Space.S),
                        )
                        Controls(
                            track = track,
                            shuffle = state?.shuffle == true,
                            repeat = state?.repeat ?: 0,
                            crossfade = state?.crossfadeApplies == true,
                            compact = compactControls,
                            onClose = onClose,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TabPanel(tab: PlayerTab, track: TrackInfo) {
    val motionScheme = MaterialTheme.motionScheme
    var lyricsMounted by remember { mutableStateOf(false) }
    var queueMounted by remember { mutableStateOf(false) }
    LaunchedEffect(tab) {
        if (tab == PlayerTab.Lyrics) lyricsMounted = true
        if (tab == PlayerTab.Queue) queueMounted = true
    }

    val fadeSpec = motionScheme.fastEffectsSpec<Float>()
    val artAlpha by animateFloatAsState(if (tab == PlayerTab.Cover) 1f else 0f, fadeSpec, label = "tab-art")
    val lyricsAlpha by animateFloatAsState(if (tab == PlayerTab.Lyrics) 1f else 0f, fadeSpec, label = "tab-lyrics")
    val queueAlpha by animateFloatAsState(if (tab == PlayerTab.Queue) 1f else 0f, fadeSpec, label = "tab-queue")

    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val artSize = minOf(maxWidth, maxHeight)
        Box(Modifier.tabLayer(tab == PlayerTab.Cover) { artAlpha }, contentAlignment = Alignment.Center) {
            ArtContent(track, interactive = tab == PlayerTab.Cover, modifier = Modifier.size(artSize))
        }
        if (lyricsMounted) {
            Box(Modifier.tabLayer(tab == PlayerTab.Lyrics) { lyricsAlpha }) {
                LyricsPanel(track, Modifier.fillMaxSize(), active = tab == PlayerTab.Lyrics)
            }
        }
        if (queueMounted) {
            Box(Modifier.tabLayer(tab == PlayerTab.Queue) { queueAlpha }, contentAlignment = Alignment.Center) {
                QueuePanel(Modifier.size(artSize), active = tab == PlayerTab.Queue)
            }
        }
    }
}

private fun Modifier.tabLayer(active: Boolean, alpha: () -> Float): Modifier =
    this
        .fillMaxSize()
        .zIndex(if (active) 1f else 0f)
        .graphicsLayer { this.alpha = alpha() }
        .then(
            if (active) {
                Modifier
            } else {
                Modifier
                    .clearAndSetSemantics {}
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                            }
                        }
                    }
            },
        )

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ArtContent(track: TrackInfo, interactive: Boolean, modifier: Modifier = Modifier) {
    val env = LocalEnv.current
    val powerSave = LocalPowerSaveMode.current
    val motion = LocalMotionEnabled.current
    val density = LocalDensity.current
    val skipThreshold = with(density) { 64.dp.toPx() }
    val maxNudgePx = with(density) { 28.dp.toPx() }
    var dragX by remember { mutableFloatStateOf(0f) }
    val animNudge by animateFloatAsState(
        targetValue = if (powerSave || !motion) 0f else dragX,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "art-swipe",
    )

    val coverShape = RoundedCornerShape(20.dp)
    Box(
        modifier
            .graphicsLayer { translationX = animNudge }
            .clip(coverShape)
            .semantics {
                customActions = listOf(
                    CustomAccessibilityAction("Next track") { env.playback.next(); true },
                    CustomAccessibilityAction("Previous track") { env.playback.previous(); true },
                )
            }
            .then(
                if (interactive) {
                    Modifier.pointerInput(skipThreshold, maxNudgePx) {
                        var total = 0f
                        detectHorizontalDragGestures(
                            onDragStart = { total = 0f; dragX = 0f },
                            onDragCancel = { total = 0f; dragX = 0f },
                            onDragEnd = {
                                when {
                                    total <= -skipThreshold -> env.playback.next()
                                    total >= skipThreshold -> env.playback.previous()
                                }
                                total = 0f
                                dragX = 0f
                            },
                            onHorizontalDrag = { change, amount ->
                                change.consume()
                                total += amount
                                dragX = (total * 0.25f).coerceIn(-maxNudgePx, maxNudgePx)
                            },
                        )
                    }
                } else {
                    Modifier
                },
            ),
    ) {
        Cover(track.fullPath ?: track.thumbPath, Modifier.fillMaxSize(), bordered = false, shape = coverShape)
    }
}

@Composable
private fun TabChips(selected: PlayerTab, onSelect: (PlayerTab) -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Box(modifier, contentAlignment = Alignment.Center) {
        SegmentedOptionsRow(
            options = PlayerTab.entries.map { it to it.label },
            selected = selected,
            onSelect = onSelect,
            modifier = Modifier.widthIn(max = 320.dp).fillMaxWidth(),
            colors = SegmentedButtonDefaults.colors(
                activeContainerColor = scheme.secondaryContainer,
                activeContentColor = scheme.onSecondaryContainer,
                inactiveContainerColor = scheme.surfaceContainerHigh.copy(alpha = 0.72f),
                inactiveContentColor = scheme.onSurfaceVariant,
                activeBorderColor = scheme.outline,
                inactiveBorderColor = scheme.outlineVariant,
            ),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TopBar(
    track: TrackInfo,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val env = LocalEnv.current
    val scheme = MaterialTheme.colorScheme
    var sheet by remember { mutableStateOf(false) }
    var audioSheet by remember { mutableStateOf(false) }

    CenterAlignedTopAppBar(
        title = {
            Column(
                Modifier
                    .widthIn(min = Dimens.Touch)
                    .heightIn(min = Dimens.Touch)
                    .then(
                        if (track.album.isNotBlank()) {
                            Modifier.clickable(
                                role = Role.Button,
                                onClickLabel = "Open album",
                            ) {
                                onClose()
                                env.nav.push(Route.Album(track.album))
                            }
                        } else {
                            Modifier
                        },
                    ),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    "Now playing",
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
                if (track.album.isNotBlank()) {
                    Text(
                        track.album,
                        color = scheme.onSurface.copy(alpha = 0.88f),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        modifier = modifier,
        navigationIcon = {
            IconButton(onClick = onClose) {
                Icon(AppIcons.ExpandMore, "Close player", modifier = Modifier.size(Dimens.IconMd))
            }
        },
        actions = {
            IconButton(onClick = { audioSheet = true }) {
                Icon(AppIcons.VolumeUp, "Volume and equalizer", modifier = Modifier.size(Dimens.IconMd))
            }
            IconButton(onClick = { sheet = true }) {
                Icon(AppIcons.MoreVert, "Track actions", modifier = Modifier.size(Dimens.IconMd))
            }
        },
        windowInsets = WindowInsets(0, 0, 0, 0),
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = Color.Transparent,
            scrolledContainerColor = Color.Transparent,
            navigationIconContentColor = scheme.onSurface,
            titleContentColor = scheme.onSurface,
            actionIconContentColor = scheme.onSurface,
        ),
    )

    if (sheet) TrackActionSheet(track, onDismiss = { sheet = false })
    if (audioSheet) VolumeEqSheet(onDismiss = { audioSheet = false })
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Controls(
    track: TrackInfo,
    shuffle: Boolean,
    repeat: Int,
    crossfade: Boolean,
    compact: Boolean,
    onClose: () -> Unit,
) {
    val env = LocalEnv.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    // Control state, not decoration: the real flag, not the lifecycle-gated LocalIsPlaying.
    val isPlaying by PlaybackHub.isPlaying.collectAsStateWithLifecycle()
    val usb by PlaybackHub.usb.collectAsStateWithLifecycle()
    val likedState = LocalLikedIds.current
    val isLiked by remember(track.id, likedState) { derivedStateOf { track.id in likedState.value } }

    Column(Modifier.fillMaxWidth().padding(horizontal = Space.Xl).padding(top = Space.S, bottom = Space.L)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(Space.S),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    track.title,
                    color = scheme.onSurface,
                    style = (if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall)
                        .copy(fontWeight = FontWeight.Bold),
                    maxLines = if (compact) 1 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (track.artist.isNotBlank()) {
                    Box(
                        Modifier
                            .widthIn(min = Dimens.Touch)
                            .heightIn(min = Dimens.Touch)
                            .clickable(
                                role = Role.Button,
                                onClickLabel = "Open artist",
                            ) {
                                scope.launch {
                                    val link = runCatching { env.library.resolveArtistForTrack(track.id) }.getOrNull()
                                    if (link != null) {
                                        onClose()
                                        env.nav.push(Route.Artist(link.name))
                                    } else {
                                        Toast.makeText(context, "No artist page for this track", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                            .padding(top = Space.Xxs),
                        contentAlignment = Alignment.TopStart,
                    ) {
                        Text(
                            track.artist,
                            color = scheme.onSurfaceVariant,
                            style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            IconToggleButton(
                checked = isLiked,
                onCheckedChange = { env.collections.toggleLiked(track.id) },
                modifier = Modifier.size(Dimens.Touch),
            ) {
                Icon(
                    if (isLiked) AppIcons.Favorite else AppIcons.FavoriteBorder,
                    contentDescription = "Like",
                    tint = if (isLiked) scheme.error else scheme.onSurfaceVariant,
                    modifier = Modifier.size(Dimens.IconMd),
                )
            }
        }

        val hiRes = track.bitsPerSample > 16 || track.sampleRate > 48_000
        val usbActive = usb as? UsbStatus.Active
        if (track.artist.isBlank()) Spacer(Modifier.height(Space.S))
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.S),
        ) {
            if (usbActive != null) {
                MetadataBadge("Bit-perfect", scheme.primaryContainer, scheme.onPrimaryContainer)
            } else {
                MetadataBadge("Shared output", scheme.surfaceContainerHigh, scheme.onSurfaceVariant)
            }
            if (hiRes) {
                MetadataBadge("Hi-res", scheme.tertiaryContainer, scheme.onTertiaryContainer)
            }
            if (track.qualityLabel.isNotBlank()) {
                MetadataBadge(track.qualityLabel, scheme.surfaceContainerHigh, scheme.onSurface)
            }
            if (crossfade) {
                MetadataBadge("Crossfade", scheme.secondaryContainer, scheme.onSecondaryContainer)
            }
        }

        Spacer(Modifier.height(if (compact) Space.Xs else Space.S))
        SeekBar(
            onSeek = { env.playback.seekTo(it) },
            fallbackDurationMs = (track.durationSecs * 1000).toLong(),
            trackKey = track.id,
        )
        Spacer(Modifier.height(Space.S))

        val sideBtnSize = if (compact) 48.dp else 56.dp
        val sideIconSize = if (compact) Dimens.IconMd else Dimens.IconLg
        val playBtnSize = if (compact) 64.dp else 76.dp
        val playIconSize = if (compact) Dimens.IconLg else Dimens.IconXl
        val modeColors = IconButtonDefaults.filledTonalIconToggleButtonColors(
            containerColor = Color.Transparent,
            contentColor = scheme.onSurfaceVariant,
            checkedContainerColor = scheme.secondaryContainer,
            checkedContentColor = scheme.onSecondaryContainer,
        )
        val navColors = IconButtonDefaults.filledTonalIconButtonColors(
            containerColor = scheme.surfaceContainerHigh,
            contentColor = scheme.onSurface,
        )

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(if (compact) Space.S else Space.M, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilledTonalIconToggleButton(
                checked = shuffle,
                onCheckedChange = { env.playback.toggleShuffle() },
                modifier = Modifier
                    .size(Dimens.Touch)
                    .semantics { stateDescription = if (shuffle) "On" else "Off" },
                shapes = IconButtonDefaults.toggleableShapes(),
                colors = modeColors,
            ) {
                Icon(AppIcons.Shuffle, "Shuffle", modifier = Modifier.size(Dimens.IconMd))
            }
            FilledTonalIconButton(
                onClick = { env.playback.previous() },
                modifier = Modifier.size(sideBtnSize),
                shapes = IconButtonDefaults.shapes(),
                colors = navColors,
            ) {
                Icon(AppIcons.SkipPrevious, "Previous", modifier = Modifier.size(sideIconSize))
            }
            PlayPauseButton(
                playing = isPlaying,
                onClick = { env.playback.togglePlay() },
                size = playBtnSize,
                iconSize = playIconSize,
            )
            FilledTonalIconButton(
                onClick = { env.playback.next() },
                modifier = Modifier.size(sideBtnSize),
                shapes = IconButtonDefaults.shapes(),
                colors = navColors,
            ) {
                Icon(AppIcons.SkipNext, "Next", modifier = Modifier.size(sideIconSize))
            }
            FilledTonalIconToggleButton(
                checked = repeat != 0,
                onCheckedChange = { env.playback.cycleRepeat() },
                modifier = Modifier
                    .size(Dimens.Touch)
                    .semantics {
                        stateDescription = when (repeat) {
                            0 -> "Off"
                            2 -> "Repeat one"
                            else -> "Repeat all"
                        }
                    },
                shapes = IconButtonDefaults.toggleableShapes(),
                colors = modeColors,
            ) {
                Icon(
                    if (repeat == 2) AppIcons.RepeatOne else AppIcons.Repeat,
                    "Repeat",
                    modifier = Modifier.size(Dimens.IconMd),
                )
            }
        }
    }
}
