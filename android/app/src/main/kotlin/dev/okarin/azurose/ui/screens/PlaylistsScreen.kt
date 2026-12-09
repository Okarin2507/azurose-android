package dev.okarin.azurose.ui.screens

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.okarin.azurose.PlaylistIoUi
import dev.okarin.azurose.ui.LocalEnv
import dev.okarin.azurose.ui.components.ConfirmDialog
import dev.okarin.azurose.ui.components.ScreenHeader
import dev.okarin.azurose.ui.components.SectionTitle
import dev.okarin.azurose.ui.components.TonalButton
import dev.okarin.azurose.ui.components.pluralCount
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.io
import dev.okarin.azurose.ui.motion.enterOnce
import dev.okarin.azurose.ui.motion.rememberEnterScope
import dev.okarin.azurose.ui.nav.PlaylistKind
import dev.okarin.azurose.ui.nav.Route
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.Space
import kotlinx.coroutines.launch
import uniffi.azurose_ffi.PlaylistInfo
import uniffi.azurose_ffi.SmartPlaylistInfo

/**
 * The Playlists tab: Favorites, custom playlists and smart playlists in one scrolling list.
 */
@Composable
fun PlaylistsScreen() {
    val env = LocalEnv.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val snapshot by env.collections.collections.collectAsStateWithLifecycle()
    val ioUi by env.collections.ioUi.collectAsStateWithLifecycle()
    var naming by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<PlaylistInfo?>(null) }
    var deletingCustom by remember { mutableStateOf<PlaylistInfo?>(null) }
    var deletingSmart by remember { mutableStateOf<SmartPlaylistInfo?>(null) }
    var importSheetOpen by remember { mutableStateOf(false) }
    var remoteImportOpen by remember { mutableStateOf(false) }
    var backupOpen by remember { mutableStateOf(false) }

    val currentCollections by rememberUpdatedState(env.collections)
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) currentCollections.importPlaylistFile(uri)
    }

    fun say(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()

    fun withSmartIds(id: Long, then: (List<String>) -> Unit) {
        scope.launch {
            val ids = io { runCatching { env.engine.smartPlaylistTracks(id).map { it.id } }.getOrDefault(emptyList()) }
            if (ids.isEmpty()) say("No matching tracks") else then(ids)
        }
    }

    val likedIds = snapshot?.liked.orEmpty()
    val likedCount = likedIds.size
    val playlists = snapshot?.playlists.orEmpty()
    val smart = snapshot?.smart.orEmpty()
    val importing = ioUi is PlaylistIoUi.Busy
    val enter = rememberEnterScope()

    Column(Modifier.fillMaxSize()) {
        ScreenHeader("Playlists") {
            IconButton(
                onClick = { importSheetOpen = true },
                enabled = !importing,
            ) {
                Icon(AppIcons.Upload, "Import", modifier = Modifier.size(Dimens.IconMd))
            }
            IconButton(onClick = { backupOpen = true }) {
                Icon(AppIcons.Download, "Backup", modifier = Modifier.size(Dimens.IconMd))
            }
        }
        when (val status = ioUi) {
            PlaylistIoUi.Idle -> Unit
            is PlaylistIoUi.Busy -> IoStatusBanner(status.message, scheme.primary, onDismiss = null)
            is PlaylistIoUi.Done -> IoStatusBanner(status.message, scheme.primary, onDismiss = { env.collections.clearIoStatus() })
            is PlaylistIoUi.Failed -> IoStatusBanner(status.message, scheme.error, onDismiss = { env.collections.clearIoStatus() }, danger = true)
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = Space.Xl)) {
            item(key = "favorites", contentType = "playlist") {
                var favMenu by remember { mutableStateOf(false) }
                ListRow(
                    onClick = { env.nav.push(Route.Playlist(PlaylistKind.Favorites)) },
                    modifier = Modifier.enterOnce(enter, "favorites"),
                    lead = {
                        IconBlock(
                            AppIcons.Favorite,
                            containerColor = scheme.errorContainer,
                            contentColor = scheme.onErrorContainer,
                            size = Dimens.ThumbMd,
                        )
                    },
                    title = "Favorites",
                    subtitle = pluralCount(likedCount, "track", "tracks"),
                    menu = {
                        PlaylistOverflow(expanded = favMenu, onOpen = { favMenu = true }, onDismiss = { favMenu = false }) {
                            MenuItem("Play", enabled = likedIds.isNotEmpty()) { favMenu = false; env.playback.playTracks(likedIds, null) }
                            MenuItem("Shuffle", enabled = likedIds.isNotEmpty()) { favMenu = false; env.playback.playTracksShuffled(likedIds) }
                        }
                    },
                )
            }

            item(key = "head-playlists", contentType = "section") {
                SectionHeader("Playlists", onNew = { naming = true })
            }
            if (playlists.isEmpty()) {
                item(key = "empty-playlists", contentType = "hint") { Hint("No playlists yet · Tap New to create one") }
            } else {
                items(playlists, key = { "pl-${it.id}" }, contentType = { "playlist" }) { playlist ->
                    PlaylistRow(
                        playlist = playlist,
                        modifier = Modifier.enterOnce(enter, "pl-${playlist.id}"),
                        onPlay = { env.playback.playTracks(playlist.trackIds, null) },
                        onShuffle = { env.playback.playTracksShuffled(playlist.trackIds) },
                        onPlayNext = { env.playback.playNext(playlist.trackIds); say("Plays next") },
                        onEnqueue = { env.playback.enqueue(playlist.trackIds); say("Added to queue") },
                        onRename = { renaming = playlist },
                        onDelete = { deletingCustom = playlist },
                    )
                }
            }

            item(key = "head-smart", contentType = "section") {
                SectionHeader("Smart playlists", onNew = { env.nav.push(Route.SmartEditor(0)) })
            }
            if (smart.isEmpty()) {
                item(key = "empty-smart", contentType = "hint") { Hint("No smart playlists · Rules build them from your library") }
            } else {
                items(smart, key = { "sm-${it.id}" }, contentType = { "playlist" }) { playlist ->
                    SmartRow(
                        playlist = playlist,
                        modifier = Modifier.enterOnce(enter, "sm-${playlist.id}"),
                        onPlay = { withSmartIds(playlist.id) { env.playback.playTracks(it, null) } },
                        onShuffle = { withSmartIds(playlist.id) { env.playback.playTracksShuffled(it) } },
                        onEdit = { env.nav.push(Route.SmartEditor(playlist.id)) },
                        onDelete = { deletingSmart = playlist },
                    )
                }
            }
        }
    }

    if (naming) {
        NameDialog(
            title = "New playlist",
            initial = "",
            confirmLabel = "Create",
            onConfirm = { name ->
                naming = false
                env.collections.createPlaylist(name) { created ->
                    env.nav.push(Route.Playlist(PlaylistKind.Custom(created.id)))
                }
            },
            onDismiss = { naming = false },
        )
    }

    renaming?.let { pl ->
        NameDialog(
            title = "Rename playlist",
            initial = pl.name,
            confirmLabel = "Rename",
            onConfirm = { name ->
                renaming = null
                env.collections.renamePlaylist(pl.id, name)
            },
            onDismiss = { renaming = null },
        )
    }

    deletingCustom?.let { pl ->
        ConfirmDialog(
            message = "Delete \"${pl.name}\"? This cannot be undone.",
            confirmLabel = "Delete",
            onConfirm = {
                deletingCustom = null
                env.collections.deletePlaylist(pl.id)
            },
            onDismiss = { deletingCustom = null },
        )
    }

    deletingSmart?.let { sm ->
        ConfirmDialog(
            message = "Delete \"${sm.name}\"? This cannot be undone.",
            confirmLabel = "Delete",
            onConfirm = {
                deletingSmart = null
                env.collections.deleteSmart(sm.id)
            },
            onDismiss = { deletingSmart = null },
        )
    }

    if (importSheetOpen) {
        PlaylistImportSheet(
            onImportFile = {
                importSheetOpen = false
                importLauncher.launch(arrayOf("*/*"))
            },
            onImportRemote = {
                importSheetOpen = false
                remoteImportOpen = true
            },
            onOpenBackup = {
                importSheetOpen = false
                backupOpen = true
            },
            onDismiss = { importSheetOpen = false },
        )
    }

    if (remoteImportOpen) {
        RemotePlaylistImportSheet(
            onDismiss = {
                remoteImportOpen = false
                env.collections.clearRemoteImport()
            },
        )
    }

    if (backupOpen) {
        BackupSheet(onDismiss = { backupOpen = false })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlaylistImportSheet(
    onImportFile: () -> Unit,
    onImportRemote: () -> Unit,
    onOpenBackup: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = Space.Gutter)
                .padding(bottom = Space.Xl),
            verticalArrangement = Arrangement.spacedBy(Space.S),
        ) {
            SectionTitle("Import")
            ImportOptionRow(
                title = "Playlist file",
                caption = "Import an .m3u, .m3u8, or single-playlist .zip file.",
                icon = AppIcons.Upload,
                onClick = onImportFile,
            )
            ImportOptionRow(
                title = "Spotify / YouTube Music",
                caption = "Match a public playlist link against your local library.",
                icon = AppIcons.QueueMusic,
                onClick = onImportRemote,
            )
            ImportOptionRow(
                title = "Restore backup",
                caption = "Import playlists, favorites, stats, and settings from a .zip backup.",
                icon = AppIcons.Download,
                onClick = onOpenBackup,
            )
        }
    }
}

@Composable
private fun ImportOptionRow(
    title: String,
    caption: String,
    icon: ImageVector,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(Space.M),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.M),
        ) {
            Surface(
                modifier = Modifier.size(Dimens.Touch),
                shape = MaterialTheme.shapes.small,
                color = scheme.primaryContainer,
                contentColor = scheme.onPrimaryContainer,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(icon, null, modifier = Modifier.size(Dimens.IconMd))
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.Xxs)) {
                Text(title, color = scheme.onSurface, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                Text(caption, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String, onNew: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = Space.Gutter, end = Space.Gutter, top = Space.L, bottom = Space.S),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SectionTitle(title, Modifier.weight(1f))
        TonalButton("New", onClick = onNew, icon = AppIcons.Add)
    }
}

@Composable
private fun Hint(text: String) {
    Text(
        text,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Space.Gutter, vertical = Space.M),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun PlaylistRow(
    playlist: PlaylistInfo,
    modifier: Modifier = Modifier,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    onPlayNext: () -> Unit,
    onEnqueue: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    val env = LocalEnv.current
    var menu by remember { mutableStateOf(false) }
    val hasTracks = playlist.trackIds.isNotEmpty()
    ListRow(
        onClick = { env.nav.push(Route.Playlist(PlaylistKind.Custom(playlist.id))) },
        modifier = modifier,
        lead = { FramedCover(playlist.coverPath, Dimens.ThumbMd) },
        title = playlist.name,
        subtitle = pluralCount(playlist.trackIds.size, "track", "tracks"),
        menu = {
            PlaylistOverflow(expanded = menu, onOpen = { menu = true }, onDismiss = { menu = false }) {
                MenuItem("Play", enabled = hasTracks) { menu = false; onPlay() }
                MenuItem("Shuffle", enabled = hasTracks) { menu = false; onShuffle() }
                MenuItem("Play next", enabled = hasTracks) { menu = false; onPlayNext() }
                MenuItem("Add to queue", enabled = hasTracks) { menu = false; onEnqueue() }
                MenuItem("Rename") { menu = false; onRename() }
                MenuItem("Delete", danger = true) { menu = false; onDelete() }
            }
        },
    )
}

@Composable
private fun SmartRow(
    playlist: SmartPlaylistInfo,
    modifier: Modifier = Modifier,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val env = LocalEnv.current
    val scheme = MaterialTheme.colorScheme
    var menu by remember { mutableStateOf(false) }
    val mode = if (playlist.matchAll) "Match all" else "Match any"
    val rules = playlist.rules.size
    ListRow(
        onClick = { env.nav.push(Route.Playlist(PlaylistKind.Smart(playlist.id))) },
        modifier = modifier,
        lead = {
            IconBlock(
                AppIcons.FilterList,
                containerColor = scheme.tertiaryContainer,
                contentColor = scheme.onTertiaryContainer,
                size = Dimens.ThumbMd,
            )
        },
        title = playlist.name,
        subtitle = "$mode · $rules ${if (rules == 1) "rule" else "rules"}",
        menu = {
            PlaylistOverflow(expanded = menu, onOpen = { menu = true }, onDismiss = { menu = false }) {
                MenuItem("Play") { menu = false; onPlay() }
                MenuItem("Shuffle") { menu = false; onShuffle() }
                MenuItem("Edit") { menu = false; onEdit() }
                MenuItem("Delete", danger = true) { menu = false; onDelete() }
            }
        },
    )
}

@Composable
private fun ListRow(
    onClick: () -> Unit,
    lead: @Composable () -> Unit,
    title: String,
    subtitle: String,
    menu: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 72.dp)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(start = Space.Gutter, end = Space.Xs, top = Space.S, bottom = Space.S),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.M),
        ) {
            lead()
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
            menu()
        }
        HorizontalDivider(Modifier.padding(horizontal = Space.Gutter), color = scheme.outlineVariant)
    }
}

@Composable
private fun PlaylistOverflow(
    expanded: Boolean,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    Box {
        IconButton(onClick = onOpen) {
            Icon(
                AppIcons.MoreVert,
                contentDescription = "Playlist actions",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(Dimens.IconMd),
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = onDismiss,
        ) {
            content()
        }
    }
}

@Composable
private fun MenuItem(label: String, enabled: Boolean = true, danger: Boolean = false, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    DropdownMenuItem(
        text = {
            Text(
                label,
                color = when {
                    !enabled -> scheme.onSurface.copy(alpha = 0.38f)
                    danger -> scheme.error
                    else -> scheme.onSurface
                },
                style = MaterialTheme.typography.bodyLarge,
            )
        },
        enabled = enabled,
        onClick = onClick,
    )
}
