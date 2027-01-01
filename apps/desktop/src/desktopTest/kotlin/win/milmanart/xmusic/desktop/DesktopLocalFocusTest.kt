package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.ml.DesktopFocusModelCatalog
import win.milmanart.xmusic.ml.FocusModelPack
import win.milmanart.xmusic.ml.ModelManifest
import win.milmanart.xmusic.ml.UnwiredWindowsDirectMlBridge
import win.milmanart.xmusic.ml.WindowsMdxGrid
import win.milmanart.xmusic.offload.LocalFocusState
import win.milmanart.xmusic.offload.OffloadNow
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopLocalFocusTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-local-focus-test-")

    private fun deleteTree(root: Path) {
        if (!Files.exists(root)) return
        Files.walk(root).use { s ->
            s.sorted(Comparator.reverseOrder()).forEach { p -> runCatching { Files.deleteIfExists(p) } }
        }
    }

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun nowFor(track: FakeFocusTrack, cursor: Long = 0L): OffloadNow = OffloadNow(
        track = track,
        trackId = "t1",
        itag = "251",
        durationSamples = track.info().durationSamples,
        cursor = cursor,
        playing = true,
        transportEligible = true,
        localFocusEligible = true,
    )

    @Test
    fun capabilityProbeIsHonestWithoutInstalledModelOrRuntime() = runBlocking {
        val root = tempDir()
        val sc = scope()
        try {
            val prefs = FocusTestPrefs()
            val descriptorBytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
            val uninstalled = DesktopFocusModelCatalog(
                packs = listOf(FocusModelPack("focus-pack", "1.0.0", ModelManifest(models = listOf(focusDescriptor(descriptorBytes))))),
                storeRoot = root.resolve("uninstalled"),
            )
            val bridge = FakeFocusBridge(listOf(focusCpuDevice()))
            val local = DesktopLocalFocus(
                scope = sc,
                prefs = prefs,
                catalog = uninstalled,
                bridge = bridge,
                runLoop = false,
            )
            local.refreshCapability()
            val consent = assertIs<FeatureState.NeedsConsent>(local.capabilityStates.value[FeatureKey.FOCUS_LOCAL])
            assertTrue(consent.summary.contains("focus-mdx"))
            val offer = assertIs<LocalFocusState.NeedsConsent>(local.state.value)
            assertEquals(8L, offer.offer.downloadBytes)
            assertFalse(local.capabilityStates.value[FeatureKey.FOCUS_LOCAL] is FeatureState.Ready)
            local.close()

            val unwired = DesktopLocalFocus(
                scope = sc,
                prefs = prefs,
                catalog = uninstalled,
                bridge = UnwiredWindowsDirectMlBridge,
                runLoop = false,
            )
            unwired.refreshCapability()
            val unavailable = assertIs<FeatureState.Unavailable>(unwired.capabilityStates.value[FeatureKey.FOCUS_LOCAL])
            assertFalse(unavailable.isUsable)
            assertTrue(unwired.state.value is LocalFocusState.Unavailable)
            assertIs<FeatureState.Unavailable>(unwired.capabilityStates.value[FeatureKey.FOCUS_NPU])
            unwired.close()
        } finally {
            sc.cancel()
            deleteTree(root)
        }
    }

    @Test
    fun verifiedModelSeparatesPcmAndPublishesPathFreeDiagnostics() = runBlocking {
        val root = tempDir()
        val sc = scope()
        try {
            val prefs = FocusTestPrefs()
            val catalog = installFocusModel(root.resolve("models"), focusCpuDevice())
            val bridge = FakeFocusBridge(listOf(focusCpuDevice()))
            val local = DesktopLocalFocus(
                scope = sc,
                prefs = prefs,
                catalog = catalog,
                bridge = bridge,
                stft = FakeFocusStft(),
                runLoop = false,
            )
            local.refreshCapability()
            // Installed/verified model is not Ready until this runtime proves a window.
            assertFalse(local.capabilityStates.value[FeatureKey.FOCUS_LOCAL] is FeatureState.Ready)
            val track = FakeFocusTrack()
            local.setActive(true) { nowFor(track) }
            assertTrue(local.pumpOnce())
            assertEquals(1, track.writes.size)
            assertEquals(0L, track.writes[0].first)
            assertEquals(WindowsMdxGrid.STEP_48, track.writes[0].second)
            assertFalse(track.writes[0].third)
            val active = assertIs<LocalFocusState.Active>(local.state.value)
            assertEquals("CPU (ONNX Runtime)", active.backend)
            assertFalse(active.npu)
            assertIs<FeatureState.Ready>(local.capabilityStates.value[FeatureKey.FOCUS_LOCAL])
            assertEquals("CPU (ONNX Runtime)", local.backendLabel)
            assertFalse(local.capabilityStates.value[FeatureKey.FOCUS_NPU] is FeatureState.Ready)

            // Diagnostics are path-free telemetry.
            val lines = local.diagnostics.value.lines().joinToString("\n")
            assertTrue(lines.contains("Focus local:"))
            assertFalse(lines.contains(root.toString()))
            assertFalse(lines.contains("/"))
            assertFalse(lines.contains("\\"))
            local.close()
        } finally {
            sc.cancel()
            deleteTree(root)
        }
    }

    @Test
    fun offGraceIsOnePointTwoFiveSecondsAndRepeatedOffDoesNotRestartIt() = runBlocking {
        val root = tempDir()
        val sc = scope()
        try {
            var now = 10_000L
            val catalog = installFocusModel(root.resolve("models"), focusCpuDevice())
            val local = DesktopLocalFocus(
                scope = sc,
                prefs = FocusTestPrefs(),
                catalog = catalog,
                bridge = FakeFocusBridge(listOf(focusCpuDevice())),
                clock = { now },
                stft = FakeFocusStft(),
                runLoop = false,
            )
            local.refreshCapability()
            val track = FakeFocusTrack()
            local.setActive(true) { nowFor(track) }
            assertTrue(local.pumpOnce())
            assertIs<LocalFocusState.Active>(local.state.value)

            local.setActive(false) { nowFor(track) }
            local.setActive(false) { nowFor(track) }
            assertIs<LocalFocusState.Active>(local.state.value)
            assertEquals(1_250L, local.diagnostics.value.graceRemainingMs)
            local.expireGraceIfDue()
            now += 1_249L
            local.expireGraceIfDue()
            assertIs<LocalFocusState.Active>(local.state.value)
            now += 1L
            local.expireGraceIfDue()
            assertIs<LocalFocusState.Idle>(local.state.value)

            // A later repeated off must not arm a new grace window.
            local.setActive(false) { nowFor(track) }
            now += 10_000L
            local.expireGraceIfDue()
            assertIs<LocalFocusState.Idle>(local.state.value)
            local.close()
        } finally {
            sc.cancel()
            deleteTree(root)
        }
    }

    @Test
    fun configLoadsLegacyKeysPersistsAndPolicyPacesOnlyNonUrgentLowLoadWindows() {
        assertFalse(DesktopFocusConfig().lowLoad, "full-speed non-gentle Focus must be the default")
        val legacy = FocusTestPrefs(
            mapOf(
                "quality" to "light",
                "device" to "gpu",
                "low_load" to "1",
                "instrumental" to "1",
            ),
        )
        val loaded = DesktopFocusConfigStore.load(legacy)
        assertEquals(DesktopFocusPreset.LIGHT, loaded.preset)
        assertEquals(DesktopFocusDevice.DML, loaded.device)
        assertFalse(loaded.lowLoad, "legacy low-load preference must be ignored (full-speed default)")
        assertNull(legacy.get("low_load"), "legacy low-load preference must be cleared")
        assertTrue(loaded.instrumental)
        assertEquals(1_250L, loaded.offGraceMs)
        assertTrue(DesktopFocusConfigStore.loadInstrumental(legacy))

        val prefs = FocusTestPrefs()
        val saved = DesktopFocusConfig(
            preset = DesktopFocusPreset.MAX,
            device = DesktopFocusDevice.CPU,
            lowLoad = true,
            instrumental = true,
        )
        DesktopFocusConfigStore.save(prefs, saved)
        val roundTrip = DesktopFocusConfigStore.load(prefs)
        assertEquals(DesktopFocusPreset.MAX, roundTrip.preset)
        assertEquals(DesktopFocusDevice.CPU, roundTrip.device)
        assertFalse(roundTrip.lowLoad, "low-load is developer-session-only and never restored on launch")
        assertTrue(roundTrip.instrumental)
        assertEquals("max", prefs.get(DesktopFocusConfigStore.PREF_PRESET))
        assertEquals("cpu", prefs.get(DesktopFocusConfigStore.PREF_DEVICE))
        assertNull(prefs.get(DesktopFocusConfigStore.PREF_LOW_LOAD))

        assertEquals(200L, DesktopFocusPolicy.pacingDelayMs(lowLoad = true, urgent = false, lastWindowMs = 100L))
        assertEquals(0L, DesktopFocusPolicy.pacingDelayMs(lowLoad = true, urgent = true, lastWindowMs = 100L))
        assertEquals(0L, DesktopFocusPolicy.pacingDelayMs(lowLoad = false, urgent = false, lastWindowMs = 100L))
        assertTrue(DesktopFocusPolicy.urgent(100L))
        assertFalse(DesktopFocusPolicy.urgent(DesktopFocusPolicy.URGENT_LEAD_SAMPLES))
    }

    @Test
    fun lowLoadWaitsOnlyForNonUrgentWindowAndUrgentFastStartDoesNotPace() = runBlocking {
        val root = tempDir()
        val sc = scope()
        try {
            var now = 0L
            val catalog = installFocusModel(root.resolve("models"), focusCpuDevice())
            val bridge = FakeFocusBridge(listOf(focusCpuDevice()), beforeRun = { now += 50L })
            val local = DesktopLocalFocus(
                scope = sc,
                prefs = FocusTestPrefs(),
                catalog = catalog,
                bridge = bridge,
                clock = { now },
                stft = FakeFocusStft(),
                runLoop = false,
            )
            assertFalse(local.config.lowLoad, "default Focus preparation must run full speed")
            // Explicit developer-mode low-load toggle still exercises pacing in-session.
            local.config = local.config.copy(lowLoad = true)
            local.refreshCapability()
            val track = FakeFocusTrack()
            // Cursor at 0 has no rendered audio ahead -> urgent fast-start, no pacing.
            local.setActive(true) { nowFor(track, cursor = 0L) }
            assertTrue(local.pumpOnce())
            assertTrue(local.diagnostics.value.urgent)
            assertFalse(local.diagnostics.value.paced)
            assertEquals(0L, local.lastPacingDelayMsForTest())
            // Segment 0 is now ready (278640 samples > 4 s lead), segment 1 is missing: non-urgent, paced.
            assertTrue(local.pumpOnce())
            assertFalse(local.diagnostics.value.urgent)
            assertTrue(local.diagnostics.value.paced)
            assertEquals(100L, local.lastPacingDelayMsForTest())
            local.close()
        } finally {
            sc.cancel()
            deleteTree(root)
        }
    }

    @Test
    fun directMlLoadFailureFallsBackToCpuHonestly() = runBlocking {
        val root = tempDir()
        val sc = scope()
        try {
            val gpu = focusGpuDevice()
            val cpu = focusCpuDevice()
            val catalog = installFocusModel(root.resolve("models"), gpu)
            val bridge = FakeFocusBridge(listOf(gpu, cpu), failGpuLoad = true)
            val local = DesktopLocalFocus(
                scope = sc,
                prefs = FocusTestPrefs(),
                catalog = catalog,
                bridge = bridge,
                stft = FakeFocusStft(),
                runLoop = false,
            )
            local.config = local.config.copy(device = DesktopFocusDevice.AUTO)
            local.refreshCapability()
            val track = FakeFocusTrack()
            local.setActive(true) { nowFor(track) }
            assertTrue(local.pumpOnce())
            assertEquals(1, track.writes.size)
            val active = assertIs<LocalFocusState.Active>(local.state.value)
            assertEquals("CPU (ONNX Runtime)", active.backend)
            assertTrue(local.diagnostics.value.fallbackActive)
            assertEquals("runtime_unavailable", local.diagnostics.value.fallbackReason)
            val cap = assertIs<FeatureState.Degraded>(local.capabilityStates.value[FeatureKey.FOCUS_LOCAL])
            assertEquals(ReasonCode.FALLBACK_ACTIVE, cap.reasonCode)
            local.close()
        } finally {
            sc.cancel()
            deleteTree(root)
        }
    }

    @Test
    fun directMlRuntimeFailureSwitchesToCpuAfterRepeatedFailures() = runBlocking {
        val root = tempDir()
        val sc = scope()
        try {
            val gpu = focusGpuDevice()
            val cpu = focusCpuDevice()
            val catalog = installFocusModel(root.resolve("models"), gpu)
            val bridge = FakeFocusBridge(listOf(gpu, cpu), failGpuRuns = true)
            val local = DesktopLocalFocus(
                scope = sc,
                prefs = FocusTestPrefs(),
                catalog = catalog,
                bridge = bridge,
                stft = FakeFocusStft(),
                runLoop = false,
            )
            local.config = local.config.copy(device = DesktopFocusDevice.AUTO)
            local.refreshCapability()
            val track = FakeFocusTrack()
            local.setActive(true) { nowFor(track) }
            assertFalse(local.pumpOnce())
            assertFalse(local.pumpOnce())
            assertTrue(local.pumpOnce())
            assertEquals("CPU (ONNX Runtime)", assertIs<LocalFocusState.Active>(local.state.value).backend)
            assertTrue(local.diagnostics.value.fallbackActive)
            assertTrue(track.writes.isNotEmpty())
            local.close()
        } finally {
            sc.cancel()
            deleteTree(root)
        }
    }

    @Test
    fun dryAudioFallbackLeavesTrackUntouchedWhenWorkerFails() = runBlocking {
        val root = tempDir()
        val sc = scope()
        try {
            val cpu = focusCpuDevice()
            val catalog = installFocusModel(root.resolve("models"), cpu)
            val bridge = FakeFocusBridge(listOf(cpu), failAllLoad = true)
            val local = DesktopLocalFocus(
                scope = sc,
                prefs = FocusTestPrefs(),
                catalog = catalog,
                bridge = bridge,
                stft = FakeFocusStft(),
                runLoop = false,
            )
            local.refreshCapability()
            val track = FakeFocusTrack()
            local.setActive(true) { nowFor(track) }
            assertFalse(local.pumpOnce())
            assertTrue(track.writes.isEmpty())
            assertTrue(local.state.value is LocalFocusState.Unavailable)
            val cap = local.capabilityStates.value[FeatureKey.FOCUS_LOCAL]
            assertFalse(cap is FeatureState.Ready)
            assertFalse(cap?.isUsable == true)
            local.close()
        } finally {
            sc.cancel()
            deleteTree(root)
        }
    }
}
