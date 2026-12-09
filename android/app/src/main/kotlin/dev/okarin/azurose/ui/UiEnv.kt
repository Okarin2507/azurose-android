package dev.okarin.azurose.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import dev.okarin.azurose.CollectionsViewModel
import dev.okarin.azurose.LibraryViewModel
import dev.okarin.azurose.StatsViewModel
import dev.okarin.azurose.media.PlaybackClient
import dev.okarin.azurose.ui.nav.NavState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.azurose_ffi.AzuroseEngine

/**
 * Everything a screen needs, passed as one composition local so screens keep a plain signature.
 * Engine calls block: run them with [io], never directly in composition.
 */
@Stable
class UiEnv(
    val engine: AzuroseEngine,
    /** The play queue (paged queue listing, etc.). Blocking calls: use [io]. */
    val player: uniffi.azurose_ffi.PlayerEngine,
    val library: LibraryViewModel,
    val collections: CollectionsViewModel,
    /** Listening history, the Stats tab and the recaps. */
    val stats: StatsViewModel,
    val nav: NavState,
    /** Asks for the audio permission if missing, then scans. */
    val scan: () -> Unit,
    /** Opens the system folder picker (SAF); the result is saved and scanned. */
    val addFolder: () -> Unit,
) {
    val playback: PlaybackClient get() = library.playback
}

val LocalEnv = staticCompositionLocalOf<UiEnv> { error("UiEnv is not provided") }

/** Runs a blocking engine call off the main thread. */
suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }
