package dev.okarin.azurose.ui.theme

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.pow
import uniffi.azurose_ffi.MaterialSchemeInfo

val Sans = FontFamily.SansSerif
val Mono = FontFamily.Monospace

/** Default cover seed accent and glow when there is no colorful cover art. */
val DefaultAccent = Color(0xFFFF6B35)
val DefaultGlow = Color(0xFFD95626)

private val DarkInk = Color(0xFF1A110F)
private val LightInk = Color(0xFFF1DFDA)

/** `0xRRGGBB` from the Rust palette to an opaque [Color]. */
fun colorOfRgb(rgb: Long): Color = Color(0xFF000000 or (rgb and 0xFFFFFF))

fun Color.withAlpha(alpha: Float): Color = copy(alpha = alpha)

/** Maps all Material 3 color roles produced by Rust's `material_scheme_of` into a Material 3 [ColorScheme]. */
fun MaterialSchemeInfo.toColorScheme(): ColorScheme {
    fun c(rgb: UInt) = colorOfRgb(rgb.toLong())
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val surf = c(surface)
    val onSurf = c(onSurface)
    return base.copy(
        primary = c(primary),
        onPrimary = c(onPrimary),
        primaryContainer = c(primaryContainer),
        onPrimaryContainer = c(onPrimaryContainer),
        inversePrimary = c(inversePrimary),
        secondary = c(secondary),
        onSecondary = c(onSecondary),
        secondaryContainer = c(secondaryContainer),
        onSecondaryContainer = c(onSecondaryContainer),
        tertiary = c(tertiary),
        onTertiary = c(onTertiary),
        tertiaryContainer = c(tertiaryContainer),
        onTertiaryContainer = c(onTertiaryContainer),
        background = surf,
        onBackground = onSurf,
        surface = surf,
        onSurface = onSurf,
        surfaceVariant = c(surfaceContainerHighest),
        onSurfaceVariant = c(onSurfaceVariant),
        surfaceTint = c(primary),
        inverseSurface = c(inverseSurface),
        inverseOnSurface = c(inverseOnSurface),
        error = c(error),
        onError = c(onError),
        errorContainer = c(errorContainer),
        onErrorContainer = c(onErrorContainer),
        outline = c(outline),
        outlineVariant = c(outlineVariant),
        scrim = Color.Black,
        surfaceBright = c(surfaceBright),
        surfaceDim = c(surfaceDim),
        surfaceContainer = c(surfaceContainer),
        surfaceContainerHigh = c(surfaceContainerHigh),
        surfaceContainerHighest = c(surfaceContainerHighest),
        surfaceContainerLow = c(surfaceContainerLow),
        surfaceContainerLowest = c(surfaceContainerLowest),
    )
}

/** Fallback dark Material 3 scheme matching the default `[0xFF, 0x6B, 0x35]` Tonal Spot seed. */
val DefaultDarkColorScheme: ColorScheme = darkColorScheme(
    primary = Color(0xFFFFB59D),
    onPrimary = Color(0xFF55200C),
    primaryContainer = Color(0xFF723520),
    onPrimaryContainer = Color(0xFFFFDBD0),
    inversePrimary = Color(0xFF8F4C35),
    secondary = Color(0xFFE7BDB0),
    onSecondary = Color(0xFF442A21),
    secondaryContainer = Color(0xFF5D4036),
    onSecondaryContainer = Color(0xFFFFDBD0),
    tertiary = Color(0xFFD6C68D),
    onTertiary = Color(0xFF393005),
    tertiaryContainer = Color(0xFF51461A),
    onTertiaryContainer = Color(0xFFF3E2A7),
    background = Color(0xFF1A110F),
    onBackground = Color(0xFFF1DFDA),
    surface = Color(0xFF1A110F),
    onSurface = Color(0xFFF1DFDA),
    surfaceVariant = Color(0xFF3D322F),
    onSurfaceVariant = Color(0xFFD8C2BB),
    surfaceTint = Color(0xFFFFB59D),
    inverseSurface = Color(0xFFF1DFDA),
    inverseOnSurface = Color(0xFF392E2B),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    outline = Color(0xFFA08D87),
    outlineVariant = Color(0xFF53433F),
    scrim = Color.Black,
    surfaceBright = Color(0xFF423734),
    surfaceDim = Color(0xFF1A110F),
    surfaceContainerLowest = Color(0xFF140C0A),
    surfaceContainerLow = Color(0xFF231917),
    surfaceContainer = Color(0xFF271D1B),
    surfaceContainerHigh = Color(0xFF322825),
    surfaceContainerHighest = Color(0xFF3D322F),
)

/** Fallback light Material 3 scheme matching the default `[0xFF, 0x6B, 0x35]` Tonal Spot seed. */
val DefaultLightColorScheme: ColorScheme = lightColorScheme(
    primary = Color(0xFF8F4C35),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDBD0),
    onPrimaryContainer = Color(0xFF723520),
    inversePrimary = Color(0xFFFFB59D),
    secondary = Color(0xFF77574D),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFDBD0),
    onSecondaryContainer = Color(0xFF5D4036),
    tertiary = Color(0xFF6A5E2F),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFF3E2A7),
    onTertiaryContainer = Color(0xFF51461A),
    background = Color(0xFFFFF8F6),
    onBackground = Color(0xFF231917),
    surface = Color(0xFFFFF8F6),
    onSurface = Color(0xFF231917),
    surfaceVariant = Color(0xFFF1DFDA),
    onSurfaceVariant = Color(0xFF53433F),
    surfaceTint = Color(0xFF8F4C35),
    inverseSurface = Color(0xFF392E2B),
    inverseOnSurface = Color(0xFFFFEDE8),
    error = Color(0xFFBA1A1A),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF93000A),
    outline = Color(0xFF85736E),
    outlineVariant = Color(0xFFD8C2BB),
    scrim = Color.Black,
    surfaceBright = Color(0xFFFFF8F6),
    surfaceDim = Color(0xFFE8D6D1),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFFFF1EC),
    surfaceContainer = Color(0xFFFCEAE5),
    surfaceContainerHigh = Color(0xFFF7E4DF),
    surfaceContainerHighest = Color(0xFFF1DFDA),
)

/** Interpolates all Material 3 color roles smoothly between [a] and [b]; surface polarity follows [b]. */
fun lerpColorScheme(a: ColorScheme, b: ColorScheme, t: Float): ColorScheme {
    if (t >= 1f) return b
    if (t <= 0f) return a
    fun l(x: Color, y: Color) = lerp(x, y, t)
    return b.copy(
        primary = l(a.primary, b.primary),
        onPrimary = l(a.onPrimary, b.onPrimary),
        primaryContainer = l(a.primaryContainer, b.primaryContainer),
        onPrimaryContainer = l(a.onPrimaryContainer, b.onPrimaryContainer),
        inversePrimary = l(a.inversePrimary, b.inversePrimary),
        secondary = l(a.secondary, b.secondary),
        onSecondary = l(a.onSecondary, b.onSecondary),
        secondaryContainer = l(a.secondaryContainer, b.secondaryContainer),
        onSecondaryContainer = l(a.onSecondaryContainer, b.onSecondaryContainer),
        tertiary = l(a.tertiary, b.tertiary),
        onTertiary = l(a.onTertiary, b.onTertiary),
        tertiaryContainer = l(a.tertiaryContainer, b.tertiaryContainer),
        onTertiaryContainer = l(a.onTertiaryContainer, b.onTertiaryContainer),
        background = l(a.background, b.background),
        onBackground = l(a.onBackground, b.onBackground),
        surface = l(a.surface, b.surface),
        onSurface = l(a.onSurface, b.onSurface),
        surfaceVariant = l(a.surfaceVariant, b.surfaceVariant),
        onSurfaceVariant = l(a.onSurfaceVariant, b.onSurfaceVariant),
        surfaceTint = l(a.surfaceTint, b.surfaceTint),
        inverseSurface = l(a.inverseSurface, b.inverseSurface),
        inverseOnSurface = l(a.inverseOnSurface, b.inverseOnSurface),
        error = l(a.error, b.error),
        onError = l(a.onError, b.onError),
        errorContainer = l(a.errorContainer, b.errorContainer),
        onErrorContainer = l(a.onErrorContainer, b.onErrorContainer),
        outline = l(a.outline, b.outline),
        outlineVariant = l(a.outlineVariant, b.outlineVariant),
        scrim = l(a.scrim, b.scrim),
        surfaceBright = l(a.surfaceBright, b.surfaceBright),
        surfaceDim = l(a.surfaceDim, b.surfaceDim),
        surfaceContainer = l(a.surfaceContainer, b.surfaceContainer),
        surfaceContainerHigh = l(a.surfaceContainerHigh, b.surfaceContainerHigh),
        surfaceContainerHighest = l(a.surfaceContainerHighest, b.surfaceContainerHighest),
        surfaceContainerLow = l(a.surfaceContainerLow, b.surfaceContainerLow),
        surfaceContainerLowest = l(a.surfaceContainerLowest, b.surfaceContainerLowest),
    )
}

/**
 * The resolved Material 3 color schemes for the app chrome ([chrome]) and content rendered over
 * artwork ([media], which remains dark even when chrome is in Light mode).
 */
@Immutable
data class ResolvedColorSchemes(
    val chrome: ColorScheme,
    val media: ColorScheme,
    val isDark: Boolean,
) {
    companion object {
        val Default = ResolvedColorSchemes(DefaultDarkColorScheme, DefaultDarkColorScheme, isDark = true)

        fun lerp(a: ResolvedColorSchemes, b: ResolvedColorSchemes, t: Float): ResolvedColorSchemes =
            ResolvedColorSchemes(
                chrome = lerpColorScheme(a.chrome, b.chrome, t),
                media = lerpColorScheme(a.media, b.media, t),
                isDark = b.isDark,
            )
    }
}

val LocalMediaColorScheme = compositionLocalOf { DefaultDarkColorScheme }
val LocalGlow = compositionLocalOf { DefaultGlow }

private fun sansStyle(
    size: Int,
    lineHeight: Int,
    weight: FontWeight = FontWeight.Normal,
    tracking: Double = 0.0,
) = TextStyle(
    fontFamily = Sans,
    fontSize = size.sp,
    lineHeight = lineHeight.sp,
    fontWeight = weight,
    letterSpacing = tracking.sp,
)

/** Standard Material 3 type scale. */
val AzuroseTypography = Typography(
    displayLarge = sansStyle(57, 64, FontWeight.Normal, -0.25),
    displayMedium = sansStyle(45, 52, FontWeight.Normal, 0.0),
    displaySmall = sansStyle(36, 44, FontWeight.Normal, 0.0),
    headlineLarge = sansStyle(32, 40, FontWeight.Normal, 0.0),
    headlineMedium = sansStyle(28, 36, FontWeight.Normal, 0.0),
    headlineSmall = sansStyle(24, 32, FontWeight.Normal, 0.0),
    titleLarge = sansStyle(22, 28, FontWeight.Medium, 0.0),
    titleMedium = sansStyle(16, 24, FontWeight.Medium, 0.15),
    titleSmall = sansStyle(14, 20, FontWeight.Medium, 0.1),
    bodyLarge = sansStyle(16, 24, FontWeight.Normal, 0.5),
    bodyMedium = sansStyle(14, 20, FontWeight.Normal, 0.25),
    bodySmall = sansStyle(12, 16, FontWeight.Normal, 0.4),
    labelLarge = sansStyle(14, 20, FontWeight.Medium, 0.1),
    labelMedium = sansStyle(12, 16, FontWeight.Medium, 0.5),
    labelSmall = sansStyle(11, 16, FontWeight.Medium, 0.5),
)

/** Monospace style for lyrics and APO preset text editing. */
val MonoStyle = TextStyle(
    fontFamily = Mono,
    fontSize = 13.sp,
    lineHeight = 20.sp,
    fontWeight = FontWeight.Normal,
)

/** Enables tabular numerals so timers, counters, and metrics align without horizontal jitter. */
fun TextStyle.tabular(): TextStyle = copy(fontFeatureSettings = "tnum")

/** Standard Material 3 corner scale. */
val AzuroseShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

/**
 * Provides the Material 3 Expressive theme for the app chrome, plus [LocalMediaColorScheme] for
 * [OverArtwork] and [LocalGlow] for ambient player backdrops.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AzuroseTheme(
    schemes: ResolvedColorSchemes = ResolvedColorSchemes.Default,
    glow: Color = DefaultGlow,
    motionEnabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    MaterialExpressiveTheme(
        colorScheme = schemes.chrome,
        motionScheme = if (motionEnabled) MotionScheme.expressive() else SnapMotionScheme,
        shapes = AzuroseShapes,
        typography = AzuroseTypography,
    ) {
        val animatedGlowColor by animateColorAsState(
            targetValue = glow,
            animationSpec = MaterialTheme.motionScheme.slowEffectsSpec(),
            label = "glow",
        )
        CompositionLocalProvider(
            LocalMediaColorScheme provides schemes.media,
            LocalGlow provides animatedGlowColor,
            LocalContentColor provides schemes.chrome.onSurface,
            content = content,
        )
    }
}

/**
 * Content drawn over cover art (the full-screen player): uses the dark media [ColorScheme] while
 * inheriting the active [MotionScheme], [Shapes], and [Typography].
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun OverArtwork(content: @Composable () -> Unit) {
    val media = LocalMediaColorScheme.current
    MaterialExpressiveTheme(
        colorScheme = media,
        motionScheme = MaterialTheme.motionScheme,
        shapes = MaterialTheme.shapes,
        typography = MaterialTheme.typography,
    ) {
        CompositionLocalProvider(
            LocalContentColor provides media.onSurface,
            content = content,
        )
    }
}

/** WCAG relative luminance of an sRGB color. */
fun relativeLuminance(c: Color): Float {
    fun lin(v: Float) = if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
    return 0.2126f * lin(c.red) + 0.7152f * lin(c.green) + 0.0722f * lin(c.blue)
}

/** WCAG contrast ratio of two colors. */
fun contrastRatio(a: Color, b: Color): Float {
    val la = relativeLuminance(a)
    val lb = relativeLuminance(b)
    return (maxOf(la, lb) + 0.05f) / (minOf(la, lb) + 0.05f)
}

/** The ink color (dark or light) that reads better on [bg]. */
fun readableTextOn(bg: Color): Color =
    if (contrastRatio(bg, DarkInk) >= contrastRatio(bg, LightInk)) DarkInk else LightInk

/**
 * Keeps [accent] when it meets [minContrast] on [bg]; otherwise nudges it toward the ink color
 * that reads on [bg].
 */
fun readableAccentOn(bg: Color, accent: Color, minContrast: Float = 4.5f): Color {
    if (contrastRatio(bg, accent) >= minContrast) return accent
    val toward = readableTextOn(bg)
    for (step in 1..10) {
        val candidate = lerp(accent, toward, step / 10f)
        if (contrastRatio(bg, candidate) >= minContrast) return candidate
    }
    return toward
}

/** [readableAccentOn] memoized per `(bg, accent)`. */
@Composable
fun rememberReadableAccentOn(
    bg: Color = MaterialTheme.colorScheme.surface,
    accent: Color = MaterialTheme.colorScheme.primary,
): Color = remember(bg, accent) { readableAccentOn(bg, accent) }
