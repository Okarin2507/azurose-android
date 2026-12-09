package dev.okarin.azurose.ui.motion

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.okarin.azurose.ui.theme.Alpha
import dev.okarin.azurose.ui.theme.LocalMotionEnabled
import dev.okarin.azurose.ui.theme.Motion
import dev.okarin.azurose.ui.theme.withAlpha

/**
 * A circular playing-status dot with a soft halo that breathes while [active] (something is
 * playing). Static when paused or when motion is off, so it costs nothing idle.
 */
@Composable
fun PulseDot(color: Color, modifier: Modifier = Modifier, size: Dp = 6.dp, active: Boolean = true) {
    val animate = active && LocalMotionEnabled.current
    // Kept as a State and read only inside the draw lambda: the pulse redraws, never recomposes.
    val phaseState: State<Float>? = if (animate) {
        rememberInfiniteTransition(label = "pulse").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                tween(Motion.PulseMs, easing = FastOutSlowInEasing),
                RepeatMode.Reverse,
            ),
            label = "pulse-phase",
        )
    } else {
        null
    }
    Canvas(modifier.size(size * 2.4f)) {
        val radius = size.toPx() / 2f
        val c = Offset(this.size.width / 2f, this.size.height / 2f)
        if (phaseState != null) {
            val phase = phaseState.value
            drawCircle(
                color = color.withAlpha(0.28f * (1f - phase)),
                radius = radius * (1f + 0.7f * phase),
                center = c,
            )
        }
        drawCircle(
            color = if (active) color else color.withAlpha(Alpha.Muted),
            radius = radius,
            center = c,
        )
    }
}
