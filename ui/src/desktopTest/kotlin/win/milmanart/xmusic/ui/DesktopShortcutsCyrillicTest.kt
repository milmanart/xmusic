package win.milmanart.xmusic.ui

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import java.awt.event.InputEvent
import java.awt.event.KeyEvent as AwtKeyEvent
import javax.swing.JPanel
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(InternalComposeUiApi::class)
class DesktopShortcutsCyrillicTest {
    private fun composeKeyEvent(
        keyCode: Int,
        keyChar: Char,
        ctrl: Boolean = false,
        id: Int = AwtKeyEvent.KEY_PRESSED,
    ): KeyEvent {
        val modifiers = if (ctrl) InputEvent.CTRL_DOWN_MASK else 0
        val awt = AwtKeyEvent(JPanel(), id, System.currentTimeMillis(), modifiers, keyCode, keyChar)
        return KeyEvent(
            key = Key.A,
            type = KeyEventType.KeyDown,
            codePoint = keyChar.code,
            isCtrlPressed = ctrl,
            nativeEvent = awt,
        )
    }

    @Test
    fun ctrlCyrillicAMapsToFocusSearchOnRussianLayout() {
        // Physical F key with the Russian layout character 'а' typed (both on key pressed and char-only events).
        val pressed = composeKeyEvent(AwtKeyEvent.VK_F, 'а', ctrl = true)
        assertEquals(ShortcutKey.F, shortcutKeyOf(pressed))
        assertEquals(
            ShortcutAction.FOCUS_SEARCH,
            shortcutFor(shortcutKeyOf(pressed), ctrlMeta = true, textInputFocused = true),
        )

        // Char-only event without a virtual key code relies on the UTF-16 code point 'а'.
        val charOnly = composeKeyEvent(AwtKeyEvent.VK_UNDEFINED, 'а', ctrl = true, id = AwtKeyEvent.KEY_TYPED)
        assertEquals(ShortcutKey.F, shortcutKeyOf(charOnly))
        assertEquals(ShortcutAction.FOCUS_SEARCH, shortcutFor(shortcutKeyOf(charOnly), ctrlMeta = true))

        val upper = composeKeyEvent(AwtKeyEvent.VK_UNDEFINED, 'А', ctrl = true, id = AwtKeyEvent.KEY_TYPED)
        assertEquals(ShortcutKey.F, shortcutKeyOf(upper))

        // Native-only fallback: no code point, AWT reports the physical F virtual key code.
        val nativeOnly = KeyEvent(
            key = Key.A,
            type = KeyEventType.KeyDown,
            codePoint = 0,
            isCtrlPressed = true,
            nativeEvent = AwtKeyEvent(
                JPanel(),
                AwtKeyEvent.KEY_PRESSED,
                System.currentTimeMillis(),
                InputEvent.CTRL_DOWN_MASK,
                AwtKeyEvent.VK_F,
                AwtKeyEvent.CHAR_UNDEFINED,
            ),
        )
        assertEquals(ShortcutKey.F, shortcutKeyOf(nativeOnly))

        // Plain typing keys stay untouched.
        val plainA = composeKeyEvent(AwtKeyEvent.VK_A, 'a')
        assertEquals(ShortcutKey.OTHER, shortcutKeyOf(plainA))
    }

    @Test
    fun cyrillicSoftSignMapsToToggleMuteWhenNoTextInputFocused() {
        val pressed = composeKeyEvent(AwtKeyEvent.VK_M, 'ь')
        assertEquals(ShortcutKey.M, shortcutKeyOf(pressed))
        assertEquals(ShortcutAction.TOGGLE_MUTE, shortcutFor(shortcutKeyOf(pressed), textInputFocused = false))
        assertEquals(ShortcutAction.NONE, shortcutFor(shortcutKeyOf(pressed), textInputFocused = true))

        val charOnly = composeKeyEvent(AwtKeyEvent.VK_UNDEFINED, 'ь', id = AwtKeyEvent.KEY_TYPED)
        assertEquals(ShortcutKey.M, shortcutKeyOf(charOnly))
        assertEquals(ShortcutAction.TOGGLE_MUTE, shortcutFor(shortcutKeyOf(charOnly)))

        val upper = composeKeyEvent(AwtKeyEvent.VK_UNDEFINED, 'Ь', id = AwtKeyEvent.KEY_TYPED)
        assertEquals(ShortcutKey.M, shortcutKeyOf(upper))
    }
}
