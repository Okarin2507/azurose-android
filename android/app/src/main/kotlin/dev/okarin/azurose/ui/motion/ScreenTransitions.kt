package dev.okarin.azurose.ui.motion

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MotionScheme

/** Where a screen change goes, deciding the direction of its Material 3 transition. */
enum class ScreenMove { Push, Pop, Switch }

/**
 * Screen transition driven by the active Material 3 [MotionScheme]:
 * - [ScreenMove.Push]: horizontal slide in from the right + fade.
 * - [ScreenMove.Pop]: mirrored horizontal slide out to the right + fade.
 * - [ScreenMove.Switch]: subtle vertical rise + cross-fade between top-level tabs.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
fun <S> AnimatedContentTransitionScope<S>.screenTransform(
    move: ScreenMove,
    motionScheme: MotionScheme,
    enabled: Boolean,
): ContentTransform {
    if (!enabled) return (EnterTransition.None togetherWith ExitTransition.None).using(SizeTransform(clip = false))
    val spatial = motionScheme.defaultSpatialSpec<androidx.compose.ui.unit.IntOffset>()
    val fadeInSpec = motionScheme.defaultEffectsSpec<Float>()
    val fadeOutSpec = motionScheme.fastEffectsSpec<Float>()
    val transform = when (move) {
        ScreenMove.Push ->
            (slideInHorizontally(spatial) { it / 5 } + fadeIn(fadeInSpec)) togetherWith
                (slideOutHorizontally(spatial) { -it / 12 } + fadeOut(fadeOutSpec))
        ScreenMove.Pop ->
            (slideInHorizontally(spatial) { -it / 12 } + fadeIn(fadeInSpec)) togetherWith
                (slideOutHorizontally(spatial) { it / 5 } + fadeOut(fadeOutSpec))
        ScreenMove.Switch ->
            (fadeIn(fadeInSpec) + slideInVertically(spatial) { it / 40 }) togetherWith
                fadeOut(fadeOutSpec)
    }
    return transform.using(SizeTransform(clip = false))
}

/** Material 3 vertical sheet expansion for opening the full-screen player. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
fun playerEnterTransition(motionScheme: MotionScheme, enabled: Boolean): EnterTransition {
    if (!enabled) return EnterTransition.None
    return slideInVertically(motionScheme.defaultSpatialSpec()) { it / 2 } +
        fadeIn(motionScheme.defaultEffectsSpec())
}

/** Material 3 vertical sheet collapse for dismissing the full-screen player. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
fun playerExitTransition(motionScheme: MotionScheme, enabled: Boolean): ExitTransition {
    if (!enabled) return ExitTransition.None
    return slideOutVertically(motionScheme.fastSpatialSpec()) { it } +
        fadeOut(motionScheme.fastEffectsSpec())
}

/** Directional slide + fade for the yearly Recap story slides. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
fun recapSlideTransform(
    forward: Boolean,
    motionScheme: MotionScheme,
    enabled: Boolean,
): ContentTransform {
    if (!enabled) return EnterTransition.None togetherWith ExitTransition.None
    val dir = if (forward) 1 else -1
    val spatial = motionScheme.defaultSpatialSpec<androidx.compose.ui.unit.IntOffset>()
    val fadeInSpec = motionScheme.defaultEffectsSpec<Float>()
    val fadeOutSpec = motionScheme.fastEffectsSpec<Float>()
    return (slideInHorizontally(spatial) { it / 6 * dir } + fadeIn(fadeInSpec)) togetherWith
        (slideOutHorizontally(spatial) { -it / 6 * dir } + fadeOut(fadeOutSpec))
}
