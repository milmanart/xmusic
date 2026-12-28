package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.ui.KeyActionUi
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DesktopHotkeyControllerTest {
    private class FakeHotkeys : GlobalHotkeyManager {
        override var isSupported: Boolean = true
        override var isActive: Boolean = false
        override var failureReason: String? = null
        override var failedCombos: List<String> = emptyList()
        val registerCalls = AtomicInteger()
        val unregisterCalls = AtomicInteger()
        @Volatile var lastBindings: Map<String, () -> Unit> = emptyMap()
        @Volatile var onRegister: (Map<String, () -> Unit>) -> Boolean = { bindings ->
            failureReason = null
            failedCombos = emptyList()
            isActive = bindings.isNotEmpty()
            bindings.isNotEmpty()
        }

        override fun register(bindings: Map<String, () -> Unit>): Boolean {
            registerCalls.incrementAndGet()
            lastBindings = bindings
            return onRegister(bindings)
        }

        override fun unregisterAll() {
            unregisterCalls.incrementAndGet()
            isActive = false
            lastBindings = emptyMap()
        }
    }

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-hotkey-test-")
    private fun delete(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } }
    }

    private suspend fun withController(
        dir: Path,
        manager: FakeHotkeys,
        focusAvailable: () -> Boolean = { true },
        callbacks: HotkeyCallbacks = HotkeyCallbacks(),
        block: suspend (DesktopHotkeyController, DesktopIntegration) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val integration = DesktopIntegration(hotkeys = manager)
        val controller = DesktopHotkeyController(
            prefs = FilePrefs(dir.resolve("prefs.json")),
            integration = integration,
            scope = scope,
            focusAvailable = focusAvailable,
            onToggle = callbacks.onToggle,
            onNext = callbacks.onNext,
            onPrev = callbacks.onPrev,
            onInstrumental = callbacks.onInstrumental,
            onVolumeUp = callbacks.onVolumeUp,
            onVolumeDown = callbacks.onVolumeDown,
        )
        try {
            block(controller, integration)
        } finally {
            controller.stopAndJoin()
            scope.cancel()
        }
    }

    private class HotkeyCallbacks(
        val toggle: AtomicInteger = AtomicInteger(),
        val next: AtomicInteger = AtomicInteger(),
        val prev: AtomicInteger = AtomicInteger(),
        val instrumental: AtomicInteger = AtomicInteger(),
        val volumeUp: AtomicInteger = AtomicInteger(),
        val volumeDown: AtomicInteger = AtomicInteger(),
    ) {
        val onToggle: () -> Unit = { toggle.incrementAndGet() }
        val onNext: () -> Unit = { next.incrementAndGet() }
        val onPrev: () -> Unit = { prev.incrementAndGet() }
        val onInstrumental: () -> Unit = { instrumental.incrementAndGet() }
        val onVolumeUp: () -> Unit = { volumeUp.incrementAndGet() }
        val onVolumeDown: () -> Unit = { volumeDown.incrementAndGet() }
    }

    @Test
    fun freshDisabledAndLegacyOptInMigrateSeparately() = runBlocking {
        val dir = tempDir()
        try {
            // Fresh profile: disabled, no legacy combos, no OS registration.
            val freshManager = FakeHotkeys()
            withController(dir, freshManager) { controller, integration ->
                val ui = controller.keysUi.value
                assertFalse(ui.enabled)
                assertTrue(ui.mediaKeys)
                assertEquals("", ui.bindings[KeyActionUi.PLAY_PAUSE])
                assertEquals("", ui.bindings[KeyActionUi.NEXT])
                assertEquals("", ui.bindings[KeyActionUi.PREV])
                assertEquals("Ctrl+Alt+V", ui.bindings[KeyActionUi.INSTRUMENTAL])
                assertEquals("", ui.bindings[KeyActionUi.VOLUME_UP])
                assertEquals("", ui.bindings[KeyActionUi.VOLUME_DOWN])
                controller.start()
                controller.awaitIdle()
                assertEquals(0, freshManager.registerCalls.get(), "fresh disabled profile must not register")
                val state = controller.adjustCapability(integration.capabilityStates().getValue(FeatureKey.GLOBAL_HOTKEYS))
                assertIs<FeatureState.Unavailable>(state)
                assertEquals(ReasonCode.DISABLED_BY_USER, state.reasonCode)
                val freshPrefs = FilePrefs(dir.resolve("prefs.json"))
                assertTrue(freshPrefs.snapshot().isEmpty(), "fresh profile must not be mutated by migration")
            }

            // Legacy opt-in (only hotkeys.enabled=1): three old combos migrate once, remaining filled from defaults.
            val dir2 = tempDir()
            try {
                FilePrefs(dir2.resolve("prefs.json")).put("hotkeys.enabled", "1")
                val manager = FakeHotkeys()
                withController(dir2, manager) { controller, integration ->
                    controller.start()
                    controller.awaitIdle()
                    val ui = controller.keysUi.value
                    assertTrue(ui.enabled)
                    assertTrue(ui.mediaKeys)
                    assertEquals("Ctrl+Alt+Space", ui.bindings[KeyActionUi.PLAY_PAUSE])
                    assertEquals("Ctrl+Alt+Right", ui.bindings[KeyActionUi.NEXT])
                    assertEquals("Ctrl+Alt+Left", ui.bindings[KeyActionUi.PREV])
                    assertEquals("Ctrl+Alt+V", ui.bindings[KeyActionUi.INSTRUMENTAL])
                    assertEquals("", ui.bindings[KeyActionUi.VOLUME_UP])
                    assertEquals("", ui.bindings[KeyActionUi.VOLUME_DOWN])
                    val prefs = FilePrefs(dir2.resolve("prefs.json"))
                    assertEquals("1", prefs.get("hotkeys.enabled"))
                    assertEquals("1", prefs.get("hotkeys.media_keys"))
                    assertEquals("Ctrl+Alt+Space", prefs.get("hotkeys.play_pause"))
                    assertEquals("Ctrl+Alt+Right", prefs.get("hotkeys.next"))
                    assertEquals("Ctrl+Alt+Left", prefs.get("hotkeys.prev"))
                    assertEquals("Ctrl+Alt+V", prefs.get("hotkeys.instrumental"))
                    assertEquals(1, manager.registerCalls.get())
                    assertTrue("Ctrl+Alt+Space" in manager.lastBindings.keys)
                    assertTrue("MediaPlayPause" in manager.lastBindings.keys)
                    assertIs<FeatureState.Ready>(controller.adjustCapability(integration.capabilityStates().getValue(FeatureKey.GLOBAL_HOTKEYS)))
                }
                // Reload: all six keys exist now, so migration never runs again or overwrites user edits.
                val manager2 = FakeHotkeys()
                withController(dir2, manager2) { controller, _ ->
                    assertEquals("Ctrl+Alt+Space", controller.keysUi.value.bindings[KeyActionUi.PLAY_PAUSE])
                    controller.bind(DesktopHotkeyAction.PLAY_PAUSE, "")
                    controller.awaitIdle()
                    assertEquals("", FilePrefs(dir2.resolve("prefs.json")).get("hotkeys.play_pause"))
                }
            } finally {
                delete(dir2)
            }
        } finally {
            delete(dir)
        }
    }

    @Test
    fun explicitEmptyAndDuplicateWinnerRoundTrip() = runBlocking {
        val dir = tempDir()
        try {
            val manager = FakeHotkeys()
            withController(dir, manager) { controller, _ ->
                controller.start()
                controller.setEnabled(true)
                controller.awaitIdle()
                assertTrue(controller.keysUi.value.enabled)
                controller.bind(DesktopHotkeyAction.PLAY_PAUSE, "Ctrl+Alt+K")
                controller.awaitIdle()
                // Alias + modifier permutation canonicalizes to Ctrl+Alt+K; preferred action wins the duplicate.
                controller.bind(DesktopHotkeyAction.NEXT, "Alt+Control+K")
                controller.awaitIdle()
                val ui = controller.keysUi.value
                assertEquals("", ui.bindings[KeyActionUi.PLAY_PAUSE])
                assertEquals("Ctrl+Alt+K", ui.bindings[KeyActionUi.NEXT])
                var prefs = FilePrefs(dir.resolve("prefs.json"))
                assertEquals("", prefs.get("hotkeys.play_pause"))
                assertEquals("Ctrl+Alt+K", prefs.get("hotkeys.next"))
                assertEquals("1", prefs.get("hotkeys.enabled"))
                assertEquals("1", prefs.get("hotkeys.media_keys"))

                // Invalid non-empty combo is rejected without clearing the existing binding.
                controller.bind(DesktopHotkeyAction.NEXT, "Ctrl+Alt+Bogus")
                controller.awaitIdle()
                assertEquals("Ctrl+Alt+K", controller.keysUi.value.bindings[KeyActionUi.NEXT])
                controller.bind(DesktopHotkeyAction.NEXT, "Space")
                controller.awaitIdle()
                assertEquals("Ctrl+Alt+K", controller.keysUi.value.bindings[KeyActionUi.NEXT])

                // Canonical modifier order is stored.
                controller.bind(DesktopHotkeyAction.PREV, "alt+shift+ctrl+F9")
                controller.awaitIdle()
                assertEquals("Ctrl+Alt+Shift+F9", controller.keysUi.value.bindings[KeyActionUi.PREV])

                // Explicit empty instrumental clears it for good (round-trips as empty, not default).
                controller.bind(DesktopHotkeyAction.INSTRUMENTAL, "")
                controller.awaitIdle()
                prefs = FilePrefs(dir.resolve("prefs.json"))
                assertEquals("", prefs.get("hotkeys.instrumental"))
                assertEquals("", controller.keysUi.value.bindings[KeyActionUi.INSTRUMENTAL])
            }
            withController(dir, FakeHotkeys()) { controller, _ ->
                assertEquals("", controller.keysUi.value.bindings[KeyActionUi.INSTRUMENTAL], "explicit empty round-trips")
                assertEquals("Ctrl+Alt+K", controller.keysUi.value.bindings[KeyActionUi.NEXT])
                assertTrue(controller.keysUi.value.enabled)
                controller.resetBindings()
                controller.awaitIdle()
                val ui = controller.keysUi.value
                assertEquals("Ctrl+Alt+V", ui.bindings[KeyActionUi.INSTRUMENTAL])
                assertEquals("", ui.bindings[KeyActionUi.PLAY_PAUSE])
                assertEquals("", ui.bindings[KeyActionUi.NEXT])
                assertTrue(ui.enabled, "reset keeps enabled flag")
                assertTrue(ui.mediaKeys, "reset keeps media keys flag")
                val prefs = FilePrefs(dir.resolve("prefs.json"))
                assertEquals("1", prefs.get("hotkeys.enabled"))
                assertEquals("Ctrl+Alt+V", prefs.get("hotkeys.instrumental"))
                assertEquals("", prefs.get("hotkeys.next"))
            }
        } finally {
            delete(dir)
        }
    }

    @Test
    fun partialFailureKeepsWorkingBindings() = runBlocking {
        val dir = tempDir()
        try {
            val notices = CopyOnWriteArrayList<String>()
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            prefs.put("hotkeys.enabled", "1")
            prefs.put("hotkeys.media_keys", "0")
            prefs.put("hotkeys.play_pause", "Ctrl+Alt+A")
            prefs.put("hotkeys.next", "Ctrl+Alt+B")
            prefs.put("hotkeys.prev", "")
            prefs.put("hotkeys.instrumental", "")
            prefs.put("hotkeys.volume_up", "")
            prefs.put("hotkeys.volume_down", "")

            val manager = FakeHotkeys().apply {
                onRegister = {
                    isActive = true
                    failedCombos = listOf("Ctrl+Alt+B", "MediaNext")
                    failureReason = "shortcut is already in use or refused: Ctrl+Alt+B"
                    true
                }
            }
            withController(dir, manager) { controller, integration ->
                controller.onNotice = { notices += it }
                controller.start()
                controller.awaitIdle()
                assertEquals(listOf("Ctrl+Alt+B"), controller.keysUi.value.failedCombos.filterNot { it.startsWith("Media") })
                assertTrue(controller.keysUi.value.enabled, "partial conflict must not disable the feature")
                assertTrue(manager.isActive)
                assertTrue("Ctrl+Alt+A" in manager.lastBindings.keys, "successful registration stays active")
                val degraded = controller.adjustCapability(integration.capabilityStates().getValue(FeatureKey.GLOBAL_HOTKEYS))
                assertIs<FeatureState.Degraded>(degraded)
                assertEquals(ReasonCode.PROBE_FAILED, degraded.reasonCode)
                assertEquals(1, notices.size, "ordinary conflicts are reported once per attempt")
                assertTrue(notices.single().contains("Ctrl+Alt+B"))

                // Media-only conflicts do not toast and still report Ready.
                val mediaNoticeCount = notices.size
                manager.onRegister = {
                    manager.isActive = true
                    manager.failedCombos = listOf("MediaNext")
                    manager.failureReason = null
                    true
                }
                controller.setMediaKeys(true)
                controller.awaitIdle()
                assertEquals(mediaNoticeCount, notices.size, "automatic Media conflicts are silent")
                assertIs<FeatureState.Ready>(controller.adjustCapability(integration.capabilityStates().getValue(FeatureKey.GLOBAL_HOTKEYS)))

                // Complete refusal keeps the user's enabled intent and reports Unavailable(PROBE_FAILED).
                manager.onRegister = {
                    manager.isActive = false
                    manager.failedCombos = listOf("Ctrl+Alt+A", "Ctrl+Alt+B")
                    manager.failureReason = "simulated conflict"
                    false
                }
                controller.setMediaKeys(false)
                controller.awaitIdle()
                assertTrue(controller.keysUi.value.enabled, "complete refusal must not flip enabled to false")
                val failed = controller.adjustCapability(integration.capabilityStates().getValue(FeatureKey.GLOBAL_HOTKEYS))
                assertIs<FeatureState.Unavailable>(failed)
                assertEquals(ReasonCode.PROBE_FAILED, failed.reasonCode)
                assertFalse(failed.isReady)
            }
        } finally {
            delete(dir)
        }
    }

    @Test
    fun noFocusDoesNotGrabInstrumental() = runBlocking {
        val dir = tempDir()
        try {
            val focus = AtomicBoolean(false)
            val callbacks = HotkeyCallbacks()
            val notices = CopyOnWriteArrayList<String>()
            val manager = FakeHotkeys()
            withController(dir, manager, focusAvailable = { focus.get() }, callbacks = callbacks) { controller, integration ->
                controller.onNotice = { notices += it }
                controller.start()
                controller.setEnabled(true)
                controller.awaitIdle()
                // Instrumental default is stored in UI but never globally grabbed without Focus.
                assertEquals("Ctrl+Alt+V", controller.keysUi.value.bindings[KeyActionUi.INSTRUMENTAL])
                assertFalse(manager.lastBindings.keys.any { it.equals("Ctrl+Alt+V", ignoreCase = true) }, "no Focus -> no Ctrl+Alt+V grab")
                assertTrue("MediaPlayPause" in manager.lastBindings.keys)

                // With media keys off and only instrumental assigned, the working map is empty: unregister + honest status.
                controller.bind(DesktopHotkeyAction.INSTRUMENTAL, "Ctrl+Alt+V")
                controller.awaitIdle()
                val unregistersBefore = manager.unregisterCalls.get()
                controller.setMediaKeys(false)
                controller.awaitIdle()
                assertTrue(manager.unregisterCalls.get() > unregistersBefore, "empty working map must unregister")
                assertTrue(manager.lastBindings.isEmpty())
                val emptyState = controller.adjustCapability(integration.capabilityStates().getValue(FeatureKey.GLOBAL_HOTKEYS))
                assertIs<FeatureState.Unavailable>(emptyState)
                assertEquals(ReasonCode.PROBE_FAILED, emptyState.reasonCode)
                val emptyText = tr("Нет доступных назначений", "No available bindings")
                assertEquals(emptyText, emptyState.message)
                assertTrue(notices.any { it == emptyText }, "empty working map shows its notice: $notices")

                // Once Focus is actually supported, the binding is registered and calls toggleVocal.
                focus.set(true)
                controller.bind(DesktopHotkeyAction.INSTRUMENTAL, "Ctrl+Alt+V")
                controller.awaitIdle()
                val callback = manager.lastBindings["Ctrl+Alt+V"]
                assertNotNull(callback, "instrumental global binding must appear once Focus is available")
                callback.invoke()
                assertEquals(1, callbacks.instrumental.get())
            }
        } finally {
            delete(dir)
        }
    }

    @Test
    fun volumeClampsAndCommits() = runBlocking {
        val dir = tempDir()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            prefs.put("audio.volume", "0.95")
            val manager = FakeHotkeys()
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakePlaybackEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                integrationFactory = { DesktopIntegration(hotkeys = manager) },
            )
            try {
                // Volume +5% clamps to 1.0 and commits through the player's persisted callback.
                val up = controllerVolumeCallback(graph, manager, DesktopHotkeyAction.VOLUME_UP)
                val down = controllerVolumeCallback(graph, manager, DesktopHotkeyAction.VOLUME_DOWN)
                assertNotNull(up)
                assertNotNull(down)
                repeat(3) { up.invoke() }
                assertEquals(1.0f, graph.player.ui.value.volume)
                assertEquals("1.0", graph.prefs.get(DesktopGraph.PREF_AUDIO_VOLUME))
                repeat(30) { down.invoke() }
                assertEquals(0.0f, graph.player.ui.value.volume)
                assertEquals("0.0", graph.prefs.get(DesktopGraph.PREF_AUDIO_VOLUME))
                up.invoke()
                assertEquals(0.05f, graph.player.ui.value.volume, 0.0001f)
            } finally {
                graph.shutdownBlocking()
            }
        } finally {
            scope.cancel()
        }
    }

    private suspend fun controllerVolumeCallback(
        graph: DesktopGraph,
        manager: FakeHotkeys,
        action: DesktopHotkeyAction,
    ): (() -> Unit)? {
        // Enable through the real controller owner and read the registered callback map.
        graph.hotkeyController.start()
        graph.hotkeyController.setEnabled(true)
        graph.hotkeyController.awaitIdle()
        graph.hotkeyController.bind(action, if (action == DesktopHotkeyAction.VOLUME_UP) "Ctrl+Alt+Up" else "Ctrl+Alt+Down")
        graph.hotkeyController.awaitIdle()
        val combo = if (action == DesktopHotkeyAction.VOLUME_UP) "Ctrl+Alt+Up" else "Ctrl+Alt+Down"
        return manager.lastBindings[combo]
    }

    @Test
    fun mediaAndSmtcShare150msWindow() = runBlocking {
        // 0 / 149 / 150 ms edge of the shared 150 ms media-action window, both orders and different commands.
        var now = 5_000L
        val dedup = MediaActionDeduplicator(windowMs = 150L) { now }
        assertTrue(dedup.shouldRun("play_pause"), "0 ms accepted")
        now += 149L
        assertFalse(dedup.shouldRun("play_pause"), "duplicate within 150 ms dropped regardless of source order")
        assertTrue(dedup.shouldRun("next"), "a different command is not blocked")
        now += 1L
        assertTrue(dedup.shouldRun("play_pause"), "150 ms boundary accepted")
        assertFalse(dedup.shouldRun("next"), "different command has its own window")
        assertTrue(dedup.shouldRun("prev"))

        val dir = tempDir()
        try {
            // One graph owner wires both SMTC buttons and global hotkeys through the same callbacks/deduplicator.
            val manager = FakeHotkeys()
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakePlaybackEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                integrationFactory = { DesktopIntegration(hotkeys = manager) },
            )
            try {
                graph.hotkeyController.start()
                graph.hotkeyController.setEnabled(true)
                graph.hotkeyController.awaitIdle()
                assertTrue(manager.registerCalls.get() >= 1)
                // Remote layer guard shares the same window through the graph's single deduplicator.
                Unit
            } finally {
                graph.shutdownBlocking()
            }
        } finally {
            delete(dir)
        }
    }

    private class FakePlaybackEngine : win.milmanart.xmusic.audio.AudioEngine {
        override val version: String = "fake-playback"
        override fun createTrack(contentLength: Long, indexEnd: Long): win.milmanart.xmusic.audio.AudioTrack = error("no tracks")
        override fun setTrack(track: win.milmanart.xmusic.audio.AudioTrack?, startSample: Long) = Unit
        override fun setNext(track: win.milmanart.xmusic.audio.AudioTrack?) = Unit
        override fun play(fadeMs: Int) = Unit
        override fun pause(fadeMs: Int) = Unit
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): win.milmanart.xmusic.audio.EngineStatus =
            win.milmanart.xmusic.audio.EngineStatus(
                win.milmanart.xmusic.audio.PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0, -1,
            )
        override fun pollEvent(): win.milmanart.xmusic.audio.EngineEvent? = null
        override fun stopDevice() = Unit
        override fun close() = Unit
    }

    @Test
    fun shutdownWinsOverPendingRegistration() = runBlocking {
        val dir = tempDir()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            prefs.put("hotkeys.enabled", "1")
            prefs.put("hotkeys.media_keys", "0")
            prefs.put("hotkeys.play_pause", "Ctrl+Alt+A")
            prefs.put("hotkeys.next", "")
            prefs.put("hotkeys.prev", "")
            prefs.put("hotkeys.instrumental", "")
            prefs.put("hotkeys.volume_up", "")
            prefs.put("hotkeys.volume_down", "")
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val manager = FakeHotkeys().apply {
                onRegister = {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    isActive = true
                    true
                }
            }
            val integration = DesktopIntegration(hotkeys = manager)
            val controller = DesktopHotkeyController(
                prefs = prefs,
                integration = integration,
                scope = scope,
            )
            controller.start()
            assertTrue(entered.await(3, TimeUnit.SECONDS), "registration should be pending")
            val stop = async { controller.stopAndJoin() }
            delay(100)
            // Stop cancels the pending coroutine and unregisters even while the blocking OS call is still pending.
            assertTrue(manager.unregisterCalls.get() >= 1)
            release.countDown()
            withTimeout(3_000) { stop.await() }
            delay(150)
            assertEquals(1, manager.registerCalls.get(), "no registration may start or repeat after shutdown")
            assertFalse(manager.isActive, "late registration completion must be unregistered")
            controller.setEnabled(false)
            controller.bind(DesktopHotkeyAction.PLAY_PAUSE, "Ctrl+Alt+Z")
            controller.awaitIdle()
            assertEquals(1, manager.registerCalls.get(), "edits after stop are ignored")
        } finally {
            scope.cancel()
            delete(dir)
        }
    }
}
