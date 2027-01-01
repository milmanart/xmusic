package win.milmanart.xmusic.desktop

import com.sun.jna.platform.win32.User32
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.PlayerUi
import win.milmanart.xmusic.player.Progress
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopIntegrationOsTest {
    private fun baseUi(
        playing: Boolean = true,
        wantPlay: Boolean = true,
        current: Boolean = true,
        remoteDevice: String? = null,
        deviceError: Int? = null,
        load: Load = Load.Idle,
    ): PlayerUi = PlayerUi(
        queue = if (current) listOf(Song("t", "Track")) else emptyList(),
        index = if (current) 0 else -1,
        playing = playing,
        wantPlay = wantPlay,
        load = load,
        remoteDevice = remoteDevice,
        audioDeviceError = deviceError,
    )

    @Test
    fun sleepInhibitOnlyWhileLocalAudioReallyPlays() {
        assertTrue(shouldInhibitSleep(baseUi(), remoteActive = false))
        assertFalse(shouldInhibitSleep(baseUi(playing = false), remoteActive = false), "paused")
        assertFalse(shouldInhibitSleep(baseUi(wantPlay = false), remoteActive = false), "paused by user")
        assertFalse(shouldInhibitSleep(baseUi(current = false), remoteActive = false), "no current track")
        assertFalse(shouldInhibitSleep(baseUi(remoteDevice = "Phone"), remoteActive = false), "mirroring a remote device")
        assertFalse(shouldInhibitSleep(baseUi(deviceError = -3), remoteActive = false), "output device failed")
        assertFalse(shouldInhibitSleep(baseUi(load = Load.Resolving), remoteActive = false), "loading/buffering")
        assertFalse(shouldInhibitSleep(baseUi(load = Load.Waiting), remoteActive = false), "waiting for stream")
        assertFalse(shouldInhibitSleep(baseUi(load = Load.Error("x")), remoteActive = false), "load error")
        assertFalse(shouldInhibitSleep(baseUi(), remoteActive = true), "Connect reports remote playback active")
    }

    private class FakeTray : TrayController, AutoCloseable {
        override var isSupported: Boolean = true
        override var isInstalled: Boolean = false
            private set
        var closed = false
        var installs = 0
        var onShow: (() -> Unit)? = null
        var onQuit: (() -> Unit)? = null
        var onTogglePlay: (() -> Unit)? = null
        var onNext: (() -> Unit)? = null
        var onPrev: (() -> Unit)? = null
        var tooltipText: String? = null

        override fun install(
            onShow: () -> Unit,
            onQuit: () -> Unit,
            onTogglePlay: (() -> Unit)?,
            onNext: (() -> Unit)?,
            onPrev: (() -> Unit)?,
        ): Boolean {
            if (!isSupported) return false
            installs++
            this.onShow = onShow
            this.onQuit = onQuit
            this.onTogglePlay = onTogglePlay
            this.onNext = onNext
            this.onPrev = onPrev
            isInstalled = true
            return true
        }

        override fun setTooltip(text: String) { tooltipText = text }

        override fun uninstall() { isInstalled = false }
        override fun close() { closed = true }
    }

    private class FakeHotkeys : GlobalHotkeyManager, AutoCloseable {
        override var isSupported: Boolean = true
        override var isActive: Boolean = false
        override var failureReason: String? = null
        override var failedCombos: List<String> = emptyList()
        var failNext = false
        var unregisters = 0
        var closed = false

        override fun register(bindings: Map<String, () -> Unit>): Boolean {
            if (!isSupported) return false
            if (failNext || bindings.isEmpty()) {
                failureReason = "simulated conflict"
                isActive = false
                return false
            }
            failureReason = null
            isActive = true
            return true
        }

        override fun unregisterAll() {
            unregisters++
            isActive = false
        }

        override fun close() { closed = true }
    }

    private class FakeSleep : SleepInhibitor, AutoCloseable {
        override var isSupported: Boolean = true
        var acquires = 0
        var releases = 0
        var closed = false
        override fun acquire(reason: String): Boolean { acquires++; return true }
        override fun release() { releases++ }
        override fun close() { closed = true }
    }

    private class FakeEngine : AudioEngine {
        val playCalls = AtomicInteger()
        val pauseCalls = AtomicInteger()
        override val version: String = "fake"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no tracks")
        override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) { playCalls.incrementAndGet() }
        override fun pause(fadeMs: Int) { pauseCalls.incrementAndGet() }
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus = EngineStatus(PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0, -1)
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() = Unit
        override fun close() = Unit
    }

    @Test
    fun capabilityStatesRequireRealActivationAndCloseReleasesBridges() {
        val tray = FakeTray()
        val hotkeys = FakeHotkeys()
        val sleep = FakeSleep()
        val integration = DesktopIntegration(tray = tray, hotkeys = hotkeys, sleepInhibitor = sleep)

        var states = integration.capabilityStates()
        val trayBefore = assertIs<FeatureState.Unavailable>(states[FeatureKey.SYSTEM_TRAY])
        assertEquals(ReasonCode.ADAPTER_NOT_WIRED, trayBefore.reasonCode)
        assertFalse(trayBefore.isUsable, "a supported but not installed tray must not claim Ready")
        val hotkeysBefore = assertIs<FeatureState.Unavailable>(states[FeatureKey.GLOBAL_HOTKEYS])
        assertEquals(ReasonCode.DISABLED_BY_USER, hotkeysBefore.reasonCode)
        assertIs<FeatureState.Ready>(states[FeatureKey.SLEEP_INHIBIT])
        val media = assertIs<FeatureState.Unavailable>(states[FeatureKey.MEDIA_SESSION])
        assertEquals(ReasonCode.ADAPTER_NOT_WIRED, media.reasonCode, "SMTC has no verified adapter yet")

        assertTrue(tray.install({}, {}, {}, {}))
        states = integration.capabilityStates()
        assertIs<FeatureState.Ready>(states[FeatureKey.SYSTEM_TRAY])

        hotkeys.failNext = true
        assertFalse(hotkeys.register(mapOf("Ctrl+Alt+Space" to {})))
        val failed = assertIs<FeatureState.Unavailable>(integration.capabilityStates()[FeatureKey.GLOBAL_HOTKEYS])
        assertEquals(ReasonCode.PROBE_FAILED, failed.reasonCode)
        assertTrue(failed.message.contains("simulated conflict"))

        hotkeys.failNext = false
        assertTrue(hotkeys.register(mapOf("Ctrl+Alt+Space" to {})))
        assertIs<FeatureState.Ready>(integration.capabilityStates()[FeatureKey.GLOBAL_HOTKEYS])

        integration.close()
        assertTrue(integration.isClosed)
        assertTrue(tray.closed)
        assertTrue(hotkeys.closed)
        assertTrue(sleep.closed)
        assertTrue(hotkeys.unregisters >= 1)
        assertTrue(sleep.releases >= 1)
        integration.close() // idempotent
        assertEquals(1, tray.installs)
    }

    @Test
    fun releaseModeGraphDefaultsCloseToTrayUntilDisabledAndSmokeStaysIsolated() {
        val dir = Files.createTempDirectory("xmusic-release-tray-graph-test-")
        val smokeDir = Files.createTempDirectory("xmusic-release-smoke-graph-test-")
        try {
            val tray = FakeTray()
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakeEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                integrationFactory = { DesktopIntegration(tray = tray) },
                releaseMode = true,
            )
            try {
                assertTrue(graph.releaseMode)
                assertTrue(graph.isCloseToTrayEnabled())
                assertTrue(tray.install({}, {}, {}, {}))
                assertTrue(graph.shouldHideWindowToTray(trayInstalled = true, windowAvailable = true))
                assertFalse(
                    graph.shouldHideWindowToTray(trayInstalled = false, windowAvailable = true),
                    "without an installed tray the window close must quit",
                )
                graph.prefs.put(DesktopReleaseDefaults.PREF_CLOSE_TO_TRAY, "0")
                assertFalse(graph.isCloseToTrayEnabled())
                assertFalse(graph.shouldHideWindowToTray(trayInstalled = true, windowAvailable = true))
                graph.prefs.put(DesktopReleaseDefaults.PREF_CLOSE_TO_TRAY, "1")
                assertTrue(graph.shouldHideWindowToTray(trayInstalled = true, windowAvailable = true))
            } finally {
                graph.shutdownBlocking()
            }

            // A release-image smoke run must never resolve the production Connect default or hide to tray.
            val smoke = DesktopGraph.create(
                profileDir = smokeDir,
                audioEngineFactory = { FakeEngine() },
                integrationFactory = { DesktopIntegration.noop() },
                smoke = true,
                releaseMode = true,
            )
            try {
                assertIs<DesktopConnectConfig.Disabled>(smoke.connectConfig)
                assertNull(smoke.connect)
                assertFalse(smoke.isCloseToTrayEnabled())
                assertFalse(smoke.shouldHideWindowToTray(trayInstalled = true, windowAvailable = true))
            } finally {
                smoke.shutdownBlocking()
            }
        } finally {
            for (root in listOf(dir, smokeDir)) {
                Files.walk(root).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } }
            }
        }
    }

    @Test
    fun partialHotkeyConflictsReportDegradedAndIgnoreMediaConflicts() {
        val hotkeys = FakeHotkeys()
        val integration = DesktopIntegration(hotkeys = hotkeys)
        assertTrue(hotkeys.register(mapOf("Ctrl+Alt+Space" to {})))
        assertIs<FeatureState.Ready>(integration.capabilityStates()[FeatureKey.GLOBAL_HOTKEYS])

        hotkeys.failedCombos = listOf("MediaNext", "MediaPlayPause")
        assertIs<FeatureState.Ready>(integration.capabilityStates()[FeatureKey.GLOBAL_HOTKEYS])

        hotkeys.failedCombos = listOf("MediaNext", "Ctrl+Alt+V", "VolumeUp")
        val degraded = assertIs<FeatureState.Degraded>(integration.capabilityStates()[FeatureKey.GLOBAL_HOTKEYS])
        assertEquals(ReasonCode.PROBE_FAILED, degraded.reasonCode)
        assertEquals("global-hotkeys", degraded.fallbackDetail)
        assertTrue(degraded.message.contains("Ctrl+Alt+V"))
        assertTrue(degraded.message.contains("VolumeUp"))
        assertFalse(degraded.message.contains("MediaNext"))
        assertTrue(degraded.isUsable)
        integration.close()
    }

    @Test
    fun graphPublishesIntegrationActivationOnlyAfterRealInstall() {
        val dir = Files.createTempDirectory("xmusic-integration-graph-test-")
        try {
            val tray = FakeTray()
            val hotkeys = FakeHotkeys()
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakeEngine() },
                integrationFactory = { DesktopIntegration(tray = tray, hotkeys = hotkeys) },
            )
            try {
                assertFalse(graph.integration.tray.isInstalled)
                assertIs<FeatureState.Unavailable>(graph.capabilities.get(FeatureKey.SYSTEM_TRAY))
                assertTrue(tray.install({}, {}, {}, {}))
                graph.refreshIntegrationCapabilities()
                assertIs<FeatureState.Ready>(graph.capabilities.get(FeatureKey.SYSTEM_TRAY))
                assertTrue(hotkeys.register(mapOf("Ctrl+Alt+Space" to {})))
                graph.refreshIntegrationCapabilities()
                assertIs<FeatureState.Ready>(graph.capabilities.get(FeatureKey.GLOBAL_HOTKEYS))
                graph.onForeground() // must be safe with no Connect and STOPPED playback
            } finally {
                graph.shutdownBlocking()
            }
            assertFalse(tray.isInstalled, "graph shutdown must uninstall the tray")
            assertFalse(hotkeys.isActive, "graph shutdown must unregister hotkeys")
        } finally {
            Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } }
        }
    }

    @Test
    fun windowsSleepInhibitorVerifiesNativelyAcquiresAndReleases() {
        if (DesktopOs.current() != DesktopOs.WINDOWS) return
        val inhibitor = WindowsSleepInhibitor()
        try {
            assertTrue(inhibitor.isSupported, "native SetThreadExecutionState self-test must succeed")
            assertTrue(inhibitor.acquire("test playback"))
            inhibitor.release()
            inhibitor.release() // idempotent
            assertTrue(inhibitor.acquire("second"))
            inhibitor.release()
        } finally {
            inhibitor.close()
        }
        assertFalse(inhibitor.isSupported, "closed inhibitor no longer claims native support")
        assertFalse(inhibitor.acquire("after close"))
        inhibitor.close() // idempotent
    }

    @Test
    fun windowsSleepInhibitorConcurrentCloseAndReleaseRaceDoesNotStall() {
        if (DesktopOs.current() != DesktopOs.WINDOWS) return
        val inhibitor = WindowsSleepInhibitor()
        try {
            assertTrue(inhibitor.isSupported)
            val start = java.util.concurrent.CountDownLatch(1)
            val failures = AtomicInteger()
            val threads = (1..4).map { i ->
                Thread({
                    try {
                        start.await()
                        repeat(20) {
                            inhibitor.acquire("race-$i")
                            inhibitor.release()
                            inhibitor.release()
                        }
                        inhibitor.close()
                    } catch (_: Throwable) {
                        failures.incrementAndGet()
                    }
                }, "sleep-race-$i").apply { isDaemon = true; start() }
            }
            start.countDown()
            for (t in threads) t.join(5_000)
            assertTrue(threads.none { it.isAlive }, "concurrent acquire/release/close stalled")
            assertEquals(0, failures.get(), "concurrent sleep-inhibitor calls must not throw")
        } finally {
            inhibitor.close()
        }
        assertFalse(inhibitor.isSupported)
        assertFalse(inhibitor.acquire("after"))
        inhibitor.release()
    }

    @Test
    fun hotkeyParserHandlesModifiersAndRejectsUnsafeCombos() {
        assertEquals(HotkeySpec(0x0001 or 0x0002, 0x20), parseHotkey("Ctrl+Alt+Space"))
        assertEquals(HotkeySpec(0x0002 or 0x0004, 0x78), parseHotkey("ctrl+shift+f9"))
        assertEquals(HotkeySpec(0x0001 or 0x0002, 0x27), parseHotkey("Ctrl+Alt+Right"))
        assertEquals(HotkeySpec(0x0001 or 0x0002, 0xB3), parseHotkey("Ctrl+Alt+MediaPlayPause"))
        assertEquals(HotkeySpec(0x0008 or 0x0002, 'K'.code), parseHotkey("Win+Ctrl+k"))
        assertFalse(parseHotkey("Ctrl+Alt+Space").let { it == null || (it.modifiers and 0x4000) != 0 })

        assertEquals(null, parseHotkey("Space"), "plain key without modifier must be rejected")
        assertEquals(null, parseHotkey("Ctrl+Alt+Bogus"))
        assertEquals(null, parseHotkey("Ctrl+Alt+A+B"))
        assertEquals(null, parseHotkey("Ctrl+Alt+F25"))
        assertEquals(null, parseHotkey(""))
        assertEquals(null, parseHotkey("Ctrl"))

        val prefs = object : Prefs {
            private val values = LinkedHashMap<String, String>()
            override fun get(key: String): String? = values[key]
            override fun put(key: String, value: String?) {
                if (value == null) values.remove(key) else values[key] = value
            }
        }
        val policy = DesktopHotkeyPolicy.load(prefs)
        assertTrue("Ctrl+Alt+V" in policy.bindings.values, "policy default instrumental binding must exist")
        val registration = DesktopHotkeyPolicy.buildRegistrationMap(policy, {}, {}, {}, {}, {}, {})
        for (combo in registration.keys) {
            assertNotNull(parseHotkey(combo), "policy hotkey must parse: $combo")
        }
    }

    @Test
    fun windowsGlobalHotkeysRegisterDispatchCallbackAndRefuseConflicts() {
        if (DesktopOs.current() != DesktopOs.WINDOWS) return
        // Find a free Ctrl+Alt+Shift+Fn combo so the test never collides with common system shortcuts.
        val combos = (9..12).map { "Ctrl+Alt+Shift+F$it" }
        var chosen: String? = null
        for (combo in combos) {
            val spec = assertNotNull(parseHotkey(combo))
            val id = 0x7A00 + combo.last().code
            val taken = User32.INSTANCE.RegisterHotKey(null, id, spec.modifiers or 0x4000, spec.vk)
            if (taken) {
                User32.INSTANCE.UnregisterHotKey(null, id)
                chosen = combo
                break
            }
        }
        val combo = assertNotNull(chosen, "no free test hotkey combo among $combos")

        val manager = WindowsGlobalHotkeys()
        val second = WindowsGlobalHotkeys()
        try {
            assertTrue(manager.isSupported)
            assertFalse(manager.register(mapOf("Space" to {})), "invalid combo must fail before touching Win32")
            assertFalse(manager.isActive)
            assertNotNull(manager.failureReason)

            val fired = AtomicInteger()
            assertTrue(manager.register(mapOf(combo to { fired.incrementAndGet() })), "register failed: ${manager.failureReason}")
            assertTrue(manager.isActive)
            assertEquals(null, manager.failureReason)
            assertTrue(manager.postHotkeyForTest(1), "test hook must post WM_HOTKEY to the message-loop thread")
            val deadline = System.nanoTime() + 2_000_000_000L
            while (fired.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10)
            assertEquals(1, fired.get(), "WM_HOTKEY callback must be dispatched on the message-loop thread")

            // Another manager cannot take the same global combo; it must fail cleanly and leave the first active.
            assertFalse(second.register(mapOf(combo to {})), "duplicate global hotkey must be refused")
            assertFalse(second.isActive)
            assertNotNull(second.failureReason)
            assertTrue(manager.isActive)

            manager.unregisterAll()
            assertFalse(manager.isActive)
            // After unregistration the combo is free again.
            assertTrue(second.register(mapOf(combo to {})), "combo must be reusable after unregister: ${second.failureReason}")
            assertTrue(second.isActive)
            second.unregisterAll()
            assertFalse(second.isActive)

            // Rapid register/unregister cycles must not stall or let an old worker clobber a new registration.
            repeat(5) { cycle ->
                manager.unregisterAll()
                assertFalse(manager.isActive)
                assertTrue(
                    manager.register(mapOf(combo to { fired.incrementAndGet() })),
                    "rapid cycle $cycle register failed: ${manager.failureReason}",
                )
                assertTrue(manager.isActive)
                val before = fired.get()
                assertTrue(manager.postHotkeyForTest(1), "rapid cycle $cycle post failed")
                val cycleDeadline = System.nanoTime() + 1_500_000_000L
                while (fired.get() == before && System.nanoTime() < cycleDeadline) Thread.sleep(5)
                assertEquals(before + 1, fired.get(), "rapid cycle $cycle callback missing")
            }
        } finally {
            manager.close()
            second.close()
        }
        assertFalse(manager.isActive)
        assertFalse(second.isActive)
    }

    @Test
    fun trayControllerInstallsAndUninstallsWhenDesktopTrayExists() {
        val tray = AwtTrayController()
        val integration = DesktopIntegration(tray = tray)
        try {
            if (tray.isSupported) {
                assertTrue(tray.install({}, {}, {}, {}), "AWT tray installation should succeed on a desktop session")
                assertTrue(tray.isInstalled)
                assertIs<FeatureState.Ready>(integration.capabilityStates()[FeatureKey.SYSTEM_TRAY])
                tray.uninstall()
                assertFalse(tray.isInstalled)
                val state = assertIs<FeatureState.Unavailable>(integration.capabilityStates()[FeatureKey.SYSTEM_TRAY])
                assertEquals(ReasonCode.ADAPTER_NOT_WIRED, state.reasonCode)
            } else {
                assertFalse(tray.install({}, {}, {}, {}), "headless/no-tray environment must not pretend to install")
                assertFalse(tray.isInstalled)
                val state = assertIs<FeatureState.Unavailable>(integration.capabilityStates()[FeatureKey.SYSTEM_TRAY])
                assertEquals(ReasonCode.ADAPTER_NOT_WIRED, state.reasonCode)
            }
        } finally {
            integration.close()
        }
        assertFalse(tray.isInstalled)
    }

    @Test
    fun mediaSessionStateMapsTrackAndQuantisesPosition() {
        assertEquals(null, mediaSessionState(PlayerUi(), Progress()), "nothing loaded -> clear")
        val song = Song(
            videoId = "vid-1",
            title = "Track",
            artists = listOf("Artist A", "Artist B"),
            durationMs = 200_000L,
            thumb = "https://example.test/thumb.jpg",
        )
        val ui = PlayerUi(
            queue = listOf(song),
            index = 0,
            playing = true,
            wantPlay = true,
            load = Load.Idle,
        )
        val state = assertNotNull(mediaSessionState(ui, Progress(positionMs = 61_900L, durationMs = 0L)))
        assertEquals("Track", state.title)
        assertEquals("Artist A, Artist B", state.artist)
        assertTrue(state.playing)
        assertEquals(61_000L, state.positionMs, "position is quantised to whole seconds")
        assertEquals(200_000L, state.durationMs, "falls back to the song duration while the stream metadata is empty")
        assertEquals("vid-1", state.videoId)
        assertEquals("https://example.test/thumb.jpg", state.artworkUrl)
        assertEquals(
            null,
            assertNotNull(
                mediaSessionState(ui.copy(queueContext = "downloads"), Progress(positionMs = 61_900L, durationMs = 0L)),
            ).artworkUrl,
            "downloads-context media session must never project remote artwork",
        )

        // Position is clamped to the duration; a paused track reports paused even if the engine flag is stale.
        val clamped = assertNotNull(
            mediaSessionState(ui.copy(playing = false), Progress(positionMs = 999_000L, durationMs = 120_000L)),
        )
        assertEquals(120_000L, clamped.positionMs)
        assertEquals(120_000L, clamped.durationMs)
        assertFalse(clamped.playing, "paused track must not report playing")
        val wantPlayOff = assertNotNull(mediaSessionState(ui.copy(wantPlay = false), Progress(positionMs = 1_000L, durationMs = 10_000L)))
        assertFalse(wantPlayOff.playing)

        // Identical player state maps to the same payload (distinctUntilChanged in the graph relies on it).
        val pr = Progress(positionMs = 61_100L, durationMs = 200_000L)
        assertEquals(mediaSessionState(ui, pr), mediaSessionState(ui, pr.copy(atMs = 12345L)))

        // canNext follows the shared PlayerBar predicate for repeat/shuffle and single/two-track queues.
        assertFalse(state.canNext, "single track with repeat off has no next")
        val single = ui.copy(queue = listOf(song), index = 0)
        val singleState = assertNotNull(mediaSessionState(single, pr))
        assertFalse(singleState.canNext, "single track with repeat off has no next")
        val twoTracks = ui.copy(queue = listOf(song, song.copy(videoId = "vid-2")), index = 0)
        assertTrue(assertNotNull(mediaSessionState(twoTracks, pr)).canNext, "second track available with repeat off")
        val repeatAll = assertNotNull(mediaSessionState(single.copy(repeat = "all"), pr))
        assertTrue(repeatAll.canNext, "repeat=all always allows next")
        // M3/W1-B: Next is disabled under repeat=one because Player.nextNow() is a no-op for it (no dead button).
        assertFalse(
            assertNotNull(mediaSessionState(single.copy(repeat = "one"), pr)).canNext,
            "repeat=one has no next action",
        )
        val twoLast = ui.copy(queue = listOf(song, song.copy(videoId = "vid-2")), index = 1)
        assertFalse(assertNotNull(mediaSessionState(twoLast, pr)).canNext, "last track of two with repeat off")
        assertTrue(assertNotNull(mediaSessionState(twoLast.copy(repeat = "all"), pr)).canNext)
        assertFalse(assertNotNull(mediaSessionState(twoLast.copy(repeat = "one"), pr)).canNext)
        assertTrue(assertNotNull(mediaSessionState(twoLast.copy(shuffle = true), pr)).canNext, "shuffle two tracks")
        assertFalse(
            assertNotNull(mediaSessionState(single.copy(shuffle = true), pr)).canNext,
            "shuffle one track cannot advance",
        )
    }

    @Test
    fun mediaSessionStateReturnsNullWhenRemoteDeviceActive() {
        val song = Song(videoId = "vid-remote", title = "Remote Track", durationMs = 120_000L)
        val localUi = PlayerUi(
            queue = listOf(song),
            index = 0,
            playing = true,
            wantPlay = true,
            load = Load.Idle,
        )
        val progress = Progress(positionMs = 5_000L, durationMs = 120_000L)
        assertNotNull(mediaSessionState(localUi, progress), "local playback must publish to SMTC")
        assertNull(
            mediaSessionState(localUi.copy(remoteDevice = "Phone"), progress),
            "remote playback on another device must clear SMTC instead of publishing it",
        )
        // Also guarded when nothing is loaded locally.
        assertNull(mediaSessionState(PlayerUi(remoteDevice = "Phone"), Progress()))
    }

    @Test
    fun graphStartsPowerMonitorAndPushesMediaSessionClears() {
        val dir = Files.createTempDirectory("xmusic-power-graph-test-")
        val media = object : MediaSessionBridge {
            override val isSupported: Boolean = true
            val clears = AtomicInteger()
            val updates = AtomicInteger()
            override fun update(state: MediaSessionState) { updates.incrementAndGet() }
            override fun clear() { clears.incrementAndGet() }
        }
        val power = object : PowerEventMonitor {
            // Real monitors report their running state, not platform support: false until start() succeeds.
            @Volatile private var running = false
            override val isSupported: Boolean get() = running
            var started = false
            var stopped = 0
            var onSuspend: (() -> Unit)? = null
            var onResume: (() -> Unit)? = null
            override fun start(onSuspend: () -> Unit, onResume: () -> Unit): Boolean {
                this.onSuspend = onSuspend
                this.onResume = onResume
                started = true
                running = true
                return true
            }
            override fun stop() {
                stopped++
                running = false
            }
        }
        val graph = DesktopGraph.create(
            profileDir = dir,
            audioEngineFactory = { FakeEngine() },
            integrationFactory = { DesktopIntegration(mediaSession = media, powerEvents = power) },
        )
        try {
            assertTrue(power.started, "power monitor must be started by the graph")
            assertTrue(graph.powerEventsActive)
            assertNotNull(power.onSuspend)
            assertNotNull(power.onResume)
            val deadline = System.nanoTime() + 2_000_000_000L
            while (media.clears.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue(media.clears.get() >= 1, "empty player must clear the OS media session")
            // Suspend and resume callbacks must be safe with idle playback and no Connect session.
            power.onSuspend?.invoke()
            power.onResume?.invoke()
        } finally {
            graph.shutdownBlocking()
        }
        assertFalse(graph.powerEventsActive)
        assertTrue(power.stopped >= 1, "graph shutdown must stop the power monitor")
        assertTrue(media.clears.get() >= 2, "integration.close() clears the media session")
        Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } }
    }

    @Test
    fun windowsPowerEventsReceivesSynthesizedSuspendAndResumeBroadcasts() {
        if (DesktopOs.current() != DesktopOs.WINDOWS) return
        val monitor = WindowsPowerEvents()
        val suspends = AtomicInteger()
        val resumes = AtomicInteger()
        try {
            assertFalse(monitor.isSupported, "not supported before the hidden window exists")
            assertTrue(monitor.start({ suspends.incrementAndGet() }, { resumes.incrementAndGet() }))
            assertTrue(monitor.isSupported)
            assertTrue(monitor.postPowerBroadcastForTest(WindowsPowerEvents.PBT_APMSUSPEND))
            val d1 = System.nanoTime() + 2_000_000_000L
            while (suspends.get() == 0 && System.nanoTime() < d1) Thread.sleep(10)
            assertEquals(1, suspends.get(), "PBT_APMSUSPEND must reach the window proc callback")

            // A duplicate suspend inside the debounce window is collapsed.
            assertTrue(monitor.postPowerBroadcastForTest(WindowsPowerEvents.PBT_APMSUSPEND))
            Thread.sleep(150)
            assertEquals(1, suspends.get(), "duplicate suspend in the debounce window is ignored")

            assertTrue(monitor.postPowerBroadcastForTest(WindowsPowerEvents.PBT_APMRESUMEAUTOMATIC))
            assertTrue(monitor.postPowerBroadcastForTest(WindowsPowerEvents.PBT_APMRESUMESUSPEND))
            val d2 = System.nanoTime() + 2_000_000_000L
            while (resumes.get() == 0 && System.nanoTime() < d2) Thread.sleep(10)
            assertEquals(1, resumes.get(), "RESUME_AUTOMATIC + RESUME_SUSPEND burst yields one resume callback")

            // After the debounce window another suspend is delivered again.
            Thread.sleep(WindowsPowerEvents.DEBOUNCE_MS + 100)
            assertTrue(monitor.postPowerBroadcastForTest(WindowsPowerEvents.PBT_APMSUSPEND))
            val d3 = System.nanoTime() + 2_000_000_000L
            while (suspends.get() < 2 && System.nanoTime() < d3) Thread.sleep(10)
            assertEquals(2, suspends.get(), "a later suspend after the debounce window is delivered")
        } finally {
            monitor.stop()
        }
        assertFalse(monitor.isSupported, "stopped monitor no longer claims support")
        assertFalse(monitor.postPowerBroadcastForTest(WindowsPowerEvents.PBT_APMSUSPEND))
        monitor.stop() // idempotent

        // Restarting after stop must create a fresh window/class and work again.
        assertTrue(monitor.start({}, {}))
        assertTrue(monitor.isSupported)
        monitor.close()
        assertFalse(monitor.isSupported)
    }

    private fun powerResumeCountOf(graph: DesktopGraph): Long? {
        val cls = graph.javaClass
        val getter = cls.declaredMethods.firstOrNull { it.name.startsWith("getPowerResumeCount") }
        if (getter != null) {
            runCatching { getter.isAccessible = true }
            return (runCatching { getter.invoke(graph) }.getOrNull() as? Number)?.toLong()
        }
        val field = cls.declaredFields.firstOrNull { it.name == "powerResumeCount" }
        if (field != null) {
            runCatching { field.isAccessible = true }
            return (runCatching { field.get(graph) }.getOrNull() as? Number)?.toLong()
        }
        return null
    }

    private fun awaitTrue(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    @Test
    fun windowsPowerEventsStartThroughDesktopGraph() {
        if (DesktopOs.current() != DesktopOs.WINDOWS) return
        val dir = Files.createTempDirectory("xmusic-power-real-graph-test-")
        val engine = FakeEngine()
        val monitor = WindowsPowerEvents()
        try {
            assertFalse(monitor.isSupported, "monitor must be inactive before the graph starts it")
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { engine },
                integrationFactory = { DesktopIntegration(powerEvents = monitor) },
            )
            try {
                assertTrue(monitor.isSupported, "graph must start the real power monitor without a readiness precondition")
                assertTrue(graph.powerEventsActive)
                val resumeBefore = assertNotNull(
                    powerResumeCountOf(graph),
                    "DesktopGraph must expose powerResumeCount after W8 integration",
                )

                // Accepted suspend pauses local playback and never starts it.
                assertTrue(monitor.postPowerBroadcastForTest(WindowsPowerEvents.PBT_APMSUSPEND))
                assertTrue(
                    awaitTrue(2_000) { engine.pauseCalls.get() >= 1 && !graph.player.ui.value.wantPlay },
                    "accepted suspend must pause local playback",
                )
                assertEquals(resumeBefore, powerResumeCountOf(graph), "suspend must not bump the resume counter")

                // Accepted resume refreshes network/Connect and bumps the graph resume counter; playback stays paused.
                assertTrue(monitor.postPowerBroadcastForTest(WindowsPowerEvents.PBT_APMRESUMEAUTOMATIC))
                assertTrue(
                    awaitTrue(2_000) { (powerResumeCountOf(graph) ?: 0L) > resumeBefore },
                    "accepted resume must reach the graph resume callback",
                )
                assertEquals(resumeBefore + 1L, powerResumeCountOf(graph))
                assertEquals(0, engine.playCalls.get(), "resume must never auto-play")
                assertFalse(graph.player.ui.value.wantPlay, "paused playback must stay paused across resume")
            } finally {
                graph.shutdownBlocking()
            }
            assertFalse(graph.powerEventsActive)
            assertFalse(monitor.isSupported, "graph shutdown must stop the real power monitor")
            assertFalse(monitor.postPowerBroadcastForTest(WindowsPowerEvents.PBT_APMSUSPEND))
            monitor.stop() // idempotent
        } finally {
            runCatching { monitor.stop() }
            Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } }
        }
    }

    @Test
    fun debounceOnlyCollapsesConsecutiveEquivalentEvents() {
        val debounce = WindowsPowerEvents.PowerDebounce()
        val t0 = 10_000L
        assertFalse(debounce.accept(0x7777, t0), "unknown codes are ignored")
        // S, S, Rauto, Rsuspend, Rcritical, S within 1 s -> S, R, S
        assertTrue(debounce.accept(WindowsPowerEvents.PBT_APMSUSPEND, t0))
        assertFalse(debounce.accept(WindowsPowerEvents.PBT_APMSUSPEND, t0 + 100))
        assertTrue(debounce.accept(WindowsPowerEvents.PBT_APMRESUMEAUTOMATIC, t0 + 200))
        assertFalse(debounce.accept(WindowsPowerEvents.PBT_APMRESUMESUSPEND, t0 + 300))
        assertFalse(debounce.accept(WindowsPowerEvents.PBT_APMRESUMECRITICAL, t0 + 700))
        assertTrue(debounce.accept(WindowsPowerEvents.PBT_APMSUSPEND, t0 + 800))

        // Boundary: same kind accepted exactly at DEBOUNCE_MS since the last accepted event; rejected events do
        // not advance the last accepted timestamp.
        val lastAccepted = t0 + 800
        assertFalse(debounce.accept(WindowsPowerEvents.PBT_APMSUSPEND, lastAccepted + WindowsPowerEvents.DEBOUNCE_MS - 1))
        assertTrue(debounce.accept(WindowsPowerEvents.PBT_APMSUSPEND, lastAccepted + WindowsPowerEvents.DEBOUNCE_MS))
        assertFalse(debounce.accept(WindowsPowerEvents.PBT_APMSUSPEND, lastAccepted + WindowsPowerEvents.DEBOUNCE_MS + 10))
        assertTrue(
            debounce.accept(
                WindowsPowerEvents.PBT_APMSUSPEND,
                lastAccepted + 2 * WindowsPowerEvents.DEBOUNCE_MS,
            ),
        )

        // Restart: the per-start debounce state resets so a fresh start accepts its first event immediately.
        val restarted = PowerDebounce()
        assertTrue(restarted.accept(WindowsPowerEvents.PBT_APMSUSPEND, t0 + 1))

        if (DesktopOs.current() == DesktopOs.WINDOWS) {
            val monitor = WindowsPowerEvents()
            val suspends = AtomicInteger()
            try {
                assertTrue(monitor.start({ suspends.incrementAndGet() }, {}))
                assertTrue(monitor.postPowerBroadcastForTest(WindowsPowerEvents.PBT_APMSUSPEND))
                assertTrue(awaitTrue(2_000) { suspends.get() == 1 })
                monitor.stop()
                assertFalse(monitor.isSupported)
                assertTrue(monitor.start({ suspends.incrementAndGet() }, {}))
                assertTrue(monitor.postPowerBroadcastForTest(WindowsPowerEvents.PBT_APMSUSPEND))
                assertTrue(
                    awaitTrue(800) { suspends.get() == 2 },
                    "restarted monitor must accept the first suspend immediately (fresh debounce)",
                )
                assertEquals(2, suspends.get())
            } finally {
                monitor.stop()
            }
        }
    }

    /**
     * Guards the real-DLL tests: on non-Windows they are skipped; an explicitly required DLL (configured via
     * -PsmtcDir or Gradle's default-location check) must exist and load; an optional genuinely absent DLL is skipped;
     * a present/configured DLL that fails to load must fail the test.
     */
    private fun requireRealSmtcOrSkip(): Boolean {
        if (DesktopOs.current() != DesktopOs.WINDOWS) return false
        val required = System.getProperty("xmusic.smtc.required") == "true"
        val dir = System.getProperty("xmusic.smtc.dir")?.trim()?.takeIf { it.isNotEmpty() }
        val dll = dir?.let { File(it, "win_smtc.dll") }
        val present = dll?.isFile == true
        if (required) {
            assertNotNull(dll, "xmusic.smtc.dir must be configured when native SMTC is required")
            assertTrue(dll.isFile, "required win_smtc.dll is missing at ${dll.absolutePath}")
        }
        if (!present && !required) {
            val loadable = runCatching { SmtcNative.ensureLoaded() }.isSuccess
            if (!loadable) return false // genuinely absent optional DLL
        }
        val loaded = runCatching { SmtcNative.ensureLoaded() }
        assertTrue(
            loaded.isSuccess,
            "win_smtc.dll must load when present/configured (${loaded.exceptionOrNull()?.let { it::class.simpleName }})",
        )
        return true
    }

    private fun awaitApplied(bridge: WindowsSmtcBridge, timeoutMs: Long = 4_000L, predicate: (LongArray) -> Boolean): LongArray {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        var last = bridge.appliedForTest()
        while (!predicate(last) && System.nanoTime() < deadline) {
            Thread.sleep(10)
            last = bridge.appliedForTest()
        }
        assertTrue(predicate(last), "SMTC applied observation not reached: ${last.toList()}")
        return last
    }

    @Test
    fun windowsSmtcBridgeCreatesRealSessionUpdatesClearsAndDispatchesButtons() {
        if (!requireRealSmtcOrSkip()) return
        val bridge = WindowsSmtcBridge()
        try {
            assertTrue(bridge.isSupported, "SMTC native session must be created (load/init failure must fail the test)")
            assertEquals("SMTC", bridge.label)
            val events = CopyOnWriteArrayList<String>()
            val callbackThreads = CopyOnWriteArrayList<Thread>()
            val caller = Thread.currentThread()
            assertTrue(
                bridge.bindButtons(
                    onPlay = { callbackThreads += Thread.currentThread(); events += "play" },
                    onPause = { callbackThreads += Thread.currentThread(); events += "pause" },
                    onNext = { callbackThreads += Thread.currentThread(); events += "next" },
                    onPrev = { callbackThreads += Thread.currentThread(); events += "prev" },
                    onSeek = { ms -> callbackThreads += Thread.currentThread(); events += "seek:$ms" },
                ),
            )
            val syntheticButtons = listOf(
                0 to 0L,
                1 to 0L,
                2 to 0L,
                3 to 0L,
                4 to 0L,
                5 to 61_000L,
                5 to -5L, // negative seek ignored by the Kotlin handler
                99 to 0L, // unknown code ignored
            )
            var expectedCallbacks = 0L
            for ((code, value) in syntheticButtons) {
                bridge.simulateButtonForTest(code, value)
                expectedCallbacks += 1
                awaitApplied(bridge) { it[4] >= expectedCallbacks }
            }
            assertEquals(listOf("play", "pause", "pause", "next", "prev", "seek:61000"), events.toList())
            assertTrue(callbackThreads.isNotEmpty(), "synthetic buttons must reach the Java callback")
            assertTrue(
                callbackThreads.all { it != caller },
                "native button callbacks must run on a native thread, not the calling test thread",
            )

            // Real WinRT Update/Clear calls on the STA worker; await each successful applied observation before
            // issuing the next operation so coalescing cannot hide an operation.
            bridge.update(
                MediaSessionState(
                    title = "Track",
                    artist = "Artist",
                    playing = true,
                    positionMs = 61_000L,
                    durationMs = 200_000L,
                    artworkUrl = "https://example.test/thumb.jpg",
                ),
            )
            awaitApplied(bridge) { it[0] == 1L && it[2] == 1L }

            bridge.update(
                MediaSessionState(
                    title = "Track",
                    artist = "Artist",
                    playing = false,
                    positionMs = 62_000L,
                    durationMs = 200_000L,
                ),
            )
            awaitApplied(bridge) { it[0] == 2L && it[2] == 1L }

            bridge.update(MediaSessionState()) // empty metadata clears the session
            awaitApplied(bridge) { it[1] == 1L && it[2] == 0L }

            bridge.clear()
            val cleared = awaitApplied(bridge) { it[1] == 2L && it[2] == 0L }
            assertEquals(2L, cleared[0], "clear must not count as an apply")
            assertTrue(bridge.isSupported, "session must stay alive across updates")

            val integration = DesktopIntegration(mediaSession = bridge)
            val state = assertIs<FeatureState.Ready>(integration.capabilityStates()[FeatureKey.MEDIA_SESSION])
            assertEquals("SMTC", state.detail)
            integration.close()
        } finally {
            bridge.close()
        }
        assertFalse(bridge.isSupported, "closed bridge no longer claims support")
        assertTrue(bridge.teardownComplete, "close must complete native teardown")
        bridge.update(MediaSessionState(title = "x", artist = "y"))
        bridge.clear()
        bridge.close() // idempotent
    }

    @Test
    fun artworkClearThenNoArtworkResetsThumbnail() {
        if (!requireRealSmtcOrSkip()) return
        val bridge = WindowsSmtcBridge()
        try {
            assertTrue(bridge.isSupported)
            bridge.update(
                MediaSessionState(
                    title = "Art",
                    artist = "Artist",
                    playing = true,
                    positionMs = 1_000L,
                    durationMs = 10_000L,
                    artworkUrl = "https://example.test/thumb.jpg",
                ),
            )
            val withArt = awaitApplied(bridge) { it[0] == 1L && it[2] == 1L }
            assertEquals(1L, withArt[3], "track with artwork must expose a non-null display thumbnail")

            bridge.clear()
            val afterClear = awaitApplied(bridge) { it[1] == 1L && it[2] == 0L && it[3] == 0L }
            assertEquals(0L, afterClear[3], "clear must reset the display updater thumbnail")

            bridge.update(
                MediaSessionState(
                    title = "NoArt",
                    artist = "Artist",
                    playing = true,
                    positionMs = 2_000L,
                    durationMs = 10_000L,
                    artworkUrl = null,
                ),
            )
            val noArt = awaitApplied(bridge) { it[0] == 2L && it[2] == 1L }
            assertEquals(0L, noArt[3], "no-artwork update after clear must set the thumbnail to null")
        } finally {
            bridge.close()
        }
        assertTrue(bridge.teardownComplete)
    }

    @Test
    fun lateSmtcButtonsIgnoredDuringRemoteAndAfterClose() {
        // Native update failure marks the bridge unsupported and ignores every late button (no takeover).
        val buttonCalls = AtomicInteger()
        val failingUpdate = object : SmtcCalls {
            override fun create(callback: WindowsSmtcBridge): Long = 55L
            override fun update(handle: Long, state: MediaSessionState): Boolean = false
            override fun clear(handle: Long) = Unit
            override fun button(handle: Long, code: Int, value: Long) { buttonCalls.incrementAndGet() }
            override fun destroy(handle: Long): Boolean = true
        }
        val bridge = WindowsSmtcBridge(failingUpdate)
        val invoked = AtomicInteger()
        try {
            assertTrue(bridge.isSupported)
            assertTrue(bridge.bindButtons({ invoked.incrementAndGet() }, { invoked.incrementAndGet() },
                { invoked.incrementAndGet() }, { invoked.incrementAndGet() }, { invoked.incrementAndGet() }))
            bridge.update(MediaSessionState(title = "T", artist = "A", playing = true))
            assertFalse(bridge.isSupported, "rejected native update must drop support")
            for (code in 0..5) bridge.onButton(code, 5_000L)
            for (code in 0..5) bridge.simulateButtonForTest(code, 5_000L)
            assertEquals(0, invoked.get(), "late buttons after a native failure must not reach the player")
            assertEquals(0, buttonCalls.get(), "failed bridge must not enqueue more native buttons")
        } finally {
            bridge.close()
        }
        assertFalse(bridge.isSupported)

        // Clear failure also drops support and ignores later buttons.
        val failingClear = object : SmtcCalls {
            override fun create(callback: WindowsSmtcBridge): Long = 56L
            override fun update(handle: Long, state: MediaSessionState): Boolean = true
            override fun clear(handle: Long) { throw IllegalStateException("native clear failed") }
            override fun button(handle: Long, code: Int, value: Long) = Unit
            override fun destroy(handle: Long): Boolean = true
        }
        val bridge2 = WindowsSmtcBridge(failingClear)
        try {
            assertTrue(bridge2.bindButtons({ invoked.incrementAndGet() }, { invoked.incrementAndGet() },
                { invoked.incrementAndGet() }, { invoked.incrementAndGet() }, { invoked.incrementAndGet() }))
            bridge2.clear()
            assertFalse(bridge2.isSupported, "failed native clear must drop support")
            for (code in 0..5) bridge2.onButton(code, 999L)
            assertEquals(0, invoked.get())
        } finally {
            bridge2.close()
        }

        // Remote playback (mirror or Connect remoteActive) keeps the OS session empty.
        val remoteSong = Song("remote-1", "Remote")
        assertNull(mediaSessionState(PlayerUi(queue = listOf(remoteSong), index = 0, playing = true, wantPlay = true, remoteDevice = "Phone"), Progress()))
        // Graph callbacks captured before shutdown stay harmless after close.
        val callbacks = arrayOfNulls<() -> Unit>(4)
        val media = object : MediaSessionBridge {
            override val isSupported: Boolean = true
            override fun bindButtons(onPlay: () -> Unit, onPause: () -> Unit, onNext: () -> Unit, onPrev: () -> Unit, onSeek: (Long) -> Unit): Boolean {
                callbacks[0] = onPlay; callbacks[1] = onPause; callbacks[2] = onNext; callbacks[3] = onPrev
                return true
            }
            override fun update(state: MediaSessionState) = Unit
            override fun clear() = Unit
        }
        val engine = FakeEngine()
        val dir = Files.createTempDirectory("xmusic-smtc-late-test-")
        val graph = DesktopGraph.create(
            profileDir = dir,
            audioEngineFactory = { engine },
            integrationFactory = { DesktopIntegration(mediaSession = media) },
        )
        try {
            assertTrue(callbacks.all { it != null }, "graph must bind all media buttons")
            callbacks.forEach { it?.invoke() }
        } finally {
            graph.shutdownBlocking()
        }
        val playsBefore = engine.playCalls.get()
        val pausesBefore = engine.pauseCalls.get()
        callbacks.forEach { it?.invoke() }
        assertEquals(playsBefore, engine.playCalls.get(), "late callbacks after graph close must not play")
        assertEquals(pausesBefore, engine.pauseCalls.get(), "late callbacks after graph close must not pause")
        Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } }
    }

    @Test
    fun absentSmtcLibraryReportsUnavailable() {
        if (DesktopOs.current() != DesktopOs.WINDOWS) return
        val failingCalls = object : SmtcCalls {
            override fun create(callback: WindowsSmtcBridge): Long =
                throw UnsatisfiedLinkError("simulated absent win_smtc.dll")

            override fun update(handle: Long, state: MediaSessionState): Boolean = error("must not be called")
            override fun clear(handle: Long) = error("must not be called")
            override fun button(handle: Long, code: Int, value: Long) = error("must not be called")
            override fun destroy(handle: Long): Boolean = error("must not be called")
        }
        val bridge = WindowsSmtcBridge(failingCalls)
        try {
            assertFalse(bridge.isSupported)
            assertTrue(bridge.teardownComplete)
            val integration = DesktopIntegration(mediaSession = bridge)
            val state = assertIs<FeatureState.Unavailable>(integration.capabilityStates()[FeatureKey.MEDIA_SESSION])
            assertEquals(ReasonCode.ADAPTER_NOT_WIRED, state.reasonCode)
            assertFalse(bridge.bindButtons({}, {}, {}, {}, {}))
            bridge.update(MediaSessionState(title = "x", artist = "y"))
            bridge.clear()
            bridge.simulateButtonForTest(0)
        } finally {
            bridge.close()
        }
        assertTrue(bridge.teardownComplete)

        // The injected failure must not have poisoned the process-wide native loader.
        val required = System.getProperty("xmusic.smtc.required") == "true"
        val dir = System.getProperty("xmusic.smtc.dir")?.trim()?.takeIf { it.isNotEmpty() }
        val dllPresent = dir?.let { File(it, "win_smtc.dll").isFile } == true
        if (required || dllPresent) {
            val loaded = runCatching { SmtcNative.ensureLoaded() }
            assertTrue(loaded.isSuccess, "injected failure must not poison SmtcNative.ensureLoaded")
            val real = WindowsSmtcBridge()
            try {
                assertTrue(real.isSupported, "real native bridge must still create a session after the injected failure")
            } finally {
                real.close()
            }
            assertTrue(real.teardownComplete)
        }
    }
}
