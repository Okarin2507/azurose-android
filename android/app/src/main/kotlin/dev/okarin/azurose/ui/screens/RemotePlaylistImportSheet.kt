package dev.okarin.azurose.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.okarin.azurose.RemoteImportUi
import dev.okarin.azurose.ui.LocalEnv
import dev.okarin.azurose.ui.components.AppTextField
import dev.okarin.azurose.ui.components.PrimaryButton
import dev.okarin.azurose.ui.components.SectionTitle
import dev.okarin.azurose.ui.components.stableKeys
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.Space
import uniffi.azurose_ffi.RemotePlaylistSourceDto

private const val MATCHED_PREVIEW = 120
private const val UNMATCHED_PREVIEW = 60

/**
 * Imports a public Spotify or YouTube / YouTube Music playlist by matching against the local library.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun RemotePlaylistImportSheet(onDismiss: () -> Unit) {
    val env = LocalEnv.current
    val scheme = MaterialTheme.colorScheme
    val state by env.collections.remoteImport.collectAsStateWithLifecycle()
    var url by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf("") }
    var showUnmatched by remember { mutableStateOf(false) }
    val fetching = state is RemoteImportUi.Fetching
    val chevronRot by animateFloatAsState(
        targetValue = if (showUnmatched) 180f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "remote-unmatched-chevron",
    )

    LaunchedEffect(state) {
        showUnmatched = false
        val ready = state as? RemoteImportUi.Ready ?: return@LaunchedEffect
        name = ready.suggestedName
    }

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
                .fillMaxHeight(0.94f)
                .navigationBarsPadding()
                .padding(horizontal = Space.Gutter)
                .padding(bottom = Space.L),
            verticalArrangement = Arrangement.spacedBy(Space.S),
        ) {
            SectionTitle("Spotify / YouTube Music")
            Text(
                "Import a public playlist. Tracks are matched against your local library; nothing is downloaded.",
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            AppTextField(
                value = url,
                onValueChange = { url = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = "Public playlist URL",
            )
            PrimaryButton(
                if (fetching) "Fetching…" else "Fetch",
                onClick = { env.collections.fetchRemotePlaylist(url) },
                modifier = Modifier.fillMaxWidth(),
                icon = AppIcons.Download,
                enabled = !fetching && url.isNotBlank(),
            )
            when (val s = state) {
                RemoteImportUi.Idle -> Text(
                    "Paste a Spotify or YouTube / YouTube Music playlist link and tap Fetch.",
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                is RemoteImportUi.Fetching -> Column(
                    Modifier.fillMaxWidth().weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(Space.M, Alignment.CenterVertically),
                ) {
                    LoadingIndicator()
                    Text(
                        "Fetching and matching tracks…",
                        color = scheme.primary,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                is RemoteImportUi.Failed -> IoStatusBanner(
                    message = s.message,
                    accent = scheme.error,
                    onDismiss = null,
                    danger = true,
                )
                is RemoteImportUi.Ready -> {
                    val matched = s.report.matched
                    val unmatched = s.report.unmatched
                    HorizontalDivider(color = scheme.outlineVariant)
                    Text(
                        "${matched.size}/${s.totalTracks} tracks matched",
                        color = scheme.primary,
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (s.source == RemotePlaylistSourceDto.SPOTIFY) {
                        Text(
                            "Spotify public embeds only list the first 100 tracks of a playlist; longer playlists import partially.",
                            color = scheme.tertiary,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    AppTextField(
                        value = name,
                        onValueChange = { name = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = "Playlist name",
                    )
                    if (unmatched.isNotEmpty()) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = Dimens.Touch)
                                .clickable { showUnmatched = !showUnmatched }
                                .padding(vertical = Space.Xs),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Space.S),
                        ) {
                            Text(
                                if (showUnmatched) "Hide ${unmatched.size} unmatched" else "Show ${unmatched.size} unmatched",
                                modifier = Modifier.weight(1f),
                                color = scheme.primary,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Icon(
                                AppIcons.ExpandMore,
                                null,
                                tint = scheme.primary,
                                modifier = Modifier
                                    .size(Dimens.IconMd)
                                    .graphicsLayer { rotationZ = chevronRot },
                            )
                        }
                    }
                    val matchedPreview = matched.take(MATCHED_PREVIEW)
                    val matchedKeys = remember(matched) {
                        stableKeys(matched.map { "m:${it.localTrackId}:${it.remoteTitle}" })
                    }
                    val unmatchedPreview = unmatched.take(UNMATCHED_PREVIEW)
                    val unmatchedKeys = remember(unmatched) {
                        stableKeys(unmatched.map { "u:${it.artist}:${it.title}" })
                    }
                    LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                        itemsIndexed(matchedPreview, key = { i, _ -> matchedKeys[i] }, contentType = { _, _ -> "matched" }) { _, track ->
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = Space.Xs),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Space.S),
                            ) {
                                Icon(AppIcons.Check, null, tint = scheme.primary, modifier = Modifier.size(Dimens.IconSm))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        track.localTitle,
                                        color = scheme.onSurface,
                                        style = MaterialTheme.typography.bodyLarge,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        track.localArtist,
                                        color = scheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        if (matched.size > MATCHED_PREVIEW) {
                            item(key = "matched-more", contentType = "hint") {
                                Text(
                                    "+ ${matched.size - MATCHED_PREVIEW} more matched tracks",
                                    modifier = Modifier.padding(vertical = Space.S),
                                    color = scheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                        if (showUnmatched && unmatched.isNotEmpty()) {
                            item(key = "unmatched-title", contentType = "section") {
                                SectionTitle(
                                    "Unmatched",
                                    Modifier.padding(top = Space.S, bottom = Space.Xs),
                                )
                            }
                            itemsIndexed(unmatchedPreview, key = { i, _ -> unmatchedKeys[i] }, contentType = { _, _ -> "unmatched" }) { _, track ->
                                Column(Modifier.fillMaxWidth().padding(vertical = Space.Xs)) {
                                    Text(
                                        track.title,
                                        color = scheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodyLarge,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        track.artist,
                                        color = scheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (unmatched.size > UNMATCHED_PREVIEW) {
                                item(key = "unmatched-more", contentType = "hint") {
                                    Text(
                                        "+ ${unmatched.size - UNMATCHED_PREVIEW} more unmatched tracks",
                                        modifier = Modifier.padding(vertical = Space.S),
                                        color = scheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                            }
                        }
                    }
                    PrimaryButton(
                        "Import",
                        onClick = {
                            env.collections.commitRemoteImport(name)
                            onDismiss()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        icon = AppIcons.Add,
                        enabled = name.isNotBlank() && matched.isNotEmpty(),
                    )
                }
            }
        }
    }
}
