package win.milmanart.xmusic.ui

import androidx.compose.ui.input.key.KeyEvent
import java.awt.event.KeyEvent as AwtKeyEvent

/**
 * Extracts the underlying AWT key event. Newer Compose multiplatform versions wrap it in an internal event object
 * exposed through `getNativeEvent()`, while older ones expose the AWT event directly.
 */
private fun awtKeyEventOf(event: KeyEvent): AwtKeyEvent? {
    val raw: Any? = event.nativeKeyEvent
    if (raw is AwtKeyEvent) return raw
    if (raw == null) return null
    return runCatching {
        val native = raw.javaClass.methods
            .firstOrNull { it.name == "getNativeEvent" && it.parameterCount == 0 }
            ?.invoke(raw)
        native as? AwtKeyEvent
    }.getOrNull()
}

/**
 * Desktop fallback: AWT virtual key codes are layout-independent (`VK_F` stays the F key on the Russian layout),
 * and `keyChar` catches Cyrillic `а`/`ь` typed events. `VK_M` maps to mute, mirroring the common mapping.
 */
actual fun platformShortcutKey(event: KeyEvent): ShortcutKey {
    val awt = awtKeyEventOf(event) ?: return ShortcutKey.OTHER
    if (awt.keyCode == AwtKeyEvent.VK_F || awt.extendedKeyCode == AwtKeyEvent.VK_F) return ShortcutKey.F
    if (awt.keyCode == AwtKeyEvent.VK_M || awt.extendedKeyCode == AwtKeyEvent.VK_M) return ShortcutKey.M
    return when (awt.keyChar) {
        'а', 'А' -> ShortcutKey.F
        'ь', 'Ь' -> ShortcutKey.M
        else -> ShortcutKey.OTHER
    }
}
