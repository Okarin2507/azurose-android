package dev.okarin.azurose.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.okarin.azurose.ui.LocalEnv
import dev.okarin.azurose.ui.components.AppOutlinedButton
import dev.okarin.azurose.ui.components.AppTextField
import dev.okarin.azurose.ui.components.ConfirmDialog
import dev.okarin.azurose.ui.components.DangerButton
import dev.okarin.azurose.ui.components.EmptyMessage
import dev.okarin.azurose.ui.components.PrimaryButton
import dev.okarin.azurose.ui.components.ScreenHeader
import dev.okarin.azurose.ui.components.SectionTitle
import dev.okarin.azurose.ui.components.SegmentedOptionsRow
import dev.okarin.azurose.ui.components.TonalButton
import dev.okarin.azurose.ui.components.formatDuration
import dev.okarin.azurose.ui.components.pluralCount
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.io
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.Space
import dev.okarin.azurose.ui.theme.tabular
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.delay
import uniffi.azurose_ffi.SmartFieldInfo
import uniffi.azurose_ffi.SmartPlaylistInfo
import uniffi.azurose_ffi.SmartPreview
import uniffi.azurose_ffi.SmartRuleInfo
import uniffi.azurose_ffi.SortOption
import uniffi.azurose_ffi.smartFields
import uniffi.azurose_ffi.smartSorts

private val NumericFields = setOf("bits", "rate", "year", "duration", "plays", "played", "added")

private const val PreviewRows = 10

private fun blankDraft() = SmartPlaylistInfo(
    id = 0L, name = "", matchAll = true, rules = emptyList(), sort = "album", limit = 0u,
)

/**
 * Create (`id == 0`) or edit a smart playlist: name, match all/any, rule cards, sort and limit,
 * with a live preview of the matching tracks.
 */
@Composable
fun SmartPlaylistEditorScreen(id: Long) {
    val env = LocalEnv.current
    val scheme = MaterialTheme.colorScheme
    val snapshot by env.collections.collections.collectAsStateWithLifecycle()
    val fields by produceState(emptyList<SmartFieldInfo>()) { value = io { smartFields() } }
    val sorts by produceState(emptyList<SortOption>()) { value = io { smartSorts() } }
    val sortOptions = remember(sorts) { sorts.map { it.key to it.label } }

    var saving by rememberSaveable(id) { mutableStateOf(false) }
    // Saveable: rotating the device must not throw away unsaved edits.
    var draft by rememberSaveable(id, stateSaver = SmartDraftSaver) {
        mutableStateOf<SmartPlaylistInfo?>(if (id == 0L) blankDraft() else null)
    }
    LaunchedEffect(id, snapshot) {
        if (draft == null) draft = snapshot?.smart?.firstOrNull { it.id == id }?.copy()
    }
    val current = draft
    val missing = current == null && snapshot != null

    var preview by remember { mutableStateOf<SmartPreview?>(null) }
    var previewFailed by remember { mutableStateOf(false) }
    // The name does not affect the matches, so leave it out of the key (typing the name never restarts the preview).
    val previewKey = remember(current) { current?.copy(name = "") }
    LaunchedEffect(previewKey) {
        val d = previewKey ?: return@LaunchedEffect
        delay(250)
        try {
            preview = io { env.engine.smartPreview(d) }
            previewFailed = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            previewFailed = true
        }
    }

    var confirmDelete by rememberSaveable { mutableStateOf(false) }

    Column(Modifier.fillMaxSize()) {
        ScreenHeader(if (id == 0L) "New smart playlist" else "Edit smart playlist", onBack = { env.nav.pop() })
        when {
            missing -> EmptyMessage("Playlist not found")
            current == null -> EmptyMessage("Loading…")
            else -> Column(
                Modifier
                    .fillMaxSize()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Space.Gutter, vertical = Space.S),
                verticalArrangement = Arrangement.spacedBy(Space.M),
            ) {
                SectionTitle("Name")
                AppTextField(
                    current.name,
                    { draft = current.copy(name = it) },
                    Modifier.fillMaxWidth(),
                    placeholder = "Smart playlist name",
                )

                SectionTitle("Match", Modifier.padding(top = Space.Xs))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Space.M),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SegmentedOptionsRow(
                        options = listOf(true to "All", false to "Any"),
                        selected = current.matchAll,
                        onSelect = { draft = current.copy(matchAll = it) },
                    )
                    Text(
                        "of the rules below",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                SectionTitle("Rules", Modifier.padding(top = Space.Xs))
                if (current.rules.isEmpty()) {
                    Text(
                        "No rules yet — every track in your library matches.",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                current.rules.forEachIndexed { index, rule ->
                    RuleCard(
                        rule = rule,
                        fields = fields,
                        onChange = { updated ->
                            draft = current.copy(rules = current.rules.mapIndexed { i, r -> if (i == index) updated else r })
                        },
                        onRemove = { draft = current.copy(rules = current.rules.filterIndexed { i, _ -> i != index }) },
                    )
                }
                TonalButton(
                    "Add rule",
                    onClick = {
                        val field = fields.first()
                        val newRule = SmartRuleInfo(field.key, field.ops.firstOrNull()?.key.orEmpty(), "")
                        draft = current.copy(rules = current.rules + newRule)
                    },
                    icon = AppIcons.Add,
                    enabled = fields.isNotEmpty(),
                )

                SectionTitle("Sort", Modifier.padding(top = Space.Xs))
                AppDropdown(
                    options = sortOptions,
                    selectedKey = current.sort,
                    onSelect = { draft = current.copy(sort = it) },
                    modifier = Modifier.fillMaxWidth(),
                )

                SectionTitle("Limit", Modifier.padding(top = Space.Xs))
                AppTextField(
                    value = if (current.limit == 0u) "" else current.limit.toString(),
                    onValueChange = { text ->
                        val digits = text.filter { it.isDigit() }.take(6)
                        draft = current.copy(limit = digits.toUIntOrNull() ?: 0u)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = "0 = no limit",
                    keyboardType = KeyboardType.Number,
                )

                PreviewBlock(preview, previewFailed)

                Column(
                    Modifier.fillMaxWidth().padding(top = Space.S, bottom = Space.Xl),
                    verticalArrangement = Arrangement.spacedBy(Space.S),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Space.M),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppOutlinedButton("Cancel", onClick = { env.nav.pop() }, modifier = Modifier.weight(1f))
                        PrimaryButton(
                            "Save",
                            onClick = {
                                saving = true
                                env.collections.saveSmart(current.copy(name = current.name.trim())) { env.nav.pop() }
                            },
                            modifier = Modifier.weight(1f),
                            enabled = current.name.isNotBlank() && !saving,
                        )
                    }
                    if (id != 0L) {
                        DangerButton(
                            "Delete smart playlist",
                            onClick = { confirmDelete = true },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }

    if (confirmDelete) {
        ConfirmDialog(
            message = "Delete this smart playlist? This cannot be undone.",
            confirmLabel = "Delete",
            onConfirm = {
                confirmDelete = false
                // The playlist screen underneath would show "not found": go back to the tab root.
                env.collections.deleteSmart(id) { env.nav.popToRoot() }
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

@Composable
private fun RuleCard(
    rule: SmartRuleInfo,
    fields: List<SmartFieldInfo>,
    onChange: (SmartRuleInfo) -> Unit,
    onRemove: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val fieldOptions = remember(fields) { fields.map { it.key to it.label } }
    val fieldsByKey = remember(fields) { fields.associateBy { it.key } }
    val field = fieldsByKey[rule.field]
    val opOptions = remember(field) { field?.ops.orEmpty().map { it.key to it.label } }
    val opsByKey = remember(field) { field?.ops.orEmpty().associateBy { it.key } }
    val op = opsByKey[rule.op]

    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.outlinedCardColors(containerColor = scheme.surfaceContainerLow),
    ) {
        Column(
            Modifier.padding(Space.M),
            verticalArrangement = Arrangement.spacedBy(Space.S),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.S), verticalAlignment = Alignment.CenterVertically) {
                AppDropdown(
                    options = fieldOptions,
                    selectedKey = rule.field,
                    onSelect = { key ->
                        if (key != rule.field) {
                            val next = fieldsByKey[key]
                            onChange(SmartRuleInfo(key, next?.ops?.firstOrNull()?.key.orEmpty(), ""))
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onRemove) {
                    Icon(AppIcons.Close, "Remove rule", tint = scheme.onSurfaceVariant, modifier = Modifier.size(Dimens.IconMd))
                }
            }
            AppDropdown(
                options = opOptions,
                selectedKey = rule.op,
                onSelect = { onChange(rule.copy(op = it)) },
                modifier = Modifier.fillMaxWidth(),
            )
            if (op == null || op.needsValue) {
                AppTextField(
                    value = rule.value,
                    onValueChange = { onChange(rule.copy(value = it)) },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = field?.hint.orEmpty(),
                    keyboardType = if (rule.field in NumericFields) KeyboardType.Number else KeyboardType.Text,
                )
            }
        }
    }
}

@Composable
private fun PreviewBlock(preview: SmartPreview?, failed: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(top = Space.Xs), verticalArrangement = Arrangement.spacedBy(Space.S)) {
        SectionTitle("Preview")
        OutlinedCard(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.outlinedCardColors(containerColor = scheme.surfaceContainerLow),
        ) {
            Column(
                Modifier.padding(Space.M),
                verticalArrangement = Arrangement.spacedBy(Space.S),
            ) {
                when {
                    preview == null -> Text(
                        if (failed) "Check the rules · No preview" else "Loading…",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    else -> {
                        val count = preview.count.toInt()
                        Text(
                            if (failed) "Check the rules · Showing last result" else "${pluralCount(count, "track", "tracks")} match",
                            color = if (failed) scheme.onSurfaceVariant else scheme.primary,
                            style = MaterialTheme.typography.titleSmall.tabular(),
                        )
                        if (preview.tracks.isNotEmpty()) HorizontalDivider(color = scheme.outlineVariant)
                        preview.tracks.take(PreviewRows).forEach { track ->
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = Space.Xxs),
                                horizontalArrangement = Arrangement.spacedBy(Space.S),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        track.title,
                                        color = scheme.onSurface,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        track.artist,
                                        color = scheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    formatDuration(track.durationSecs),
                                    color = scheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.labelMedium.tabular(),
                                )
                            }
                        }
                        if (count > PreviewRows) {
                            Text(
                                "+ ${count - PreviewRows} more",
                                color = scheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        }
    }
}
