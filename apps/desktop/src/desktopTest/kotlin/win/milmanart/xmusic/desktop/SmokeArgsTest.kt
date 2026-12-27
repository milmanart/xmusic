package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.AppLanguage
import win.milmanart.xmusic.Lang
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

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

    @Test
    fun smokeBootstrapRedirectsLanguageAndRestoresOverride() {
        val base = Files.createTempDirectory("xmusic-smoke-args-test-")
        val fixture = base.resolve("normal-profile")
        Files.createDirectories(fixture)
        val normalLanguage = fixture.resolve("language.txt")
        Files.writeString(normalLanguage, "ru", Charsets.UTF_8)
        val prevProperty = System.getProperty(DesktopProfile.PROFILE_DIR_PROPERTY)
        val prevLang = Lang.current
        var firstSmoke: DesktopRunProfile? = null
        var secondSmoke: DesktopRunProfile? = null
        try {
            System.setProperty(DesktopProfile.PROFILE_DIR_PROPERTY, fixture.toString())
            // Success path: language changes land in the disposable smoke directory, not the old profile.
            val first = DesktopRunProfile.open(smoke = true)
            firstSmoke = first
            var propertyInside: String? = null
            withSmokeProfileOverride(first) {
                propertyInside = System.getProperty(DesktopProfile.PROFILE_DIR_PROPERTY)
                AppLanguage.refresh()
                AppLanguage.setChoice("en")
                assertEquals("en", AppLanguage.choice())
            }
            assertEquals(first.dir.toString(), propertyInside)
            assertEquals(fixture.toString(), System.getProperty(DesktopProfile.PROFILE_DIR_PROPERTY))
            assertEquals("ru", Files.readString(normalLanguage, Charsets.UTF_8), "old language.txt must stay unchanged")
            assertTrue(Files.isRegularFile(first.dir.resolve("language.txt")), "smoke language choice goes to disposable dir")
            assertEquals("en", Files.readString(first.dir.resolve("language.txt"), Charsets.UTF_8))

            // Thrown construction path: the override is still restored and the old language.txt stays untouched.
            val second = DesktopRunProfile.open(smoke = true)
            secondSmoke = second
            val thrown = runCatching {
                withSmokeProfileOverride(second) {
                    assertEquals(second.dir.toString(), System.getProperty(DesktopProfile.PROFILE_DIR_PROPERTY))
                    AppLanguage.setChoice("ru")
                    throw IllegalStateException("construction failed")
                }
            }
            assertTrue(thrown.isFailure)
            assertEquals(fixture.toString(), System.getProperty(DesktopProfile.PROFILE_DIR_PROPERTY))
            assertEquals("ru", Files.readString(normalLanguage, Charsets.UTF_8), "old language.txt must stay unchanged on throw")
            assertEquals("ru", Files.readString(second.dir.resolve("language.txt"), Charsets.UTF_8))
        } finally {
            Lang.set(prevLang)
            if (prevProperty == null) System.clearProperty(DesktopProfile.PROFILE_DIR_PROPERTY)
            else System.setProperty(DesktopProfile.PROFILE_DIR_PROPERTY, prevProperty)
            runCatching { firstSmoke?.finish(true) }
            runCatching { secondSmoke?.finish(true) }
            runCatching {
                Files.walk(base).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
                }
            }
        }
    }
}
