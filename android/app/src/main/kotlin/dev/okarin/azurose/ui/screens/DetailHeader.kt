package dev.okarin.azurose.ui.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import coil3.compose.AsyncImage
import dev.okarin.azurose.ui.components.Cover
import dev.okarin.azurose.ui.components.MetadataBadge
import dev.okarin.azurose.ui.components.PrimaryButton
import dev.okarin.azurose.ui.components.TonalButton
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.theme.Alpha
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.LocalGlow
import dev.okarin.azurose.ui.theme.LocalMotionEnabled
import dev.okarin.azurose.ui.theme.Space
import dev.okarin.azurose.ui.theme.rememberReadableAccentOn
import dev.okarin.azurose.ui.theme.withAlpha
import java.io.File
import uniffi.azurose_ffi.ArtistLinkInfo

/** Result of an async detail load: [value] is null when the item does not exist. */
internal class DetailLoad<T>(val value: T?)

/** Play and Shuffle buttons shared by the album, artist and playlist headers. */
@Composable
internal fun DetailActionButtons(
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    playLabel: String = "Play",
) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = Space.Gutter),
        horizontalArrangement = Arrangement.spacedBy(Space.M),
    ) {
        PrimaryButton(
            playLabel,
            onClick = onPlay,
            modifier = Modifier.weight(1f),
            icon = AppIcons.Play,
            enabled = enabled,
        )
        TonalButton(
            "Shuffle",
            onClick = onShuffle,
            modifier = Modifier.weight(1f),
            icon = AppIcons.Shuffle,
            enabled = enabled,
        )
    }
}

/**
 * Hero block of a detail screen (album, artist, playlist): blurred cover backdrop tinted by the
 * hero glow, large rounded cover, title, artist links or subtitle, metadata line, quality badge,
 * and Play / Shuffle action buttons.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun DetailHero(
    coverPath: String?,
    title: String,
    meta: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    onSubtitle: (() -> Unit)? = null,
    artistLinks: List<ArtistLinkInfo> = emptyList(),
    onArtistClick: ((String) -> Unit)? = null,
    quality: String? = null,
    coverShape: Shape = MaterialTheme.shapes.medium,
    coverOverlay: @Composable BoxScope.() -> Unit = {},
    coverContent: (@Composable BoxScope.() -> Unit)? = null,
    heroGlow: Color? = null,
    tintFromDetail: Boolean = false,
    titleContent: (@Composable () -> Unit)? = null,
    header: @Composable () -> Unit,
    actions: @Composable () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val glow = if (tintFromDetail) (heroGlow ?: scheme.surfaceContainer) else LocalGlow.current
    val bg = scheme.background
    val dark = bg.luminance() < 0.5f
    val coverFile = remember(coverPath) { coverPath?.let(::File) }
    // On a light surface, keep the blur and tint gentle so dark text stays crisp.
    val topGlowAlpha = if (dark) Alpha.HeroFade else 0.16f
    val midBgAlpha = if (dark) Alpha.Muted else 0.72f
    val coverScrimAlpha = if (dark) Alpha.HeroScrim else 0.16f
    // Glow tint at the top, fading into the background so the track list reads on a flat ground.
    val tint = remember(glow, bg, topGlowAlpha, midBgAlpha) {
        Brush.verticalGradient(
            0f to glow.withAlpha(topGlowAlpha),
            0.45f to bg.withAlpha(midBgAlpha),
            1f to bg,
        )
    }
    val motionEnabled = LocalMotionEnabled.current
    val revealSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    // Saveable: the hero is a LazyColumn item, disposed when scrolled away; scrolling back must
    // not replay the entrance.
    var revealed by rememberSaveable { mutableStateOf(false) }
    val reveal = remember { Animatable(if (motionEnabled && !revealed) 0f else 1f) }
    LaunchedEffect(Unit) {
        reveal.animateTo(1f, revealSpec)
        revealed = true
    }

    Box(modifier.fillMaxWidth()) {
        if (coverFile != null) {
            AsyncImage(
                coverFile,
                contentDescription = null,
                modifier = Modifier
                    .matchParentSize()
                    .blur(Dimens.BackdropBlur)
                    .graphicsLayer { alpha = coverScrimAlpha * reveal.value },
                contentScale = ContentScale.Crop,
            )
        }
        Box(Modifier.matchParentSize().background(tint))
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            header()
            Box(
                Modifier
                    .padding(top = Space.S)
                    .size(Dimens.HeroCover)
                    .graphicsLayer {
                        val p = reveal.value
                        alpha = p.coerceIn(0f, 1f)
                        val s = 0.94f + 0.06f * p
                        scaleX = s
                        scaleY = s
                    }
                    .clip(coverShape),
            ) {
                if (coverContent != null) {
                    coverContent()
                } else {
                    Cover(coverPath, Modifier.fillMaxSize(), bordered = false, shape = coverShape)
                }
                coverOverlay()
            }
            Spacer(Modifier.height(Space.L))
            if (titleContent != null) {
                titleContent()
            } else {
                Text(
                    title,
                    modifier = Modifier.padding(horizontal = Space.Xxl),
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (artistLinks.isNotEmpty() && onArtistClick != null) {
                ArtistLinkRow(artistLinks, onArtistClick, bg)
            } else if (subtitle != null) {
                // Only a hero with a subtitle link reads the accent.
                val linkColor = rememberReadableAccentOn(bg, scheme.primary)
                if (onSubtitle != null) {
                    TextButton(onClick = onSubtitle) {
                        Text(
                            subtitle,
                            color = linkColor,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    Text(
                        subtitle,
                        modifier = Modifier.padding(horizontal = Space.L, vertical = Space.Xs),
                        color = linkColor,
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Text(
                meta,
                modifier = Modifier.padding(horizontal = Space.L),
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (quality != null) {
                Spacer(Modifier.height(Space.S))
                MetadataBadge(quality, scheme.surfaceContainerHigh, scheme.onSurface)
            }
            Spacer(Modifier.height(Space.L))
            actions()
            Spacer(Modifier.height(Space.M))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ArtistLinkRow(links: List<ArtistLinkInfo>, onClick: (String) -> Unit, bg: Color) {
    val visibleLimit = 3
    var expanded by remember(links) { mutableStateOf(false) }
    val shown = if (expanded) links else links.take(visibleLimit)
    val hidden = links.size - shown.size
    val scheme = MaterialTheme.colorScheme
    val tint = rememberReadableAccentOn(bg, scheme.primary)
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.L, vertical = Space.Xs),
        horizontalArrangement = Arrangement.spacedBy(Space.Xs, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.Center,
    ) {
        shown.forEach { link ->
            TextButton(
                onClick = { onClick(link.name) },
                contentPadding = PaddingValues(horizontal = Space.S, vertical = Space.Xs),
            ) {
                Text(
                    link.name,
                    color = tint,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (hidden > 0) {
            val overflowLabel = if (hidden == 1) "1 more artist" else "$hidden more artists"
            TextButton(
                onClick = { expanded = true },
                modifier = Modifier.semantics { contentDescription = overflowLabel },
                contentPadding = PaddingValues(horizontal = Space.S, vertical = Space.Xs),
            ) {
                Text("+$hidden", color = scheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
