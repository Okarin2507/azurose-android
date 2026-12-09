package dev.okarin.azurose.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import dev.okarin.azurose.ui.components.AppTextField
import dev.okarin.azurose.ui.components.Cover
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.Space
import java.util.Locale

/** Square Material 3 tonal block holding an icon, used as the thumbnail for Favorites and smart playlists. */
@Composable
internal fun IconBlock(
    icon: ImageVector,
    containerColor: Color,
    contentColor: Color,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.size(size),
        shape = MaterialTheme.shapes.small,
        color = containerColor,
        contentColor = contentColor,
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Icon(icon, null, modifier = Modifier.size(size * 0.44f))
        }
    }
}

/** Playlist cover in a row, framed by the shared cover shape. */
@Composable
internal fun FramedCover(path: String?, size: Dp, modifier: Modifier = Modifier) {
    Cover(path, modifier, size = size, bordered = true)
}

/** Material 3 [ExposedDropdownMenuBox] of `(key, label)` options. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppDropdown(
    options: List<Pair<String, String>>,
    selectedKey: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    val label = options.firstOrNull { it.first == selectedKey }?.second ?: selectedKey
    val scheme = MaterialTheme.colorScheme

    ExposedDropdownMenuBox(
        expanded = open,
        onExpandedChange = { open = it },
        modifier = modifier,
    ) {
        OutlinedTextField(
            value = label,
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = open) },
            colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
            shape = MaterialTheme.shapes.small,
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled = true)
                .fillMaxWidth(),
        )
        ExposedDropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
        ) {
            options.forEach { (key, text) ->
                val isSelected = key == selectedKey
                DropdownMenuItem(
                    text = {
                        Text(
                            text,
                            color = if (isSelected) scheme.primary else scheme.onSurface,
                            style = MaterialTheme.typography.bodyLarge.copy(
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            ),
                        )
                    },
                    onClick = {
                        open = false
                        onSelect(key)
                    },
                    contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                )
            }
        }
    }
}

/** Material 3 dialog asking for a playlist or profile name. */
@Composable
internal fun NameDialog(
    title: String,
    initial: String,
    confirmLabel: String,
    placeholder: String = "Playlist name",
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { AppTextField(name, { name = it }, Modifier.fillMaxWidth(), placeholder = placeholder) },
        confirmButton = {
            TextButton(onClick = { onConfirm(name.trim()) }, enabled = name.isNotBlank()) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/** `1h 23m` / `45m` for a total length in seconds. */
internal fun totalLabel(seconds: Double): String {
    val minutes = (seconds / 60).toLong().coerceAtLeast(0)
    val h = minutes / 60
    val m = minutes % 60
    return if (h > 0) "${h}h %02dm".format(Locale.US, m) else "${m}m"
}

/** Inline banner for playlist import/export status shared between [PlaylistsScreen] and [PlaylistDetailScreen]. */
@Composable
internal fun IoStatusBanner(message: String, accent: Color, onDismiss: (() -> Unit)?, danger: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val background = if (danger) scheme.errorContainer else scheme.surfaceContainerLow
    val foreground = if (danger) scheme.onErrorContainer else accent
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Space.Gutter, vertical = Space.Xs),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = background),
        border = if (danger) null else BorderStroke(Dimens.Stroke, accent),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = Space.M, top = Space.S, bottom = Space.S, end = if (onDismiss != null) Space.Xs else Space.M),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.S),
        ) {
            Text(
                message,
                modifier = Modifier.weight(1f),
                color = foreground,
                style = MaterialTheme.typography.bodyMedium,
            )
            if (onDismiss != null) {
                IconButton(onClick = onDismiss) {
                    Icon(AppIcons.Close, "Dismiss", tint = foreground, modifier = Modifier.size(Dimens.IconMd))
                }
            }
        }
    }
}

/**
 * Maps a drag/move `[fromVisible] -> [toVisible]` over resolved [visibleIds] onto indices in
 * [rawIds], which may still include unindexed or offline track IDs.
 */
internal fun resolveRawMoveIndices(
    rawIds: List<String>,
    visibleIds: List<String>,
    fromVisible: Int,
    toVisible: Int,
): Pair<Int, Int>? {
    if (fromVisible == toVisible) return null
    if (fromVisible !in visibleIds.indices || toVisible !in visibleIds.indices) return null
    val fromTarget = visibleIds[fromVisible]
    val toTarget = visibleIds[toVisible]
    val fromOccurrence = visibleIds.take(fromVisible + 1).count { it == fromTarget }
    val toOccurrence = visibleIds.take(toVisible + 1).count { it == toTarget }
    val rawFrom = nthIndexOf(rawIds, fromTarget, fromOccurrence) ?: return null
    val rawTo = nthIndexOf(rawIds, toTarget, toOccurrence) ?: return null
    return if (rawFrom == rawTo) null else rawFrom to rawTo
}

private fun nthIndexOf(list: List<String>, target: String, n: Int): Int? {
    var seen = 0
    list.forEachIndexed { index, value ->
        if (value == target) {
            seen++
            if (seen == n) return index
        }
    }
    return null
}
