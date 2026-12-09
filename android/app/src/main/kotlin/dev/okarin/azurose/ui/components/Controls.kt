package dev.okarin.azurose.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconToggleButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonColors
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.Space

/**
 * Material 3 Expressive morphing Play / Pause toggle button:
 * transitions smoothly between a circle (paused) and a squircle (playing), with scaled icon crossfade.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PlayPauseButton(
    playing: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = Dimens.Touch,
    iconSize: Dp = size * 0.46f,
) {
    val scheme = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val description = if (playing) "Pause" else "Play"
    FilledIconToggleButton(
        checked = playing,
        onCheckedChange = { onClick() },
        // Override toggle semantics so TalkBack announces Play/Pause as a standard button rather than a checkbox.
        modifier = modifier
            .size(size)
            .clearAndSetSemantics {
                contentDescription = description
                role = Role.Button
                onClick(label = description) {
                    onClick()
                    true
                }
            },
        shapes = IconButtonDefaults.toggleableShapes(
            shape = CircleShape,
            pressedShape = RoundedCornerShape(size * 0.22f),
            checkedShape = RoundedCornerShape(size * 0.28f),
        ),
        colors = IconButtonDefaults.filledIconToggleButtonColors(
            containerColor = scheme.primary,
            contentColor = scheme.onPrimary,
            checkedContainerColor = scheme.primaryContainer,
            checkedContentColor = scheme.onPrimaryContainer,
        ),
    ) {
        AnimatedContent(
            targetState = playing,
            transitionSpec = {
                (scaleIn(initialScale = 0.72f, animationSpec = motion.fastSpatialSpec()) +
                    fadeIn(motion.fastEffectsSpec())) togetherWith
                    (scaleOut(targetScale = 0.72f, animationSpec = motion.fastSpatialSpec()) +
                        fadeOut(motion.fastEffectsSpec()))
            },
            label = "play-pause-icon",
        ) { isPlaying ->
            Icon(
                imageVector = if (isPlaying) AppIcons.Pause else AppIcons.Play,
                contentDescription = null,
                modifier = Modifier.size(iconSize),
            )
        }
    }
}

/** Primary Material 3 filled button with expressive shapes. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PrimaryButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) {
    Button(
        onClick = onClick,
        shapes = ButtonDefaults.shapes(),
        modifier = modifier.heightIn(min = Dimens.Touch),
        enabled = enabled,
    ) {
        ButtonLabelContent(label, icon)
    }
}

/** Material 3 filled tonal button with expressive shapes. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TonalButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) {
    FilledTonalButton(
        onClick = onClick,
        shapes = ButtonDefaults.shapes(),
        modifier = modifier.heightIn(min = Dimens.Touch),
        enabled = enabled,
    ) {
        ButtonLabelContent(label, icon)
    }
}

/** Material 3 outlined button with expressive shapes. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AppOutlinedButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) {
    OutlinedButton(
        onClick = onClick,
        shapes = ButtonDefaults.shapes(),
        modifier = modifier.heightIn(min = Dimens.Touch),
        enabled = enabled,
    ) {
        ButtonLabelContent(label, icon)
    }
}

/** Destructive Material 3 error-container filled button. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DangerButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    Button(
        onClick = onClick,
        shapes = ButtonDefaults.shapes(),
        modifier = modifier.heightIn(min = Dimens.Touch),
        enabled = enabled,
        colors = ButtonDefaults.buttonColors(
            containerColor = scheme.errorContainer,
            contentColor = scheme.onErrorContainer,
        ),
    ) {
        ButtonLabelContent(label, icon)
    }
}

/** Destructive Material 3 outlined button for secondary danger actions among outlined buttons. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DangerOutlinedButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    OutlinedButton(
        onClick = onClick,
        shapes = ButtonDefaults.shapes(),
        modifier = modifier.heightIn(min = Dimens.Touch),
        enabled = enabled,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.error),
        border = BorderStroke(
            Dimens.Stroke,
            if (enabled) scheme.error.copy(alpha = 0.5f) else scheme.outlineVariant,
        ),
    ) {
        ButtonLabelContent(label, icon)
    }
}

@Composable
private fun ButtonLabelContent(label: String, icon: ImageVector?) {
    if (icon != null) {
        Icon(icon, null, modifier = Modifier.size(Dimens.IconSm))
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
    }
    Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** Material 3 single-choice segmented button row for mutually exclusive options. */
@Composable
fun <T> SegmentedOptionsRow(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: SegmentedButtonColors = SegmentedButtonDefaults.colors(),
) {
    SingleChoiceSegmentedButtonRow(modifier = modifier) {
        options.forEachIndexed { index, (value, label) ->
            SegmentedButton(
                selected = value == selected,
                onClick = { onSelect(value) },
                shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                enabled = enabled,
                colors = colors,
                icon = {},
            ) {
                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Material 3 filter chip with an animated check leading icon when [selected]. */
@Composable
fun AppFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        modifier = modifier,
        enabled = enabled,
        leadingIcon = if (selected) {
            { Icon(AppIcons.Check, null, modifier = Modifier.size(FilterChipDefaults.IconSize)) }
        } else {
            null
        },
    )
}

/** Unified Material 3 tonal pill badge for audio format, bit-perfect routing, and status tags. */
@Composable
fun MetadataBadge(
    label: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.small,
        color = containerColor,
        contentColor = contentColor,
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = Space.Xs),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
        )
    }
}

/** Material 3 section header label. */
@Composable
fun SectionTitle(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    Text(
        text = text,
        modifier = modifier.semantics { heading() },
        color = color,
        style = MaterialTheme.typography.titleSmall,
    )
}

/**
 * Material 3 continuous or stepped slider backed by [SliderState], keeping the thumb responsive
 * while dragging and synchronized with external [value] updates when idle.
 */
@Composable
fun ControlSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val clamped = value.coerceIn(valueRange.start, valueRange.endInclusive)
    val state = remember(steps, valueRange) {
        SliderState(value = clamped, steps = steps, trackRange = valueRange)
    }
    SideEffect {
        if (!state.isDragging && state.value != clamped) {
            state.value = clamped
        }
    }
    Slider(
        state = state,
        onValueChange = { next ->
            state.value = next
            onValueChange(next)
        },
        modifier = modifier,
        enabled = enabled,
        onValueChangeFinished = onValueChangeFinished,
    )
}
