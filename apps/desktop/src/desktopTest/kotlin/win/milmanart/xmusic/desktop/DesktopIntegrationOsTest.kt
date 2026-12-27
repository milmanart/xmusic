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
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.PlayerUi
import win.milmanart.xmusic.player.Progress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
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
        override val version: String = "fake"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no tracks")
        override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) = Unit
        override fun pause(fadeMs: Int) = Unit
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

        for (combo in DESKTOP_HOTKEYS.keys) {
            assertNotNull(parseHotkey(combo), "default desktop hotkey must parse: $combo")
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
            override val isSupported: Boolean = true
            var started = false
            var stopped = 0
            var onSuspend: (() -> Unit)? = null
            var onResume: (() -> Unit)? = null
            override fun start(onSuspend: () -> Unit, onResume: () -> Unit): Boolean {
                this.onSuspend = onSuspend
                this.onResume = onResume
                started = true
                return true
            }
            override fun stop() { stopped++ }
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

    @Test
    fun windowsSmtcBridgeCreatesRealSessionUpdatesClearsAndDispatchesButtons() {
        if (DesktopOs.current() != DesktopOs.WINDOWS) return
        val bridge = WindowsSmtcBridge()
        try {
            if (!bridge.isSupported) {
                // Honest degradation when win_smtc.dll was not built in this checkout: no crash, no fake Ready.
                val integration = DesktopIntegration(mediaSession = bridge)
                val state = assertIs<FeatureState.Unavailable>(integration.capabilityStates()[FeatureKey.MEDIA_SESSION])
                assertEquals(ReasonCode.ADAPTER_NOT_WIRED, state.reasonCode)
                assertFalse(bridge.bindButtons({}, {}, {}, {}, {}))
                bridge.update(MediaSessionState(title = "x", artist = "y"))
                bridge.clear()
                return
            }
            assertEquals("SMTC", bridge.label)
            val events = java.util.concurrent.CopyOnWriteArrayList<String>()
            assertTrue(
                bridge.bindButtons(
                    onPlay = { events += "play" },
                    onPause = { events += "pause" },
                    onNext = { events += "next" },
                    onPrev = { events += "prev" },
                    onSeek = { ms -> events += "seek:$ms" },
                ),
            )
            bridge.simulateButtonForTest(0)
            bridge.simulateButtonForTest(1)
            bridge.simulateButtonForTest(2)
            bridge.simulateButtonForTest(3)
            bridge.simulateButtonForTest(4)
            bridge.simulateButtonForTest(5, 61_000L)
            bridge.simulateButtonForTest(5, -5L) // negative seek ignored
            bridge.simulateButtonForTest(99) // unknown code ignored
            assertEquals(listOf("play", "pause", "pause", "next", "prev", "seek:61000"), events)

            // Real WinRT Update/Clear calls on the STA thread; must stay alive and not throw.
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
            bridge.update(MediaSessionState(title = "Track", artist = "Artist", playing = false, positionMs = 62_000L, durationMs = 200_000L))
            bridge.update(MediaSessionState()) // empty metadata clears the session
            bridge.clear()
            Thread.sleep(300)
            assertTrue(bridge.isSupported, "session must stay alive across updates")

            val integration = DesktopIntegration(mediaSession = bridge)
            val state = assertIs<FeatureState.Ready>(integration.capabilityStates()[FeatureKey.MEDIA_SESSION])
            assertEquals("SMTC", state.detail)
            integration.close()
        } finally {
            bridge.close()
        }
        assertFalse(bridge.isSupported, "closed bridge no longer claims support")
        bridge.update(MediaSessionState(title = "x", artist = "y"))
        bridge.clear()
        bridge.close() // idempotent
    }
}
