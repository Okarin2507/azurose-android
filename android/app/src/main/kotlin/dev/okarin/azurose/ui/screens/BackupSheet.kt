package dev.okarin.azurose.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.okarin.azurose.BackupUi
import dev.okarin.azurose.ui.LocalEnv
import dev.okarin.azurose.ui.components.AppOutlinedButton
import dev.okarin.azurose.ui.components.AppTextField
import dev.okarin.azurose.ui.components.PrimaryButton
import dev.okarin.azurose.ui.components.SegmentedOptionsRow
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.Space
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Backup ZIP export / import, launched from the Playlists tab. Compatible with `~/.azurose`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BackupSheet(onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = Space.Gutter)
                .padding(bottom = Space.Xl),
            verticalArrangement = Arrangement.spacedBy(Space.S),
        ) {
            BackupContent()
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BackupContent() {
    val env = LocalEnv.current
    val scheme = MaterialTheme.colorScheme
    val backupUi by env.library.backupUi.collectAsStateWithLifecycle()
    val pendingReplace by env.library.pendingReplace.collectAsStateWithLifecycle()
    val library by env.library.library.collectAsStateWithLifecycle()
    var replaceMode by rememberSaveable { mutableStateOf(false) }
    var sourceRoot by rememberSaveable { mutableStateOf("") }
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    val busy = backupUi is BackupUi.Busy
    val chevronRot by animateFloatAsState(
        targetValue = if (advancedExpanded) 180f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "backup-adv-chevron",
    )

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri: Uri? ->
        if (uri != null && !busy) env.library.exportBackup(uri)
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null || busy) return@rememberLauncherForActivityResult
        if (replaceMode) {
            env.library.inspectBackupForReplace(uri)
        } else {
            env.library.importBackup(uri, replace = false, sourceRoot = sourceRoot)
        }
    }

    SettingsPanel("Backup & sync") {
        Caption("Export or import playlists, stats, listening history and settings (.zip).")
        if (library?.trackCount == 0u) {
            Caption("Imported paths remap automatically after scanning.", color = scheme.tertiary)
        }
        SegmentedOptionsRow(
            options = listOf(false to "Merge", true to "Replace"),
            selected = replaceMode,
            onSelect = { if (!busy) replaceMode = it },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        )
        Caption(
            if (replaceMode) "Overwrites existing data." else "Adds new items, keeps higher play counts.",
        )
        HorizontalDivider(color = scheme.outlineVariant)
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = Dimens.Touch)
                .semantics { stateDescription = if (advancedExpanded) "Expanded" else "Collapsed" }
                .clickable { advancedExpanded = !advancedExpanded }
                .padding(vertical = Space.S),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.S),
        ) {
            Text(
                "Advanced: desktop music root",
                modifier = Modifier.weight(1f),
                color = scheme.onSurfaceVariant,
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
        AnimatedVisibility(visible = advancedExpanded) {
            AppTextField(
                value = sourceRoot,
                onValueChange = { sourceRoot = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = "Auto-detect (e.g. /home/user/Music)",
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.S)) {
            AppOutlinedButton(
                "Export ZIP",
                onClick = {
                    val stamp = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
                    exportLauncher.launch("azurose-backup-$stamp.zip")
                },
                modifier = Modifier.weight(1f),
                icon = AppIcons.Download,
                enabled = !busy,
            )
            PrimaryButton(
                "Import ZIP",
                onClick = {
                    importLauncher.launch(
                        arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"),
                    )
                },
                modifier = Modifier.weight(1f),
                icon = AppIcons.Upload,
                enabled = !busy,
            )
        }
        when (val b = backupUi) {
            BackupUi.Idle -> Unit
            BackupUi.Busy -> Caption("Processing backup…", color = scheme.primary)
            is BackupUi.Done -> Caption(b.message, color = scheme.primary)
            is BackupUi.Failed -> Caption(b.message, color = scheme.error)
        }
    }

    pendingReplace?.let { pending ->
        val p = pending.preview
        val title = if (p.isSinglePlaylistExport) "Single playlist archive" else "Warning"
        val message = if (p.isSinglePlaylistExport) {
            val plName = p.singlePlaylistName ?: "Playlist"
            "This archive only exports one playlist (\"$plName\", 0 favorites, 0 smart playlists).\n\n" +
                "Replacing will wipe all existing playlists, favorites and custom smart playlists."
        } else {
            val sections = buildList {
                if (p.hasCollections) add("${p.playlistCount} playlists · ${p.likedCount} liked · ${p.smartPlaylistCount} smart")
                if (p.hasStats) add("Play stats")
                if (p.listenCount > 0u) add("${p.listenCount} listens")
                if (p.hasSettings) add("Settings")
                if (p.coverCount > 0u) add("${p.coverCount} covers")
            }.joinToString(" · ")
            "Replace current data with archive ($sections)? This cannot be undone."
        }
        AlertDialog(
            onDismissRequest = { env.library.dismissPendingReplace() },
            title = { Text(title, color = scheme.error) },
            text = { Text(message) },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(Space.S)) {
                    if (p.isSinglePlaylistExport) {
                        TextButton(onClick = { env.library.confirmPendingImport(replace = false, sourceRoot = sourceRoot) }) {
                            Text("Merge instead")
                        }
                    }
                    TextButton(onClick = { env.library.confirmPendingImport(replace = true, sourceRoot = sourceRoot) }) {
                        Text(if (p.isSinglePlaylistExport) "Replace all" else "Replace", color = scheme.error)
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { env.library.dismissPendingReplace() }) {
                    Text("Cancel")
                }
            },
        )
    }
}
