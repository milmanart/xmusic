package win.milmanart.xmusic.ui

import androidx.compose.ui.input.key.Key
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopShortcutsTest {
    @Test
    fun key_mapping_only_covers_app_shortcuts() {
        assertEquals(ShortcutKey.SPACE, shortcutKeyOf(Key.Spacebar))
        assertEquals(ShortcutKey.ARROW_LEFT, shortcutKeyOf(Key.DirectionLeft))
        assertEquals(ShortcutKey.ARROW_RIGHT, shortcutKeyOf(Key.DirectionRight))
        assertEquals(ShortcutKey.F, shortcutKeyOf(Key.F))
        assertEquals(ShortcutKey.ESCAPE, shortcutKeyOf(Key.Escape))
        // Letters, Tab and media keys are left alone (media keys belong to the OS media session, never doubled here).
        assertEquals(ShortcutKey.OTHER, shortcutKeyOf(Key.A))
        assertEquals(ShortcutKey.OTHER, shortcutKeyOf(Key.Tab))
    }

    @Test
    fun space_toggles_play_only_without_text_focus_or_modifiers() {
        assertEquals(ShortcutAction.TOGGLE_PLAY, shortcutFor(ShortcutKey.SPACE))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.SPACE, textInputFocused = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.SPACE, ctrlMeta = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.SPACE, shift = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.SPACE, alt = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.SPACE, modalOpen = true))
    }

    @Test
    fun ctrl_or_meta_arrows_switch_tracks() {
        assertEquals(ShortcutAction.PREVIOUS, shortcutFor(ShortcutKey.ARROW_LEFT, ctrlMeta = true))
        assertEquals(ShortcutAction.NEXT, shortcutFor(ShortcutKey.ARROW_RIGHT, ctrlMeta = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ARROW_LEFT))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ARROW_RIGHT))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ARROW_LEFT, ctrlMeta = true, textInputFocused = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ARROW_RIGHT, ctrlMeta = true, textInputFocused = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ARROW_LEFT, ctrlMeta = true, shift = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ARROW_LEFT, ctrlMeta = true, modalOpen = true))
    }

    @Test
    fun ctrl_or_meta_f_focuses_search() {
        assertEquals(ShortcutAction.FOCUS_SEARCH, shortcutFor(ShortcutKey.F, ctrlMeta = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.F))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.F, ctrlMeta = true, textInputFocused = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.F, ctrlMeta = true, alt = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.F, ctrlMeta = true, modalOpen = true))
    }

    @Test
    fun escape_closes_top_layer_then_goes_back() {
        // The topmost layer wins over back navigation and even over a focused text field.
        assertEquals(ShortcutAction.DISMISS_TOP, shortcutFor(ShortcutKey.ESCAPE, topLayerOpen = true, canGoBack = true))
        assertEquals(ShortcutAction.DISMISS_TOP, shortcutFor(ShortcutKey.ESCAPE, topLayerOpen = true, textInputFocused = true))
        assertEquals(ShortcutAction.DISMISS_TOP, shortcutFor(ShortcutKey.ESCAPE, topLayerOpen = true, modalOpen = true))
        // No layer: back when there is somewhere to go back to, never while typing, nothing otherwise.
        assertEquals(ShortcutAction.BACK, shortcutFor(ShortcutKey.ESCAPE, canGoBack = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ESCAPE, canGoBack = true, textInputFocused = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ESCAPE))
    }

    @Test
    fun unknown_keys_and_shift_combos_are_ignored() {
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.OTHER, ctrlMeta = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.F, ctrlMeta = true, shift = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ARROW_RIGHT, ctrlMeta = true, shift = true))
    }

    @Test
    fun shortcut_state_tracks_multiple_text_inputs_and_focus_requests() {
        val state = ShortcutState()
        assertFalse(state.textInputFocused)
        state.setTextInputFocused("search", true)
        assertTrue(state.textInputFocused)
        state.setTextInputFocused("device-name", true)
        state.setTextInputFocused("search", false)
        assertTrue(state.textInputFocused) // the other field still owns the keyboard
        state.setTextInputFocused("device-name", false)
        assertFalse(state.textInputFocused)
        assertEquals(0, state.searchFocusRequest)
        state.requestSearchFocus()
        state.requestSearchFocus()
        assertEquals(2, state.searchFocusRequest)
    }
}
