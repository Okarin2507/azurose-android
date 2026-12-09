package dev.okarin.azurose.ui.screens

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.okarin.azurose.ui.LocalEnv
import dev.okarin.azurose.ui.components.ActionRow
import dev.okarin.azurose.ui.components.ConfirmDialog
import dev.okarin.azurose.ui.components.Cover
import dev.okarin.azurose.ui.components.CoverPickerSheet
import dev.okarin.azurose.ui.components.EmptyMessage
import dev.okarin.azurose.ui.components.LocalLikedIds
import dev.okarin.azurose.ui.components.PlaylistPicker
import dev.okarin.azurose.ui.components.ScreenHeader
import dev.okarin.azurose.ui.components.SectionTitle
import dev.okarin.azurose.ui.components.SheetAction
import dev.okarin.azurose.ui.components.TrackActionSheet
import dev.okarin.azurose.ui.components.TrackRow
import dev.okarin.azurose.ui.components.formatDuration
import dev.okarin.azurose.ui.components.pluralCount
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.io
import dev.okarin.azurose.ui.nav.Route
import dev.okarin.azurose.ui.nav.TagTarget
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.Space
import kotlinx.coroutines.launch
import uniffi.azurose_ffi.AlbumDetail
import uniffi.azurose_ffi.TrackInfo

private sealed interface AlbumListRow {
    data class Disc(val number: Int) : AlbumListRow
    data class Track(val index: Int, val track: TrackInfo) : AlbumListRow
}

private fun albumRows(tracks: List<TrackInfo>): List<AlbumListRow> {
    val byDisc = tracks.withIndex().groupBy { it.value.discNumber }.toSortedMap()
    val rows = ArrayList<AlbumListRow>(tracks.size + byDisc.size)
    for ((disc, group) in byDisc) {
        if (byDisc.size > 1) rows += AlbumListRow.Disc(disc)
        for (item in group) rows += AlbumListRow.Track(item.index, item.value)
    }
    return rows
}

/**
 * Album page: cover over a palette-tinted gradient, play/shuffle buttons and the track list
 * (grouped by disc for multi-disc albums).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlbumDetailScreen(key: String) {
    val env = LocalEnv.current
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val revision by env.library.libraryRevision.collectAsStateWithLifecycle()
    val load by produceState<DetailLoad<AlbumDetail>?>(null, key, revision) {
        value = DetailLoad(io { runCatching { env.engine.getAlbumDetail(key) }.getOrNull() })
    }
    val detail = load?.value
    if (detail == null) {
        Column(Modifier.fillMaxSize()) {
            ScreenHeader("Album", onBack = { env.nav.pop() })
            if (load != null) EmptyMessage("Album not found")
        }
        return
    }

    val album = detail.album
    val tracks = detail.tracks
    val trackIds = remember(tracks) { tracks.map { it.id } }
    val rows = remember(tracks) { albumRows(tracks) }
    var sheetTrack by remember { mutableStateOf<TrackInfo?>(null) }
    var albumMenu by remember { mutableStateOf(false) }
    var pickingPlaylist by remember { mutableStateOf(false) }
    var showCoverPicker by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun say(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    val coverPath = album.fullPath ?: album.thumbPath
    val heroGlow by produceState<Color?>(null, coverPath) {
        value = env.library.detailPalette(coverPath)?.glow
    }
    val likedIds = LocalLikedIds.current
    val allLiked by remember(trackIds, likedIds) {
        derivedStateOf { trackIds.isNotEmpty() && trackIds.all { it in likedIds.value } }
    }
    val meta = buildList {
        if (album.year > 0) add(album.year.toString())
        add(pluralCount(album.trackCount, "track", "tracks"))
        add(formatDuration(album.durationSecs))
    }.joinToString(" · ")
    // Old libraries may still carry a single unsplit credit: keep it as the subtitle link.
    val fallbackArtist = album.artist.takeIf { detail.artistLinks.isEmpty() && it.isNotBlank() }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = Space.L)) {
        item(key = "header", contentType = "header") {
            DetailHero(
                coverPath = coverPath,
                title = album.name,
                meta = meta,
                artistLinks = detail.artistLinks,
                onArtistClick = { env.nav.push(Route.Artist(it)) },
                subtitle = fallbackArtist,
                onSubtitle = fallbackArtist?.let { name -> { env.nav.push(Route.Artist(name)) } },
                quality = album.qualityLabel,
                heroGlow = heroGlow,
                tintFromDetail = true,
                header = {
                    ScreenHeader("Album", onBack = { env.nav.pop() }, containerColor = Color.Transparent) {
                        if (trackIds.isNotEmpty()) {
                            IconToggleButton(
                                checked = allLiked,
                                onCheckedChange = { env.collections.setTracksLiked(trackIds, !allLiked) },
                            ) {
                                Icon(
                                    if (allLiked) AppIcons.Favorite else AppIcons.FavoriteBorder,
                                    contentDescription = if (allLiked) "Unlike album" else "Like album",
                                    tint = if (allLiked) scheme.error else scheme.onSurface,
                                    modifier = Modifier.size(Dimens.IconMd),
                                )
                            }
                        }
                        IconButton(onClick = {
                            pickingPlaylist = false
                            albumMenu = true
                        }) {
                            Icon(AppIcons.MoreVert, "Album actions", modifier = Modifier.size(Dimens.IconMd))
                        }
                    }
                },
                actions = {
                    DetailActionButtons(
                        onPlay = { env.playback.playAlbum(key, null) },
                        onShuffle = { env.playback.playAlbumShuffled(key) },
                        enabled = tracks.isNotEmpty(),
                    )
                },
            )
        }
        if (tracks.isEmpty()) {
            item(key = "empty", contentType = "empty") { EmptyMessage("No tracks") }
        }
        items(
            rows,
            key = { row ->
                when (row) {
                    is AlbumListRow.Disc -> "disc-${row.number}"
                    is AlbumListRow.Track -> "track-${row.index}-${row.track.id}"
                }
            },
            contentType = { row ->
                when (row) {
                    is AlbumListRow.Disc -> "disc"
                    is AlbumListRow.Track -> "track"
                }
            },
        ) { row ->
            when (row) {
                is AlbumListRow.Disc -> SectionTitle(
                    "Disc ${row.number}",
                    Modifier.padding(start = Space.Gutter, end = Space.Gutter, top = Space.L, bottom = Space.Xs),
                )
                is AlbumListRow.Track -> TrackRow(
                    row.track,
                    onClick = { env.playback.playAlbum(key, row.index) },
                    onMore = { sheetTrack = row.track },
                    number = row.track.trackNumber.toString().padStart(2, '0'),
                )
            }
        }
    }

    sheetTrack?.let { TrackActionSheet(it, onDismiss = { sheetTrack = null }) }

    if (albumMenu) {
        ModalBottomSheet(onDismissRequest = { albumMenu = false }) {
            Column(Modifier.navigationBarsPadding().padding(bottom = Space.M)) {
                Row(
                    Modifier.padding(horizontal = Space.Gutter, vertical = Space.M),
                    horizontalArrangement = Arrangement.spacedBy(Space.M),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Cover(coverPath, size = Dimens.ThumbMd)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.Xxs)) {
                        Text(
                            album.name,
                            color = scheme.onSurface,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            album.artist,
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                HorizontalDivider(color = scheme.outlineVariant)
                if (pickingPlaylist) {
                    PlaylistPicker(trackIds = trackIds) { name ->
                        say("Added album to $name")
                        albumMenu = false
                    }
                } else {
                    val actions = listOf(
                        SheetAction("Play next", AppIcons.PlaylistPlay, enabled = trackIds.isNotEmpty()) {
                            env.playback.playNext(trackIds)
                            say("Plays next")
                            albumMenu = false
                        },
                        SheetAction("Add to queue", AppIcons.QueueMusic, enabled = trackIds.isNotEmpty()) {
                            env.playback.enqueue(trackIds)
                            say("Added to queue")
                            albumMenu = false
                        },
                        SheetAction("Add to playlist", AppIcons.Add, enabled = trackIds.isNotEmpty()) {
                            pickingPlaylist = true
                        },
                        SheetAction("Edit album tags", AppIcons.Edit) {
                            albumMenu = false
                            env.nav.push(Route.TagEditor(TagTarget.Album(key)))
                        },
                        SheetAction("Fetch cover online", AppIcons.Download) {
                            albumMenu = false
                            showCoverPicker = true
                        },
                        SheetAction("Scan ReplayGain", AppIcons.Tune, enabled = trackIds.isNotEmpty()) {
                            albumMenu = false
                            say("Scanning ReplayGain…")
                            env.library.scanAlbumReplayGain(key) { msg -> say(msg) }
                        },
                        SheetAction("Remove from library", AppIcons.Delete, danger = true) {
                            albumMenu = false
                            confirmDelete = true
                        },
                    )
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                        actions.forEach { ActionRow(it) }
                    }
                }
            }
        }
    }

    if (showCoverPicker) {
        CoverPickerSheet(
            initialAlbum = album.name,
            initialArtist = album.artist,
            trackTitle = tracks.firstOrNull()?.title.orEmpty(),
            year = album.year,
            onDismiss = { showCoverPicker = false },
            onPickedFile = { file ->
                scope.launch {
                    val ok = io {
                        try {
                            env.engine.applyAlbumCover(key, file.absolutePath) != null
                        } finally {
                            file.delete()
                        }
                    }
                    if (ok) {
                        env.library.reload()
                        say("Cover applied")
                    } else {
                        say("Could not apply cover")
                    }
                }
            },
        )
    }

    if (confirmDelete) {
        ConfirmDialog(
            message = "Remove \"${album.name}\" from the library? The music files are not deleted.",
            confirmLabel = "Delete",
            onConfirm = {
                confirmDelete = false
                env.library.deleteAlbums(listOf(key)) { removed ->
                    if (removed > 0) env.nav.pop()
                }
            },
            onDismiss = { confirmDelete = false },
        )
    }
}
