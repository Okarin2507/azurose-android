package dev.okarin.azurose.ui.theme

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import uniffi.azurose_ffi.materialSchemeOf

/** `ColorScheme` setting values (`native-settings.json`). */
object ColorSchemes {
    const val SYSTEM = "system"
    const val DARK = "dark"
    const val LIGHT = "light"
}

/** Cover colors used as the Material 3 Tonal Spot seed and ambient player backdrop glow. */
data class CoverColors(
    val accent: Color = DefaultAccent,
    val glow: Color = DefaultGlow,
    /** False for grayscale artwork: falls back to the default accent seed. */
    val vivid: Boolean = true,
)

/** Resolves the chrome and over-artwork Material 3 [ColorScheme] pair for the active color scheme and cover. */
fun resolveTheme(colorScheme: String?, systemDark: Boolean, cover: CoverColors): ResolvedColorSchemes {
    val dark = when (colorScheme) {
        ColorSchemes.DARK -> true
        ColorSchemes.LIGHT -> false
        else -> systemDark
    }
    val seed = (cover.accent.toArgb() and 0xFFFFFF).toUInt()
    val chrome = materialSchemeOf(seed, cover.vivid, dark).toColorScheme()
    // Content over artwork keeps light-on-dark colors and takes its accents from the dark scheme.
    val media = if (dark) chrome else materialSchemeOf(seed, cover.vivid, true).toColorScheme()
    return ResolvedColorSchemes(chrome = chrome, media = media, isDark = dark)
}

/**
 * [target], with a smooth cross-fade from the previous scheme whenever it changes (light / dark
 * switch or a new playing cover). Jumps straight to [target] when motion is off.
 */
@Composable
fun animatedTheme(target: ResolvedColorSchemes, motion: Boolean): ResolvedColorSchemes {
    var from by remember { mutableStateOf(target) }
    var to by remember { mutableStateOf(target) }
    val progress = remember { Animatable(1f) }
    LaunchedEffect(target) {
        if (target == to) return@LaunchedEffect
        // Start from what is on screen now, so a change mid-fade doesn't jump.
        from = ResolvedColorSchemes.lerp(from, to, progress.value)
        to = target
        progress.snapTo(0f)
        progress.animateTo(1f, if (motion) tween(Motion.ThemeFadeMs) else snap())
    }
    val t = progress.value
    return if (t >= 1f) to else ResolvedColorSchemes.lerp(from, to, t)
}
