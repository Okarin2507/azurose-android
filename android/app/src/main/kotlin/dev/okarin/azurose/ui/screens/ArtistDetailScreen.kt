package dev.okarin.azurose.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.okarin.azurose.ui.LocalEnv
import dev.okarin.azurose.ui.components.ArtistAvatar
import dev.okarin.azurose.ui.components.Cover
import dev.okarin.azurose.ui.components.EmptyMessage
import dev.okarin.azurose.ui.components.MetadataBadge
import dev.okarin.azurose.ui.components.ScreenHeader
import dev.okarin.azurose.ui.components.SectionTitle
import dev.okarin.azurose.ui.components.pluralCount
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.io
import dev.okarin.azurose.ui.motion.enterOnce
import dev.okarin.azurose.ui.motion.rememberEnterScope
import dev.okarin.azurose.ui.nav.Route
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.Space
import kotlinx.coroutines.launch
import uniffi.azurose_ffi.ArtistDetail

/**
 * Artist page: the shared [DetailHero] (portrait or generic person glyph, name, totals), Play all /
 * Shuffle over every track, and one row per album (newest first).
 */
@Composable
fun ArtistDetailScreen(name: String) {
    val env = LocalEnv.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val revision by env.library.libraryRevision.collectAsStateWithLifecycle()
    val enter = rememberEnterScope()
    val load by produceState<DetailLoad<ArtistDetail>?>(null, name, revision) {
        value = DetailLoad(io { runCatching { env.engine.getArtistDetail(name) }.getOrNull() })
    }
    val detail = load?.value
    if (detail == null) {
        Column(Modifier.fillMaxSize()) {
            ScreenHeader("Artist", onBack = { env.nav.pop() })
            if (load != null) EmptyMessage("Artist not found")
        }
        return
    }

    val artist = detail.artist
    val albums = detail.albums
    val artistPictures by env.library.artistPictures.collectAsStateWithLifecycle()
    val customKeys by env.library.artistCustomPictureKeys.collectAsStateWithLifecycle()
    val notice by env.library.artistPictureNotice.collectAsStateWithLifecycle()
    LaunchedEffect(artist.pictureKey) {
        env.library.ensureArtistPicture(artist.pictureKey, artist.name)
    }
    val portraitPath = artistPictures[artist.pictureKey]
    val hasCustomPicture = artist.pictureKey in customKeys
    val heroGlow by produceState<Color?>(null, portraitPath) {
        value = env.library.detailPalette(portraitPath)?.glow
    }

    val picturePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri != null) env.library.setCustomArtistPicture(artist.pictureKey, uri)
    }
    fun pickPicture() = picturePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))

    fun playAll(shuffled: Boolean) {
        scope.launch {
            val ids = runCatching { env.library.getArtistTrackIds(artist.name) }.getOrDefault(emptyList())
            if (ids.isEmpty()) return@launch
            if (shuffled) env.playback.playTracksShuffled(ids) else env.playback.playTracks(ids, null)
        }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = Space.L)) {
        item(key = "header", contentType = "header") {
            DetailHero(
                coverPath = portraitPath,
                coverShape = CircleShape,
                coverContent = {
                    ArtistAvatar(portraitPath, size = Dimens.HeroCover, shape = CircleShape)
                },
                title = artist.name,
                meta = "${pluralCount(artist.albumCount, "album", "albums")} · ${pluralCount(artist.trackCount, "track", "tracks")}",
                heroGlow = heroGlow,
                // No portrait: a neutral surface, never the playing track's glow through the hero.
                tintFromDetail = true,
                header = {
                    ScreenHeader("Artist", onBack = { env.nav.pop() }, containerColor = Color.Transparent) {
                        IconButton(onClick = { pickPicture() }) {
                            Icon(AppIcons.Edit, "Change artist image", modifier = Modifier.size(Dimens.IconMd))
                        }
                    }
                },
                actions = {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        DetailActionButtons(
                            onPlay = { playAll(shuffled = false) },
                            onShuffle = { playAll(shuffled = true) },
                            enabled = albums.isNotEmpty(),
                            playLabel = "Play all",
                        )
                        if (hasCustomPicture) {
                            TextButton(
                                onClick = { env.library.resetCustomArtistPicture(artist.pictureKey, artist.name) },
                            ) {
                                Text("Reset image", color = scheme.onSurfaceVariant)
                            }
                        }
                    }
                },
            )
        }
        notice?.let { message ->
            item(key = "notice", contentType = "notice") {
                ArtistPictureNotice(message, onDismiss = { env.library.dismissArtistPictureNotice() })
            }
        }
        if (albums.isEmpty()) {
            item(key = "empty", contentType = "empty") { EmptyMessage("No albums") }
        } else {
            item(key = "albums-title", contentType = "section") {
                SectionTitle("Albums", Modifier.padding(start = Space.Gutter, end = Space.Gutter, top = Space.M, bottom = Space.Xs))
            }
        }
        items(albums, key = { it.key }, contentType = { "album" }) { album ->
            Column(Modifier.fillMaxWidth().enterOnce(enter, album.key)) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 72.dp)
                        .clickable(role = Role.Button) { env.nav.push(Route.Album(album.key)) }
                        .padding(horizontal = Space.Gutter, vertical = Space.S),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.M),
                ) {
                    val coverShape = MaterialTheme.shapes.small
                    Box(Modifier.size(Dimens.ThumbMd).clip(coverShape)) {
                        Cover(album.thumbPath, Modifier.fillMaxSize(), bordered = false, shape = coverShape)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.Xs)) {
                        Text(
                            album.name,
                            color = scheme.onSurface,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            buildList {
                                if (album.year > 0) add(album.year.toString())
                                add(pluralCount(album.trackCount, "track", "tracks"))
                            }.joinToString(" · "),
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        val quality = album.qualityLabel
                        if (quality != null) {
                            MetadataBadge(quality, scheme.surfaceContainerHigh, scheme.onSurface)
                        }
                    }
                    Icon(AppIcons.ChevronRight, null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(Dimens.IconMd))
                }
                HorizontalDivider(Modifier.padding(horizontal = Space.Gutter), color = scheme.outlineVariant)
            }
        }
    }
}

@Composable
private fun ArtistPictureNotice(message: String, onDismiss: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Space.Gutter, vertical = Space.Xs),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = scheme.errorContainer),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = Space.M, end = Space.Xs, top = Space.Xs, bottom = Space.Xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.S),
        ) {
            Text(
                message,
                modifier = Modifier.weight(1f),
                color = scheme.onErrorContainer,
                style = MaterialTheme.typography.bodySmall,
            )
            IconButton(onClick = onDismiss) {
                Icon(AppIcons.Close, "Dismiss", tint = scheme.onErrorContainer, modifier = Modifier.size(Dimens.IconMd))
            }
        }
    }
}
