package win.milmanart.xmusic.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SmokeArgsTest {
    @Test
    fun absentOrDisabledSmokeMode() {
        assertNull(DesktopSmokeArgs.parse(emptyArray(), null))
        assertNull(DesktopSmokeArgs.parse(arrayOf("--other", "value"), null))
        assertNull(DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms"), null))
        assertNull(DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms="), null))
        assertNull(DesktopSmokeArgs.parse(emptyArray(), ""))
        assertNull(DesktopSmokeArgs.parse(emptyArray(), "   "))
    }

    @Test
    fun parsesCliArgumentAndSystemProperty() {
        assertEquals(2500L, DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms=2500"), null))
        assertEquals(3000L, DesktopSmokeArgs.parse(arrayOf("--ignored", "--smoke-exit-ms=3000", "extra"), null))
        assertEquals(2500L, DesktopSmokeArgs.parse(emptyArray(), "2500"))
        assertEquals(4000L, DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms= 4000 "), null))
    }

    @Test
    fun cliArgumentWinsOverSystemProperty() {
        assertEquals(3000L, DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms=3000"), "2500"))
        // A second valid CLI value is still deterministic: first valid CLI occurrence wins.
        assertEquals(1200L, DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms=1200", "--smoke-exit-ms=5000"), "2500"))
    }

    @Test
    fun invalidValuesAreIgnoredAndFallBackToSystemProperty() {
        assertNull(DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms=abc"), null))
        assertNull(DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms=12.5"), null))
        assertNull(DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms=0"), null))
        assertNull(DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms=-100"), null))
        assertNull(DesktopSmokeArgs.parse(emptyArray(), "nope"))
        assertNull(DesktopSmokeArgs.parse(emptyArray(), "0"))
        assertNull(DesktopSmokeArgs.parse(emptyArray(), "-5"))
        // Invalid CLI value does not mask a valid system property.
        assertEquals(2500L, DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms=abc"), "2500"))
        assertEquals(2500L, DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms=0"), "2500"))
        // Invalid CLI and invalid property -> off.
        assertNull(DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms=-1"), "also-bad"))
    }

    @Test
    fun validValuesAreClampedToReasonableBounds() {
        assertEquals(DesktopSmokeArgs.MIN_SMOKE_EXIT_MS, DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms=1"), null))
        assertEquals(DesktopSmokeArgs.MIN_SMOKE_EXIT_MS, DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms=249"), null))
        assertEquals(DesktopSmokeArgs.MIN_SMOKE_EXIT_MS, DesktopSmokeArgs.parse(emptyArray(), "10"))
        assertEquals(DesktopSmokeArgs.MAX_SMOKE_EXIT_MS, DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms=999999999"), null))
        assertEquals(DesktopSmokeArgs.MIN_SMOKE_EXIT_MS, DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms=250"), null))
        assertEquals(DesktopSmokeArgs.MAX_SMOKE_EXIT_MS, DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms=600000"), null))
        // Overflowing number is not a valid Long -> ignored.
        assertNull(DesktopSmokeArgs.parse(arrayOf("--smoke-exit-ms=999999999999999999999"), null))
    }
}
