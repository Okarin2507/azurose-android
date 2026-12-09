package dev.okarin.azurose.ui.stats

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.okarin.azurose.ListensTaskUi
import dev.okarin.azurose.StatsSection
import dev.okarin.azurose.StatsViewModel
import dev.okarin.azurose.storage.ListenArtCache
import dev.okarin.azurose.ui.LocalEnv
import dev.okarin.azurose.ui.components.AppFilterChip
import dev.okarin.azurose.ui.components.AppOutlinedButton
import dev.okarin.azurose.ui.components.ArtistAvatar
import dev.okarin.azurose.ui.components.ConfirmDialog
import dev.okarin.azurose.ui.components.Cover
import dev.okarin.azurose.ui.components.DangerOutlinedButton
import dev.okarin.azurose.ui.components.EmptyMessage
import dev.okarin.azurose.ui.components.MetadataBadge
import dev.okarin.azurose.ui.components.ScreenHeader
import dev.okarin.azurose.ui.components.SectionTitle
import dev.okarin.azurose.ui.components.TonalButton
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.motion.enterOnce
import dev.okarin.azurose.ui.motion.rememberEnterScope
import dev.okarin.azurose.ui.nav.Route
import dev.okarin.azurose.ui.screens.Caption
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.Space
import dev.okarin.azurose.ui.theme.tabular
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uniffi.azurose_ffi.ListenDto
import uniffi.azurose_ffi.ListenSourceDto
import uniffi.azurose_ffi.ListensInfoDto
import uniffi.azurose_ffi.RankedAlbumDto
import uniffi.azurose_ffi.RankedArtistDto
import uniffi.azurose_ffi.RankedTrackDto
import uniffi.azurose_ffi.RecapPeriodDto
import uniffi.azurose_ffi.RecapSummaryDto

/** Items shown per list on the overview before "See all". */
private const val PREVIEW_N = 5

/** How often the open Stats screen checks whether the history changed (a cheap revision read). */
private const val POLL_MS = 20_000L

/**
 * The Stats tab: listening time, top tracks / artists / albums, charts and the raw history of a
 * period, plus the history tools (import, export, clear). Everything shown comes from one
 * [RecapSummaryDto] per period, computed in Rust off the main thread.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun StatsScreen() {
    val env = LocalEnv.current
    val vm = env.stats
    val period by vm.period.collectAsStateWithLifecycle()
    val section by vm.section.collectAsStateWithLifecycle()
    val summary by vm.summary.collectAsStateWithLifecycle()
    val info by vm.info.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    val task by vm.task.collectAsStateWithLifecycle()
    val artPaths by vm.artPaths.collectAsStateWithLifecycle()
    val settings by env.library.settings.collectAsStateWithLifecycle()
    val pictures by env.library.artistPictures.collectAsStateWithLifecycle()

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                vm.refresh()
                delay(POLL_MS)
            }
        }
    }

    // Covers of items outside the library, and portraits of the top artists, for what is shown.
    val s = summary
    LaunchedEffect(s, section, settings != null) {
        if (s == null) return@LaunchedEffect
        val n = if (section == StatsSection.Overview) PREVIEW_N else Int.MAX_VALUE
        val wanted = ArrayList<ListenArtCache.Request>()
        if (section == StatsSection.Overview || section == StatsSection.Tracks) {
            s.topTracks.take(n).filter { it.cover == null }.mapTo(wanted) { ListenArtCache.Request(it.artist, it.album, it.title) }
        }
        if (section == StatsSection.Overview || section == StatsSection.Albums) {
            s.topAlbums.take(n).filter { it.cover == null }.mapTo(wanted) { ListenArtCache.Request(it.artist, it.title, "") }
        }
        if (section == StatsSection.Overview || section == StatsSection.History) {
            s.recent.take(n).filter { it.cover == null }.mapTo(wanted) { ListenArtCache.Request(it.artist, it.album, it.title) }
        }
        vm.requestArt(wanted, settings)
        if (section == StatsSection.Overview || section == StatsSection.Artists) {
            s.topArtists.take(minOf(n, 20)).forEach { env.library.ensureArtistPicture(it.pictureKey, it.name) }
        }
    }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.import(uris)
    }
    val exportJsonl = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-ndjson")) { uri ->
        if (uri != null) vm.export(uri, csv = false)
    }
    val exportCsv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) vm.export(uri, csv = true)
    }
    var confirmClear by remember { mutableStateOf<ClearTarget?>(null) }

    val tools = DataTools(
        onImport = { importer.launch(arrayOf("*/*")) },
        onExportJsonl = { exportJsonl.launch("azurose-listens.jsonl") },
        onExportCsv = { exportCsv.launch("azurose-listens.csv") },
        onClear = { confirmClear = it },
        task = task,
        onDismissTask = vm::dismissTask,
    )

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val enter = rememberEnterScope()
    val count = info?.count ?: 0uL
    Column(Modifier.fillMaxSize()) {
        ScreenHeader(
            "Stats",
            status = info?.let { "${StatsFormat.thousands(it.count)} ${if (it.count == 1uL) "listen" else "listens"}" },
        ) {
            if (loading) {
                Box(Modifier.size(Dimens.Touch), contentAlignment = Alignment.Center) {
                    LoadingIndicator(Modifier.size(Dimens.IconMd))
                }
            }
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(start = Space.Gutter, end = Space.Gutter, bottom = Space.Xxxl),
            verticalArrangement = Arrangement.spacedBy(Space.L),
        ) {
            // Results of import / export / clear show beside the "Your history" panel the user acted
            // from (usually scrolled far down); the top of the list is only for when it is absent.
            val panelInList = info != null &&
                (count == 0uL || (s != null && s.period == period && section == StatsSection.Overview))
            if (task !is ListensTaskUi.Idle && !panelInList) {
                item(key = "task") { TaskBanner(task, onDismiss = vm::dismissTask) }
            }
            if (info != null && count == 0uL) {
                item(key = "empty") { EmptyHistory(info!!.enabled) }
                dataPanel(info, tools)
                return@LazyColumn
            }
            item(key = "period") { PeriodPicker(period, info, vm) }
            item(key = "sections") { SectionChips(section, vm::setSection) }
            if (s == null || s.period != period) {
                if (!loading) item(key = "none") { EmptyMessage("No stats yet") }
                return@LazyColumn
            }
            if (s.listens == 0u) {
                item(key = "quiet") {
                    // "the last 4 weeks", but month names and years keep their capitals.
                    val label = StatsFormat.periodLabel(period)
                    val inPeriod = if (period is RecapPeriodDto.Month || period is RecapPeriodDto.Year) label else "the ${label.lowercase()}"
                    EmptyMessage("No listens in $inPeriod")
                }
                if (section == StatsSection.Overview) dataPanel(info, tools)
                return@LazyColumn
            }
            val nav = env.nav
            val playTracks: (List<String?>, Int) -> Unit = { ids, i ->
                val playable = ids.mapIndexedNotNull { j, id -> id?.let { j to it } }
                val start = playable.indexOfFirst { it.first == i }
                if (start >= 0) env.playback.playTracks(playable.map { it.second }, start)
            }
            val openArtist: (RankedArtistDto) -> Unit = { a ->
                a.sampleId?.let { id ->
                    scope.launch {
                        val link = runCatching { env.library.resolveArtistForTrack(id) }.getOrNull()
                        nav.push(Route.Artist(link?.name ?: a.name))
                    }
                }
            }
            val openAlbum: (RankedAlbumDto) -> Unit = { a -> a.albumKey?.let { nav.push(Route.Album(it)) } }

            when (section) {
                StatsSection.Overview -> overview(
                    s = s,
                    info = info,
                    art = artPaths,
                    pictures = pictures,
                    tools = tools,
                    enter = { key -> Modifier.enterOnce(enter, key) },
                    onSeeAll = vm::setSection,
                    onRecap = { vm.openRecap(s.period) },
                    playTracks = playTracks,
                    openArtist = openArtist,
                    openAlbum = openAlbum,
                )
                StatsSection.Tracks -> itemsIndexed(s.topTracks, key = { i, _ -> "t$i" }) { i, t ->
                    TrackRankRow(i + 1, t, artPaths) { playTracks(s.topTracks.map { it.id }, i) }
                }
                StatsSection.Artists -> itemsIndexed(s.topArtists, key = { i, _ -> "a$i" }) { i, a ->
                    ArtistRankRow(i + 1, a, pictures) { openArtist(a) }
                }
                StatsSection.Albums -> itemsIndexed(s.topAlbums, key = { i, _ -> "l$i" }) { i, a ->
                    AlbumRankRow(i + 1, a, artPaths) { openAlbum(a) }
                }
                StatsSection.History -> {
                    item(key = "history-note") {
                        Caption("Latest ${s.recent.size} of ${StatsFormat.thousands(s.listens)} listens in this period")
                    }
                    itemsIndexed(s.recent, key = { i, l -> "h$i:${l.ts}" }) { i, l ->
                        HistoryRow(l, artPaths) { playTracks(s.recent.map { it.id }, i) }
                    }
                }
            }
        }
    }

    confirmClear?.let { target ->
        ConfirmDialog(
            title = if (target.source == null) "Clear listening history?" else "Remove ${StatsViewModel.sourceLabel(target.source)} listens?",
            message = if (target.source == null) {
                "Every listen is deleted, including imported history. Play counts in the library are kept. This cannot be undone."
            } else {
                "Listens imported from ${StatsViewModel.sourceLabel(target.source)} are deleted. Everything else is kept."
            },
            confirmLabel = if (target.source == null) "Clear" else "Remove",
            onConfirm = {
                confirmClear = null
                vm.clear(target.source)
            },
            onDismiss = { confirmClear = null },
        )
    }
}

/** `null` source = everything. */
private data class ClearTarget(val source: ListenSourceDto?)

private class DataTools(
    val onImport: () -> Unit,
    val onExportJsonl: () -> Unit,
    val onExportCsv: () -> Unit,
    val onClear: (ClearTarget) -> Unit,
    val task: ListensTaskUi,
    val onDismissTask: () -> Unit,
) {
    val busy: Boolean get() = task is ListensTaskUi.Busy
}

/** The "Your history" panel, preceded by the result of the last import / export / clear. */
private fun LazyListScope.dataPanel(info: ListensInfoDto?, tools: DataTools) {
    if (tools.task !is ListensTaskUi.Idle) {
        item(key = "task") { TaskBanner(tools.task, onDismiss = tools.onDismissTask) }
    }
    item(key = "data") { DataPanel(info, tools) }
}

private fun LazyListScope.overview(
    s: RecapSummaryDto,
    info: ListensInfoDto?,
    art: Map<String, String>,
    pictures: Map<String, String>,
    tools: DataTools,
    enter: @Composable (String) -> Modifier,
    onSeeAll: (StatsSection) -> Unit,
    onRecap: () -> Unit,
    playTracks: (List<String?>, Int) -> Unit,
    openArtist: (RankedArtistDto) -> Unit,
    openAlbum: (RankedAlbumDto) -> Unit,
) {
    item(key = "kpis") { Kpis(s, enter("kpis")) }
    if (s.period is RecapPeriodDto.Month || s.period is RecapPeriodDto.Year) {
        item(key = "recap") {
            TonalButton(
                if (s.period is RecapPeriodDto.Year) "Play your ${StatsFormat.periodLabel(s.period)} story" else "Open ${StatsFormat.periodLabel(s.period)} recap",
                onRecap,
                Modifier.fillMaxWidth(),
                icon = AppIcons.Play,
            )
        }
    }
    item(key = "activity") {
        StatsCard("Activity", enter("activity")) { ActivityChart(s.buckets, Grain.of(s.period)) }
    }
    item(key = "when") {
        StatsCard("When you listen", enter("when")) {
            HoursChart(s.hours)
            WeekdayChart(s.weekdays)
            s.busiestDay?.let { b ->
                Caption("Busiest day: ${StatsFormat.date(b.startMs)} · ${StatsFormat.playsLine(b.plays, b.ms)}")
            }
        }
    }
    item(key = "persona") { PersonaCard(s, enter("persona")) }
    item(key = "top-tracks") {
        StatsCard("Top tracks", enter("top-tracks"), more = moreAction(s.topTracks.size) { onSeeAll(StatsSection.Tracks) }) {
            s.topTracks.take(PREVIEW_N).forEachIndexed { i, t ->
                TrackRankRow(i + 1, t, art, padded = false) { playTracks(s.topTracks.map { it.id }, i) }
            }
        }
    }
    item(key = "top-artists") {
        StatsCard("Top artists", enter("top-artists"), more = moreAction(s.topArtists.size) { onSeeAll(StatsSection.Artists) }) {
            s.topArtists.take(PREVIEW_N).forEachIndexed { i, a ->
                ArtistRankRow(i + 1, a, pictures, padded = false) { openArtist(a) }
            }
        }
    }
    item(key = "top-albums") {
        StatsCard("Top albums", enter("top-albums"), more = moreAction(s.topAlbums.size) { onSeeAll(StatsSection.Albums) }) {
            s.topAlbums.take(PREVIEW_N).forEachIndexed { i, a ->
                AlbumRankRow(i + 1, a, art, padded = false) { openAlbum(a) }
            }
        }
    }
    if (s.sources.size > 1 || s.sources.any { it.source != ListenSourceDto.LOCAL }) {
        item(key = "sources") { SourcesCard(s) }
    }
    item(key = "recent") {
        StatsCard("Recently played", more = moreAction(s.recent.size) { onSeeAll(StatsSection.History) }) {
            s.recent.take(PREVIEW_N).forEachIndexed { i, l ->
                HistoryRow(l, art, padded = false) { playTracks(s.recent.map { it.id }, i) }
            }
        }
    }
    dataPanel(info, tools)
}

private fun moreAction(size: Int, onClick: () -> Unit): (() -> Unit)? = if (size > PREVIEW_N) onClick else null

// ---- pickers --------------------------------------------------------------------------------

@Composable
private fun PeriodPicker(period: RecapPeriodDto, info: ListensInfoDto?, vm: StatsViewModel) {
    val (ty, tm) = vm.today.collectAsStateWithLifecycle().value
    val first = info?.firstTs?.let { StatsFormat.local(it) }
    val firstYear = first?.get(java.util.Calendar.YEAR) ?: ty
    val firstMonth = first?.get(java.util.Calendar.MONTH)?.plus(1) ?: tm
    Column(verticalArrangement = Arrangement.spacedBy(Space.Xs)) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Space.S)) {
            AppFilterChip("4 weeks", period == RecapPeriodDto.Last4Weeks, { vm.setPeriod(RecapPeriodDto.Last4Weeks) })
            AppFilterChip("Month", period is RecapPeriodDto.Month, {
                if (period !is RecapPeriodDto.Month) vm.setPeriod(RecapPeriodDto.Month(ty, tm.toUInt()))
            })
            AppFilterChip("6 months", period == RecapPeriodDto.Last6Months, { vm.setPeriod(RecapPeriodDto.Last6Months) })
            AppFilterChip("Year", period is RecapPeriodDto.Year, {
                if (period !is RecapPeriodDto.Year) vm.setPeriod(RecapPeriodDto.Year(ty))
            })
            AppFilterChip("Lifetime", period == RecapPeriodDto.Lifetime, { vm.setPeriod(RecapPeriodDto.Lifetime) })
        }
        when (period) {
            is RecapPeriodDto.Month -> {
                val y = period.year
                val m = period.month.toInt()
                val canBack = y > firstYear || (y == firstYear && m > firstMonth)
                val canNext = y < ty || (y == ty && m < tm)
                Stepper(
                    StatsFormat.periodLabel(period),
                    canBack,
                    canNext,
                    onBack = { vm.setPeriod(if (m == 1) RecapPeriodDto.Month(y - 1, 12u) else RecapPeriodDto.Month(y, (m - 1).toUInt())) },
                    onNext = { vm.setPeriod(if (m == 12) RecapPeriodDto.Month(y + 1, 1u) else RecapPeriodDto.Month(y, (m + 1).toUInt())) },
                )
            }
            is RecapPeriodDto.Year -> Stepper(
                StatsFormat.periodLabel(period),
                period.year > firstYear,
                period.year < ty,
                onBack = { vm.setPeriod(RecapPeriodDto.Year(period.year - 1)) },
                onNext = { vm.setPeriod(RecapPeriodDto.Year(period.year + 1)) },
            )
            else -> Unit
        }
    }
}

@Composable
private fun Stepper(label: String, canBack: Boolean, canNext: Boolean, onBack: () -> Unit, onNext: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack, enabled = canBack) {
            Icon(AppIcons.ChevronLeft, contentDescription = "Previous")
        }
        Text(
            label,
            Modifier.weight(1f).semantics { heading() },
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        IconButton(onClick = onNext, enabled = canNext) {
            Icon(AppIcons.ChevronRight, contentDescription = "Next")
        }
    }
}

@Composable
private fun SectionChips(section: StatsSection, onSelect: (StatsSection) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Space.S)) {
        StatsSection.entries.forEach { s -> AppFilterChip(s.label, s == section, { onSelect(s) }) }
    }
}

// ---- cards ----------------------------------------------------------------------------------

@Composable
private fun StatsCard(
    title: String,
    modifier: Modifier = Modifier,
    more: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.S)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SectionTitle(title, Modifier.weight(1f))
            if (more != null) {
                TextButton(onClick = more) {
                    Text("See all")
                    Spacer(Modifier.width(Space.Xxs))
                    Icon(AppIcons.ChevronRight, contentDescription = null, modifier = Modifier.size(Dimens.IconSm))
                }
            }
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainerLow),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Space.L, vertical = Space.M),
                verticalArrangement = Arrangement.spacedBy(Space.M),
                content = content,
            )
        }
    }
}

@Composable
private fun Kpis(s: RecapSummaryDto, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val delta = StatsFormat.delta(s.totalMs, s.prevTotalMs)
    val tiles = buildList {
        add(Triple("Listening time", StatsFormat.duration(s.totalMs), delta?.let { "${it.second} vs ${StatsFormat.previousLabel(s.period)}" }))
        add(Triple("Plays", StatsFormat.thousands(s.listens), null))
        add(Triple("Tracks", StatsFormat.thousands(s.distinctTracks), null))
        add(Triple("Artists", StatsFormat.thousands(s.distinctArtists), if (s.period != RecapPeriodDto.Lifetime && s.newArtists > 0u) "${s.newArtists} new" else null))
        add(Triple("Albums", StatsFormat.thousands(s.distinctAlbums), null))
        add(Triple("Active days", StatsFormat.thousands(s.activeDays), if (s.longestStreakDays > 1u) "${s.longestStreakDays}-day streak" else null))
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Space.S)) {
        tiles.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(Space.S)) {
                row.forEach { (label, value, note) ->
                    val up = label == "Listening time" && delta?.first == true
                    val down = label == "Listening time" && delta?.first == false
                    val noteColor = when {
                        up -> scheme.primary
                        down -> scheme.tertiary
                        else -> scheme.onSurfaceVariant
                    }
                    Kpi(label, value, note, noteColor, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun Kpi(label: String, value: String, note: String?, noteColor: Color, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    Card(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainerLow),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.L, vertical = Space.M)
                .semantics(mergeDescendants = true) {},
            verticalArrangement = Arrangement.spacedBy(Space.Xxs),
        ) {
            Text(label, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium, maxLines = 1)
            Text(
                value,
                color = scheme.onSurface,
                style = MaterialTheme.typography.headlineSmall.tabular(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                note ?: " ",
                color = noteColor,
                style = MaterialTheme.typography.labelSmall.tabular(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PersonaCard(s: RecapSummaryDto, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val (name, blurb) = StatsFormat.persona(s.persona)
    StatsCard("Your listening style", modifier) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.M)) {
            MetadataBadge(name, scheme.secondaryContainer, scheme.onSecondaryContainer)
            Text(blurb, Modifier.weight(1f), color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun SourcesCard(s: RecapSummaryDto) {
    val scheme = MaterialTheme.colorScheme
    val total = s.sources.sumOf { it.listens.toLong() }.coerceAtLeast(1)
    StatsCard("Sources") {
        s.sources.forEach { src ->
            val share = src.listens.toLong().toFloat() / total
            Column(verticalArrangement = Arrangement.spacedBy(Space.Xs)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        StatsViewModel.sourceLabel(src.source),
                        Modifier.weight(1f),
                        color = scheme.onSurface,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        StatsFormat.thousands(src.listens),
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium.tabular(),
                    )
                }
                LinearProgressIndicator(
                    progress = { share.coerceIn(0.01f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(6.dp),
                    color = scheme.primary,
                    trackColor = scheme.surfaceContainerHighest,
                    strokeCap = StrokeCap.Round,
                    gapSize = 0.dp,
                    drawStopIndicator = {},
                )
            }
        }
    }
}

@Composable
private fun EmptyHistory(enabled: Boolean) {
    Column(Modifier.fillMaxWidth().padding(top = Space.Xl), verticalArrangement = Arrangement.spacedBy(Space.S)) {
        Text("No listening history yet", color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium)
        Caption(
            if (enabled) {
                "Listens are recorded once a track has played for half its length or 4 minutes. " +
                    "You can also import your history from Spotify, Apple Music, Last.fm, ListenBrainz or YouTube Music."
            } else {
                "Listening history is off. Turn it on in Settings to record what you play."
            },
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TaskBanner(task: ListensTaskUi, onDismiss: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val (text, color) = when (task) {
        is ListensTaskUi.Busy -> task.message to scheme.onSurface
        is ListensTaskUi.Done -> task.message to scheme.primary
        is ListensTaskUi.Failed -> task.message to scheme.error
        ListensTaskUi.Idle -> return
    }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val details = (task as? ListensTaskUi.Done)?.details.orEmpty()
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainerLow),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(start = Space.L, end = Space.Xs, top = Space.Xs, bottom = Space.Xs),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (task is ListensTaskUi.Busy) {
                    LoadingIndicator(Modifier.size(Dimens.IconMd))
                    Spacer(Modifier.width(Space.M))
                }
                Text(
                    text,
                    Modifier.weight(1f).padding(vertical = Space.M),
                    color = color,
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (task !is ListensTaskUi.Busy) {
                    IconButton(onClick = onDismiss) {
                        Icon(AppIcons.Close, contentDescription = "Dismiss")
                    }
                }
            }
            if (details.isNotEmpty()) {
                val shown = if (expanded) details else details.take(3)
                shown.forEach { Caption(it, Modifier.padding(end = Space.L)) }
                if (details.size > 3) {
                    TextButton(onClick = { expanded = !expanded }) {
                        Text(if (expanded) "Show less" else "Show all ${details.size}")
                    }
                }
            }
        }
    }
}

@Composable
private fun DataPanel(info: ListensInfoDto?, tools: DataTools) {
    StatsCard("Your history") {
        val i = info
        if (i != null && i.count > 0uL) {
            val range = if (i.firstTs != null && i.lastTs != null) {
                " · ${StatsFormat.date(i.firstTs!!)} – ${StatsFormat.date(i.lastTs!!)}"
            } else {
                ""
            }
            Caption("${StatsFormat.thousands(i.count)} ${if (i.count == 1uL) "listen" else "listens"}$range")
        }
        Caption("Import a streaming history export (JSON, CSV or the ZIP as downloaded). Export writes every listen as JSONL or CSV.")
        TonalButton("Import", tools.onImport, Modifier.fillMaxWidth(), icon = AppIcons.Download, enabled = !tools.busy)
        if (i != null && i.count > 0uL) {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.S)) {
                AppOutlinedButton("Export JSONL", tools.onExportJsonl, Modifier.weight(1f), icon = AppIcons.Upload, enabled = !tools.busy)
                AppOutlinedButton("Export CSV", tools.onExportCsv, Modifier.weight(1f), icon = AppIcons.Upload, enabled = !tools.busy)
            }
            if (i.sources.size > 1) {
                i.sources.forEach { src ->
                    AppOutlinedButton(
                        "Remove ${StatsViewModel.sourceLabel(src.source)} listens (${StatsFormat.thousands(src.listens)})",
                        { tools.onClear(ClearTarget(src.source)) },
                        Modifier.fillMaxWidth(),
                        enabled = !tools.busy,
                    )
                }
            }
            DangerOutlinedButton(
                "Clear listening history",
                { tools.onClear(ClearTarget(null)) },
                Modifier.fillMaxWidth(),
                icon = AppIcons.Delete,
                enabled = !tools.busy,
            )
        }
    }
}

// ---- rows -----------------------------------------------------------------------------------

@Composable
private fun RankRow(
    rank: Int?,
    title: String,
    subtitle: String,
    trailing: String,
    padded: Boolean,
    onClick: (() -> Unit)?,
    lead: @Composable () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .heightIn(min = Dimens.Touch)
            .padding(vertical = if (padded) Space.Xs else 0.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.M),
    ) {
        if (rank != null) {
            Text(
                "$rank",
                Modifier.widthIn(min = 24.dp),
                color = if (rank <= 3) scheme.primary else scheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelLarge.tabular(),
                textAlign = TextAlign.End,
            )
        }
        lead()
        Column(Modifier.weight(1f)) {
            Text(
                title.ifBlank { "Unknown" },
                color = scheme.onSurface,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            trailing,
            color = scheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium.tabular(),
            maxLines = 1,
        )
    }
}

/** A history item's cover: the library thumbnail, else the online one from [ListenArtCache]. */
internal fun listenCover(cover: String?, art: Map<String, String>, artist: String, album: String, title: String): String? =
    cover ?: ListenArtCache.pathFor(art, artist, album, title)

@Composable
private fun TrackRankRow(rank: Int, t: RankedTrackDto, art: Map<String, String>, padded: Boolean = true, onClick: () -> Unit) {
    RankRow(rank, t.title, t.artist, StatsFormat.plays(t.plays), padded, if (t.id != null) onClick else null) {
        Cover(listenCover(t.cover, art, t.artist, t.album, t.title), size = Dimens.ThumbSm)
    }
}

@Composable
private fun ArtistRankRow(rank: Int, a: RankedArtistDto, pictures: Map<String, String>, padded: Boolean = true, onClick: () -> Unit) {
    RankRow(rank, a.name, StatsFormat.duration(a.ms), StatsFormat.plays(a.plays), padded, if (a.sampleId != null) onClick else null) {
        ArtistAvatar(pictures[a.pictureKey], Dimens.ThumbSm)
    }
}

@Composable
private fun AlbumRankRow(rank: Int, a: RankedAlbumDto, art: Map<String, String>, padded: Boolean = true, onClick: () -> Unit) {
    RankRow(rank, a.title, a.artist, StatsFormat.plays(a.plays), padded, if (a.albumKey != null) onClick else null) {
        Cover(listenCover(a.cover, art, a.artist, a.title, ""), size = Dimens.ThumbSm)
    }
}

@Composable
private fun HistoryRow(l: ListenDto, art: Map<String, String>, padded: Boolean = true, onClick: () -> Unit) {
    val meta = buildString {
        append(l.artist)
        if (l.source != ListenSourceDto.LOCAL) append(" · ").append(StatsViewModel.sourceLabel(l.source))
    }
    RankRow(null, l.title, meta, StatsFormat.ago(l.ts), padded, if (l.id != null) onClick else null) {
        Cover(listenCover(l.cover, art, l.artist, l.album, l.title), size = Dimens.ThumbSm)
    }
}
