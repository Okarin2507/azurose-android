package dev.okarin.azurose.ui.stats

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.okarin.azurose.ui.theme.Alpha
import dev.okarin.azurose.ui.theme.LocalMotionEnabled
import dev.okarin.azurose.ui.theme.Space
import dev.okarin.azurose.ui.theme.tabular
import java.util.Calendar
import uniffi.azurose_ffi.ListenBucketDto

/**
 * A plain bar chart: one bar per value, the tallest at full height, rounded tops. Tapping a bar
 * selects it (shown in [caption] above the chart); bars grow in once using [MaterialTheme.motionScheme].
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Bars(
    values: List<Float>,
    labels: List<String>,
    description: String,
    caption: (Int?) -> String,
    modifier: Modifier = Modifier,
    height: Dp = 120.dp,
    barColor: Color = MaterialTheme.colorScheme.primary,
) {
    val scheme = MaterialTheme.colorScheme
    var selected by rememberSaveable(values.size) { mutableIntStateOf(-1) }
    val motion = LocalMotionEnabled.current
    val slowSpec = MaterialTheme.motionScheme.slowSpatialSpec<Float>()
    val grow = remember(values) { Animatable(if (motion) 0f else 1f) }
    LaunchedEffect(values, motion) {
        if (motion) grow.animateTo(1f, slowSpec) else grow.snapTo(1f)
    }
    val max = values.maxOrNull()?.takeIf { it > 0f } ?: 1f
    val dim = barColor.copy(alpha = Alpha.Muted)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.Xs)) {
        Text(
            caption(selected.takeIf { it in values.indices }),
            color = scheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall.tabular(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(height)
                .semantics { contentDescription = description }
                .pointerInput(values.size) {
                    detectTapGestures { pos ->
                        if (values.isEmpty()) return@detectTapGestures
                        val i = (pos.x / (size.width.toFloat() / values.size)).toInt().coerceIn(0, values.lastIndex)
                        selected = if (selected == i) -1 else i
                    }
                },
        ) {
            if (values.isEmpty()) return@Canvas
            val slot = size.width / values.size
            val gap = (slot * 0.22f).coerceIn(1f, 6.dp.toPx())
            val w = (slot - gap).coerceAtLeast(1f)
            val r = CornerRadius((w / 2f).coerceAtMost(4.dp.toPx()))
            val minH = 2.dp.toPx()
            values.forEachIndexed { i, v ->
                val x = i * slot + gap / 2f
                if (v <= 0f) return@forEachIndexed
                val h = (size.height * (v / max) * grow.value).coerceAtLeast(minH)
                val color = if (selected < 0 || selected == i) barColor else dim
                drawRoundRect(color, Offset(x, size.height - h), Size(w, h), r)
            }
        }
        if (labels.isNotEmpty()) {
            Row(Modifier.fillMaxWidth()) {
                labels.forEach { l ->
                    // Centred on its bar but free to spill into the (blank) neighbouring slots, so
                    // a two-digit tick under a narrow bar is not clipped.
                    Text(
                        l,
                        Modifier.weight(1f).wrapContentWidth(unbounded = true),
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

/** Labels under a chart: at most [count] evenly spaced ticks, the rest blank. */
private fun sparse(n: Int, count: Int, label: (Int) -> String): List<String> {
    if (n <= 0) return emptyList()
    if (n <= count) return List(n, label)
    val step = (n + count - 1) / count
    return List(n) { i -> if (i % step == 0) label(i) else "" }
}

internal fun bucketLabel(startMs: Long, grain: Grain): String {
    val c = StatsFormat.local(startMs)
    return when (grain) {
        Grain.Day -> "${c.get(Calendar.DAY_OF_MONTH)}"
        Grain.Month -> StatsFormat.monthAbbr(c.get(Calendar.MONTH) + 1)
        Grain.Year -> "${c.get(Calendar.YEAR)}"
    }
}

private fun bucketTitle(startMs: Long, grain: Grain): String {
    val c = StatsFormat.local(startMs)
    return when (grain) {
        Grain.Day -> StatsFormat.date(startMs)
        Grain.Month -> "${StatsFormat.monthName(c.get(Calendar.MONTH) + 1)} ${c.get(Calendar.YEAR)}"
        Grain.Year -> "${c.get(Calendar.YEAR)}"
    }
}

/** Listening time per day / month / year of the period. */
@Composable
internal fun ActivityChart(buckets: List<ListenBucketDto>, grain: Grain, modifier: Modifier = Modifier) {
    val values = remember(buckets) { buckets.map { it.ms.toFloat() } }
    val labels = remember(buckets, grain) {
        sparse(buckets.size, if (grain == Grain.Day) 7 else 6) { bucketLabel(buckets[it].startMs, grain) }
    }
    val peak = buckets.maxByOrNull { it.ms }
    Bars(
        values = values,
        labels = labels,
        description = "Listening time per ${grain.unit}" +
            (peak?.let { ", most on ${bucketTitle(it.startMs, grain)}: ${StatsFormat.duration(it.ms)}" } ?: ""),
        caption = { i ->
            if (i == null) {
                "Per ${grain.unit} · tap a bar"
            } else {
                val b = buckets[i]
                "${bucketTitle(b.startMs, grain)} · ${StatsFormat.duration(b.ms)} · ${StatsFormat.plays(b.plays)}"
            }
        },
        modifier = modifier,
    )
}

/** Listening time by hour of the day (local time). */
@Composable
internal fun HoursChart(hours: List<ULong>, modifier: Modifier = Modifier) {
    val values = remember(hours) { hours.map { it.toFloat() } }
    val peak = hours.indices.maxByOrNull { hours[it] }
    Bars(
        values = values,
        labels = sparse(hours.size, 8) { "$it" },
        description = "Listening by hour of the day" + (peak?.let { ", most around $it:00" } ?: ""),
        caption = { i ->
            if (i == null) "By hour of the day" else "%02d:00–%02d:59 · %s".format(i, i, StatsFormat.duration(hours[i]))
        },
        modifier = modifier,
        height = 88.dp,
    )
}

/** Listening time by weekday, Monday first. */
@Composable
internal fun WeekdayChart(weekdays: List<ULong>, modifier: Modifier = Modifier) {
    val values = remember(weekdays) { weekdays.map { it.toFloat() } }
    val peak = weekdays.indices.maxByOrNull { weekdays[it] }
    Bars(
        values = values,
        labels = List(weekdays.size) { StatsFormat.WEEKDAYS.getOrElse(it) { "" } },
        description = "Listening by weekday" + (peak?.let { ", most on ${StatsFormat.WEEKDAYS[it]}" } ?: ""),
        caption = { i ->
            if (i == null) "By weekday" else "${StatsFormat.WEEKDAYS[i]} · ${StatsFormat.duration(weekdays[i])}"
        },
        modifier = modifier,
        height = 88.dp,
    )
}
