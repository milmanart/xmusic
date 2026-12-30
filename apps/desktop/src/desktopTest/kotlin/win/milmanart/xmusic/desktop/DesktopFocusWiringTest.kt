package win.milmanart.xmusic.desktop

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DesktopFocusWiringTest {
    private class SilentEngine : AudioEngine {
        override val version: String = "silent-fake"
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

    private class FakeHotkeys : GlobalHotkeyManager {
        override var isSupported: Boolean = true
        @Volatile override var isActive: Boolean = false
        @Volatile override var failureReason: String? = null
        @Volatile override var failedCombos: List<String> = emptyList()
        @Volatile var lastBindings: Map<String, () -> Unit> = emptyMap()
        override fun register(bindings: Map<String, () -> Unit>): Boolean {
            lastBindings = bindings
            isActive = bindings.isNotEmpty()
            return isActive
        }
        override fun unregisterAll() {
            isActive = false
            lastBindings = emptyMap()
        }
    }

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-focus-wiring-test-")

    private fun deleteTree(root: Path) {
        if (!Files.exists(root)) return
        Files.walk(root).use { s ->
            s.sorted(Comparator.reverseOrder()).forEach { p -> runCatching { Files.deleteIfExists(p) } }
        }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 4_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            delay(20L)
        }
        return condition()
    }

    @Test
    fun localFocusWithoutConnectPublishesActualCapabilitiesAndPersistsInstrumentalHotkey() = runBlocking {
        val root = tempDir()
        try {
            val prefs = FilePrefs(root.resolve("prefs.json"))
            prefs.put("hotkeys.enabled", "1")
            prefs.put("hotkeys.media_keys", "0")
            val catalog = installFocusModel(root.resolve("focus-models"), focusCpuDevice())
            val bridge = FakeFocusBridge(listOf(focusCpuDevice()))
            val manager = FakeHotkeys()
            val graph = DesktopGraph.create(
                profileDir = root,
                audioEngineFactory = { SilentEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                integrationFactory = { DesktopIntegration(hotkeys = manager) },
                restoreResume = false,
                decoderMaskProvider = { 0 },
                decoderAdapterAvailable = { false },
                focusBridge = bridge,
                focusCatalog = catalog,
            )
            try {
                // No Connect session: local Focus is still probed and published from the installed verified catalog.
                assertEquals(null, graph.connect)
                val localCap = graph.capabilities.get(FeatureKey.FOCUS_LOCAL)
                assertFalse(localCap is FeatureState.Unavailable, "local Focus must not be hardcoded unavailable: $localCap")
                assertFalse(localCap.isReady, "installed verified model is not Ready before runtime proof")
                val gpu = graph.capabilities.get(FeatureKey.FOCUS_GPU)
                assertFalse(gpu is FeatureState.Ready, "GPU cannot be Ready without verified placement")
                val npu = assertIs<FeatureState.Unavailable>(graph.capabilities.get(FeatureKey.FOCUS_NPU))
                assertEquals(ReasonCode.PLATFORM_UNSUPPORTED, npu.reasonCode)
                val host = assertIs<FeatureState.Unavailable>(graph.capabilities.get(FeatureKey.FOCUS_HOST))
                assertEquals(ReasonCode.DISABLED_BY_USER, host.reasonCode)

                // The Ctrl+Alt+V instrumental binding is registered through the policy/controller once local Focus
                // is usable, and invoking it toggles the player mode and persists the preference.
                assertTrue(
                    awaitTrue { "Ctrl+Alt+V" in manager.lastBindings },
                    "instrumental hotkey must be registered with Focus enabled: ${manager.lastBindings.keys}",
                )
                assertNotNull(manager.lastBindings["Ctrl+Alt+V"])
                manager.lastBindings.getValue("Ctrl+Alt+V").invoke()
                assertTrue(awaitTrue { graph.player.ui.value.vocalOff }, "hotkey must toggle Focus mode")
                assertTrue(awaitTrue { FilePrefs(root.resolve("prefs.json")).get(DesktopFocusConfigStore.PREF_INSTRUMENTAL) == "1" })

                // Developer diagnostics are path-free telemetry.
                val diagnostics = graph.focusDiagnosticsLines().joinToString("\n")
                assertTrue(diagnostics.contains("Focus local:"))
                assertTrue(diagnostics.contains("Focus host:"))
                assertFalse(diagnostics.contains(root.toString()))
                assertFalse(diagnostics.contains("/"))
                assertFalse(diagnostics.contains("\\"))
            } finally {
                graph.shutdownBlocking()
            }
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun desktopCapabilitiesUseProvidedLocalAndHostStates() {
        val states = DesktopGraph.desktopCapabilities(
            engineState = FeatureState.Ready("xcore"),
            focusLocalStates = mapOf(
                FeatureKey.FOCUS_LOCAL to FeatureState.Ready("GPU (DirectML)"),
                FeatureKey.FOCUS_GPU to FeatureState.Ready("GPU (DirectML)"),
                FeatureKey.FOCUS_NPU to FeatureState.Unavailable(ReasonCode.PLATFORM_UNSUPPORTED),
            ),
            focusHostState = FeatureState.Degraded(ReasonCode.SERVICE_UNAVAILABLE, "busy", "GPU (DirectML)"),
        )
        assertEquals("GPU (DirectML)", assertIs<FeatureState.Ready>(states[FeatureKey.FOCUS_LOCAL]).detail)
        assertIs<FeatureState.Ready>(states[FeatureKey.FOCUS_GPU])
        assertEquals(ReasonCode.SERVICE_UNAVAILABLE, assertIs<FeatureState.Degraded>(states[FeatureKey.FOCUS_HOST]).reasonCode)
        // Defaults without Focus wiring keep the honest pre-wiring unavailable state.
        val defaultStates = DesktopGraph.desktopCapabilities(FeatureState.Ready("xcore"))
        assertIs<FeatureState.Unavailable>(defaultStates[FeatureKey.FOCUS_LOCAL])
        assertIs<FeatureState.Unavailable>(defaultStates[FeatureKey.FOCUS_HOST])
    }

    @Test
    fun persistedInstrumentalPreferenceRestoresOnNextGraph() = runBlocking {
        val root = tempDir()
        try {
            FilePrefs(root.resolve("prefs.json")).put(DesktopFocusConfigStore.PREF_INSTRUMENTAL, "1")
            val catalog = installFocusModel(root.resolve("focus-models"), focusCpuDevice())
            val graph = DesktopGraph.create(
                profileDir = root,
                audioEngineFactory = { SilentEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                integrationFactory = { DesktopIntegration.noop() },
                restoreResume = false,
                decoderMaskProvider = { 0 },
                decoderAdapterAvailable = { false },
                focusBridge = FakeFocusBridge(listOf(focusCpuDevice())),
                focusCatalog = catalog,
            )
            try {
                assertTrue(awaitTrue { graph.player.ui.value.vocalOff }, "persisted instrumental preference must restore")
            } finally {
                graph.shutdownBlocking()
            }
        } finally {
            deleteTree(root)
        }
    }
}
