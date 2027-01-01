package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioOutputDevice
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.audio.dsp.EqBands
import win.milmanart.xmusic.audio.dsp.EqPresets
import win.milmanart.xmusic.audio.dsp.EqProfile
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopAudioSettingsTest {
    private class FakeAudioEngine : AudioEngine {
        var devices: List<AudioOutputDevice> = listOf(
            AudioOutputDevice("dev-a", "Speakers A", isDefault = true),
            AudioOutputDevice("dev-b", "Speakers B", isDefault = false),
        )
        val listCalls = java.util.concurrent.atomic.AtomicInteger()
        val setDeviceCalls = java.util.concurrent.CopyOnWriteArrayList<String?>()
        @Volatile var acceptSet: (String?) -> Boolean = { true }
        @Volatile var eqAccept: (FloatArray?) -> Boolean = { true }
        val tapsCalls = java.util.concurrent.CopyOnWriteArrayList<FloatArray?>()
        val playCalls = java.util.concurrent.atomic.AtomicInteger()
        val pauseCalls = java.util.concurrent.atomic.AtomicInteger()
        val pendingEvents = java.util.concurrent.ConcurrentLinkedQueue<EngineEvent>()
        @Volatile var state: PlayState = PlayState.STOPPED
        @Volatile var closed = false

        override val version: String = "fake-audio-1.0"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no tracks")
        override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) { playCalls.incrementAndGet(); state = PlayState.PLAYING }
        override fun pause(fadeMs: Int) { pauseCalls.incrementAndGet(); state = PlayState.PAUSED }
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus = EngineStatus(
            state = state, buffering = false, cursor = 0, framesPlayed = 0, underruns = 0,
            sampleRate = 48_000, vocalMix = 0, trackId = 0, softPauses = 0, outputLatencyMs = -1,
        )
        override fun pollEvent(): EngineEvent? = pendingEvents.poll()
        override fun stopDevice() = Unit
        override fun listOutputDevices(): List<AudioOutputDevice> {
            listCalls.incrementAndGet()
            return devices
        }
        override fun setOutputDevice(deviceId: String?): Boolean {
            setDeviceCalls += deviceId
            return acceptSet(deviceId)
        }
        override fun setEqTaps(taps: FloatArray?): Boolean {
            tapsCalls += taps
            return eqAccept(taps)
        }
        override fun close() { closed = true }
    }

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-audio-test-")
    private fun delete(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 3_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            delay(15)
        }
        return condition()
    }

    private suspend fun withLang(lang: String, block: suspend () -> Unit) {
        val prev = Lang.current
        Lang.set(lang)
        try { block() } finally { Lang.set(prev) }
    }

    @Test
    fun customSurvivesPresetRestartAndFlatBypasses() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val prefs = FilePrefs(dir.resolve("prefs.json"))
                val engine = FakeAudioEngine()
                val settings = DesktopAudioSettings(engine, prefs, scope)
                settings.restore()
                assertEquals(FeatureState.Ready("xcore-fir-4096"), settings.state.value.eqState)

                var custom = EqProfile.preset(EqPresets.FLAT)
                for (i in 0 until EqBands.COUNT) custom = custom.withBandGain(i, ((i + 1) * 0.5))
                settings.changeEq(custom)
                assertTrue(awaitTrue { settings.state.value.eqProfile.effectivePresetId == EqPresets.CUSTOM && settings.state.value.eqState is FeatureState.Ready })
                val firstCustom = settings.state.value.eqProfile
                assertEquals(custom.customGains, firstCustom.customGains)
                val lastTaps = engine.tapsCalls.lastOrNull()
                assertNotNull(lastTaps)
                assertEquals(4096, lastTaps!!.size, "non-flat EQ must install 4096 FIR taps")
                assertEquals("custom", prefs.get("audio.eq_preset"))
                assertEquals(win.milmanart.xmusic.audio.dsp.formatGains(custom.customGains), prefs.get("audio.eq_custom"))

                val bass = firstCustom.withPreset(EqPresets.BASS)
                settings.changeEq(bass)
                assertTrue(awaitTrue { settings.state.value.eqProfile.effectivePresetId == EqPresets.BASS })
                assertEquals(4096, engine.tapsCalls.last()!!.size)
                assertEquals("bass", prefs.get("audio.eq_preset"))
                assertEquals(
                    win.milmanart.xmusic.audio.dsp.formatGains(custom.customGains),
                    prefs.get("audio.eq_custom"),
                    "selecting Bass must keep the remembered Custom curve",
                )
                settings.closeAndDrain()

                // Restart: reopened FilePrefs must restore Bass and the exact remembered Custom ten bands.
                val reopened = FilePrefs(dir.resolve("prefs.json"))
                assertEquals("bass", reopened.get("audio.eq_preset"))
                assertEquals(win.milmanart.xmusic.audio.dsp.formatGains(custom.customGains), reopened.get("audio.eq_custom"))
                val engine2 = FakeAudioEngine()
                val settings2 = DesktopAudioSettings(engine2, reopened, scope)
                settings2.restore()
                assertEquals(FeatureState.Ready("xcore-fir-4096"), settings2.state.value.eqState)
                assertEquals(EqPresets.BASS, settings2.state.value.eqProfile.effectivePresetId)
                settings2.changeEq(settings2.state.value.eqProfile.withPreset(EqPresets.CUSTOM))
                assertTrue(awaitTrue { settings2.state.value.eqProfile.effectivePresetId == EqPresets.CUSTOM })
                assertEquals(custom.customGains, settings2.state.value.eqProfile.customGains, "all ten custom bands survive restart")
                assertEquals(4096, engine2.tapsCalls.last()!!.size)

                // Flat bypasses the FIR (null taps) but keeps the remembered Custom curve in memory/prefs.
                settings2.changeEq(settings2.state.value.eqProfile.withPreset(EqPresets.FLAT))
                assertTrue(awaitTrue { settings2.state.value.eqProfile.effectivePresetId == EqPresets.FLAT })
                assertNull(engine2.tapsCalls.last(), "flat curve must pass null taps (bypass)")
                assertEquals(FeatureState.Ready("xcore-fir-4096"), settings2.state.value.eqState)
                assertEquals("flat", reopened.get("audio.eq_preset"))
                assertEquals(win.milmanart.xmusic.audio.dsp.formatGains(custom.customGains), reopened.get("audio.eq_custom"))
                assertTrue(settings2.state.value.eqProfile.withPreset(EqPresets.CUSTOM).customGains == custom.customGains)
                settings2.closeAndDrain()
            } finally {
                scope.cancel()
                delete(dir)
            }
        }
    }

    @Test
    fun rapidEditsCommitLatestAndFlushOnExit() = runBlocking {
        val dir = tempDir()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            val engine = FakeAudioEngine()
            val settings = DesktopAudioSettings(engine, prefs, scope, debounceMs = 120L)
            settings.restore()
            engine.tapsCalls.clear()
            var draft = settings.state.value.eqProfile
            // Three trailing slider moves inside one 120 ms window apply only the final draft.
            draft = draft.withBandGain(0, 1.0); settings.changeEq(draft)
            delay(30)
            draft = draft.withBandGain(0, 2.0); settings.changeEq(draft)
            delay(30)
            draft = draft.withBandGain(0, 3.0); settings.changeEq(draft)
            assertTrue(awaitTrue(2_000) { settings.state.value.eqProfile.customGains[0] == 3.0 && engine.tapsCalls.isNotEmpty() })
            delay(200)
            assertEquals(1, engine.tapsCalls.size, "coalesced drag should install one FIR")
            assertEquals("3", prefs.get("audio.eq_custom")?.split(",")?.first())

            // Exit before the debounce timer fires: closeAndDrain must flush the latest pending profile.
            engine.tapsCalls.clear()
            draft = settings.state.value.eqProfile.withBandGain(1, -2.5)
            settings.changeEq(draft)
            settings.closeAndDrain()
            assertEquals(EqPresets.CUSTOM, settings.state.value.eqProfile.effectivePresetId)
            assertEquals(-2.5, settings.state.value.eqProfile.gainsDb[1])
            assertTrue(engine.tapsCalls.isNotEmpty(), "pending drag must be applied on close")
            val persisted = FilePrefs(dir.resolve("prefs.json"))
            assertEquals("custom", persisted.get("audio.eq_preset"))
            val gains = persisted.get("audio.eq_custom")?.split(",") ?: emptyList()
            assertEquals("3", gains[0])
            assertEquals("-2.5", gains[1])
        } finally {
            scope.cancel()
            delete(dir)
        }
    }

    @Test
    fun savedDeviceIsIgnoredAndResetToSystemDefault() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val prefs = FilePrefs(dir.resolve("prefs.json"))
                prefs.put(DesktopAudioSettings.PREF_DEVICE, "dev-a")
                val engine = FakeAudioEngine()
                val settings = DesktopAudioSettings(engine, prefs, scope)
                settings.restore()
                val state = settings.state.value
                assertNull(state.selectedOutputDeviceId, "startup must always use the system default")
                assertNull(state.deviceNotice)
                assertNull(prefs.get(DesktopAudioSettings.PREF_DEVICE), "legacy saved device must be reset")
                assertTrue(engine.setDeviceCalls.isEmpty(), "startup must never apply a saved device")
                assertEquals(1, engine.listCalls.get())
                settings.closeAndDrain()
            } finally {
                scope.cancel()
                delete(dir)
            }
        }
    }

    @Test
    fun developerSelectionRollsBackAndRestartResetsToSystemDefault() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val prefs = FilePrefs(dir.resolve("prefs.json"))
                prefs.put(DesktopAudioSettings.PREF_DEVICE, "dev-a")
                val engine = FakeAudioEngine()
                val settings = DesktopAudioSettings(engine, prefs, scope)
                settings.restore()
                assertNull(settings.state.value.selectedOutputDeviceId)
                assertNull(prefs.get(DesktopAudioSettings.PREF_DEVICE))
                assertTrue(engine.setDeviceCalls.isEmpty())

                // Explicit in-session developer/diagnostic selection works; startup ignored the legacy pref.
                settings.selectDevice("dev-a")
                assertTrue(awaitTrue { engine.setDeviceCalls == listOf("dev-a") && !settings.state.value.deviceBusy })
                assertEquals("dev-a", settings.state.value.selectedOutputDeviceId)
                assertEquals("dev-a", prefs.get(DesktopAudioSettings.PREF_DEVICE))

                engine.setDeviceCalls.clear()
                engine.acceptSet = { id -> id == "dev-a" || id == null }
                settings.selectDevice("dev-b")
                assertTrue(awaitTrue { engine.setDeviceCalls.size >= 2 && !settings.state.value.deviceBusy })
                assertEquals(listOf("dev-b", "dev-a"), engine.setDeviceCalls.toList(), "failed selection must roll back to prior choice")
                assertEquals("dev-a", settings.state.value.selectedOutputDeviceId, "UI keeps the last confirmed choice")
                assertEquals("dev-a", prefs.get(DesktopAudioSettings.PREF_DEVICE), "failed selection must not overwrite prefs")
                assertEquals("Could not switch output device", settings.state.value.deviceNotice)

                // Explicit system choice is accepted.
                engine.setDeviceCalls.clear()
                engine.acceptSet = { true }
                settings.selectDevice(null)
                assertTrue(awaitTrue { engine.setDeviceCalls.isNotEmpty() && !settings.state.value.deviceBusy })
                assertNull(settings.state.value.selectedOutputDeviceId)
                assertEquals("", prefs.get(DesktopAudioSettings.PREF_DEVICE))
                settings.closeAndDrain()

                // Even a developer selection is not restored on the next launch: system default wins and pref clears.
                val engine2 = FakeAudioEngine()
                val settings2 = DesktopAudioSettings(engine2, FilePrefs(dir.resolve("prefs.json")), scope)
                settings2.restore()
                assertNull(settings2.state.value.selectedOutputDeviceId)
                assertNull(FilePrefs(dir.resolve("prefs.json")).get(DesktopAudioSettings.PREF_DEVICE))
                assertTrue(engine2.setDeviceCalls.isEmpty())
                settings2.closeAndDrain()
            } finally {
                scope.cancel()
                delete(dir)
            }
        }
    }

    @Test
    fun resumeOnlyEnumerates() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val prefs = FilePrefs(dir.resolve("prefs.json"))
                prefs.put(DesktopAudioSettings.PREF_DEVICE, "dev-a")
                val engine = FakeAudioEngine()
                val settings = DesktopAudioSettings(engine, prefs, scope)
                settings.restore()
                assertNull(settings.state.value.selectedOutputDeviceId)
                assertNull(prefs.get(DesktopAudioSettings.PREF_DEVICE))
                assertTrue(engine.setDeviceCalls.isEmpty())

                // Developer-mode explicit in-session selection, then refresh/resume enumerates only.
                settings.selectDevice("dev-a")
                assertTrue(awaitTrue { engine.setDeviceCalls == listOf("dev-a") && !settings.state.value.deviceBusy })
                val listBefore = engine.listCalls.get()
                settings.refreshDevices()
                assertTrue(awaitTrue { engine.listCalls.get() > listBefore })
                assertEquals(listOf("dev-a"), engine.setDeviceCalls.toList(), "refresh must not switch the device")
                assertEquals("dev-a", settings.state.value.selectedOutputDeviceId)
                assertEquals(0, engine.playCalls.get())
                assertEquals(0, engine.pauseCalls.get())

                // A device disappearing while in use reports the loss without claiming a new actual route.
                engine.devices = listOf(AudioOutputDevice("dev-b", "B", isDefault = true))
                val listMid = engine.listCalls.get()
                settings.refreshDevices()
                assertTrue(awaitTrue { engine.listCalls.get() > listMid && settings.state.value.deviceNotice != null })
                assertEquals("dev-a", settings.state.value.selectedOutputDeviceId, "do not claim system route without confirmation")
                assertEquals("The selected output device is no longer available", settings.state.value.deviceNotice)
                assertEquals(listOf("dev-a"), engine.setDeviceCalls.toList())
                settings.closeAndDrain()
            } finally {
                scope.cancel()
                delete(dir)
            }
        }
    }

    @Test
    fun eqFailureAndMissingAbiNeverClaimReady() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                // Working engine whose EQ interface rejects every installation: playback stays available, EQ never Ready.
                val engine = FakeAudioEngine()
                engine.eqAccept = { false }
                val graph = DesktopGraph.create(
                    profileDir = dir.resolve("eq-fail"),
                    audioEngineFactory = { engine },
                    connectConfig = DesktopConnectConfig.Disabled,
                )
                try {
                    val eq = graph.capabilities.get(FeatureKey.EQUALIZER)
                    assertIs<FeatureState.Unavailable>(eq)
                    assertEquals(ReasonCode.PROBE_FAILED, eq.reasonCode)
                    assertFalse(eq.isReady)
                    assertIs<FeatureState.Ready>(graph.capabilities.get(FeatureKey.AUDIO_ENGINE))
                    assertTrue(awaitTrue { graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS) is FeatureState.Ready })
                    graph.audioSettings.retryEq()
                    delay(120)
                    assertFalse(graph.capabilities.get(FeatureKey.EQUALIZER).isReady)
                    // Device error downgrades EQ to HARDWARE_MISSING; language refresh keeps the live failure.
                    engine.pendingEvents.add(EngineEvent.DeviceError(0L, -3))
                    assertTrue(awaitTrue { graph.player.ui.value.audioDeviceError == -3 })
                    assertTrue(awaitTrue { (graph.capabilities.get(FeatureKey.EQUALIZER) as? FeatureState.Unavailable)?.reasonCode == ReasonCode.HARDWARE_MISSING })
                    graph.refreshCapabilitiesForLanguage()
                    assertEquals(
                        ReasonCode.HARDWARE_MISSING,
                        (graph.capabilities.get(FeatureKey.EQUALIZER) as? FeatureState.Unavailable)?.reasonCode,
                    )
                    assertFalse(graph.capabilities.get(FeatureKey.EQUALIZER).isReady)
                } finally {
                    graph.shutdownBlocking()
                }

                // Missing JNI symbol/ABI: EQUALIZER is Unavailable(ABI_INCOMPATIBLE), never Ready even after retry/refresh.
                val graphAbi = DesktopGraph.create(
                    profileDir = dir.resolve("eq-abi"),
                    audioEngineFactory = { throw UnsatisfiedLinkError("missing JNI symbol engineSetEqIr") },
                    connectConfig = DesktopConnectConfig.Disabled,
                )
                try {
                    val eq = graphAbi.capabilities.get(FeatureKey.EQUALIZER)
                    assertIs<FeatureState.Unavailable>(eq)
                    assertEquals(ReasonCode.ABI_INCOMPATIBLE, eq.reasonCode)
                    assertFalse(eq.isReady)
                    graphAbi.audioSettings.retryEq()
                    graphAbi.refreshCapabilitiesForLanguage()
                    delay(100)
                    assertEquals(
                        ReasonCode.ABI_INCOMPATIBLE,
                        (graphAbi.capabilities.get(FeatureKey.EQUALIZER) as? FeatureState.Unavailable)?.reasonCode,
                    )
                } finally {
                    graphAbi.shutdownBlocking()
                }

                // Missing runtime (no library): RUNTIME_MISSING.
                val graphMissing = DesktopGraph.create(
                    profileDir = dir.resolve("eq-missing"),
                    audioEngineFactory = { throw IllegalStateException("xcore: failed to load native library") },
                    connectConfig = DesktopConnectConfig.Disabled,
                )
                try {
                    val eq = graphMissing.capabilities.get(FeatureKey.EQUALIZER)
                    assertIs<FeatureState.Unavailable>(eq)
                    assertEquals(ReasonCode.RUNTIME_MISSING, eq.reasonCode)
                } finally {
                    graphMissing.shutdownBlocking()
                }
            } finally {
                scope.cancel()
                delete(dir)
            }
        }
    }

    @Test
    fun prefsFailureReportsVolatileChanges() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                // Make prefs.json a non-empty directory so atomic persistence always fails while memory keeps values.
                val prefsPath = dir.resolve("prefs.json")
                Files.createDirectories(prefsPath)
                Files.writeString(prefsPath.resolve("blocker"), "x")
                val prefs = FilePrefs(prefsPath)
                val engine = FakeAudioEngine()
                val notices = java.util.concurrent.CopyOnWriteArrayList<String>()
                val settings = DesktopAudioSettings(engine, prefs, scope)
                settings.onNotice = { notices += it }
                settings.restore()
                assertTrue(awaitTrue { settings.state.value.eqState is FeatureState.Ready })
                settings.changeEq(settings.state.value.eqProfile.withBandGain(0, 4.0))
                assertTrue(awaitTrue { settings.state.value.eqProfile.effectivePresetId == EqPresets.CUSTOM && settings.state.value.eqNotice != null })
                val state = settings.state.value
                assertIs<FeatureState.Ready>(state.eqState, "the setting is applied in memory even when disk save fails")
                assertEquals("Setting applied but not saved to disk", state.eqNotice)
                assertTrue(notices.contains("Setting applied but not saved to disk"))
                assertEquals(4.0, state.eqProfile.gainsDb[0])
                assertEquals("custom", prefs.snapshot()[DesktopAudioSettings.PREF_EQ_PRESET])
                assertEquals("4", prefs.snapshot()[DesktopAudioSettings.PREF_EQ_CUSTOM]?.split(",")?.first())
                assertFalse(prefs.flush(), "blocked prefs path must report failed flush")
                settings.closeAndDrain()
            } finally {
                scope.cancel()
                delete(dir)
            }
        }
    }
}

