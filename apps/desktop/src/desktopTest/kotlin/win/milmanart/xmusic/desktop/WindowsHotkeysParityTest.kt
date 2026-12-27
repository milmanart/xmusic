package win.milmanart.xmusic.desktop

import com.sun.jna.platform.win32.User32
import win.milmanart.xmusic.innertube.Prefs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WindowsHotkeysParityTest {
    private class MemoryPrefs : Prefs {
        private val values = LinkedHashMap<String, String>()
        override fun get(key: String): String? = values[key]
        override fun put(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }
    }

    @Test
    fun parseHotkeySupportsBareMediaAndFunctionKeysAndNewNamedKeys() {
        assertEquals(HotkeySpec(0, 0x78), parseHotkey("F9"))
        assertEquals(HotkeySpec(0, 0x70), parseHotkey("F1"))
        assertEquals(HotkeySpec(0, 0x87), parseHotkey("f24"))

        assertEquals(HotkeySpec(0, 0xB3), parseHotkey("MediaPlayPause"))
        assertEquals(HotkeySpec(0, 0xB0), parseHotkey("MediaNext"))
        assertEquals(HotkeySpec(0, 0xB1), parseHotkey("MediaPrev"))
        assertEquals(HotkeySpec(0, 0xB2), parseHotkey("MediaStop"))

        assertEquals(HotkeySpec(0x0002 or 0x0001, 'V'.code), parseHotkey("Ctrl+Alt+V"))
        assertEquals(HotkeySpec(0x0002 or 0x0004, 0x78), parseHotkey("Ctrl+Shift+F9"))

        assertEquals(HotkeySpec(0x0002, 0x1B), parseHotkey("Ctrl+Esc"))
        assertEquals(HotkeySpec(0x0002, 0x1B), parseHotkey("Ctrl+Escape"))
        assertEquals(HotkeySpec(0x0002, 0x08), parseHotkey("Ctrl+Backspace"))
        assertEquals(HotkeySpec(0x0002, 0x2D), parseHotkey("Ctrl+Insert"))
        assertEquals(HotkeySpec(0x0002, 0x2E), parseHotkey("Ctrl+Delete"))
        assertEquals(HotkeySpec(0x0002, 0x24), parseHotkey("Ctrl+Home"))
        assertEquals(HotkeySpec(0x0002, 0x23), parseHotkey("Ctrl+End"))
        assertEquals(HotkeySpec(0x0002, 0x21), parseHotkey("Ctrl+PageUp"))
        assertEquals(HotkeySpec(0x0002, 0x22), parseHotkey("Ctrl+PageDown"))
        assertEquals(HotkeySpec(0x0002, 0x13), parseHotkey("Ctrl+Pause"))
    }

    @Test
    fun parseHotkeyStillRejectsPlainTypingKeys() {
        assertEquals(null, parseHotkey("Space"))
        assertEquals(null, parseHotkey("A"))
        assertEquals(null, parseHotkey("Enter"))
        assertEquals(null, parseHotkey("Tab"))
        assertEquals(null, parseHotkey("Left"))
        assertEquals(null, parseHotkey(""))
        assertEquals(null, parseHotkey("Ctrl"))
        assertEquals(null, parseHotkey("Ctrl+Alt+Bogus"))
        assertEquals(null, parseHotkey("Ctrl+Alt+F25"))
        assertEquals(null, parseHotkey("Ctrl+Alt+A+B"))
    }

    private fun findFreeCombo(): String? {
        for (n in 13..24) {
            val combo = "Ctrl+Alt+Shift+F$n"
            val spec = parseHotkey(combo) ?: continue
            val id = 0x7B00 + n
            val ok = runCatching {
                User32.INSTANCE.RegisterHotKey(null, id, spec.modifiers or 0x4000, spec.vk)
            }.getOrDefault(false)
            if (ok) {
                runCatching { User32.INSTANCE.UnregisterHotKey(null, id) }
                return combo
            }
        }
        return null
    }

    @Test
    fun bestEffortRegistrationKeepsFreeCombosWhenOneConflicts() {
        if (DesktopOs.current() != DesktopOs.WINDOWS) return
        val first = WindowsGlobalHotkeys()
        val second = WindowsGlobalHotkeys()
        try {
            val heldCombo = assertNotNull(findFreeCombo(), "no free test hotkey combo for the conflict holder")
            assertTrue(first.register(mapOf(heldCombo to {})), "holder registration failed: ${first.failureReason}")
            assertTrue(first.isActive)

            val freeCombo = assertNotNull(findFreeCombo(), "no second free test hotkey combo")
            assertTrue(freeCombo != heldCombo)

            assertTrue(
                second.register(mapOf(heldCombo to {}, freeCombo to {})),
                "best-effort registration must succeed while at least one combo is free: ${second.failureReason}",
            )
            assertTrue(second.isActive)
            assertEquals(listOf(heldCombo), second.failedCombos)
            assertNotNull(second.failureReason, "partial non-media conflict must be reported")
            assertTrue(second.failureReason!!.contains(heldCombo))
            assertTrue(first.isActive, "the holder must keep its registration")

            second.unregisterAll()
            assertFalse(second.isActive)
            assertTrue(second.failedCombos.isEmpty())
            assertEquals(null, second.failureReason)

            // All combos refused -> false, inactive, conflicts exposed.
            assertFalse(second.register(mapOf(heldCombo to {})))
            assertFalse(second.isActive)
            assertEquals(listOf(heldCombo), second.failedCombos)
            assertNotNull(second.failureReason)
            assertTrue(second.failureReason!!.contains(heldCombo))
            assertFalse(second.register(mapOf("Space" to {})), "unparseable combo must still fail before Win32")
            assertTrue(second.failedCombos.isEmpty())
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun hotkeyPolicyDeduplicatesCaseInsensitivelyAndAppliesLegacyInstrumentalDefault() {
        val prefs = MemoryPrefs()
        val legacy = DesktopHotkeyPolicy.load(prefs)
        assertEquals("Ctrl+Alt+V", legacy.bindings[DesktopHotkeyAction.INSTRUMENTAL])
        assertEquals("", legacy.bindings[DesktopHotkeyAction.PLAY_PAUSE])
        assertEquals("", legacy.bindings[DesktopHotkeyAction.NEXT])
        assertEquals("", legacy.bindings[DesktopHotkeyAction.VOLUME_UP])
        assertFalse(legacy.enabled)
        assertTrue(legacy.mediaKeys)
        assertEquals("1", if (legacy.mediaKeys) "1" else "0", "media keys default to enabled")

        prefs.put("hotkeys.instrumental", "")
        assertEquals("", DesktopHotkeyPolicy.load(prefs).bindings[DesktopHotkeyAction.INSTRUMENTAL])

        prefs.put("hotkeys.enabled", "1")
        prefs.put(PREF_HOTKEYS_MEDIA_KEYS, "0")
        prefs.put("hotkeys.play_pause", "Ctrl+Alt+Space")
        prefs.put("hotkeys.next", "ctrl+alt+space")
        prefs.put("hotkeys.prev", "Ctrl+Alt+Bogus")
        prefs.put("hotkeys.volume_up", "F10")
        val loaded = DesktopHotkeyPolicy.load(prefs)
        assertTrue(loaded.enabled)
        assertFalse(loaded.mediaKeys)
        assertEquals("Ctrl+Alt+Space", loaded.bindings[DesktopHotkeyAction.PLAY_PAUSE])
        assertEquals("ctrl+alt+space", loaded.bindings[DesktopHotkeyAction.NEXT])
        assertEquals("Ctrl+Alt+Bogus", loaded.bindings[DesktopHotkeyAction.PREV])
        assertEquals("F10", loaded.bindings[DesktopHotkeyAction.VOLUME_UP])

        val preferredFirst = DesktopHotkeyPolicy.normalizeAndDedupe(loaded.bindings, DesktopHotkeyAction.PLAY_PAUSE)
        assertEquals("Ctrl+Alt+Space", preferredFirst[DesktopHotkeyAction.PLAY_PAUSE])
        assertEquals("", preferredFirst[DesktopHotkeyAction.NEXT])
        assertEquals("", preferredFirst[DesktopHotkeyAction.PREV])
        assertEquals("F10", preferredFirst[DesktopHotkeyAction.VOLUME_UP])

        val preferredSecond = DesktopHotkeyPolicy.normalizeAndDedupe(loaded.bindings, DesktopHotkeyAction.NEXT)
        assertEquals("", preferredSecond[DesktopHotkeyAction.PLAY_PAUSE])
        assertEquals("ctrl+alt+space", preferredSecond[DesktopHotkeyAction.NEXT])

        val lastWins = DesktopHotkeyPolicy.normalizeAndDedupe(loaded.bindings)
        assertEquals("", lastWins[DesktopHotkeyAction.PLAY_PAUSE])
        assertEquals("ctrl+alt+space", lastWins[DesktopHotkeyAction.NEXT])

        var toggles = 0
        var instrumentals = 0
        val config = DesktopHotkeyConfig(
            enabled = true,
            mediaKeys = true,
            bindings = mapOf(
                DesktopHotkeyAction.PLAY_PAUSE to "Ctrl+Alt+Space",
                DesktopHotkeyAction.NEXT to "Bogus",
                DesktopHotkeyAction.INSTRUMENTAL to "MediaPlayPause",
            ),
        )
        val registration = DesktopHotkeyPolicy.buildRegistrationMap(
            config,
            onToggle = { toggles++ },
            onNext = {},
            onPrev = {},
            onInstrumental = { instrumentals++ },
            onVolumeUp = {},
            onVolumeDown = {},
        )
        assertEquals(setOf("Ctrl+Alt+Space", "MediaPlayPause", "MediaNext", "MediaPrev"), registration.keys)
        registration.getValue("MediaPlayPause").invoke()
        assertEquals(1, instrumentals, "explicit user binding on MediaPlayPause must not be overwritten by toggle")
        assertEquals(0, toggles)
        registration.getValue("Ctrl+Alt+Space").invoke()
        assertEquals(1, toggles)

        val mediaOff = DesktopHotkeyPolicy.buildRegistrationMap(
            config.copy(mediaKeys = false),
            onToggle = {},
            onNext = {},
            onPrev = {},
            onInstrumental = {},
            onVolumeUp = {},
            onVolumeDown = {},
        )
        assertEquals(setOf("Ctrl+Alt+Space", "MediaPlayPause"), mediaOff.keys)
    }

    @Test
    fun hotkeyPolicyDeduplicatesByParsedSpecAcrossModifierOrderAliasesAndCase() {
        val modifierOrders = mapOf(
            DesktopHotkeyAction.PLAY_PAUSE to "Ctrl+Alt+V",
            DesktopHotkeyAction.NEXT to "Alt+Ctrl+V",
            DesktopHotkeyAction.PREV to "Control+Alt+V",
        )
        val lastWins = DesktopHotkeyPolicy.normalizeAndDedupe(modifierOrders)
        assertEquals("", lastWins[DesktopHotkeyAction.PLAY_PAUSE])
        assertEquals("", lastWins[DesktopHotkeyAction.NEXT])
        assertEquals("Control+Alt+V", lastWins[DesktopHotkeyAction.PREV])

        val preferred = DesktopHotkeyPolicy.normalizeAndDedupe(modifierOrders, DesktopHotkeyAction.PLAY_PAUSE)
        assertEquals("Ctrl+Alt+V", preferred[DesktopHotkeyAction.PLAY_PAUSE])
        assertEquals("", preferred[DesktopHotkeyAction.NEXT])
        assertEquals("", preferred[DesktopHotkeyAction.PREV])

        val escAliases = DesktopHotkeyPolicy.normalizeAndDedupe(
            mapOf(
                DesktopHotkeyAction.PLAY_PAUSE to "Ctrl+Esc",
                DesktopHotkeyAction.NEXT to "ctrl+escape",
            ),
            DesktopHotkeyAction.PLAY_PAUSE,
        )
        assertEquals("Ctrl+Esc", escAliases[DesktopHotkeyAction.PLAY_PAUSE])
        assertEquals("", escAliases[DesktopHotkeyAction.NEXT])

        val bareMediaSpellings = DesktopHotkeyPolicy.normalizeAndDedupe(
            mapOf(
                DesktopHotkeyAction.PLAY_PAUSE to "MediaPlayPause",
                DesktopHotkeyAction.NEXT to "mediaplaypause",
            ),
        )
        assertEquals("", bareMediaSpellings[DesktopHotkeyAction.PLAY_PAUSE])
        assertEquals("mediaplaypause", bareMediaSpellings[DesktopHotkeyAction.NEXT])

        val modifiedMediaSpellings = DesktopHotkeyPolicy.normalizeAndDedupe(
            mapOf(
                DesktopHotkeyAction.INSTRUMENTAL to "Ctrl+Alt+MediaPlayPause",
                DesktopHotkeyAction.VOLUME_UP to "alt+ctrl+mediaplaypause",
            ),
        )
        assertEquals("", modifiedMediaSpellings[DesktopHotkeyAction.INSTRUMENTAL])
        assertEquals("alt+ctrl+mediaplaypause", modifiedMediaSpellings[DesktopHotkeyAction.VOLUME_UP])

        var nextCount = 0
        var volumeDownCount = 0
        val registration = DesktopHotkeyPolicy.buildRegistrationMap(
            DesktopHotkeyConfig(
                enabled = true,
                mediaKeys = true,
                bindings = mapOf(
                    DesktopHotkeyAction.PLAY_PAUSE to "Ctrl+Alt+V",
                    DesktopHotkeyAction.NEXT to "Alt+Ctrl+V",
                    DesktopHotkeyAction.INSTRUMENTAL to "Ctrl+Esc",
                    DesktopHotkeyAction.VOLUME_UP to "Ctrl+Escape",
                    DesktopHotkeyAction.VOLUME_DOWN to "mediaplaypause",
                ),
            ),
            onToggle = {},
            onNext = { nextCount++ },
            onPrev = {},
            onInstrumental = {},
            onVolumeUp = {},
            onVolumeDown = { volumeDownCount++ },
        )
        assertEquals(
            setOf("Alt+Ctrl+V", "Ctrl+Escape", "mediaplaypause", "MediaNext", "MediaPrev"),
            registration.keys,
            "modifier order, aliases and media-key casing must not produce duplicate registrations",
        )
        assertFalse("MediaPlayPause" in registration, "explicit bare media binding already occupies the auto media key")
        registration.getValue("Alt+Ctrl+V").invoke()
        registration.getValue("mediaplaypause").invoke()
        assertEquals(1, nextCount)
        assertEquals(1, volumeDownCount)
    }

    @Test
    fun mediaActionDeduplicatorDropsDuplicateWithin150MsAndAllowsDifferentActions() {
        var now = 1_000L
        val dedup = MediaActionDeduplicator(150L) { now }
        assertTrue(dedup.shouldRun("toggle"))
        now = 1_149L
        assertFalse(dedup.shouldRun("toggle"), "duplicate within 150 ms must be dropped")
        assertTrue(dedup.shouldRun("next"), "a different action is not blocked")
        assertTrue(dedup.shouldRun("previous"))
        assertFalse(dedup.shouldRun("next"))
        assertFalse(dedup.shouldRun("previous"))
        now = 1_150L
        assertTrue(dedup.shouldRun("toggle"), "the same action is allowed again after 150 ms")
        assertFalse(dedup.shouldRun("toggle"))
        now = 1_300L
        assertTrue(dedup.shouldRun("toggle"), "dropped duplicates must not advance the accepted timestamp")
    }
}
