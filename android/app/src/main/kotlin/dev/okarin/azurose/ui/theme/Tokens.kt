package dev.okarin.azurose.ui.theme

import androidx.compose.ui.unit.dp

/** Material 3 4 dp spacing grid shared across screens and components. */
object Space {
    val Xxs = 2.dp
    val Xs = 4.dp
    val S = 8.dp
    val M = 12.dp
    val L = 16.dp
    val Xl = 20.dp
    val Xxl = 24.dp
    val Xxxl = 32.dp

    /** Horizontal screen margin. */
    val Gutter = L
}

/** Standard Material 3 component dimensions. */
object Dimens {
    /** Minimum touch target (Material 3 / WCAG 2.5.8). */
    val Touch = 48.dp
    val Stroke = 1.dp
    val Rule = 2.dp

    val IconSm = 18.dp
    val IconMd = 24.dp
    val IconLg = 28.dp
    val IconXl = 34.dp

    val ThumbSm = 48.dp
    val ThumbMd = 56.dp
    val HeroCover = 220.dp

    /** Blur radius of the artwork backdrop behind the player and detail heroes. */
    val BackdropBlur = 48.dp
}

/** Translucent overlay alpha levels for artwork backdrops and scrims. */
object Alpha {
    const val HeroFade = 0.30f
    const val ArtGlow = 0.35f
    const val HeroScrim = 0.42f
    const val Muted = 0.55f
    const val Scrim = 0.62f
    const val BackdropTop = 0.78f
    const val ScrimMid = 0.82f
    const val ScrimDeep = 0.95f
}
