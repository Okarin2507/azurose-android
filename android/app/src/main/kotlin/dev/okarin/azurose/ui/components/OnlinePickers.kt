package dev.okarin.azurose.ui.components

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.okarin.azurose.storage.ArtworkCandidate
import dev.okarin.azurose.storage.ArtworkProviders
import dev.okarin.azurose.storage.ArtworkQuery
import dev.okarin.azurose.storage.LyricCandidate
import dev.okarin.azurose.storage.LyricQuery
import dev.okarin.azurose.storage.LyricsProviders
import dev.okarin.azurose.storage.OnlineArtworkLookup
import dev.okarin.azurose.storage.OnlineLyricsLookup
import dev.okarin.azurose.ui.LocalEnv
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.io
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.Space
import dev.okarin.azurose.ui.theme.tabular
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import uniffi.azurose_ffi.TrackInfo

/**
 * Interactive online lyrics picker searching LRCLIB, NetEase, KuGou, and Lyrics.ovh.
 * Tapping a result saves it to the persistent lyrics cache and calls [onSaved].
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LyricPickerSheet(
    track: TrackInfo,
    onDismiss: () -> Unit,
    onSaved: () -> Unit = {},
    onPickedText: ((String) -> Unit)? = null,
) {
    val env = LocalEnv.current
    val scope = rememberCoroutineScope()
    val settings by env.library.settings.collectAsStateWithLifecycle()
    val providers = remember(settings) { settings?.let(LyricsProviders::fromSettings) ?: LyricsProviders() }
    val scheme = MaterialTheme.colorScheme

    var titleQuery by remember(track.id) { mutableStateOf(track.title) }
    var artistQuery by remember(track.id) { mutableStateOf(track.artist) }
    var searchTick by remember(track.id) { mutableIntStateOf(0) }

    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<List<LyricCandidate>>(emptyList()) }

    LaunchedEffect(track.id, searchTick, providers) {
        loading = true
        error = null
        if (!providers.anyEnabled) {
            results = emptyList()
            error = "All lyrics providers are disabled. Enable one in Settings → Lyrics providers."
            loading = false
            return@LaunchedEffect
        }
        results = try {
            OnlineLyricsLookup.searchAll(
                LyricQuery(
                    title = titleQuery,
                    artist = artistQuery,
                    album = track.album,
                    durationSecs = track.durationSecs,
                ),
                providers,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "Search failed"
            emptyList()
        } finally {
            loading = false
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!saving) onDismiss() },
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.84f)
                .navigationBarsPadding()
                .padding(horizontal = Space.Gutter)
                .padding(bottom = Space.L),
            verticalArrangement = Arrangement.spacedBy(Space.S),
        ) {
            SectionTitle("Online lyrics")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.S)) {
                AppTextField(
                    value = titleQuery,
                    onValueChange = { titleQuery = it },
                    modifier = Modifier.weight(1f),
                    placeholder = "Title",
                )
                AppTextField(
                    value = artistQuery,
                    onValueChange = { artistQuery = it },
                    modifier = Modifier.weight(1f),
                    placeholder = "Artist",
                )
            }
            TonalButton(
                if (loading) "Searching…" else "Search providers",
                onClick = { if (!loading && !saving) searchTick++ },
                modifier = Modifier.fillMaxWidth(),
                icon = AppIcons.Search,
                enabled = !loading && !saving && titleQuery.isNotBlank() && providers.anyEnabled,
            )
            error?.let {
                Text(it, color = scheme.error, style = MaterialTheme.typography.bodySmall)
            }
            HorizontalDivider(color = scheme.outlineVariant)

            when {
                loading -> Column(
                    Modifier.fillMaxWidth().weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(Space.M, Alignment.CenterVertically),
                ) {
                    LoadingIndicator()
                    Text(
                        "Querying LRCLIB, NetEase, KuGou, and Lyrics.ovh…",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                results.isEmpty() -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    EmptyMessage(
                        if (!providers.anyEnabled) {
                            "All lyrics providers are disabled · enable one in Settings"
                        } else {
                            "No lyrics found — try editing the query"
                        },
                    )
                }
                else -> {
                    val candidateKeys = remember(results) {
                        stableKeys(results.map { "${it.source}|${it.title}|${it.artist}|${it.synced}|${it.text.hashCode()}" })
                    }
                    LazyColumn(
                        Modifier.fillMaxWidth().weight(1f),
                        verticalArrangement = Arrangement.spacedBy(Space.S),
                    ) {
                        itemsIndexed(results, key = { i, _ -> candidateKeys[i] }, contentType = { _, _ -> "lyric" }) { _, cand ->
                            LyricCandidateCard(
                                candidate = cand,
                                enabled = !saving,
                                onClick = {
                                    if (saving) return@LyricCandidateCard
                                    if (onPickedText != null) {
                                        onPickedText(cand.text)
                                        onDismiss()
                                        return@LyricCandidateCard
                                    }
                                    saving = true
                                    error = null
                                    scope.launch {
                                        try {
                                            io { env.engine.saveTrackLyrics(track.id, cand.text) }
                                            onSaved()
                                            onDismiss()
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            error = e.message ?: "Could not save lyrics"
                                            saving = false
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LyricCandidateCard(
    candidate: LyricCandidate,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    OutlinedCard(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.outlinedCardColors(containerColor = scheme.surfaceContainerLow),
        border = BorderStroke(
            Dimens.Stroke,
            if (candidate.synced) scheme.primary.copy(alpha = 0.5f) else scheme.outlineVariant,
        ),
    ) {
        Column(
            Modifier.padding(Space.M),
            verticalArrangement = Arrangement.spacedBy(Space.Xs),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.S),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MetadataBadge(candidate.source, scheme.tertiaryContainer, scheme.onTertiaryContainer)
                MetadataBadge(
                    if (candidate.synced) "Synced LRC" else "Plain",
                    if (candidate.synced) scheme.secondaryContainer else scheme.surfaceContainerHighest,
                    if (candidate.synced) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                candidate.durationSecs?.let { dur ->
                    Text(
                        formatDuration(dur),
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium.tabular(),
                    )
                }
            }
            Text(
                candidate.title.ifBlank { "Untitled" },
                color = scheme.onSurface,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = listOfNotNull(
                candidate.artist.ifBlank { null },
                candidate.album?.ifBlank { null },
            ).joinToString(" · ")
            if (sub.isNotEmpty()) {
                Text(
                    sub,
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (candidate.preview.isNotEmpty()) {
                Text(
                    candidate.preview,
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Interactive online cover picker searching iTunes, Deezer, and MusicBrainz/Cover Art Archive.
 * Downloads the high-resolution cover to a temp file and hands it to [onPickedFile].
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun CoverPickerSheet(
    initialAlbum: String,
    initialArtist: String,
    trackTitle: String = "",
    year: Int = 0,
    onDismiss: () -> Unit,
    onPickedFile: (File) -> Unit,
) {
    val env = LocalEnv.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by env.library.settings.collectAsStateWithLifecycle()
    val scheme = MaterialTheme.colorScheme

    var albumQuery by remember(initialAlbum) { mutableStateOf(initialAlbum) }
    var artistQuery by remember(initialArtist) { mutableStateOf(initialArtist) }
    var searchTick by remember(initialAlbum, initialArtist) { mutableIntStateOf(0) }

    var loading by remember { mutableStateOf(true) }
    var downloading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<List<ArtworkCandidate>>(emptyList()) }

    LaunchedEffect(initialAlbum, initialArtist, searchTick) {
        loading = true
        error = null
        val s = settings
        val providers = ArtworkProviders(
            itunes = s?.artworkItunes ?: true,
            deezer = s?.artworkDeezer ?: true,
            musicbrainz = s?.artworkMusicbrainz ?: true,
        )
        results = try {
            OnlineArtworkLookup.searchAll(
                ArtworkQuery(
                    album = albumQuery,
                    artist = artistQuery,
                    trackTitle = trackTitle,
                    year = year,
                    providers = providers,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "Search failed"
            emptyList()
        } finally {
            loading = false
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!downloading) onDismiss() },
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.86f)
                .navigationBarsPadding()
                .padding(horizontal = Space.Gutter)
                .padding(bottom = Space.L),
            verticalArrangement = Arrangement.spacedBy(Space.S),
        ) {
            SectionTitle("Online covers")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.S)) {
                AppTextField(
                    value = albumQuery,
                    onValueChange = { albumQuery = it },
                    modifier = Modifier.weight(1f),
                    placeholder = "Album",
                )
                AppTextField(
                    value = artistQuery,
                    onValueChange = { artistQuery = it },
                    modifier = Modifier.weight(1f),
                    placeholder = "Artist",
                )
            }
            TonalButton(
                if (loading) "Searching…" else "Search covers",
                onClick = { if (!loading && !downloading) searchTick++ },
                modifier = Modifier.fillMaxWidth(),
                icon = AppIcons.Search,
                enabled = !loading && !downloading && (albumQuery.isNotBlank() || trackTitle.isNotBlank()),
            )
            if (downloading) {
                Text("Downloading high-res cover…", color = scheme.tertiary, style = MaterialTheme.typography.bodySmall)
            }
            error?.let {
                Text(it, color = scheme.error, style = MaterialTheme.typography.bodySmall)
            }
            HorizontalDivider(color = scheme.outlineVariant)

            when {
                loading -> Column(
                    Modifier.fillMaxWidth().weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(Space.M, Alignment.CenterVertically),
                ) {
                    LoadingIndicator()
                    Text(
                        "Querying iTunes, Deezer, and Cover Art Archive…",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                results.isEmpty() -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    EmptyMessage("No covers found — try editing the query")
                }
                else -> {
                    val rows = remember(results) { results.chunked(2) }
                    val rowKeys = remember(rows) { stableKeys(rows.map { row -> row.joinToString("|") { it.thumbUrl } }) }
                    LazyColumn(
                        Modifier.fillMaxWidth().weight(1f),
                        verticalArrangement = Arrangement.spacedBy(Space.S),
                    ) {
                        itemsIndexed(rows, key = { i, _ -> rowKeys[i] }, contentType = { _, _ -> "cover-row" }) { _, pair ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.S)) {
                                pair.forEach { cand ->
                                    val isBest = rows.firstOrNull()?.firstOrNull() == cand && cand.score >= 65
                                    CoverCandidateTile(
                                        candidate = cand,
                                        isBest = isBest,
                                        enabled = !downloading,
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            if (downloading) return@CoverCandidateTile
                                            downloading = true
                                            error = null
                                            scope.launch {
                                                val file = try {
                                                    OnlineArtworkLookup.downloadCoverToFile(cand, context.cacheDir)
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (_: Exception) {
                                                    null
                                                }
                                                if (file != null) {
                                                    onPickedFile(file)
                                                    onDismiss()
                                                } else {
                                                    downloading = false
                                                    error = "Cover download failed — try another result"
                                                }
                                            }
                                        },
                                    )
                                }
                                if (pair.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CoverCandidateTile(
    candidate: ArtworkCandidate,
    isBest: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val url = candidate.thumbUrl
    val thumb by produceState<ImageBitmap?>(ThumbCache.get(url), url) {
        // Re-read per URL: produceState keeps its value when only the key changes.
        value = ThumbCache.get(url)
        if (value != null) return@produceState
        val bytes = OnlineArtworkLookup.downloadThumbnailBytes(url) ?: return@produceState
        val bmp = io { decodeThumb(bytes) } ?: return@produceState
        ThumbCache.put(url, bmp)
        value = bmp
    }

    Card(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainerLow),
        border = BorderStroke(Dimens.Stroke, if (isBest) scheme.primary else scheme.outlineVariant),
    ) {
        Column(
            Modifier.padding(Space.S),
            verticalArrangement = Arrangement.spacedBy(Space.Xs),
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(MaterialTheme.shapes.small)
                    .background(scheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                val img = thumb
                if (img != null) {
                    Image(
                        bitmap = img,
                        contentDescription = candidate.title,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                    )
                } else {
                    Text("Loading", color = scheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                }
                Row(
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(Space.Xs),
                    horizontalArrangement = Arrangement.spacedBy(Space.Xs),
                ) {
                    if (isBest) {
                        MetadataBadge("Best", scheme.primaryContainer, scheme.onPrimaryContainer)
                    }
                    MetadataBadge(candidate.source, scheme.tertiaryContainer, scheme.onTertiaryContainer)
                }
            }
            Text(
                candidate.title.ifBlank { "Untitled" },
                color = scheme.onSurface,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = listOfNotNull(candidate.artist.ifBlank { null }, candidate.year).joinToString(" · ")
            Text(
                sub.ifBlank { " " },
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Decoded candidate thumbnails by URL: scrolling back up neither refetches nor re-decodes them. */
private val ThumbCache = LruCache<String, ImageBitmap>(24)

/** Thumbnails are decoded at about this size: a grid tile never needs the full-size image. */
private const val ThumbTargetPx = 320

/** Decodes [bytes] subsampled by a power of two down to roughly [ThumbTargetPx], to bound memory. */
private fun decodeThumb(bytes: ByteArray): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= ThumbTargetPx && bounds.outHeight / (sample * 2) >= ThumbTargetPx) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
}
