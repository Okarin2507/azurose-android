package dev.okarin.azurose.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.okarin.azurose.ScanUi
import dev.okarin.azurose.ui.LocalEnv
import dev.okarin.azurose.ui.components.AppOutlinedButton
import dev.okarin.azurose.ui.components.ConfirmDialog
import dev.okarin.azurose.ui.components.DangerButton
import dev.okarin.azurose.ui.components.EmptyMessage
import dev.okarin.azurose.ui.components.PrimaryButton
import dev.okarin.azurose.ui.components.ScreenHeader
import dev.okarin.azurose.ui.components.TonalButton
import dev.okarin.azurose.ui.components.pluralCount
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.io
import dev.okarin.azurose.ui.motion.enterOnce
import dev.okarin.azurose.ui.motion.rememberEnterScope
import dev.okarin.azurose.ui.nav.Route
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.Space
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import uniffi.azurose_ffi.LibrarySnapshot
import uniffi.azurose_ffi.SortOption
import uniffi.azurose_ffi.librarySorts

/**
 * The library tab: albums grid or artists list, sort menu, multi-select album removal and
 * scan feedback.
 */
@Composable
fun LibraryScreen() {
    val env = LocalEnv.current
    val snapshot by env.library.library.collectAsStateWithLifecycle()
    val settings by env.library.settings.collectAsStateWithLifecycle()
    val scan by env.library.scan.collectAsStateWithLifecycle()
    val scheme = MaterialTheme.colorScheme

    // Local override so the tab reacts immediately; the persisted setting is the source of truth otherwise.
    var viewOverride by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(settings?.libraryView) {
        if (settings?.libraryView == viewOverride) viewOverride = null
    }
    val view = viewOverride ?: settings?.libraryView ?: "albums"
    val albumsView = view != "artists"

    val albumGridState = rememberLazyGridState()
    val artistListState = rememberLazyListState()

    LaunchedEffect(env.nav.libraryScrollToTopPending) {
        if (env.nav.consumeLibraryScrollToTop()) {
            albumGridState.scrollToItem(0)
            artistListState.scrollToItem(0)
        }
    }
    var lastAlbumsView by rememberSaveable { mutableStateOf(albumsView) }
    LaunchedEffect(albumsView) {
        if (lastAlbumsView != albumsView) {
            lastAlbumsView = albumsView
            albumGridState.scrollToItem(0)
            artistListState.scrollToItem(0)
        }
    }
    var lastSort by rememberSaveable { mutableStateOf(snapshot?.sort) }
    LaunchedEffect(snapshot?.sort) {
        val currentSort = snapshot?.sort ?: return@LaunchedEffect
        val previous = lastSort
        lastSort = currentSort
        if (previous != null && previous != currentSort) {
            albumGridState.scrollToItem(0)
            artistListState.scrollToItem(0)
        }
    }

    var selecting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var confirmDelete by remember { mutableStateOf(false) }

    fun exitSelect() {
        selecting = false
        selected = emptySet()
        confirmDelete = false
    }

    BackHandler(enabled = selecting && !env.nav.playerOpen) { exitSelect() }

    val sorts by produceState<List<SortOption>>(emptyList()) { value = io { librarySorts() } }
    var sortMenu by remember { mutableStateOf(false) }
    val scanningNow = scan is ScanUi.Running

    val summaryStatus = snapshot?.let { s ->
        val primary = if (albumsView) pluralCount(s.albums.size, "album", "albums") else pluralCount(s.artists.size, "artist", "artists")
        "$primary · ${pluralCount(s.trackCount, "track", "tracks")}"
    }

    Column(Modifier.fillMaxSize()) {
        ScreenHeader(
            title = "Azurose",
            status = summaryStatus,
        ) {
            IconButton(onClick = { env.scan() }, enabled = !scanningNow) {
                Icon(AppIcons.Refresh, "Rescan library", modifier = Modifier.size(Dimens.IconMd))
            }
            Box {
                IconButton(onClick = { sortMenu = true }) {
                    Icon(AppIcons.Sort, "Sort", modifier = Modifier.size(Dimens.IconMd))
                }
                DropdownMenu(
                    expanded = sortMenu,
                    onDismissRequest = { sortMenu = false },
                ) {
                    val current = snapshot?.sort
                    sorts.forEach { option ->
                        val isSelected = option.key == current
                        DropdownMenuItem(
                            text = {
                                Text(
                                    option.label,
                                    color = if (isSelected) scheme.primary else scheme.onSurface,
                                    style = MaterialTheme.typography.bodyLarge.copy(
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    ),
                                )
                            },
                            onClick = {
                                sortMenu = false
                                env.library.setSort(option.key)
                            },
                        )
                    }
                }
            }
        }

        PrimaryTabRow(
            selectedTabIndex = if (albumsView) 0 else 1,
            containerColor = scheme.surface,
            divider = { HorizontalDivider(color = scheme.outlineVariant) },
        ) {
            Tab(
                selected = albumsView,
                onClick = {
                    viewOverride = "albums"
                    env.library.setView("albums")
                },
                text = { Text("Albums") },
            )
            Tab(
                selected = !albumsView,
                onClick = {
                    viewOverride = "artists"
                    if (selecting) exitSelect()
                    env.library.setView("artists")
                    env.library.retryArtistPictures()
                },
                text = { Text("Artists") },
            )
        }

        ScanStrip(scan) { env.library.cancelScan() }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            val snap = snapshot
            when {
                snap == null -> EmptyMessage("Loading…")
                snap.trackCount == 0u && scan !is ScanUi.Running -> {
                    Column(
                        Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        EmptyMessage("No music yet")
                        Row(horizontalArrangement = Arrangement.spacedBy(Space.M)) {
                            PrimaryButton("Scan", env.scan)
                            TonalButton("Add folder", env.addFolder)
                        }
                    }
                }
                albumsView -> AlbumGrid(
                    snap, albumGridState, selecting, selected,
                    onOpen = { env.nav.push(Route.Album(it)) },
                    onToggle = { key -> selected = if (key in selected) selected - key else selected + key },
                    onStartSelect = { key ->
                        selecting = true
                        selected = setOf(key)
                    },
                )
                else -> ArtistList(snap, artistListState) { env.nav.push(Route.Artist(it)) }
            }
        }

        if (selecting) {
            val allKeys = remember(snapshot) { snapshot?.albums?.map { it.key }.orEmpty() }
            SelectionBar(
                count = selected.size,
                onSelectAll = { selected = allKeys.toSet() },
                onCancel = { exitSelect() },
                onDelete = { confirmDelete = true },
            )
        }
    }

    if (confirmDelete && selected.isNotEmpty()) {
        val n = selected.size
        ConfirmDialog(
            message = "Remove $n ${if (n == 1) "album" else "albums"} from the library? The music files are not deleted.",
            confirmLabel = "Delete",
            onConfirm = {
                val keys = selected.toList()
                confirmDelete = false
                env.library.deleteAlbums(keys) { exitSelect() }
            },
            onDismiss = { confirmDelete = false },
        )
    }

    // Albums can vanish (rescan, delete): drop selected keys that no longer exist.
    LaunchedEffect(snapshot) {
        val present = snapshot?.albums?.mapTo(HashSet()) { it.key } ?: return@LaunchedEffect
        if (selected.any { it !in present }) selected = selected.filterTo(HashSet()) { it in present }
    }
}

@Composable
private fun AlbumGrid(
    snap: LibrarySnapshot,
    state: LazyGridState,
    selecting: Boolean,
    selected: Set<String>,
    onOpen: (String) -> Unit,
    onToggle: (String) -> Unit,
    onStartSelect: (String) -> Unit,
) {
    val enter = rememberEnterScope()
    LazyVerticalGrid(
        columns = GridCells.Adaptive(156.dp),
        state = state,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = Space.L, end = Space.L, top = Space.M, bottom = Space.Xl),
        horizontalArrangement = Arrangement.spacedBy(Space.M),
        verticalArrangement = Arrangement.spacedBy(Space.M),
    ) {
        items(snap.albums, key = { it.key }, contentType = { "album" }) { album ->
            AlbumCard(
                album = album,
                selecting = selecting,
                selected = album.key in selected,
                onClick = { if (selecting) onToggle(album.key) else onOpen(album.key) },
                onLongClick = { if (selecting) onToggle(album.key) else onStartSelect(album.key) },
                modifier = Modifier.enterOnce(enter, album.key),
            )
        }
    }
}

@Composable
private fun ArtistList(snap: LibrarySnapshot, state: LazyListState, onOpen: (String) -> Unit) {
    val env = LocalEnv.current
    val artistPictures by env.library.artistPictures.collectAsStateWithLifecycle()
    val enter = rememberEnterScope()
    LaunchedEffect(snap.artists) {
        val visible = state.layoutInfo.visibleItemsInfo.mapNotNull { snap.artists.getOrNull(it.index)?.pictureKey }
        env.library.ensureArtistPictures(snap.artists, visible)
    }
    LaunchedEffect(state, snap.artists) {
        snapshotFlow {
            state.layoutInfo.visibleItemsInfo.mapNotNull { snap.artists.getOrNull(it.index)?.pictureKey }
        }
            .distinctUntilChanged()
            .collectLatest { keys ->
                // A fast scroll would otherwise reprioritize the fetch queue on every frame.
                delay(120)
                if (keys.isNotEmpty()) env.library.prioritizeArtistPictures(keys)
            }
    }
    LazyColumn(modifier = Modifier.fillMaxSize(), state = state, contentPadding = PaddingValues(bottom = Space.Xl)) {
        items(snap.artists, key = { it.name }, contentType = { "artist" }) { artist ->
            ArtistRow(
                artist = artist,
                picturePath = artistPictures[artist.pictureKey],
                onClick = { onOpen(artist.name) },
                modifier = Modifier.enterOnce(enter, artist.name),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ScanStrip(scan: ScanUi, onCancel: () -> Unit) {
    val env = LocalEnv.current
    val dismiss = { env.library.dismissScanResult() }
    val scheme = MaterialTheme.colorScheme

    // The result hides itself after a while: LibraryViewModel clears it back to Idle.
    when (scan) {
        ScanUi.Idle -> Unit
        is ScanUi.Running -> Card(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Space.L, vertical = Space.S),
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainerLow),
        ) {
            Column(
                Modifier.padding(horizontal = Space.M, vertical = Space.S),
                verticalArrangement = Arrangement.spacedBy(Space.S),
            ) {
                val phase = scan.phase.replaceFirstChar { it.titlecase() }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (scan.total > 0u) "$phase ${scan.scanned}/${scan.total}" else phase,
                        modifier = Modifier.weight(1f),
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(onClick = onCancel) {
                        Text("Cancel")
                    }
                }
                if (scan.total > 0u) {
                    LinearWavyProgressIndicator(
                        progress = { (scan.scanned.toFloat() / scan.total.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }
        is ScanUi.Failed -> Card(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Space.L, vertical = Space.S),
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = scheme.errorContainer),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(start = Space.M, end = Space.Xs, top = Space.Xs, bottom = Space.Xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.S),
            ) {
                Text(
                    scan.message,
                    modifier = Modifier.weight(1f),
                    color = scheme.onErrorContainer,
                    style = MaterialTheme.typography.bodySmall,
                )
                IconButton(onClick = dismiss) {
                    Icon(AppIcons.Close, "Dismiss", tint = scheme.onErrorContainer, modifier = Modifier.size(Dimens.IconMd))
                }
            }
        }
        is ScanUi.Done -> {
            val summary = scan.summary
            val parts = buildList {
                if (summary.addedTracks > 0u) add("+${summary.addedTracks} tracks")
                if (summary.newAlbums > 0u) add("+${summary.newAlbums} albums")
                if (summary.updatedTracks > 0u) add("${summary.updatedTracks} updated")
                if (summary.removedTracks > 0u) add("-${summary.removedTracks} removed")
                if (summary.covers > 0u) add("${summary.covers} covers")
            }
            val doneLabel = if (parts.isEmpty()) "Library up to date" else parts.joinToString(" · ")
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Space.L, vertical = Space.S),
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.cardColors(containerColor = scheme.secondaryContainer),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(start = Space.M, end = Space.Xs, top = Space.Xs, bottom = Space.Xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.S),
                ) {
                    Text(
                        doneLabel,
                        modifier = Modifier.weight(1f),
                        color = scheme.onSecondaryContainer,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    IconButton(onClick = dismiss) {
                        Icon(AppIcons.Close, "Dismiss", tint = scheme.onSecondaryContainer, modifier = Modifier.size(Dimens.IconMd))
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectionBar(count: Int, onSelectAll: () -> Unit, onCancel: () -> Unit, onDelete: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = scheme.surfaceContainer,
        tonalElevation = 3.dp,
    ) {
        Column(Modifier.fillMaxWidth()) {
            HorizontalDivider(color = scheme.outlineVariant)
            Column(
                Modifier.fillMaxWidth().padding(horizontal = Space.L, vertical = Space.M),
                verticalArrangement = Arrangement.spacedBy(Space.S),
            ) {
                Text("$count selected", color = scheme.primary, style = MaterialTheme.typography.titleSmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.S)) {
                    AppOutlinedButton("Select all", onSelectAll, Modifier.weight(1f))
                    AppOutlinedButton("Cancel", onCancel, Modifier.weight(1f))
                    DangerButton("Delete", onDelete, Modifier.weight(1f), enabled = count > 0)
                }
            }
        }
    }
}
