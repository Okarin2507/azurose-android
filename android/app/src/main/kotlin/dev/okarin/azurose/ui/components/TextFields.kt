package dev.okarin.azurose.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.MonoStyle

/**
 * Single-line Material 3 outlined text field. When [secure] is true, renders
 * [OutlinedSecureTextField] with an integrated visibility toggle trailing icon.
 */
@Composable
fun AppTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String = "",
    keyboardType: KeyboardType = KeyboardType.Text,
    inputTransformation: InputTransformation? = null,
    secure: Boolean = false,
) {
    val state = rememberSyncedTextState(value, onValueChange)
    val labelComposable: (@Composable () -> Unit)? = label?.let {
        { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
    val placeholderComposable: (@Composable () -> Unit)? = if (placeholder.isNotEmpty()) {
        { Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    } else {
        null
    }

    if (secure) {
        var visible by rememberSaveable { mutableStateOf(false) }
        OutlinedSecureTextField(
            state = state,
            modifier = modifier.fillMaxWidth(),
            textStyle = MaterialTheme.typography.bodyLarge,
            label = if (labelComposable != null) { { labelComposable() } } else null,
            placeholder = placeholderComposable,
            trailingIcon = {
                IconButton(onClick = { visible = !visible }) {
                    Icon(
                        imageVector = if (visible) AppIcons.VisibilityOff else AppIcons.Visibility,
                        contentDescription = if (visible) "Hide key" else "Show key",
                        modifier = Modifier.size(Dimens.IconMd),
                    )
                }
            },
            inputTransformation = inputTransformation,
            textObfuscationMode = if (visible) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            shape = MaterialTheme.shapes.small,
        )
    } else {
        OutlinedTextField(
            state = state,
            modifier = modifier.fillMaxWidth(),
            textStyle = MaterialTheme.typography.bodyLarge,
            label = if (labelComposable != null) { { labelComposable() } } else null,
            placeholder = placeholderComposable,
            inputTransformation = inputTransformation,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            lineLimits = TextFieldLineLimits.SingleLine,
            shape = MaterialTheme.shapes.small,
        )
    }
}

/** Multi-line Material 3 outlined text field (used for synced/plain lyrics and APO import). */
@Composable
fun AppMultilineTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String = "",
) {
    val state = rememberSyncedTextState(value, onValueChange)
    OutlinedTextField(
        state = state,
        modifier = modifier.fillMaxWidth(),
        textStyle = MonoStyle.copy(color = MaterialTheme.colorScheme.onSurface),
        label = label?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
        placeholder = if (placeholder.isNotEmpty()) { { Text(placeholder, style = MonoStyle) } } else null,
        lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 5, maxHeightInLines = 10),
        shape = MaterialTheme.shapes.small,
    )
}

/**
 * Tells an echo of what the text field itself reported apart from a genuine external change.
 *
 * The field reports every edit through [onEmit]; the parent echoes each one back as the `value`
 * some recomposition later. [isExternal] is asked for every incoming `value`: an echo is consumed
 * (together with the older echoes it overtook) and ignored, so an echo of an older keystroke never
 * overwrites what has been typed since. Anything else was changed from outside (e.g. a Clear
 * button) and must be written to the field, even when it equals something typed earlier.
 */
internal class EchoFilter(private val capacity: Int = 16) {
    private val emitted = ArrayDeque<String>()

    fun onEmit(text: String) {
        emitted.addLast(text)
        if (emitted.size > capacity) emitted.removeFirst()
    }

    /** `true` when [value] must be written to the field; [current] is what the field shows now. */
    fun isExternal(value: String, current: String): Boolean {
        val index = emitted.indexOf(value)
        if (index >= 0) {
            repeat(index + 1) { emitted.removeFirst() }
            return false
        }
        if (value == current) return false
        // A genuine external change supersedes whatever echoes were still pending.
        emitted.clear()
        return true
    }
}

/**
 * A [TextFieldState] that mirrors a plain `value` / `onValueChange` pair, so callers keep a simple
 * String API while the field uses the state-based Material 3 text fields.
 */
@Composable
fun rememberSyncedTextState(value: String, onValueChange: (String) -> Unit): TextFieldState {
    val state = rememberTextFieldState(value)
    val latestChange by rememberUpdatedState(onValueChange)
    val latestValue by rememberUpdatedState(value)
    val echoes = remember { EchoFilter() }
    LaunchedEffect(value) {
        if (echoes.isExternal(value, state.text.toString())) {
            state.setTextAndPlaceCursorAtEnd(value)
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() }.collect {
            if (it != latestValue) {
                echoes.onEmit(it)
                latestChange(it)
            }
        }
    }
    return state
}
