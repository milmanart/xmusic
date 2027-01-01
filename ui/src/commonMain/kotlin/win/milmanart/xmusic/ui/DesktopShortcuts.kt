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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.utf16CodePoint

/** Keys that the app gives a meaning to inside its window. Everything else is left to the focused control. */
enum class ShortcutKey { SPACE, ARROW_LEFT, ARROW_RIGHT, ARROW_UP, ARROW_DOWN, F, M, ESCAPE, OTHER }

/** Action decided by [shortcutFor]. */
enum class ShortcutAction {
    NONE,
    TOGGLE_PLAY,
    PREVIOUS,
    NEXT,
    SEEK_BACK,
    SEEK_FORWARD,
    VOLUME_UP,
    VOLUME_DOWN,
    TOGGLE_MUTE,
    FOCUS_SEARCH,
    BLUR_INPUT,
    DISMISS_TOP,
    BACK,
}

/** Seek step for bare Left/Right arrow shortcuts (ms). */
const val SHORTCUT_SEEK_STEP_MS = 5_000L

/** Volume step for Up/Down shortcuts (0..1 fraction = 5%). */
const val SHORTCUT_VOLUME_STEP = 0.05f

/**
 * Maps a Compose [Key] to a [ShortcutKey]. Only these keys are ever considered; hardware media keys
 * (Key.MediaPlayPause, …) and other system combinations stay [ShortcutKey.OTHER] and are left untouched, so
 * in-window shortcuts never double-fire with hardware media keys or OS media session (SMTC/MPRIS) events.
 */
fun shortcutKeyOf(key: Key): ShortcutKey = when (key) {
    Key.Spacebar -> ShortcutKey.SPACE
    Key.DirectionLeft -> ShortcutKey.ARROW_LEFT
    Key.DirectionRight -> ShortcutKey.ARROW_RIGHT
    Key.DirectionUp -> ShortcutKey.ARROW_UP
    Key.DirectionDown -> ShortcutKey.ARROW_DOWN
    Key.F -> ShortcutKey.F
    Key.M -> ShortcutKey.M
    Key.Escape -> ShortcutKey.ESCAPE
    else -> ShortcutKey.OTHER
}

/** Platform fallback for layouts where the logical key or code point does not identify the physical shortcut key. */
expect fun platformShortcutKey(event: KeyEvent): ShortcutKey

/**
 * Maps a Compose [KeyEvent] to a [ShortcutKey]. Uses the logical key first, then the typed code point (so
 * `Ctrl+а` on the Russian layout and `ь` for mute work regardless of keyboard layout) and finally the platform
 * fallback [platformShortcutKey] (AWT key code / extended key code on desktop).
 */
fun shortcutKeyOf(event: KeyEvent): ShortcutKey {
    val primary = shortcutKeyOf(event.key)
    if (primary != ShortcutKey.OTHER) return primary
    return when (event.utf16CodePoint) {
        'а'.code, 'А'.code, 'f'.code, 'F'.code -> ShortcutKey.F
        'ь'.code, 'Ь'.code, 'm'.code, 'M'.code -> ShortcutKey.M
        else -> platformShortcutKey(event)
    }
}

/**
 * Pure shortcut policy, independent of Compose/AWT key events.
 *
 * - Space toggles play/pause when no text field is focused and no Ctrl/Meta/Shift/Alt is held.
 * - M toggles mute when no text field is focused and no modifiers are held.
 * - Ctrl/Meta + ArrowLeft/ArrowRight switches to the previous/next track.
 * - Bare ArrowLeft/ArrowRight seeks backward/forward by 5 seconds when no text field is focused.
 * - ArrowUp/ArrowDown (with or without Ctrl/Meta) adjusts volume by ±5% when no text field is focused.
 * - Ctrl/Meta + F opens Search and focuses its field — even from another text field (e.g. Settings).
 * - Escape first closes the topmost layer ([topLayerOpen]); next blurs a focused text input ([BLUR_INPUT]);
 *   finally navigates back when [canGoBack] is true.
 * - While a modal layer is open ([modalOpen]) or a text input has focus ([textInputFocused]) transport and
 *   non-Ctrl+F shortcuts are NOT intercepted, so typing, caret movement and IME keep working.
 */
fun shortcutFor(
    key: ShortcutKey,
    ctrlMeta: Boolean = false,
    textInputFocused: Boolean = false,
    arrowInputFocused: Boolean = false,
    alt: Boolean = false,
    shift: Boolean = false,
    modalOpen: Boolean = false,
    topLayerOpen: Boolean = false,
    canGoBack: Boolean = false,
): ShortcutAction {
    if (key == ShortcutKey.ESCAPE) {
        return when {
            topLayerOpen -> ShortcutAction.DISMISS_TOP
            textInputFocused || arrowInputFocused -> ShortcutAction.BLUR_INPUT
            canGoBack -> ShortcutAction.BACK
            else -> ShortcutAction.NONE
        }
    }
    if (modalOpen) return ShortcutAction.NONE
    if (alt) return ShortcutAction.NONE
    // Ctrl/Meta + F jumps to Search even when another text field (e.g. device name) owns focus.
    if (key == ShortcutKey.F && ctrlMeta && !shift) return ShortcutAction.FOCUS_SEARCH
    if (textInputFocused) return ShortcutAction.NONE
    if (arrowInputFocused &&
        (key == ShortcutKey.ARROW_LEFT || key == ShortcutKey.ARROW_RIGHT ||
            key == ShortcutKey.ARROW_UP || key == ShortcutKey.ARROW_DOWN)
    ) {
        return ShortcutAction.NONE
    }
    return when (key) {
        ShortcutKey.SPACE -> if (!ctrlMeta && !shift) ShortcutAction.TOGGLE_PLAY else ShortcutAction.NONE
        ShortcutKey.M -> if (!ctrlMeta && !shift) ShortcutAction.TOGGLE_MUTE else ShortcutAction.NONE
        ShortcutKey.ARROW_LEFT -> when {
            shift -> ShortcutAction.NONE
            ctrlMeta -> ShortcutAction.PREVIOUS
            else -> ShortcutAction.SEEK_BACK
        }
        ShortcutKey.ARROW_RIGHT -> when {
            shift -> ShortcutAction.NONE
            ctrlMeta -> ShortcutAction.NEXT
            else -> ShortcutAction.SEEK_FORWARD
        }
        ShortcutKey.ARROW_UP -> if (!shift) ShortcutAction.VOLUME_UP else ShortcutAction.NONE
        ShortcutKey.ARROW_DOWN -> if (!shift) ShortcutAction.VOLUME_DOWN else ShortcutAction.NONE
        ShortcutKey.F, ShortcutKey.ESCAPE, ShortcutKey.OTHER -> ShortcutAction.NONE
    }
}

/**
 * Tiny shared state of the in-window shortcuts:
 * - [textInputFocused] is true while any text field (search box, device-name field, password dialog) owns focus;
 * - [searchFocusRequest] is bumped by Ctrl+F; SearchPage observes it and focuses its field.
 *
 * Text fields register with [trackTextInputFocus] and remove themselves on dispose, so leaving the Search page
 * while the field is focused cannot leave the flag stuck.
 */
@Stable
class ShortcutState {
    private val focusedTextInputs = mutableStateMapOf<String, Boolean>()
    private val focusedArrowInputs = mutableStateMapOf<String, Boolean>()

    var searchFocusRequest by mutableIntStateOf(0)
        private set

    val textInputFocused: Boolean get() = focusedTextInputs.isNotEmpty()
    /** True while a custom control that uses arrow keys (EQ faders, sliders) owns keyboard focus. */
    val arrowInputFocused: Boolean get() = focusedArrowInputs.isNotEmpty()

    fun setTextInputFocused(id: String, focused: Boolean) {
        if (focused) focusedTextInputs[id] = true else focusedTextInputs.remove(id)
    }

    fun setArrowInputFocused(id: String, focused: Boolean) {
        if (focused) focusedArrowInputs[id] = true else focusedArrowInputs.remove(id)
    }

    fun requestSearchFocus() {
        searchFocusRequest++
    }
}

/**
 * Window-level key event bridge so desktop hosts (`Window(onPreviewKeyEvent = dispatcher::dispatch)`) can route
 * shortcuts even if focus temporarily left the root Compose node.
 */
@Stable
class WindowKeyDispatcher {
    internal var handler: ((KeyEvent) -> Boolean)? = null

    fun dispatch(event: KeyEvent): Boolean = handler?.invoke(event) ?: false
}

/** Provided by App at the root; `null` in previews/tests that do not need text-focus tracking. */
val LocalShortcutState = staticCompositionLocalOf<ShortcutState?> { null }

/** Root focus requester provided by App so text inputs can restore keyboard focus after clearing focus. */
val LocalRootFocus = staticCompositionLocalOf<FocusRequester?> { null }

/** Marks a text input as a keyboard-shortcut guard while it is focused. Safe when [state] is null. */
@Composable
fun Modifier.trackTextInputFocus(id: String, state: ShortcutState?): Modifier {
    if (state == null) return this
    DisposableEffect(state, id) {
        onDispose { state.setTextInputFocused(id, false) }
    }
    return this.onFocusChanged { state.setTextInputFocused(id, it.isFocused) }
}

/** Marks a custom arrow-key control as focused so window shortcuts do not steal its arrows. */
@Composable
fun Modifier.trackArrowInputFocus(id: String, state: ShortcutState?): Modifier {
    if (state == null) return this
    DisposableEffect(state, id) {
        onDispose { state.setArrowInputFocused(id, false) }
    }
    return this.onFocusChanged { state.setArrowInputFocused(id, it.isFocused) }
}
