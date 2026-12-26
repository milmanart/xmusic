package win.milmanart.xmusic.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key

/** Keys that the app gives a meaning to inside its window. Everything else is left to the focused control. */
enum class ShortcutKey { SPACE, ARROW_LEFT, ARROW_RIGHT, F, ESCAPE, OTHER }

/** Action decided by [shortcutFor]. */
enum class ShortcutAction { NONE, TOGGLE_PLAY, PREVIOUS, NEXT, FOCUS_SEARCH, DISMISS_TOP, BACK }

/**
 * Maps a Compose [Key] to a [ShortcutKey]. Only these keys are ever considered; hardware media keys
 * (Key.MediaPlayPause, …) and other system combinations stay [ShortcutKey.OTHER] and are left untouched, so
 * in-window shortcuts never double-fire with hardware media keys or OS media session (SMTC/MPRIS) events.
 */
fun shortcutKeyOf(key: Key): ShortcutKey = when (key) {
    Key.Spacebar -> ShortcutKey.SPACE
    Key.DirectionLeft -> ShortcutKey.ARROW_LEFT
    Key.DirectionRight -> ShortcutKey.ARROW_RIGHT
    Key.F -> ShortcutKey.F
    Key.Escape -> ShortcutKey.ESCAPE
    else -> ShortcutKey.OTHER
}

/**
 * Pure shortcut policy, independent of Compose/AWT key events.
 *
 * - Space toggles play/pause when no text field is focused and no Ctrl/Meta/Shift/Alt is held.
 * - Ctrl/Meta + ArrowLeft/ArrowRight switches to the previous/next track.
 * - Ctrl/Meta + F opens Search and focuses its field.
 * - Escape first closes the topmost layer (sheet/player overlay/dialog via [topLayerOpen]); without a layer it goes
 *   back when [canGoBack] is true (e.g. an artist/album page opened from a list). Escape is not swallowed inside a
 *   bare text field with nothing to close.
 * - While a modal layer is open ([modalOpen]) or a text input has focus ([textInputFocused]) the transport and
 *   navigation shortcuts are NOT intercepted, so Space types a space, arrows move the caret and IME/system combos
 *   keep working. Alt (AltGr), Shift and unknown keys always return [ShortcutAction.NONE].
 */
fun shortcutFor(
    key: ShortcutKey,
    ctrlMeta: Boolean = false,
    textInputFocused: Boolean = false,
    alt: Boolean = false,
    shift: Boolean = false,
    modalOpen: Boolean = false,
    topLayerOpen: Boolean = false,
    canGoBack: Boolean = false,
): ShortcutAction {
    if (key == ShortcutKey.ESCAPE) {
        return when {
            topLayerOpen -> ShortcutAction.DISMISS_TOP
            textInputFocused -> ShortcutAction.NONE
            canGoBack -> ShortcutAction.BACK
            else -> ShortcutAction.NONE
        }
    }
    if (modalOpen) return ShortcutAction.NONE
    if (alt) return ShortcutAction.NONE
    if (textInputFocused) return ShortcutAction.NONE
    return when (key) {
        ShortcutKey.SPACE -> if (!ctrlMeta && !shift) ShortcutAction.TOGGLE_PLAY else ShortcutAction.NONE
        ShortcutKey.ARROW_LEFT -> if (ctrlMeta && !shift) ShortcutAction.PREVIOUS else ShortcutAction.NONE
        ShortcutKey.ARROW_RIGHT -> if (ctrlMeta && !shift) ShortcutAction.NEXT else ShortcutAction.NONE
        ShortcutKey.F -> if (ctrlMeta && !shift) ShortcutAction.FOCUS_SEARCH else ShortcutAction.NONE
        ShortcutKey.ESCAPE, ShortcutKey.OTHER -> ShortcutAction.NONE
    }
}

/**
 * Tiny shared state of the in-window shortcuts:
 * - [textInputFocused] is true while any text field (search box, device-name field) owns the focus;
 * - [searchFocusRequest] is bumped by Ctrl+F; SearchPage observes it and focuses its field.
 *
 * Text fields register with [trackTextInputFocus] and remove themselves on dispose, so leaving the Search page
 * while the field is focused cannot leave the flag stuck.
 */
@Stable
class ShortcutState {
    private val focusedTextInputs = mutableStateMapOf<String, Boolean>()

    var searchFocusRequest by mutableIntStateOf(0)
        private set

    val textInputFocused: Boolean get() = focusedTextInputs.isNotEmpty()

    fun setTextInputFocused(id: String, focused: Boolean) {
        if (focused) focusedTextInputs[id] = true else focusedTextInputs.remove(id)
    }

    fun requestSearchFocus() {
        searchFocusRequest++
    }
}

/** Provided by App at the root; `null` in previews/tests that do not need text-focus tracking. */
val LocalShortcutState = staticCompositionLocalOf<ShortcutState?> { null }

/** Marks a text input as a keyboard-shortcut guard while it is focused. Safe when [state] is null. */
@Composable
fun Modifier.trackTextInputFocus(id: String, state: ShortcutState?): Modifier {
    if (state == null) return this
    DisposableEffect(state, id) {
        onDispose { state.setTextInputFocused(id, false) }
    }
    return this.onFocusChanged { state.setTextInputFocused(id, it.isFocused) }
}
