package win.milmanart.xmusic.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopDwmThemeTest {
    @Test
    fun resolveEffectiveDarkRespectsExplicitAndSystemModes() {
        assertTrue(resolveEffectiveDark("dark") { false }, "explicit dark ignores the system value")
        assertTrue(resolveEffectiveDark("DARK") { false })
        assertFalse(resolveEffectiveDark("light") { true }, "explicit light ignores the system value")
        assertFalse(resolveEffectiveDark(" light ") { true })

        assertTrue(resolveEffectiveDark("system") { true })
        assertFalse(resolveEffectiveDark("system") { false })
        assertTrue(resolveEffectiveDark("") { true }, "unknown/empty preference falls back to system")
        assertFalse(resolveEffectiveDark("unknown") { false })

        var systemCalls = 0
        resolveEffectiveDark("dark") { systemCalls++; true }
        resolveEffectiveDark("light") { systemCalls++; false }
        assertEquals(0, systemCalls, "explicit themes must not query the system")
        resolveEffectiveDark("system") { systemCalls++; true }
        assertEquals(1, systemCalls)
    }

    @Test
    fun systemDarkCacheReturnsStableValueWithoutCrash() {
        val t0 = 9_000_000L
        val first = isWindowsSystemDark { t0 }
        val second = isWindowsSystemDark { t0 + 100L }
        assertEquals(first, second, "value inside the 2 s cache window must be stable")
        val refreshed = runCatching { isWindowsSystemDark { t0 + 2_500L } }
        assertTrue(refreshed.isSuccess, "cache refresh must never throw")
        val later = runCatching { isWindowsSystemDark { t0 + 5_000L } }
        assertTrue(later.isSuccess, "repeated reads must never throw")
        if (DesktopOs.current() != DesktopOs.WINDOWS) {
            assertTrue(first, "non-Windows falls back to dark without touching the registry")
        }
    }
}
