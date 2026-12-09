package dev.okarin.azurose.ui.screens

import android.app.Activity
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.compose.AsyncImage
import dev.okarin.azurose.TagEditorViewModel
import dev.okarin.azurose.ui.LocalEnv
import dev.okarin.azurose.ui.components.AppMultilineTextField
import dev.okarin.azurose.ui.components.AppOutlinedButton
import dev.okarin.azurose.ui.components.Cover
import dev.okarin.azurose.ui.components.CoverPickerSheet
import dev.okarin.azurose.ui.components.DangerOutlinedButton
import dev.okarin.azurose.ui.components.EmptyMessage
import dev.okarin.azurose.ui.components.LocalNowPlayingId
import dev.okarin.azurose.ui.components.LyricPickerSheet
import dev.okarin.azurose.ui.components.PrimaryButton
import dev.okarin.azurose.ui.components.ScreenHeader
import dev.okarin.azurose.ui.components.SectionTitle
import dev.okarin.azurose.ui.components.TonalButton
import dev.okarin.azurose.ui.components.pluralCount
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.nav.Route
import dev.okarin.azurose.ui.nav.TagTarget
import dev.okarin.azurose.ui.theme.Space

/**
 * Edit the tags (and cover) of one track or of every track of an album.
 */
@Composable
fun TagEditorScreen(target: TagTarget, vm: TagEditorViewModel = viewModel()) {
    val env = LocalEnv.current
    val activity = LocalActivity.current

    BackHandler(enabled = vm.saving) {}
    LaunchedEffect(target) { vm.ensureLoaded(target) }

    LaunchedEffect(vm.reloadTick) {
        if (vm.reloadTick > 0) env.library.reload()
    }
    LaunchedEffect(vm.completedEvent) {
        val done = vm.completedEvent ?: return@LaunchedEffect
        vm.consumeCompleted()
        vm.clearSession()
        env.nav.pop()
        val renamed = done.renamedAlbum
        val old = (done.target as? TagTarget.Album)?.key
        if (renamed != null && old != null && renamed != old && env.nav.current == Route.Album(old)) {
            env.nav.pop()
            env.nav.push(Route.Album(renamed))
        }
    }

    DisposableEffect(target) {
        onDispose {
            if (activity?.isChangingConfigurations != true && !vm.saving) {
                vm.clearSession()
            }
        }
    }

    when (val state = vm.loadState) {
        TagEditorViewModel.LoadState.Loading -> Column(Modifier.fillMaxSize()) {
            ScreenHeader("Edit tags", onBack = { if (!vm.saving) { vm.clearSession(); env.nav.pop() } })
        }
        TagEditorViewModel.LoadState.Missing -> Column(Modifier.fillMaxSize()) {
            ScreenHeader("Edit tags", onBack = { if (!vm.saving) { vm.clearSession(); env.nav.pop() } })
            EmptyMessage(if (target is TagTarget.Album) "Album not found" else "Track not found")
        }
        is TagEditorViewModel.LoadState.Ready -> TagEditorBody(target, state.data, state.form, vm)
    }
}

@Composable
private fun TagEditorBody(
    target: TagTarget,
    data: TagLoad,
    form: TagForm,
    vm: TagEditorViewModel,
) {
    val env = LocalEnv.current
    val scheme = MaterialTheme.colorScheme
    val tracks = data.tracks
    val albumMode = target is TagTarget.Album

    val playingId = LocalNowPlayingId.current
    val touchesPlaying = playingId != null && tracks.any { it.id == playingId }

    val accessLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val edit = vm.pendingEdit
        if (result.resultCode == Activity.RESULT_OK) {
            if (edit != null) vm.launchWrite(tracks, edit, env.playback) else vm.onSessionResetAfterGrant()
        } else {
            vm.onAccessDenied()
        }
    }

    LaunchedEffect(vm.pendingWriteRequest) {
        val sender = vm.pendingWriteRequest ?: return@LaunchedEffect
        vm.consumeWriteRequest()
        try {
            accessLauncher.launch(IntentSenderRequest.Builder(sender).build())
        } catch (_: Exception) {
            // The system cannot show the write-access dialog: do not leave the editor stuck in "saving".
            vm.onAccessDenied()
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri != null) vm.pickCover(uri)
    }
    var showCoverPicker by remember { mutableStateOf(false) }
    var showLyricPicker by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize()) {
        ScreenHeader("Edit tags", onBack = { if (!vm.saving) { vm.clearSession(); env.nav.pop() } })
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.Gutter, vertical = Space.S),
            verticalArrangement = Arrangement.spacedBy(Space.M),
        ) {
            Caption(
                if (albumMode) "${pluralCount(tracks.size, "track", "tracks")} · Changed fields apply to all tracks." else tracks[0].title,
                color = scheme.onSurfaceVariant,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(Space.M), verticalAlignment = Alignment.Top) {
                val preview = vm.coverFile
                // Cover.
                val coverShape = MaterialTheme.shapes.medium
                when {
                    vm.removeCover -> Cover(null, size = 120.dp, shape = coverShape)
                    preview != null -> AsyncImage(
                        preview,
                        null,
                        Modifier
                            .size(120.dp)
                            .clip(coverShape)
                            .background(scheme.surfaceContainerHighest, coverShape),
                        contentScale = ContentScale.Crop,
                    )
                    else -> Cover(data.coverPath, size = 120.dp, shape = coverShape)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.S)) {
                    TonalButton(
                        "Change cover",
                        onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                        modifier = Modifier.fillMaxWidth(),
                        icon = AppIcons.Image,
                        enabled = !vm.saving && !vm.pickingCover,
                    )
                    TonalButton(
                        "Fetch cover",
                        onClick = { showCoverPicker = true },
                        modifier = Modifier.fillMaxWidth(),
                        icon = AppIcons.Download,
                        enabled = !vm.saving && !vm.pickingCover,
                    )
                    DangerOutlinedButton(
                        "Remove cover",
                        onClick = { vm.markRemoveCover() },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !vm.saving && !vm.pickingCover && !vm.removeCover && (data.coverPath != null || vm.coverFile != null),
                    )
                    when {
                        vm.removeCover -> Caption("Cover will be removed.", color = scheme.tertiary)
                        vm.coverFile != null -> Caption("New cover selected.", color = scheme.tertiary)
                    }
                    Caption("Cover changes apply to every track being edited.")
                }
            }

            if (!albumMode) TagFieldRow("Title", form.title)
            TagFieldRow("Artist", form.artist)
            TagFieldRow("Album", form.albumName)
            TagFieldRow("Album artist", form.albumArtist)
            Row(horizontalArrangement = Arrangement.spacedBy(Space.S)) {
                TagFieldRow("Year", form.year, Modifier.weight(1f), numeric = true)
                if (!albumMode) TagFieldRow("Track #", form.track, Modifier.weight(1f), numeric = true)
                TagFieldRow("Disc #", form.disc, Modifier.weight(1f), numeric = true)
            }

            if (!albumMode) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.S)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        SectionTitle("Lyrics")
                        TonalButton(
                            "Fetch lyrics",
                            onClick = { showLyricPicker = true },
                            icon = AppIcons.Download,
                            enabled = !vm.saving,
                        )
                    }
                    AppMultilineTextField(
                        value = form.lyrics.text,
                        onValueChange = { form.lyrics.text = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = form.lyrics.placeholder,
                    )
                }
            }

            if (touchesPlaying) Caption("Playback pauses while tags are written.")

            if (vm.saving) Caption("Saving ${vm.progress}/${tracks.size}", color = scheme.tertiary)
            vm.error?.let { Caption(it, color = scheme.error) }
            vm.updated?.let { n ->
                if (n > 0) Caption("${pluralCount(n, "track", "tracks")} updated", color = scheme.primary)
            }
            vm.failures.forEach { (track, message) ->
                Caption("${track.title}: $message", color = scheme.error)
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.S)) {
                AppOutlinedButton(
                    "Cancel",
                    onClick = {
                        vm.clearSession()
                        env.nav.pop()
                    },
                    modifier = Modifier.weight(1f),
                    enabled = !vm.saving,
                )
                PrimaryButton(
                    "Save",
                    onClick = { vm.beginSave(env.playback) },
                    modifier = Modifier.weight(1f),
                    enabled = !vm.saving && !vm.pickingCover,
                )
            }
            Spacer(Modifier.height(Space.S))
        }
    }

    if (showCoverPicker) {
        CoverPickerSheet(
            initialAlbum = form.albumName.text.ifBlank { data.album?.name ?: tracks[0].album },
            initialArtist = form.albumArtist.text.ifBlank { form.artist.text.ifBlank { tracks[0].artist } },
            trackTitle = form.title.text.ifBlank { tracks[0].title },
            year = form.year.text.toIntOrNull() ?: data.album?.year ?: 0,
            onDismiss = { showCoverPicker = false },
            onPickedFile = { file -> vm.setFetchedCover(file) },
        )
    }

    if (showLyricPicker && !albumMode) {
        val base = tracks[0]
        val queryTrack = base.copy(
            title = form.title.text.ifBlank { base.title },
            artist = form.artist.text.ifBlank { base.artist },
            album = form.albumName.text.ifBlank { base.album },
        )
        LyricPickerSheet(
            track = queryTrack,
            onDismiss = { showLyricPicker = false },
            onPickedText = { text -> form.lyrics.text = text },
        )
    }
}
