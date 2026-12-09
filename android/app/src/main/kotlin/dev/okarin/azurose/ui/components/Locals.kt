package dev.okarin.azurose.ui.components

import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf

/** Id of the playing track, provided once by the app shell so list rows do not each collect it. */
val LocalNowPlayingId = compositionLocalOf<String?> { null }

/**
 * Favorite track ids, provided once by the app shell as a [State] so a membership change recomposes
 * only the rows that derive their heart from it, never every list that reads the set.
 */
val LocalLikedIds = compositionLocalOf<State<Set<String>>> { mutableStateOf(emptySet()) }

/** Whether audio is playing right now (not just loaded), for pulsing "now playing" marks. */
val LocalIsPlaying = compositionLocalOf { false }
