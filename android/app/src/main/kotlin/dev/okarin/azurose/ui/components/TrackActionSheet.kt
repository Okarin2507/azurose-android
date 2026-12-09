package dev.okarin.azurose.ui.components

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.okarin.azurose.ui.LocalEnv
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.nav.Route
import dev.okarin.azurose.ui.nav.TagTarget
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.Space
import kotlinx.coroutines.launch
import uniffi.azurose_ffi.TrackInfo

/** One row of an action sheet. */
data class SheetAction(
    val label: String,
    val icon: ImageVector,
    val enabled: Boolean = true,
    val danger: Boolean = false,
    val onClick: () -> Unit,
)

/**
 * The `⋮` menu of a track: Play next, Add to queue, Favorite, Add to playlist, Go to album/artist,
 * Edit tags, plus any caller [extraActions] (e.g. Remove from playlist).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrackActionSheet(track: TrackInfo, onDismiss: () -> Unit, extraActions: List<SheetAction> = emptyList()) {
    val env = LocalEnv.current
    val context = LocalContext.current
    var picking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val likedState = LocalLikedIds.current
    val isLiked by remember(track.id, likedState) { derivedStateOf { track.id in likedState.value } }
    val scheme = MaterialTheme.colorScheme

    fun say(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.navigationBarsPadding().padding(bottom = Space.M)) {
            Row(
                Modifier.padding(horizontal = Space.Gutter, vertical = Space.M),
                horizontalArrangement = Arrangement.spacedBy(Space.M),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Cover(track.thumbPath, size = Dimens.ThumbMd)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.Xxs)) {
                    Text(
                        track.title,
                        color = scheme.onSurface,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "${track.artist} · ${track.album}",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            HorizontalDivider(color = scheme.outlineVariant)
            if (picking) {
                PlaylistPicker(track, onDone = { name ->
                    say("Added to $name")
                    onDismiss()
                })
            } else {
                val actions = listOfNotNull(
                    SheetAction("Play next", AppIcons.PlaylistPlay) {
                        env.playback.playNext(listOf(track.id)); say("Plays next"); onDismiss()
                    },
                    SheetAction("Add to queue", AppIcons.QueueMusic) {
                        env.playback.enqueue(listOf(track.id)); say("Added to queue"); onDismiss()
                    },
                    SheetAction(
                        if (isLiked) "Remove from favorites" else "Favorite",
                        if (isLiked) AppIcons.Favorite else AppIcons.FavoriteBorder,
                    ) {
                        env.collections.toggleLiked(track.id); onDismiss()
                    },
                    SheetAction("Add to playlist", AppIcons.Add) { picking = true },
                    if (track.album.isNotBlank()) {
                        SheetAction("Go to album", AppIcons.Album) {
                            env.nav.playerOpen = false
                            env.nav.push(Route.Album(track.album))
                            onDismiss()
                        }
                    } else null,
                    if (track.artist.isNotBlank()) {
                        SheetAction("Go to artist", AppIcons.Person) {
                            scope.launch {
                                val link = runCatching { env.library.resolveArtistForTrack(track.id) }.getOrNull()
                                if (link != null) {
                                    env.nav.playerOpen = false
                                    env.nav.push(Route.Artist(link.name))
                                    onDismiss()
                                } else {
                                    say("No artist page for this track")
                                }
                            }
                        }
                    } else null,
                    SheetAction("Edit tags", AppIcons.Edit) {
                        env.nav.playerOpen = false
                        env.nav.push(Route.TagEditor(TagTarget.Track(track.id)))
                        onDismiss()
                    },
                ) + extraActions
                // Scrolls on its own: in landscape the sheet is shorter than its actions.
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    actions.forEach { ActionRow(it) }
                }
            }
        }
    }
}

@Composable
fun ActionRow(action: SheetAction) {
    val scheme = MaterialTheme.colorScheme
    val tint = when {
        !action.enabled -> scheme.onSurface.copy(alpha = 0.38f)
        action.danger -> scheme.error
        else -> scheme.onSurface
    }
    ListItem(
        onClick = action.onClick,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp),
        enabled = action.enabled,
        leadingContent = {
            Icon(action.icon, contentDescription = null, modifier = Modifier.size(Dimens.IconMd))
        },
        colors = ListItemDefaults.colors(
            containerColor = Color.Transparent,
            contentColor = tint,
            leadingContentColor = tint,
            disabledContentColor = tint,
            disabledLeadingContentColor = tint,
        ),
    ) {
        Text(action.label, style = MaterialTheme.typography.bodyLarge)
    }
}

/** Pick an existing playlist, or create one on the spot, and add [track] (or [trackIds]) to it. */
@Composable
fun PlaylistPicker(track: TrackInfo, onDone: (String) -> Unit) = PlaylistPicker(listOf(track.id), onDone)

@Composable
fun PlaylistPicker(trackIds: List<String>, onDone: (playlistName: String) -> Unit) {
    val env = LocalEnv.current
    val snapshot by env.collections.collections.collectAsStateWithLifecycle()
    var name by remember { mutableStateOf("") }
    val scheme = MaterialTheme.colorScheme

    Column {
        AppTextField(
            value = name,
            onValueChange = { name = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = Space.Gutter, vertical = Space.M),
            placeholder = "New playlist name",
        )
        ActionRow(SheetAction("Create and add", AppIcons.Add, enabled = name.isNotBlank()) {
            val n = name.trim()
            env.collections.createPlaylist(n) { created ->
                env.collections.addToPlaylist(created.id, trackIds) { onDone(created.name) }
            }
        })
        LazyColumn {
            items(snapshot?.playlists.orEmpty(), key = { it.id }, contentType = { "playlist" }) { p ->
                val count = p.trackIds.size
                val contains = trackIds.isNotEmpty() && trackIds.all { it in p.trackIds }
                val rowShape = MaterialTheme.shapes.medium
                Row(
                    Modifier
                        .fillMaxWidth()
                        .then(
                            if (contains) {
                                Modifier
                                    .padding(horizontal = Space.S, vertical = Space.Xxs)
                                    .clip(rowShape)
                                    .background(scheme.secondaryContainer, rowShape)
                            } else {
                                Modifier.clip(rowShape)
                            },
                        )
                        .clickable(role = Role.Button) {
                            env.collections.addToPlaylist(p.id, trackIds) { onDone(p.name) }
                        }
                        .padding(horizontal = Space.Gutter, vertical = Space.M),
                    horizontalArrangement = Arrangement.spacedBy(Space.M),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Cover(p.coverPath, size = Dimens.ThumbSm)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.Xxs)) {
                        Text(
                            p.name,
                            color = if (contains) scheme.onSecondaryContainer else scheme.onSurface,
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            pluralCount(count, "track", "tracks"),
                            color = if (contains) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    if (contains) {
                        Icon(
                            AppIcons.Check,
                            contentDescription = "Already in playlist",
                            tint = scheme.onSecondaryContainer,
                            modifier = Modifier.size(Dimens.IconMd),
                        )
                    }
                }
            }
        }
    }
}
