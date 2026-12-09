package dev.okarin.azurose.ui.stats

import java.util.Calendar
import uniffi.azurose_ffi.PersonaDto
import uniffi.azurose_ffi.RecapPeriodDto

/** Text formatting shared by the Stats screen and the recaps (ported from the desktop build). */
internal object StatsFormat {
    private val MONTHS = arrayOf(
        "January", "February", "March", "April", "May", "June",
        "July", "August", "September", "October", "November", "December",
    )
    val WEEKDAYS = arrayOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

    fun monthName(month: Int): String = MONTHS[(month - 1).coerceIn(0, 11)]

    fun monthAbbr(month: Int): String = monthName(month).take(3)

    /** `1234567` -> `1,234,567`. */
    fun thousands(n: Long): String = "%,d".format(java.util.Locale.US, n)

    fun thousands(n: ULong): String = thousands(n.toLong())

    fun thousands(n: UInt): String = thousands(n.toLong())

    fun minutes(ms: ULong): Long = (ms / 60_000u).toLong()

    /** Listening time: minutes, or hours from 600 minutes up. */
    fun duration(ms: ULong): String {
        val min = minutes(ms)
        return if (min >= 600) "${thousands(min / 60)} h" else "${thousands(min)} min"
    }

    fun plays(n: UInt): String = "${thousands(n)} ${if (n == 1u) "play" else "plays"}"

    fun playsLine(plays: UInt, ms: ULong): String = "${plays(plays)} · ${duration(ms)}"

    /** `+12% vs before` / `-3% vs before`; `null` without a previous period to compare with. */
    fun delta(total: ULong, prev: ULong?): Pair<Boolean, String>? {
        val p = prev ?: return null
        if (p == 0uL) return null
        val pct = ((total.toDouble() - p.toDouble()) / p.toDouble() * 100.0).let { Math.round(it) }
        return (pct >= 0) to (if (pct >= 0) "+$pct%" else "$pct%")
    }

    fun local(ms: Long): Calendar = Calendar.getInstance().apply { timeInMillis = ms }

    fun date(ms: Long, withYear: Boolean = true): String {
        val c = local(ms)
        val base = "${c.get(Calendar.DAY_OF_MONTH)} ${monthAbbr(c.get(Calendar.MONTH) + 1)}"
        return if (withYear) "$base ${c.get(Calendar.YEAR)}" else base
    }

    /** `2 h ago` for recent listens, the date for older ones. */
    fun ago(ts: Long, now: Long = System.currentTimeMillis()): String {
        val secs = ((now - ts).coerceAtLeast(0)) / 1000
        return when {
            secs < 60 -> "just now"
            secs < 3600 -> "${secs / 60} min ago"
            secs < 86_400 -> "${secs / 3600} h ago"
            secs < 604_800 -> "${secs / 86_400} d ago"
            else -> date(ts)
        }
    }

    fun persona(p: PersonaDto): Pair<String, String> = when (p) {
        PersonaDto.NIGHT_OWL -> "Night owl" to "Most of your listening happens after dark."
        PersonaDto.EARLY_BIRD -> "Early bird" to "You start the day with music."
        PersonaDto.LOYALIST -> "Loyalist" to "One artist dominates your rotation."
        PersonaDto.EXPLORER -> "Explorer" to "You keep finding new artists."
        PersonaDto.MARATHONER -> "Marathoner" to "Long sessions and long streaks."
        PersonaDto.ECLECTIC -> "Eclectic" to "A little of everything."
    }

    fun periodLabel(p: RecapPeriodDto): String = when (p) {
        is RecapPeriodDto.Month -> "${monthName(p.month.toInt())} ${p.year}"
        is RecapPeriodDto.Year -> p.year.toString()
        RecapPeriodDto.Last4Weeks -> "Last 4 weeks"
        RecapPeriodDto.Last6Months -> "Last 6 months"
        RecapPeriodDto.Lifetime -> "Lifetime"
    }

    /** Name of the period before [p], for "vs March". */
    fun previousLabel(p: RecapPeriodDto): String = when (p) {
        is RecapPeriodDto.Month -> monthName(if (p.month == 1u) 12 else p.month.toInt() - 1)
        is RecapPeriodDto.Year -> (p.year - 1).toString()
        else -> "before"
    }

    fun recapTitle(p: RecapPeriodDto): String = when (p) {
        is RecapPeriodDto.Year -> "Your ${p.year} in music"
        else -> "${periodLabel(p)} recap"
    }
}

/** Bucket granularity of an activity chart, fixed by the period (never guessed from the data). */
internal enum class Grain(val unit: String) {
    Day("day"),
    Month("month"),
    Year("year"),
    ;

    companion object {
        fun of(p: RecapPeriodDto): Grain = when (p) {
            is RecapPeriodDto.Year, RecapPeriodDto.Last6Months -> Month
            RecapPeriodDto.Lifetime -> Year
            else -> Day
        }
    }
}
