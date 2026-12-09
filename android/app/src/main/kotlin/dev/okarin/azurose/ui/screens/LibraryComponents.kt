package dev.okarin.azurose.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.okarin.azurose.ui.components.ArtistAvatar
import dev.okarin.azurose.ui.components.Cover
import dev.okarin.azurose.ui.components.pluralCount
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.Space
import uniffi.azurose_ffi.AlbumSummary
import uniffi.azurose_ffi.ArtistInfo

/**
 * Album grid card: Material 3 card with square cover, title, artist and `year · N tracks`.
 * In select mode, selected cards show a primary border and circular check badge.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AlbumCard(
    album: AlbumSummary,
    selecting: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val cardShape = MaterialTheme.shapes.medium
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = cardShape,
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainerLow),
        border = if (selected) BorderStroke(Dimens.Rule, scheme.primary) else null,
    ) {
        // Clip before combinedClickable so the ripple stays inside the rounded card corners.
        Column(
            Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .combinedClickable(role = Role.Button, onClick = onClick, onLongClick = onLongClick),
        ) {
            Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
                Cover(album.thumbPath, Modifier.fillMaxSize(), bordered = false, shape = RectangleShape)
                if (selecting) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(Space.S)
                            .size(Dimens.IconMd)
                            .clip(CircleShape)
                            .background(if (selected) scheme.primary else scheme.scrim.copy(alpha = 0.5f), CircleShape)
                            .border(BorderStroke(Dimens.Stroke, if (selected) scheme.primary else scheme.outline), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (selected) {
                            Icon(AppIcons.Check, "Selected", tint = scheme.onPrimary, modifier = Modifier.size(Dimens.IconSm))
                        }
                    }
                }
            }
            Column(
                Modifier.padding(horizontal = Space.M, vertical = Space.S),
                verticalArrangement = Arrangement.spacedBy(Space.Xxs),
            ) {
                Text(
                    album.name,
                    color = if (selected) scheme.primary else scheme.onSurface,
                    style = MaterialTheme.typography.titleSmall,
                    minLines = 2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    album.artist,
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val tracks = pluralCount(album.trackCount, "track", "tracks")
                Text(
                    if (album.year > 0) "${album.year} · $tracks" else tracks,
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** One artist in the artists list: portrait or the generic person glyph, name and counts. */
@Composable
fun ArtistRow(
    artist: ArtistInfo,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    picturePath: String? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 72.dp)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = Space.Gutter, vertical = Space.S),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.M),
        ) {
            ArtistAvatar(picturePath, size = Dimens.ThumbSm, shape = CircleShape)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.Xxs)) {
                Text(
                    artist.name,
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${pluralCount(artist.albumCount, "album", "albums")} · ${pluralCount(artist.trackCount, "track", "tracks")}",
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
