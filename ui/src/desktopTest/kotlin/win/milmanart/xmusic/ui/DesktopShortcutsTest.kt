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
        assertEquals(ShortcutKey.ARROW_UP, shortcutKeyOf(Key.DirectionUp))
        assertEquals(ShortcutKey.ARROW_DOWN, shortcutKeyOf(Key.DirectionDown))
        assertEquals(ShortcutKey.F, shortcutKeyOf(Key.F))
        assertEquals(ShortcutKey.M, shortcutKeyOf(Key.M))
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
    fun m_toggles_mute_and_respects_text_focus_and_modifiers() {
        assertEquals(ShortcutAction.TOGGLE_MUTE, shortcutFor(ShortcutKey.M))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.M, textInputFocused = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.M, ctrlMeta = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.M, shift = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.M, alt = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.M, modalOpen = true))
    }

    @Test
    fun arrows_seek_or_switch_tracks_and_adjust_volume() {
        assertEquals(ShortcutAction.PREVIOUS, shortcutFor(ShortcutKey.ARROW_LEFT, ctrlMeta = true))
        assertEquals(ShortcutAction.NEXT, shortcutFor(ShortcutKey.ARROW_RIGHT, ctrlMeta = true))
        assertEquals(ShortcutAction.SEEK_BACK, shortcutFor(ShortcutKey.ARROW_LEFT))
        assertEquals(ShortcutAction.SEEK_FORWARD, shortcutFor(ShortcutKey.ARROW_RIGHT))
        assertEquals(ShortcutAction.VOLUME_UP, shortcutFor(ShortcutKey.ARROW_UP))
        assertEquals(ShortcutAction.VOLUME_DOWN, shortcutFor(ShortcutKey.ARROW_DOWN))
        assertEquals(ShortcutAction.VOLUME_UP, shortcutFor(ShortcutKey.ARROW_UP, ctrlMeta = true))
        assertEquals(ShortcutAction.VOLUME_DOWN, shortcutFor(ShortcutKey.ARROW_DOWN, ctrlMeta = true))
        // Text input guard blocks all arrow shortcuts so caret movement keeps working.
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ARROW_LEFT, textInputFocused = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ARROW_RIGHT, textInputFocused = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ARROW_LEFT, ctrlMeta = true, textInputFocused = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ARROW_RIGHT, ctrlMeta = true, textInputFocused = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ARROW_UP, textInputFocused = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ARROW_DOWN, textInputFocused = true))
        // Shift and modals also block transport/volume arrows.
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ARROW_LEFT, shift = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ARROW_LEFT, ctrlMeta = true, shift = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ARROW_UP, shift = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.ARROW_LEFT, ctrlMeta = true, modalOpen = true))
    }

    @Test
    fun ctrl_or_meta_f_focuses_search_even_from_other_text_inputs() {
        assertEquals(ShortcutAction.FOCUS_SEARCH, shortcutFor(ShortcutKey.F, ctrlMeta = true))
        assertEquals(ShortcutAction.FOCUS_SEARCH, shortcutFor(ShortcutKey.F, ctrlMeta = true, textInputFocused = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.F))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.F, ctrlMeta = true, alt = true))
        assertEquals(ShortcutAction.NONE, shortcutFor(ShortcutKey.F, ctrlMeta = true, modalOpen = true))
    }

    @Test
    fun escape_closes_top_layer_then_blurs_input_then_goes_back() {
        // The topmost layer wins over input blur and back navigation.
        assertEquals(ShortcutAction.DISMISS_TOP, shortcutFor(ShortcutKey.ESCAPE, topLayerOpen = true, canGoBack = true))
        assertEquals(ShortcutAction.DISMISS_TOP, shortcutFor(ShortcutKey.ESCAPE, topLayerOpen = true, textInputFocused = true))
        assertEquals(ShortcutAction.DISMISS_TOP, shortcutFor(ShortcutKey.ESCAPE, topLayerOpen = true, modalOpen = true))
        // Focused text field without an open modal layer blurs the input so shortcuts resume.
        assertEquals(ShortcutAction.BLUR_INPUT, shortcutFor(ShortcutKey.ESCAPE, canGoBack = true, textInputFocused = true))
        assertEquals(ShortcutAction.BLUR_INPUT, shortcutFor(ShortcutKey.ESCAPE, textInputFocused = true))
        // No layer and no focused text field: navigate back if possible, otherwise ignore.
        assertEquals(ShortcutAction.BACK, shortcutFor(ShortcutKey.ESCAPE, canGoBack = true))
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
