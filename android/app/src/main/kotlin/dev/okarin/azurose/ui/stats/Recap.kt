package dev.okarin.azurose.ui.stats

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.okarin.azurose.RecapUi
import dev.okarin.azurose.StatsSection
import dev.okarin.azurose.storage.ListenArtCache
import dev.okarin.azurose.ui.LocalEnv
import dev.okarin.azurose.ui.components.AppOutlinedButton
import dev.okarin.azurose.ui.components.ArtistAvatar
import dev.okarin.azurose.ui.components.Cover
import dev.okarin.azurose.ui.components.MetadataBadge
import dev.okarin.azurose.ui.components.PrimaryButton
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.motion.recapSlideTransform
import dev.okarin.azurose.ui.nav.Tab
import dev.okarin.azurose.ui.theme.Alpha
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.LocalMotionEnabled
import dev.okarin.azurose.ui.theme.Space
import dev.okarin.azurose.ui.theme.tabular
import java.util.Calendar
import uniffi.azurose_ffi.RecapPeriodDto
import uniffi.azurose_ffi.RecapSummaryDto

/**
 * The recap on top of the app: the card of a finished month or the story of a year. Closing it
 * marks it seen, so a finished period is offered only once.
 */
@Composable
fun RecapOverlay() {
    val env = LocalEnv.current
    val vm = env.stats
    val recap by vm.recap.collectAsStateWithLifecycle()
    val r = recap ?: return
    val art by vm.artPaths.collectAsStateWithLifecycle()
    val pictures by env.library.artistPictures.collectAsStateWithLifecycle()
    val settings by env.library.settings.collectAsStateWithLifecycle()
    val s = r.summary
    LaunchedEffect(s) {
        if (s == null) return@LaunchedEffect
        val wanted = ArrayList<ListenArtCache.Request>()
        (s.topTracks.take(5) + listOfNotNull(s.firstListen) + s.monthlyTop.map { it.track })
            .filter { it.cover == null }
            .mapTo(wanted) { ListenArtCache.Request(it.artist, it.album, it.title) }
        s.topAlbums.take(5).filter { it.cover == null }.mapTo(wanted) { ListenArtCache.Request(it.artist, it.title, "") }
        vm.requestArt(wanted, settings)
        s.topArtists.take(5).forEach { env.library.ensureArtistPicture(it.pictureKey, it.name) }
    }
    val viewInStats = {
        vm.setPeriod(r.period)
        vm.setSection(StatsSection.Overview)
        env.nav.playerOpen = false
        env.nav.selectTab(Tab.Stats)
        vm.closeRecap()
    }
    val pics = RecapPics(art, pictures)
    if (r.isStory) {
        RecapStory(r, pics, onClose = vm::closeRecap, onViewInStats = viewInStats)
    } else {
        RecapCard(r, pics, onClose = vm::closeRecap, onViewInStats = viewInStats)
    }
}

/** Snapshot of the cover / portrait caches for the recap. */
private class RecapPics(val art: Map<String, String>, val pictures: Map<String, String>)

// ---- monthly card ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RecapCard(r: RecapUi, pics: RecapPics, onClose: () -> Unit, onViewInStats: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Dialog(onDismissRequest = onClose) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            color = scheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(Space.Xxl),
                verticalArrangement = Arrangement.spacedBy(Space.L),
            ) {
                Text(
                    StatsFormat.recapTitle(r.period),
                    Modifier.semantics { heading() },
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.headlineSmall,
                )
                val s = r.summary
                if (s == null) {
                    Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                        LoadingIndicator()
                    }
                } else if (s.listens == 0u) {
                    Text("No listens this month.", color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                } else {
                    CardBody(s, pics)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.S, Alignment.End)) {
                    TextButton(onClick = onClose) { Text("Close") }
                    PrimaryButton("View in stats", onViewInStats)
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.CardBody(s: RecapSummaryDto, pics: RecapPics) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.semantics(mergeDescendants = true) {}) {
        Text(
            StatsFormat.duration(s.totalMs),
            color = scheme.primary,
            style = MaterialTheme.typography.displaySmall.tabular(),
        )
        Text(
            "${StatsFormat.plays(s.listens)} · ${s.distinctTracks} tracks · ${s.distinctArtists} artists",
            color = scheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        StatsFormat.delta(s.totalMs, s.prevTotalMs)?.let { (up, pct) ->
            Text(
                "$pct vs ${StatsFormat.previousLabel(s.period)}",
                color = if (up) scheme.primary else scheme.tertiary,
                style = MaterialTheme.typography.labelLarge.tabular(),
            )
        }
    }
    s.topArtists.firstOrNull()?.let { a ->
        CardLine("Top artist", a.name, StatsFormat.playsLine(a.plays, a.ms)) {
            ArtistAvatar(pics.pictures[a.pictureKey], Dimens.ThumbMd)
        }
    }
    s.topTracks.firstOrNull()?.let { t ->
        CardLine("Top track", t.title, t.artist) {
            Cover(listenCover(t.cover, pics.art, t.artist, t.album, t.title), size = Dimens.ThumbMd)
        }
    }
    s.topAlbums.firstOrNull()?.let { a ->
        CardLine("Top album", a.title, a.artist) {
            Cover(listenCover(a.cover, pics.art, a.artist, a.title, ""), size = Dimens.ThumbMd)
        }
    }
    val (name, blurb) = StatsFormat.persona(s.persona)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.M)) {
        MetadataBadge(name, scheme.secondaryContainer, scheme.onSecondaryContainer)
        Text(blurb, Modifier.weight(1f), color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun CardLine(kicker: String, title: String, meta: String, lead: @Composable () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.M),
    ) {
        lead()
        Column(Modifier.weight(1f)) {
            Text(kicker, color = scheme.primary, style = MaterialTheme.typography.labelMedium)
            Text(
                title,
                color = scheme.onSurface,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                meta,
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// ---- yearly story ---------------------------------------------------------------------------

private enum class Slide { Intro, Empty, Minutes, First, Artist, Tracks, Albums, Months, Clock, Habits, Summary }

/** The slides worth showing for [s], in order (those without data are skipped), as on desktop. */
private fun slidesOf(s: RecapSummaryDto): List<Slide> {
    if (s.listens == 0u) return listOf(Slide.Empty)
    val v = mutableListOf(Slide.Intro, Slide.Minutes)
    if (s.firstListen != null) v += Slide.First
    if (s.topArtists.isNotEmpty()) v += Slide.Artist
    if (s.topTracks.isNotEmpty()) v += Slide.Tracks
    if (s.topAlbums.isNotEmpty()) v += Slide.Albums
    if (s.buckets.size >= 2 && s.buckets.any { it.ms > 0uL }) v += Slide.Months
    if (s.hours.any { it > 0uL }) v += Slide.Clock
    if (habitTiles(s).isNotEmpty()) v += Slide.Habits
    v += Slide.Summary
    return v
}

private fun habitTiles(s: RecapSummaryDto): List<Pair<String, String>> = buildList {
    s.busiestDay?.takeIf { it.ms > 0uL }?.let {
        add(StatsFormat.date(it.startMs, withYear = false) to "busiest day · ${StatsFormat.thousands(StatsFormat.minutes(it.ms))} min")
    }
    if (s.longestStreakDays > 0u) add("${s.longestStreakDays} days" to "longest streak in a row")
    if (s.activeDays > 0u) add(StatsFormat.thousands(s.activeDays) to "days with music")
    if (s.newArtists > 0u) add(StatsFormat.thousands(s.newArtists) to "new artists discovered")
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RecapStory(r: RecapUi, pics: RecapPics, onClose: () -> Unit, onViewInStats: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val s = r.summary
        val year = (r.period as? RecapPeriodDto.Year)?.year ?: 0
        val slides = remember(s) { s?.let(::slidesOf).orEmpty() }
        var index by rememberSaveable(r.period.toString()) { mutableIntStateOf(0) }
        val i = index.coerceIn(0, (slides.size - 1).coerceAtLeast(0))
        // Read the state when called: the tap detector below keeps the lambdas of its first frame.
        val last = slides.lastIndex
        val next = { if (index < last) index = (index + 1).coerceAtLeast(0) }
        val prev = { if (index > 0) index = (index - 1).coerceAtMost(last.coerceAtLeast(0)) }
        val motion = LocalMotionEnabled.current
        Box(
            Modifier
                .fillMaxSize()
                .background(scheme.background)
                .background(Brush.verticalGradient(listOf(scheme.primary.copy(alpha = Alpha.ArtGlow), scheme.background)))
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            Column(Modifier.fillMaxSize()) {
                // Progress segments and close.
                Row(
                    Modifier.fillMaxWidth().padding(start = Space.Gutter, end = Space.Xs, top = Space.S),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.Xs),
                ) {
                    slides.indices.forEach { k ->
                        LinearProgressIndicator(
                            progress = { if (k <= i) 1f else 0f },
                            modifier = Modifier.weight(1f).height(4.dp),
                            color = scheme.primary,
                            trackColor = scheme.onSurface.copy(alpha = 0.18f),
                            strokeCap = StrokeCap.Round,
                            gapSize = 0.dp,
                            drawStopIndicator = {},
                        )
                    }
                    if (slides.isEmpty()) Box(Modifier.weight(1f))
                    IconButton(onClick = onClose) {
                        Icon(AppIcons.Close, contentDescription = "Close recap", tint = scheme.onSurface)
                    }
                }
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .pointerInput(slides.size) {
                            detectTapGestures { pos -> if (pos.x < size.width / 3f) prev() else next() }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (s == null) {
                        LoadingIndicator()
                    } else {
                        AnimatedContent(
                            targetState = i,
                            transitionSpec = {
                                recapSlideTransform(
                                    forward = targetState > initialState,
                                    motionScheme = motionScheme,
                                    enabled = motion,
                                )
                            },
                            label = "recap-slide",
                        ) { k ->
                            Column(
                                Modifier
                                    .fillMaxSize()
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = Space.Xxl, vertical = Space.L)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                                verticalArrangement = Arrangement.spacedBy(Space.L, Alignment.CenterVertically),
                            ) {
                                SlideBody(slides.getOrElse(k) { Slide.Empty }, s, year, pics, onClose, onViewInStats)
                            }
                        }
                    }
                }
                // Explicit buttons for TalkBack / Switch Access; taps on the slide do the same.
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = Space.S, vertical = Space.S),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = prev, enabled = i > 0) {
                        Icon(AppIcons.ChevronLeft, contentDescription = "Previous slide")
                    }
                    Text(
                        if (slides.isEmpty()) "" else "${i + 1} / ${slides.size}",
                        Modifier.weight(1f),
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium.tabular(),
                        textAlign = TextAlign.Center,
                    )
                    IconButton(onClick = next, enabled = i < slides.lastIndex) {
                        Icon(AppIcons.ChevronRight, contentDescription = "Next slide")
                    }
                }
            }
        }
    }
}

@Composable
private fun Kicker(text: String) {
    Text(
        text.uppercase(),
        Modifier.semantics { heading() },
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.labelLarge,
    )
}

@Composable
private fun Big(text: String, size: Int = 40) {
    Text(
        text,
        color = MaterialTheme.colorScheme.onSurface,
        style = MaterialTheme.typography.displaySmall.copy(fontSize = size.sp, lineHeight = (size + 6).sp).tabular(),
    )
}

@Composable
private fun Line(text: String, dim: Boolean = true) {
    val scheme = MaterialTheme.colorScheme
    Text(
        text,
        color = if (dim) scheme.onSurfaceVariant else scheme.onSurface,
        style = MaterialTheme.typography.bodyLarge,
    )
}

@Composable
private fun ColumnScope.SlideBody(
    slide: Slide,
    s: RecapSummaryDto,
    year: Int,
    pics: RecapPics,
    onClose: () -> Unit,
    onViewInStats: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    when (slide) {
        Slide.Empty -> {
            Big("$year", 72)
            Line("There is almost no listening to recap yet.")
            PrimaryButton("Close", onClose)
        }
        Slide.Intro -> {
            Kicker("Your $year recap")
            Big("$year", 72)
            Line("${StatsFormat.thousands(s.listens)} plays across ${StatsFormat.thousands(s.distinctArtists)} artists. Here is how your year sounded.")
            Text("Tap to begin", color = scheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
        }
        Slide.Minutes -> {
            Kicker("Total listening")
            val min = StatsFormat.minutes(s.totalMs)
            Big(StatsFormat.thousands(min), 64)
            Line("minutes", dim = false)
            val days = min / 1440.0
            Line(if (days >= 1.0) "that's %.1f days of music".format(days) else "that's %.1f hours of music".format(days * 24))
            StatsFormat.delta(s.totalMs, s.prevTotalMs)?.let { (up, pct) ->
                Text(
                    "$pct vs ${year - 1}",
                    color = if (up) scheme.primary else scheme.tertiary,
                    style = MaterialTheme.typography.titleSmall.tabular(),
                )
            }
            Line("${StatsFormat.thousands(s.listens)} plays · ${StatsFormat.thousands(s.distinctTracks)} different tracks")
        }
        Slide.First -> {
            val t = s.firstListen ?: return
            Kicker("First play of the year")
            Line("You started $year with", dim = false)
            Cover(listenCover(t.cover, pics.art, t.artist, t.album, t.title), size = 180.dp)
            Big(t.title, 26)
            Line(t.artist)
            s.firstListenTs?.let { Line(StatsFormat.date(it)) }
        }
        Slide.Artist -> {
            val a = s.topArtists.first()
            Kicker("Top artist")
            Line("Your most played artist", dim = false)
            ArtistAvatar(pics.pictures[a.pictureKey], 180.dp)
            Big(a.name, 30)
            Line("${StatsFormat.plays(a.plays)} · ${StatsFormat.thousands(StatsFormat.minutes(a.ms))} min")
        }
        Slide.Tracks -> {
            val t = s.topTracks.first()
            Kicker("Top tracks")
            Line("Your most played track", dim = false)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.L)) {
                Cover(listenCover(t.cover, pics.art, t.artist, t.album, t.title), size = 96.dp)
                Column(Modifier.weight(1f)) {
                    Big(t.title, 24)
                    Line(t.artist)
                    Line(StatsFormat.plays(t.plays))
                }
            }
            s.topTracks.drop(1).take(4).forEachIndexed { k, x ->
                StoryRow(k + 2, x.title, x.artist, StatsFormat.plays(x.plays)) {
                    Cover(listenCover(x.cover, pics.art, x.artist, x.album, x.title), size = Dimens.ThumbSm)
                }
            }
        }
        Slide.Albums -> {
            Kicker("Top albums")
            s.topAlbums.take(5).forEachIndexed { k, a ->
                StoryRow(k + 1, a.title, a.artist, StatsFormat.plays(a.plays)) {
                    Cover(listenCover(a.cover, pics.art, a.artist, a.title, ""), size = if (k == 0) 72.dp else Dimens.ThumbSm)
                }
            }
        }
        Slide.Months -> {
            Kicker("Month by month")
            val peak = s.buckets.maxByOrNull { it.ms }
            peak?.let {
                val m = StatsFormat.local(it.startMs).get(Calendar.MONTH) + 1
                Big("${StatsFormat.monthName(m)} was your biggest month", 26)
                s.monthlyTop.firstOrNull { t -> t.month.toInt() == m }?.let { t ->
                    Line("On repeat: ${t.track.title} · ${t.track.artist}")
                }
            }
            ActivityChart(s.buckets, Grain.Month)
        }
        Slide.Clock -> {
            Kicker("Listening clock")
            val (name, blurb) = StatsFormat.persona(s.persona)
            Line("You are")
            Big(name, 36)
            Line(blurb)
            HoursChart(s.hours)
            s.hours.indices.maxByOrNull { s.hours[it] }?.let { Line("You listen most around %02d:00".format(it), dim = false) }
        }
        Slide.Habits -> {
            Kicker("Habits")
            Big("How you listened", 30)
            habitTiles(s).chunked(2).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(Space.M)) {
                    row.forEach { (v, l) ->
                        Card(
                            modifier = Modifier.weight(1f),
                            shape = MaterialTheme.shapes.large,
                            colors = CardDefaults.cardColors(
                                containerColor = scheme.surfaceContainer.copy(alpha = Alpha.ScrimMid),
                            ),
                        ) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(Space.L)
                                    .semantics(mergeDescendants = true) {},
                            ) {
                                Text(v, color = scheme.primary, style = MaterialTheme.typography.headlineMedium.tabular())
                                Text(l, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                    if (row.size == 1) Box(Modifier.weight(1f))
                }
            }
        }
        Slide.Summary -> {
            Kicker("$year in review")
            Column(Modifier.semantics(mergeDescendants = true) {}) {
                Text("Minutes listened", color = scheme.primary, style = MaterialTheme.typography.labelLarge)
                Big(StatsFormat.thousands(StatsFormat.minutes(s.totalMs)), 44)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Space.L)) {
                SummaryList("Top artists", s.topArtists.take(5).map { it.name }, Modifier.weight(1f))
                SummaryList("Top tracks", s.topTracks.take(5).map { it.title }, Modifier.weight(1f))
            }
            MetadataBadge(
                StatsFormat.persona(s.persona).first,
                scheme.secondaryContainer,
                scheme.onSecondaryContainer,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(Space.S)) {
                AppOutlinedButton("Close", onClose)
                PrimaryButton("View in stats", onViewInStats)
            }
        }
    }
}

@Composable
private fun SummaryList(title: String, names: List<String>, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(Space.Xs)) {
        Text(title, color = scheme.primary, style = MaterialTheme.typography.titleSmall)
        names.forEachIndexed { k, n ->
            Text(
                "${k + 1}. $n",
                color = scheme.onSurface,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun StoryRow(rank: Int, title: String, meta: String, trailing: String, lead: @Composable () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.M),
    ) {
        Text(
            "$rank",
            Modifier.widthIn(min = 24.dp),
            color = scheme.primary,
            style = MaterialTheme.typography.titleSmall.tabular(),
        )
        lead()
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = scheme.onSurface,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                meta,
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            trailing,
            color = scheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium.tabular(),
        )
    }
}
