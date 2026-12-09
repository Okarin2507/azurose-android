package dev.okarin.azurose.ui.theme

import android.content.ContentResolver
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** Shared timing/distance constants complementing [MaterialTheme.motionScheme]. */
object Motion {
    /** Cross-fade of the whole Material 3 color scheme (light / dark switch or new cover). */
    const val ThemeFadeMs = 400

    /** Vertical rise distance of page entrance cascades. */
    val PageEnterRise = 12.dp

    /** Window after a scope opens in which an item's first sight still plays its entrance. */
    const val EnterWindowMs = 700L

    /** Grid / list item cascade: per-item delay and the index after which items arrive together. */
    const val StaggerMs = 28
    const val StaggerCap = 10

    /** A gap longer than this starts a fresh entrance burst (e.g. async results arriving). */
    const val AbsenceMs = 100

    /** Playing-dot pulse period. */
    const val PulseMs = 1100
}

/** A [MotionScheme] whose every spec snaps immediately; active when [LocalMotionEnabled] is false. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
object SnapMotionScheme : MotionScheme {
    override fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> fastSpatialSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> slowSpatialSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> defaultEffectsSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> fastEffectsSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> slowEffectsSpec(): FiniteAnimationSpec<T> = snap()
}

/**
 * Whether decorative and expressive motion runs. Off in Battery Saver and when the system animator
 * duration scale is 0 ("Remove animations"). Transitions then snap immediately to their end state.
 */
val LocalMotionEnabled = compositionLocalOf { true }

/**
 * Whether the system "animator duration scale" is above 0. Observed live, so toggling "Remove
 * animations" applies without restarting the activity.
 */
@Composable
fun rememberSystemAnimationsOn(): Boolean {
    val resolver = LocalContext.current.contentResolver
    var on by remember(resolver) { mutableStateOf(readAnimationsOn(resolver)) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                on = readAnimationsOn(resolver)
            }
        }
        resolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE),
            false,
            observer,
        )
        on = readAnimationsOn(resolver)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return on
}

private fun readAnimationsOn(resolver: ContentResolver): Boolean =
    Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
