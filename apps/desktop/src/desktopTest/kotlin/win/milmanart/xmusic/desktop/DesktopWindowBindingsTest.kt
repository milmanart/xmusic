package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.PlayerUi
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopWindowBindingsTest {
    private fun ui(vararg songs: Song, index: Int = 0) = PlayerUi(
        queue = songs.toList(),
        index = if (songs.isEmpty()) -1 else index,
    )

    @Test
    fun titleHandlesIdleMissingArtistAndControls() {
        assertEquals("xMusic", desktopWindowTitle(PlayerUi()))
        assertEquals("xMusic", desktopWindowTitle(ui(Song("id", "   \n\t  "))))
        assertEquals("Just a title · xMusic", desktopWindowTitle(ui(Song("id", "Just a title"))))
        val withArtist = Song(
            videoId = "id",
            title = "First\nLine\u0000Title",
            artists = listOf("Artist A", "Artist B"),
        )
        val title = desktopWindowTitle(ui(withArtist))
        assertEquals("First Line Title — Artist A, Artist B · xMusic", title)
        assertFalse('\n' in title || '\u0000' in title || '\t' in title)
        val controlOnly = desktopWindowTitle(ui(Song("id", "A\r\nB\u0007C")))
        assertEquals("A B C · xMusic", controlOnly)
        assertTrue(controlOnly.none { it.code < 0x20 || it.code == 0x7F })

        val long = desktopWindowTitle(ui(Song("id", "T".repeat(500), artists = listOf("A".repeat(500)))), maxLength = 80)
        assertTrue(long.length <= 80, "title must be bounded: ${long.length}")
        assertTrue(long.endsWith(" · xMusic"), "suffix stays present: $long")
        assertTrue('\n' !in long)
        // Empty artistLine behaves as an absent artist, never as "Title —  · xMusic".
        val blankArtist = desktopWindowTitle(ui(Song("id", "Title", artists = listOf("  "))))
        assertTrue(blankArtist.endsWith(" · xMusic"))
        assertFalse("—" in blankArtist, blankArtist)
    }

    @Test
    fun themeChangesOnSelectionAndFocus() {
        assertTrue(desktopEffectiveDark("dark", sampledSystemDark = false), "manual dark wins over a light system")
        assertFalse(desktopEffectiveDark("light", sampledSystemDark = true), "manual light wins over a dark system")
        assertTrue(desktopEffectiveDark("system", sampledSystemDark = true))
        assertFalse(desktopEffectiveDark("system", sampledSystemDark = false), "focus sample changes system theme")
        assertTrue(desktopEffectiveDark("unknown", sampledSystemDark = true))
        assertFalse(desktopEffectiveDark("unknown", sampledSystemDark = false))
        // A simulated preference selection + focus resample updates the effective value.
        var pref = "system"
        var sampled = true
        var effective = desktopEffectiveDark(pref, sampled)
        assertTrue(effective)
        sampled = false
        effective = desktopEffectiveDark(pref, sampled)
        assertFalse(effective)
        pref = "dark"
        effective = desktopEffectiveDark(pref, sampled)
        assertTrue(effective, "selection overrides system sample")
    }

    @Test
    fun closeToTrayDefaultsOnOnlyInReleaseAndKeepsExplicitOverride() {
        val empty = UpdateMapPrefs()
        // Dev/test default: close quits unless the user opted in.
        assertFalse(closeToTraySetting(empty, releaseMode = false, smokeMode = false))
        assertFalse(
            shouldHideWindowToTray(empty, trayInstalled = true, windowAvailable = true, releaseMode = false),
        )
        // Windows release default: the close button hides to the tray while playback continues.
        assertTrue(closeToTraySetting(empty, releaseMode = true, smokeMode = false))
        assertTrue(
            shouldHideWindowToTray(empty, trayInstalled = true, windowAvailable = true, releaseMode = true),
        )
        // Missing tray, missing window and smoke mode always exit through the normal cleanup path.
        assertFalse(
            shouldHideWindowToTray(empty, trayInstalled = false, windowAvailable = true, releaseMode = true),
            "without an installed tray the close button must quit",
        )
        assertFalse(shouldHideWindowToTray(empty, trayInstalled = true, windowAvailable = false, releaseMode = true))
        assertFalse(closeToTraySetting(empty, releaseMode = true, smokeMode = true))
        assertFalse(shouldHideWindowToTray(empty, trayInstalled = true, windowAvailable = true, releaseMode = true, smokeMode = true))

        // Explicit opt-out persists in release; explicit opt-in still works in dev.
        val disabled = UpdateMapPrefs(mapOf(DesktopReleaseDefaults.PREF_CLOSE_TO_TRAY to "0"))
        assertFalse(closeToTraySetting(disabled, releaseMode = true, smokeMode = false))
        assertFalse(shouldHideWindowToTray(disabled, trayInstalled = true, windowAvailable = true, releaseMode = true))
        val enabled = UpdateMapPrefs(mapOf(DesktopReleaseDefaults.PREF_CLOSE_TO_TRAY to "1"))
        assertTrue(closeToTraySetting(enabled, releaseMode = false, smokeMode = false))
        assertTrue(shouldHideWindowToTray(enabled, trayInstalled = true, windowAvailable = true, releaseMode = false))

        assertTrue(DesktopReleaseDefaults.isEnabledProperty("1"))
        assertFalse(DesktopReleaseDefaults.isEnabledProperty("0"))
        assertFalse(DesktopReleaseDefaults.isEnabledProperty(null))
    }

    @Test
    fun trayMenuTracksLanguageWithoutPlayerTick() {
        val ruPaused = trayMenuLabels(playing = false, lang = "ru")
        assertEquals("Воспроизвести", ruPaused.playPause)
        assertEquals("Следующий трек", ruPaused.next)
        assertEquals("Предыдущий трек", ruPaused.prev)
        val ruPlaying = trayMenuLabels(playing = true, lang = "ru")
        assertEquals("Пауза", ruPlaying.playPause)
        val enPaused = trayMenuLabels(playing = false, lang = "en")
        assertEquals("Play", enPaused.playPause)
        assertEquals("Next track", enPaused.next)
        assertEquals("Previous track", enPaused.prev)
        val enPlaying = trayMenuLabels(playing = true, lang = "en")
        assertEquals("Pause", enPlaying.playPause)
        assertTrue(ruPaused != enPaused, "language change updates labels without a playback tick")
        // AwtTrayController.updateMenu is safe to call without an installed icon (headless).
        val tray = AwtTrayController()
        tray.updateMenu(playing = true, canNext = false, lang = "ru")
        tray.uninstall()
        assertFalse(tray.isInstalled)
        // Default interface method keeps custom/fake controllers source-compatible.
        val calls = AtomicInteger()
        val fake = object : TrayController {
            override val isSupported: Boolean = false
            override val isInstalled: Boolean = false
            override fun install(
                onShow: () -> Unit,
                onQuit: () -> Unit,
                onTogglePlay: (() -> Unit)?,
                onNext: (() -> Unit)?,
                onPrev: (() -> Unit)?,
            ): Boolean = false
            override fun uninstall() = Unit
            override fun updateMenu(playing: Boolean, canNext: Boolean, lang: String) {
                calls.incrementAndGet()
            }
        }
        fake.updateMenu(true, true, "en")
        assertEquals(1, calls.get())
    }

    @Test
    fun knownLinksOnlyAndNoFallbackOnRefusal() {
        val opened = ArrayList<String>()
        val valid = listOf(
            "https://music.youtube.com/channel/UC123abc",
            "https://music.youtube.com/browse/VLPL123",
            "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://music.youtube.com/watch?v=a%26b%3Dc",
            "https://music.youtube.com:443/watch?v=abc",
            "https://developers.google.com/ml-kit/language/translation",
        )
        for (url in valid) {
            opened.clear()
            assertTrue(openCatalogLink(url) { opened += it; true }, "should allow $url")
            assertEquals(listOf(url), opened, "URL must be opened exactly once, unchanged")
        }

        val invalid = listOf(
            "http://music.youtube.com/watch?v=x",
            "https://music.youtube.com.evil.com/watch?v=x",
            "https://music.youtube.com.evil.com/channel/UC1",
            "https://music.youtube.com@evil.com/watch?v=x",
            "https://user:pass@music.youtube.com/watch?v=x",
            "https://music.youtube.com:8443/watch?v=x",
            "https://example.com/watch?v=x",
            "https://example.com/channel/UC1",
            "https://music.youtube.com/",
            "https://music.youtube.com/channel/",
            "https://music.youtube.com/channel/UC1/extra",
            "https://music.youtube.com/browse/",
            "https://music.youtube.com/watch",
            "https://music.youtube.com/watch?x=1",
            "https://music.youtube.com/watchlist?v=x",
            "https://developers.google.com/ml-kit/language/other",
            "https://developers.google.com/ml-kit/language/translation/extra",
            "https://developers.google.com/ml-kit/language/translation/",
            "file:///C:/Windows/win.ini",
            "\\\\server\\share\\file",
            "//server/share",
            "xmusic://yt-sync?d=pc&s=sid&k=AAAA",
            "javascript:alert(1)",
            "https://music.youtube.com/watch?v=x\n",
            "https://music.youtube.com/watch?v=x\u0000",
            "https://music.youtube.com/watch?v=" + "a".repeat(2049),
        )
        for (url in invalid) {
            opened.clear()
            assertFalse(openCatalogLink(url) { opened += it; true }, "must reject: ${url.take(80)}")
            assertTrue(opened.isEmpty(), "rejected URL must not reach opener: ${url.take(80)}")
        }
        // Exactly 2048 chars is allowed by the shared policy if structurally valid.
        val maxValid = "https://music.youtube.com/watch?v=" + "a".repeat(2048 - "https://music.youtube.com/watch?v=".length)
        assertEquals(2048, maxValid.length)
        opened.clear()
        assertTrue(openCatalogLink(maxValid) { opened += it; true })
        assertEquals(1, opened.size)

        // Opener refusal is final: called once, no fallback path, returns false.
        val attempts = AtomicInteger()
        val refused = openCatalogLink("https://music.youtube.com/watch?v=x") {
            attempts.incrementAndGet()
            false
        }
        assertFalse(refused)
        assertEquals(1, attempts.get(), "refusal must not trigger a fallback")
    }
}
