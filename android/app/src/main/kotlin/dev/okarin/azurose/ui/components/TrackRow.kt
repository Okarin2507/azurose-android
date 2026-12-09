package dev.okarin.azurose.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.motion.PulseDot
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.Space
import dev.okarin.azurose.ui.theme.tabular
import uniffi.azurose_ffi.TrackInfo

/**
 * One track in a list. The playing track sits in a rounded `secondaryContainer` pill with a
 * pulsing dot in place of its [number] (track number or position). Hearts indicate favorites.
 */
@Composable
fun TrackRow(
    track: TrackInfo,
    onClick: () -> Unit,
    onMore: () -> Unit,
    modifier: Modifier = Modifier,
    number: String? = null,
    showCover: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val isCurrent = LocalNowPlayingId.current == track.id
    val titleColor = if (isCurrent) scheme.onSecondaryContainer else scheme.onSurface
    val metaColor = if (isCurrent) scheme.onSecondaryContainer.copy(alpha = 0.8f) else scheme.onSurfaceVariant
    val likedIds = LocalLikedIds.current
    // Membership is derived: liking one track recomposes only the row whose heart actually flips.
    val isLiked by remember(track.id, likedIds) { derivedStateOf { track.id in likedIds.value } }
    val subtitle = remember(track.artist, track.qualityLabel) {
        listOf(track.artist, track.qualityLabel).filter { it.isNotBlank() }.joinToString(" · ")
    }
    val duration = remember(track.durationSecs) { formatDuration(track.durationSecs) }
    val rowShape = MaterialTheme.shapes.medium

    Column(modifier.fillMaxWidth()) {
        Box(
            Modifier
                .fillMaxWidth()
                .then(
                    if (isCurrent) {
                        Modifier
                            .padding(horizontal = Space.S, vertical = Space.Xxs)
                            .clip(rowShape)
                            .background(scheme.secondaryContainer, rowShape)
                    } else {
                        Modifier
                    },
                ),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .clip(rowShape)
                    .clickable(role = Role.Button, onClick = onClick)
                    .padding(
                        start = if (isCurrent) Space.S else Space.Gutter,
                        end = if (isCurrent) Space.Xs else Space.S,
                        top = Space.S,
                        bottom = Space.S,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.M),
            ) {
                if (showCover) {
                    Cover(track.thumbPath, size = Dimens.ThumbSm)
                } else if (number != null) {
                    Box(
                        Modifier
                            .widthIn(min = Space.Xxl)
                            .then(if (isCurrent) Modifier.semantics { contentDescription = "Now playing, $number" } else Modifier),
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        if (isCurrent) {
                            PulseDot(titleColor, size = 6.dp, active = LocalIsPlaying.current)
                        } else {
                            Text(
                                number,
                                color = scheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium.tabular(),
                                textAlign = TextAlign.End,
                                maxLines = 1,
                            )
                        }
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.Xxs)) {
                    Text(
                        track.title,
                        color = titleColor,
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        subtitle,
                        color = metaColor,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (isLiked) {
                    Icon(
                        AppIcons.Favorite,
                        contentDescription = "Favorite",
                        tint = scheme.error,
                        modifier = Modifier.size(Dimens.IconSm),
                    )
                }
                Text(
                    duration,
                    color = metaColor,
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    maxLines = 1,
                )
                IconButton(onClick = onMore, modifier = Modifier.size(Dimens.Touch)) {
                    Icon(
                        AppIcons.MoreVert,
                        contentDescription = "More",
                        tint = metaColor,
                        modifier = Modifier.size(Dimens.IconMd),
                    )
                }
            }
        }
        HorizontalDivider(
            Modifier.padding(horizontal = Space.Gutter),
            thickness = Dimens.Stroke,
            color = scheme.outlineVariant,
        )
    }
}
