package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.AppLanguage
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.PlayerUi
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopSupportTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-desktop-support-test-")

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    // ---- DesktopOs ----

    @Test
    fun osDetectionHandlesWindowsMacAndOtherWithoutMistakingDarwinForWindows() {
        assertEquals(DesktopOs.WINDOWS, DesktopOs.detect("Windows 11"))
        assertEquals(DesktopOs.WINDOWS, DesktopOs.detect("Windows 10"))
        assertEquals(DesktopOs.MACOS, DesktopOs.detect("Mac OS X"))
        assertEquals(DesktopOs.MACOS, DesktopOs.detect("Darwin"))
        assertEquals(DesktopOs.OTHER, DesktopOs.detect("Linux"))
        assertEquals(DesktopOs.OTHER, DesktopOs.detect(""))
    }

    // ---- profile directory resolution ----

    @Test
    fun defaultProfileDirectoryPerOs() {
        val winLocal = mapOf("LOCALAPPDATA" to "C:\\Users\\tester\\AppData\\Local", "APPDATA" to "C:\\Users\\tester\\AppData\\Roaming")
        val winPath = DesktopProfile.defaultProfileDir(DesktopOs.WINDOWS, winLocal, "C:\\Users\\tester")
        assertEquals(Paths.get("C:\\Users\\tester\\AppData\\Local", "xMusic-Unified"), winPath)
        assertFalse(winPath.toString().contains("Roaming"))
        assertFalse(winPath.fileName.toString() == "xMusic")

        // Missing/blank LOCALAPPDATA falls back to <home>/.xmusic-unified.
        assertEquals(
            Paths.get("C:\\Users\\tester", ".xmusic-unified"),
            DesktopProfile.defaultProfileDir(DesktopOs.WINDOWS, emptyMap(), "C:\\Users\\tester"),
        )
        assertEquals(
            Paths.get("C:\\Users\\tester", ".xmusic-unified"),
            DesktopProfile.defaultProfileDir(DesktopOs.WINDOWS, mapOf("LOCALAPPDATA" to "  "), "C:\\Users\\tester"),
        )

        assertEquals(
            Paths.get("/Users/tester", "Library", "Application Support", "xMusic-Unified"),
            DesktopProfile.defaultProfileDir(DesktopOs.MACOS, emptyMap(), "/Users/tester"),
        )
        assertEquals(
            Paths.get("/home/tester", ".local", "share", "xMusic-Unified"),
            DesktopProfile.defaultProfileDir(DesktopOs.OTHER, emptyMap(), "/home/tester"),
        )
    }

    @Test
    fun profileOverrideAndLegacyPythonProfileGuard() {
        val dir = tempDir()
        try {
            val resolved = DesktopProfile.resolveProfileDir(
                override = dir.toString(),
                os = DesktopOs.WINDOWS,
                env = mapOf("LOCALAPPDATA" to "C:\\Users\\tester\\AppData\\Local"),
                home = "C:\\Users\\tester",
            )
            assertEquals(dir.toAbsolutePath().normalize(), resolved)

            val winEnv = mapOf(
                "APPDATA" to "C:\\Users\\tester\\AppData\\Roaming",
                "LOCALAPPDATA" to "C:\\Users\\tester\\AppData\\Local",
            )
            // Legacy Python profiles (and anything inside them) are forbidden for the unified client.
            for (legacy in listOf(
                "C:\\Users\\tester\\AppData\\Roaming\\xMusic",
                "C:\\Users\\tester\\AppData\\Roaming\\xmusic",
                "C:\\Users\\tester\\AppData\\Roaming\\xMusic\\cache",
                "C:\\Users\\tester\\AppData\\Local\\xMusic",
                "C:\\Users\\tester\\AppData\\Local\\xMusic\\models",
            )) {
                assertTrue(
                    DesktopProfile.isLegacyPythonProfileDir(Paths.get(legacy), DesktopOs.WINDOWS, winEnv),
                    "$legacy must be detected as the legacy Python profile",
                )
                assertFailsWith<IllegalArgumentException>("override $legacy must be rejected") {
                    DesktopProfile.resolveProfileDir(override = legacy, os = DesktopOs.WINDOWS, env = winEnv, home = "C:\\Users\\tester")
                }
            }
            // Similar-looking names that are NOT the legacy profile stay allowed.
            for (allowed in listOf(
                "C:\\Users\\tester\\AppData\\Local\\xMusic-Unified",
                "C:\\Users\\tester\\AppData\\Roaming\\xMusic-Unified",
                "C:\\Users\\tester\\AppData\\Local\\xMusic2",
                "C:\\Users\\tester\\AppData\\Local\\xMusic-Unified\\nested",
            )) {
                assertFalse(
                    DesktopProfile.isLegacyPythonProfileDir(Paths.get(allowed), DesktopOs.WINDOWS, winEnv),
                    "$allowed must not be treated as the legacy profile",
                )
            }
            // macOS/Linux default directories are not legacy profiles either.
            assertFalse(
                DesktopProfile.isLegacyPythonProfileDir(
                    Paths.get("/Users/tester/Library/Application Support/xMusic-Unified"),
                    DesktopOs.MACOS,
                    emptyMap(),
                ),
            )
        } finally {
            deleteRecursively(dir)
        }
    }

    // ---- window size ----

    @Test
    fun windowSizeRestoreDefaultsClampsAndPersists() {
        val dir = tempDir()
        try {
            val file = dir.resolve("prefs.json")
            val prefs = FilePrefs(file)

            // Defaults when absent.
            assertEquals(WindowSize(900, 640), DesktopWindowSize.restore(prefs))

            // Garbage / non-positive values fall back to defaults.
            prefs.put(DesktopWindowSize.PREF_WIDTH, "abc")
            prefs.put(DesktopWindowSize.PREF_HEIGHT, "-10")
            assertEquals(WindowSize(900, 640), DesktopWindowSize.restore(prefs))
            prefs.put(DesktopWindowSize.PREF_WIDTH, "0")
            prefs.put(DesktopWindowSize.PREF_HEIGHT, "")
            assertEquals(WindowSize(900, 640), DesktopWindowSize.restore(prefs))

            // Valid values are restored, out-of-range values are clamped to min/max.
            DesktopWindowSize.save(prefs, 1280, 800)
            assertEquals(WindowSize(1280, 800), DesktopWindowSize.restore(FilePrefs(file)))
            DesktopWindowSize.save(prefs, 100, 100)
            assertEquals(WindowSize(DesktopWindowSize.MIN_WIDTH, DesktopWindowSize.MIN_HEIGHT), DesktopWindowSize.restore(prefs))
            DesktopWindowSize.save(prefs, 99999, 99999)
            assertEquals(WindowSize(DesktopWindowSize.MAX_WIDTH, DesktopWindowSize.MAX_HEIGHT), DesktopWindowSize.restore(prefs))

            // Non-positive save calls are ignored and do not overwrite the previous good value.
            DesktopWindowSize.save(prefs, 1024, 720)
            DesktopWindowSize.save(prefs, 0, 0)
            assertEquals(WindowSize(1024, 720), DesktopWindowSize.restore(FilePrefs(file)))
            // Out-of-range getters clamp as well.
            prefs.put(DesktopWindowSize.PREF_WIDTH, "100")
            prefs.put(DesktopWindowSize.PREF_HEIGHT, "99999")
            assertEquals(WindowSize(DesktopWindowSize.MIN_WIDTH, DesktopWindowSize.MAX_HEIGHT), DesktopWindowSize.restore(prefs))
        } finally {
            deleteRecursively(dir)
        }
    }

    // ---- InMemorySecretStore ----

    @Test
    fun secretStoreIsSessionOnlyAndThreadSafe() {
        val store = InMemorySecretStore()
        assertFalse(store.isPersistent)
        assertNull(store.get())

        store.put("""{"account_id":"a","device_token":"t"}""")
        assertEquals("""{"account_id":"a","device_token":"t"}""", store.get())
        store.clear()
        assertNull(store.get())

        // Concurrent put/get/clear must never throw or corrupt the stored string.
        val threads = 6
        val perThread = 30
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failures = AtomicInteger()
        repeat(threads) { t ->
            Thread({
                try {
                    start.await(5, TimeUnit.SECONDS)
                    for (i in 0 until perThread) {
                        val value = "secret-$t-$i"
                        store.put(value)
                        val seen = store.get()
                        if (seen != null && !seen.startsWith("secret-")) failures.incrementAndGet()
                        if (i % 7 == 0) store.clear()
                    }
                } catch (_: Throwable) {
                    failures.incrementAndGet()
                } finally {
                    done.countDown()
                }
            }, "secret-worker-$t").start()
        }
        start.countDown()
        assertTrue(done.await(15, TimeUnit.SECONDS))
        assertEquals(0, failures.get())
        store.clear()
        assertNull(store.get())
    }

    // ---- DesktopIntegration no-ops ----

    @Test
    fun desktopIntegrationNoopsReportHonestUnavailableCapabilities() {
        val integration = DesktopIntegration.noop()
        assertFalse(integration.isClosed)
        assertFalse(integration.tray.isSupported)
        assertFalse(integration.tray.isInstalled)
        assertFalse(integration.tray.install({}, {}), "no-op tray must not pretend to install")
        assertFalse(integration.hotkeys.isSupported)
        assertFalse(integration.hotkeys.register(mapOf("Space" to {})), "no-op hotkeys must not pretend to register")
        assertFalse(integration.mediaSession.isSupported)
        assertFalse(integration.sleepInhibitor.isSupported)
        assertFalse(integration.sleepInhibitor.acquire("playing"), "no-op sleep inhibitor must not pretend to acquire")
        assertFalse(integration.powerEvents.isSupported)
        assertFalse(integration.powerEvents.start({}, {}), "no-op power monitor must not pretend to start")

        val states = integration.capabilityStates()
        assertEquals(
            setOf(FeatureKey.SYSTEM_TRAY, FeatureKey.GLOBAL_HOTKEYS, FeatureKey.MEDIA_SESSION, FeatureKey.SLEEP_INHIBIT),
            states.keys,
        )
        for ((key, state) in states) {
            assertIs<FeatureState.Unavailable>(state, "$key must be Unavailable")
            assertEquals(ReasonCode.ADAPTER_NOT_WIRED, state.reasonCode, "$key reason")
            assertTrue(state.message.isNotBlank(), "$key needs an explanation")
            assertFalse(state.isUsable)
        }

        // close() is idempotent and marks the integration closed; no-op calls remain safe.
        integration.close()
        assertTrue(integration.isClosed)
        integration.close()
        integration.tray.uninstall()
        integration.hotkeys.unregisterAll()
        integration.mediaSession.update(MediaSessionState(title = "t", artist = "a", playing = true))
        integration.mediaSession.clear()
        integration.sleepInhibitor.release()
        integration.powerEvents.stop()
        assertTrue(integration.isClosed)
    }

    // ---- system-only context snapshot ----

    @Test
    fun desktopContextSnapshotUsesOnlyRealClockAndLeavesSensorsUnknown() {
        val now = 1_800_000_000_000L
        val snap = desktopContextSnapshot(nowUtcMs = now, tzOffsetMin = 180)
        assertTrue(snap.snapshotId.startsWith("snap"))
        assertEquals(now, snap.capturedUtcMs)
        assertEquals(180, snap.tzOffsetMin)
        assertTrue(Regex("""\d{4}-\d{2}-\d{2}""").matches(snap.localDate), "localDate=${snap.localDate}")
        assertTrue(snap.localHour in 0..23)
        assertTrue(snap.localMinute in 0..59)
        assertTrue(snap.dayOfWeek in 1..7)
        assertEquals(snap.dayOfWeek >= 6, snap.isWeekend)
        assertTrue(snap.month in 1..12)
        assertEquals("${snap.localHour / 2}_${if (snap.isWeekend) "we" else "wd"}", snap.cellKey)
        // Device sensors are not available on desktop and must never be fabricated.
        assertTrue(snap.poseMissing)
        assertTrue(snap.lightMissing)
        assertTrue(snap.motionMissing)
        assertTrue(snap.alarmMissing)
        assertTrue(snap.brightnessMissing)
        assertNull(snap.screenBrightness)
        assertNull(snap.minutesToNextAlarm)
    }

    @Test
    fun appLanguageRespectsProfileDirOverrideAndUsesLocalAppData() {
        val dir = tempDir()
        val prevProp = System.getProperty(DesktopProfile.PROFILE_DIR_PROPERTY)
        val prevLang = Lang.current
        try {
            val winLocal = mapOf(
                "LOCALAPPDATA" to "C:\\Users\\tester\\AppData\\Local",
                "APPDATA" to "C:\\Users\\tester\\AppData\\Roaming",
            )
            val defaultFile = AppLanguage.languageFile(
                override = null,
                osName = "Windows 11",
                env = winLocal,
                home = "C:\\Users\\tester",
            )
            assertEquals(
                Paths.get("C:\\Users\\tester\\AppData\\Local", "xMusic-Unified", "language.txt").toFile(),
                defaultFile,
            )
            assertFalse(defaultFile.path.contains("Roaming"))

            System.setProperty(DesktopProfile.PROFILE_DIR_PROPERTY, dir.toString())
            AppLanguage.setChoice("en")
            assertEquals("en", AppLanguage.choice())
            assertEquals("en", Lang.current)
            assertTrue(Files.isRegularFile(dir.resolve("language.txt")))
        } finally {
            if (prevProp == null) System.clearProperty(DesktopProfile.PROFILE_DIR_PROPERTY)
            else System.setProperty(DesktopProfile.PROFILE_DIR_PROPERTY, prevProp)
            Lang.set(prevLang)
            deleteRecursively(dir)
        }
    }

    @Test
    fun desktopCapabilitiesRefreshWhenLanguageChangesAndClipboardIsHeadlessSafe() {
        val prev = Lang.current
        try {
            Lang.set("ru")
            val ruCaps = DesktopGraph.desktopCapabilities(FeatureState.Ready("test"))
            val ruFocus = assertIs<FeatureState.Unavailable>(ruCaps[FeatureKey.FOCUS_LOCAL])
            assertTrue(ruFocus.message.contains("недоступен", ignoreCase = true))

            Lang.set("en")
            val enCaps = DesktopGraph.desktopCapabilities(FeatureState.Ready("test"))
            val enFocus = assertIs<FeatureState.Unavailable>(enCaps[FeatureKey.FOCUS_LOCAL])
            assertTrue(enFocus.message.contains("not available", ignoreCase = true))

            assertFalse(copyToDesktopClipboard(""))
            assertFalse(copyToDesktopClipboard("   "))
        } finally {
            Lang.set(prev)
        }
    }

    @Test
    fun trayTooltipChangesLanguageWithoutPlaybackTick() {
        val song = Song("unicode-track", "Ночная волна 🎵 — очень длинное название трека для проверки ограничения длины подсказки в системном трее")
        val playingUi = PlayerUi(queue = listOf(song), index = 0, playing = true, wantPlay = true)
        val pausedUi = playingUi.copy(playing = false, wantPlay = false)

        val ruPlaying = trayTooltip(playingUi, "ru")
        val enPlaying = trayTooltip(playingUi, "en")
        assertTrue(ruPlaying.startsWith("xMusic — "), ruPlaying)
        assertTrue(ruPlaying.contains("Ночная волна 🎵"), "Unicode title must survive: $ruPlaying")
        assertTrue(ruPlaying.contains("воспроизводится"), ruPlaying)
        assertFalse(ruPlaying.contains("playing"), ruPlaying)
        assertTrue(enPlaying.contains("playing"), enPlaying)
        assertFalse(enPlaying.contains("воспроизводится"), enPlaying)
        assertNotEquals(ruPlaying, enPlaying, "language change must change the tooltip without a playback tick")
        assertTrue(ruPlaying.length <= 120 && enPlaying.length <= 120, "tooltip length bound: ${ruPlaying.length}/${enPlaying.length}")

        // Paused/playing UI state itself is unchanged by tooltip localization.
        assertTrue(playingUi.playing)
        assertTrue(playingUi.wantPlay)
        val ruPaused = trayTooltip(pausedUi, "ru")
        val enPaused = trayTooltip(pausedUi, "en")
        assertTrue(ruPaused.contains("на паузе"), ruPaused)
        assertTrue(enPaused.contains("paused"), enPaused)
        assertFalse(ruPaused.contains("воспроизводится"), ruPaused)
        assertFalse(enPaused.contains("playing"), enPaused)
        assertFalse(pausedUi.playing)
        assertFalse(pausedUi.wantPlay)

        // Remote device name is preserved verbatim in both languages.
        val remoteUi = playingUi.copy(remoteDevice = "Pixel 9 Pro")
        val ruRemote = trayTooltip(remoteUi, "ru")
        val enRemote = trayTooltip(remoteUi, "en")
        assertTrue(ruRemote.contains(" • Pixel 9 Pro"), ruRemote)
        assertTrue(enRemote.contains(" • Pixel 9 Pro"), enRemote)
        assertEquals(ruRemote, enRemote, "remote name is not localized")

        // Empty player only has the app name; title is bounded to 80 chars before the overall 120 cap.
        assertEquals("xMusic", trayTooltip(PlayerUi(), "ru"))
        val asciiLong = PlayerUi(queue = listOf(Song("long", "T".repeat(200))), index = 0, playing = false)
        val bounded = trayTooltip(asciiLong, "en")
        assertTrue(bounded.length <= 120, "bounded tooltip length=${bounded.length}")
        assertFalse(bounded.contains("T".repeat(81)), "title must be truncated to 80 chars")
    }
}
