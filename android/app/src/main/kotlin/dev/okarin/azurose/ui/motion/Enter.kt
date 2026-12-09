package dev.okarin.azurose.ui.motion

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import dev.okarin.azurose.ui.theme.LocalMotionEnabled
import dev.okarin.azurose.ui.theme.Motion
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Plays a short page-entrance cascade (fade in while rising a few dp) once per item when a screen
 * opens using the active Material 3 [MotionScheme] spec. Items that compose later while scrolling
 * appear immediately without replaying.
 */
@Stable
class EnterScope internal constructor(private val windowMs: Long) {
    private val seen = HashSet<Any>()
    private var firstAt = -1L
    private var lastAt = 0L
    private var burst = 0

    internal fun claim(key: Any): Int {
        if (!seen.add(key)) return -1
        val now = SystemClock.uptimeMillis()
        if (firstAt < 0) firstAt = now
        if (now - firstAt > windowMs) return -1
        // A gap longer than AbsenceMs starts a new burst (e.g. results arriving after a load).
        if (now - lastAt > Motion.AbsenceMs) burst = 0
        lastAt = now
        return burst++
    }
}

/** One cascade per screen; a new [key] (e.g. a new search query) starts a fresh cascade. */
@Composable
fun rememberEnterScope(key: Any? = null, windowMs: Long = Motion.EnterWindowMs): EnterScope =
    remember(key) { EnterScope(windowMs) }

/**
 * Cascade entrance for an item identified by [key] inside [scope], animated with
 * `MaterialTheme.motionScheme.defaultSpatialSpec()`.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun Modifier.enterOnce(
    scope: EnterScope,
    key: Any,
    rise: Dp = Motion.PageEnterRise,
): Modifier {
    if (!LocalMotionEnabled.current) return this
    val slot = remember(scope, key) { scope.claim(key) }
    if (slot < 0) return this
    val risePx = with(LocalDensity.current) { rise.toPx() }
    val delayMs = minOf(slot, Motion.StaggerCap) * Motion.StaggerMs
    val spec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    return this then EnterElement(key, risePx, delayMs, spec)
}

private data class EnterElement(
    val key: Any,
    val risePx: Float,
    val delayMs: Int,
    val spec: FiniteAnimationSpec<Float>,
) : ModifierNodeElement<EnterNode>() {
    override fun create() = EnterNode(key, risePx, delayMs, spec)

    override fun update(node: EnterNode) {
        node.update(key, risePx, delayMs, spec)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "enterOnce"
        properties["key"] = key
        properties["delayMs"] = delayMs
    }
}

private class EnterNode(
    private var key: Any,
    private var risePx: Float,
    private var delayMs: Int,
    private var spec: FiniteAnimationSpec<Float>,
) : Modifier.Node(), LayoutModifierNode {
    private val progress = Animatable(0f)
    private var played = false

    override fun onAttach() = play()

    fun update(key: Any, risePx: Float, delayMs: Int, spec: FiniteAnimationSpec<Float>) {
        this.risePx = risePx
        this.delayMs = delayMs
        this.spec = spec
        if (this.key != key) {
            // A node reused for another (newly claimed) item plays that item's entrance.
            this.key = key
            played = false
            if (isAttached) play()
        }
    }

    private fun play() {
        val replay = played
        played = true
        coroutineScope.launch {
            if (replay) {
                progress.snapTo(1f)
            } else {
                progress.snapTo(0f)
                if (delayMs > 0) delay(delayMs.toLong())
                progress.animateTo(1f, spec)
            }
        }
    }

    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            placeable.placeWithLayer(0, 0) {
                val p = progress.value
                alpha = p.coerceIn(0f, 1f)
                translationY = (1f - p) * risePx
            }
        }
    }
}
