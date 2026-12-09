package dev.okarin.azurose.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import coil3.compose.AsyncImage
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.theme.Dimens
import java.io.File

/** Cover art from a cache file, or an album glyph when there is none. */
@Composable
fun Cover(
    path: String?,
    modifier: Modifier = Modifier,
    size: Dp? = null,
    bordered: Boolean = false,
    shape: Shape = MaterialTheme.shapes.small,
) {
    val scheme = MaterialTheme.colorScheme
    val file = remember(path) { path?.let(::File) }
    val sized = if (size != null) modifier.size(size) else modifier
    val base = sized
        .clip(shape)
        .background(scheme.surfaceContainerHighest, shape)
        .then(if (bordered) Modifier.border(BorderStroke(Dimens.Stroke, scheme.outlineVariant), shape) else Modifier)
    if (file == null) {
        Box(base, contentAlignment = Alignment.Center) {
            Icon(AppIcons.Album, null, tint = scheme.onSurfaceVariant, modifier = Modifier.fillMaxSize(0.4f))
        }
    } else {
        AsyncImage(file, null, base, contentScale = ContentScale.Crop)
    }
}

/**
 * Artist portrait: the cached picture when there is one, otherwise the generic person glyph on a
 * circular surface. Never falls back to album art: a portrait-less artist must not look like an album.
 */
@Composable
fun ArtistAvatar(
    picturePath: String?,
    size: Dp,
    modifier: Modifier = Modifier,
    shape: Shape = CircleShape,
) {
    if (picturePath != null) {
        Cover(picturePath, modifier, size = size, shape = shape)
        return
    }
    val scheme = MaterialTheme.colorScheme
    val base = modifier
        .size(size)
        .clip(shape)
        .background(scheme.surfaceContainerHighest, shape)
        .border(BorderStroke(Dimens.Stroke, scheme.outlineVariant), shape)
    Box(base, contentAlignment = Alignment.Center) {
        Icon(AppIcons.Person, null, tint = scheme.onSurfaceVariant, modifier = Modifier.fillMaxSize(0.4f))
    }
}
