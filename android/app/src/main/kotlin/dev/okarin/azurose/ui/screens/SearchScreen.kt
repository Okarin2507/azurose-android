package dev.okarin.azurose.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.okarin.azurose.ui.LocalEnv
import dev.okarin.azurose.ui.components.AppFilterChip
import dev.okarin.azurose.ui.components.ArtistAvatar
import dev.okarin.azurose.ui.components.Cover
import dev.okarin.azurose.ui.components.ScreenHeader
import dev.okarin.azurose.ui.components.SectionTitle
import dev.okarin.azurose.ui.components.TrackActionSheet
import dev.okarin.azurose.ui.components.TrackRow
import dev.okarin.azurose.ui.components.pluralCount
import dev.okarin.azurose.ui.components.rememberSyncedTextState
import dev.okarin.azurose.ui.components.stableKeys
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.io
import dev.okarin.azurose.ui.motion.enterOnce
import dev.okarin.azurose.ui.motion.rememberEnterScope
import dev.okarin.azurose.ui.nav.PlaylistKind
import dev.okarin.azurose.ui.nav.Route
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.Space
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import uniffi.azurose_ffi.SearchResults
import uniffi.azurose_ffi.TrackInfo

private val NoResults = SearchResults(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())

private enum class SearchFilter(val label: String) {
    All("All"),
    Albums("Albums"),
    Artists("Artists"),
    Playlists("Playlists"),
    Tracks("Tracks"),
}

/** Search tab: debounced search over albums, artists, playlists, smart playlists and tracks. */
@Composable
fun SearchScreen() {
    val env = LocalEnv.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(SearchFilter.All) }
    var results by remember { mutableStateOf<SearchResults?>(null) }
    var sheetTrack by remember { mutableStateOf<TrackInfo?>(null) }

    val libraryRevision by env.library.libraryRevision.collectAsStateWithLifecycle()
    val collectionsRevision by env.collections.collectionsRevision.collectAsStateWithLifecycle()
    val artistPictures by env.library.artistPictures.collectAsStateWithLifecycle()
    LaunchedEffect(results?.artists) {
        val artists = results?.artists.orEmpty()
        if (artists.isNotEmpty()) env.library.ensureArtistPictures(artists, artists.map { it.pictureKey })
    }
    // A rescan, delete, or playlist edit changes what exists: refresh the results of the current query too.
    LaunchedEffect(query, libraryRevision, collectionsRevision) {
        if (query.isBlank()) {
            results = null
            return@LaunchedEffect
        }
        delay(250)
        results = try {
            io { env.engine.searchLibrary(query) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            NoResults
        }
    }

    val hideKeyboardOnScroll = remember(keyboard) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y != 0f) keyboard?.hide()
                return Offset.Zero
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        ScreenHeader("Search")
        SearchField(
            query = query,
            onQueryChange = { query = it },
            onSearch = {
                keyboard?.hide()
                focusManager.clearFocus()
            },
        )

        val r = results
        val playlistHitsCount = if (r == null) 0 else r.playlists.size + r.smartPlaylists.size
        val hasAnyResults = r != null &&
            (r.albums.isNotEmpty() || r.artists.isNotEmpty() || playlistHitsCount > 0 || r.tracks.isNotEmpty())
        if (hasAnyResults) {
            val total = r.albums.size + r.artists.size + playlistHitsCount + r.tracks.size
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = Space.Gutter, vertical = Space.Xs),
                horizontalArrangement = Arrangement.spacedBy(Space.S),
            ) {
                val counts = listOf(
                    SearchFilter.All to total,
                    SearchFilter.Albums to r.albums.size,
                    SearchFilter.Artists to r.artists.size,
                    SearchFilter.Playlists to playlistHitsCount,
                    SearchFilter.Tracks to r.tracks.size,
                )
                counts.forEach { (tab, count) ->
                    if (tab == SearchFilter.All || count > 0) {
                        AppFilterChip(
                            label = "${tab.label} ($count)",
                            selected = filter == tab,
                            onClick = { filter = tab },
                        )
                    }
                }
            }
        }

        when {
            query.isBlank() -> IdlePanel(
                "Search your library",
                "Find tracks, albums, artists and playlists.",
            )
            r == null -> Unit
            !hasAnyResults -> IdlePanel(
                "No results for \u201C${query.trim()}\u201D",
                "Try a different search.",
            )
            else -> {
                val showAlbums = (filter == SearchFilter.All || filter == SearchFilter.Albums) && r.albums.isNotEmpty()
                val showArtists = (filter == SearchFilter.All || filter == SearchFilter.Artists) && r.artists.isNotEmpty()
                val showPlaylists = (filter == SearchFilter.All || filter == SearchFilter.Playlists) && playlistHitsCount > 0
                val showTracks = (filter == SearchFilter.All || filter == SearchFilter.Tracks) && r.tracks.isNotEmpty()
                if (!showAlbums && !showArtists && !showPlaylists && !showTracks) {
                    IdlePanel(
                        "No results for \u201C${query.trim()}\u201D",
                        if (filter == SearchFilter.All) "Try a different search." else "Nothing in ${filter.label.lowercase()} matches this search.",
                    )
                } else {
                    val trackIds = remember(r) { r.tracks.map { it.id } }
                    val trackKeys = remember(r) { stableKeys(r.tracks.map { "t:${it.id}" }) }
                    // A fresh cascade per query; a refresh of the same query (rescan, playlist edit) keeps
                    // the scope, so rows whose key survives it do not replay.
                    val enter = rememberEnterScope(query)
                    val headerPad = Modifier.padding(start = Space.Gutter, end = Space.Gutter, top = Space.L, bottom = Space.S)
                    LazyColumn(
                        Modifier.weight(1f).fillMaxWidth().nestedScroll(hideKeyboardOnScroll),
                        contentPadding = PaddingValues(bottom = Space.L),
                    ) {
                        if (showAlbums) {
                            item(key = "h-albums", contentType = "section") { SectionTitle("Albums", headerPad) }
                            items(r.albums, key = { "a:${it.key}" }, contentType = { "result" }) { album ->
                                ResultRow(
                                    thumb = album.thumbPath,
                                    title = album.name,
                                    subtitle = album.artist,
                                    onClick = { env.nav.push(Route.Album(album.key)) },
                                    modifier = Modifier.enterOnce(enter, "a:${album.key}"),
                                )
                            }
                        }
                        if (showArtists) {
                            item(key = "h-artists", contentType = "section") { SectionTitle("Artists", headerPad) }
                            items(r.artists, key = { "r:${it.name}" }, contentType = { "result" }) { artist ->
                                ResultRow(
                                    lead = { ArtistAvatar(artistPictures[artist.pictureKey], size = Dimens.ThumbSm) },
                                    title = artist.name,
                                    subtitle = "${pluralCount(artist.albumCount, "album", "albums")} · ${pluralCount(artist.trackCount, "track", "tracks")}",
                                    onClick = { env.nav.push(Route.Artist(artist.name)) },
                                    modifier = Modifier.enterOnce(enter, "r:${artist.name}"),
                                )
                            }
                        }
                        if (showPlaylists) {
                            item(key = "h-playlists", contentType = "section") { SectionTitle("Playlists", headerPad) }
                            items(r.playlists, key = { "pl:${it.id}" }, contentType = { "result" }) { playlist ->
                                ResultRow(
                                    thumb = playlist.coverPath,
                                    title = playlist.name,
                                    subtitle = pluralCount(playlist.trackIds.size, "track", "tracks"),
                                    onClick = { env.nav.push(Route.Playlist(PlaylistKind.Custom(playlist.id))) },
                                    modifier = Modifier.enterOnce(enter, "pl:${playlist.id}"),
                                )
                            }
                            items(r.smartPlaylists, key = { "sm:${it.id}" }, contentType = { "result" }) { smart ->
                                val mode = if (smart.matchAll) "Match all" else "Match any"
                                ResultRow(
                                    lead = { SmartPlaylistIcon() },
                                    title = smart.name,
                                    subtitle = "Smart · $mode · ${pluralCount(smart.rules.size, "rule", "rules")}",
                                    onClick = { env.nav.push(Route.Playlist(PlaylistKind.Smart(smart.id))) },
                                    modifier = Modifier.enterOnce(enter, "sm:${smart.id}"),
                                )
                            }
                        }
                        if (showTracks) {
                            item(key = "h-tracks", contentType = "section") { SectionTitle("Tracks", headerPad) }
                            itemsIndexed(r.tracks, key = { index, _ -> trackKeys[index] }, contentType = { _, _ -> "track" }) { index, track ->
                                TrackRow(
                                    track = track,
                                    showCover = true,
                                    onClick = { env.playback.playTracks(trackIds, index) },
                                    onMore = { sheetTrack = track },
                                    modifier = Modifier.enterOnce(enter, trackKeys[index]),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    sheetTrack?.let { TrackActionSheet(it, onDismiss = { sheetTrack = null }) }
}

@Composable
private fun SearchField(query: String, onQueryChange: (String) -> Unit, onSearch: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val cursor = SolidColor(scheme.primary)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.Gutter, vertical = Space.S)
            .heightIn(min = 56.dp),
        shape = CircleShape,
        color = scheme.surfaceContainerHigh,
        border = if (focused) BorderStroke(Dimens.Stroke, scheme.primary.copy(alpha = 0.6f)) else null,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = Space.L, end = Space.Xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.M),
        ) {
            Icon(
                AppIcons.Search,
                null,
                tint = if (focused) scheme.primary else scheme.onSurfaceVariant,
                modifier = Modifier.size(Dimens.IconMd),
            )
            val state = rememberSyncedTextState(query, onQueryChange)
            BasicTextField(
                state = state,
                modifier = Modifier
                    .weight(1f)
                    .onFocusChanged { focused = it.isFocused },
                lineLimits = TextFieldLineLimits.SingleLine,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = scheme.onSurface),
                cursorBrush = cursor,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                onKeyboardAction = KeyboardActionHandler { onSearch() },
                decorator = TextFieldDecorator { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (state.text.isEmpty()) {
                            Text(
                                "Search tracks, albums, artists",
                                color = scheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                        inner()
                    }
                },
            )
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(AppIcons.Close, "Clear", tint = scheme.onSurfaceVariant, modifier = Modifier.size(Dimens.IconMd))
                }
            }
        }
    }
}

@Composable
private fun IdlePanel(title: String, line: String) {
    val scheme = MaterialTheme.colorScheme
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.Gutter, vertical = Space.L),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainerLow),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = Space.L, vertical = Space.Xxl),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Space.M),
        ) {
            Icon(
                AppIcons.Search,
                null,
                tint = scheme.onSurfaceVariant.copy(alpha = 0.4f),
                modifier = Modifier.size(40.dp),
            )
            Text(title, color = scheme.onSurface, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            Text(line, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun SmartPlaylistIcon() {
    val scheme = MaterialTheme.colorScheme
    IconBlock(
        AppIcons.FilterList,
        containerColor = scheme.tertiaryContainer,
        contentColor = scheme.onTertiaryContainer,
        size = Dimens.ThumbSm,
    )
}

@Composable
private fun ResultRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    thumb: String? = null,
    lead: (@Composable () -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = Space.Gutter, vertical = Space.S),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.M),
        ) {
            if (lead != null) lead() else Cover(thumb, size = Dimens.ThumbSm)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.Xxs)) {
                Text(
                    title,
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    subtitle,
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(AppIcons.ChevronRight, null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(Dimens.IconMd))
        }
        HorizontalDivider(Modifier.padding(horizontal = Space.Gutter), color = scheme.outlineVariant)
    }
}
