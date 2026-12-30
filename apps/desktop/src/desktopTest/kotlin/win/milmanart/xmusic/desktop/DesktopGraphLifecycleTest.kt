package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.ui.DesktopVideoRuntime

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.ClusterInfo
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.audio.TrackInfo
import win.milmanart.xmusic.audio.createAudioEngine
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.personalization.Telemetry
import win.milmanart.xmusic.player.ResumePoint
import win.milmanart.xmusic.desktop.update.UpdateFeedResolver
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Lifecycle and honesty tests for [DesktopGraph]. No GUI is created and no network request is made:
 * the graph only builds `InnerTube`, the player and the capability registry.
 */
class DesktopGraphLifecycleTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-desktop-graph-test-")

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 4_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            delay(20)
        }
        return condition()
    }

    /** Wraps a real engine, counting ticker calls and close() invocations. */
    private class CountingEngine(private val delegate: AudioEngine) : AudioEngine {
        val statusCalls = AtomicInteger()
        val pollCalls = AtomicInteger()
        val closeCalls = AtomicInteger()

        override val version: String get() = delegate.version
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = delegate.createTrack(contentLength, indexEnd)
        override fun setTrack(track: AudioTrack?, startSample: Long) = delegate.setTrack(track, startSample)
        override fun setNext(track: AudioTrack?) = delegate.setNext(track)
        override fun play(fadeMs: Int) = delegate.play(fadeMs)
        override fun pause(fadeMs: Int) = delegate.pause(fadeMs)
        override fun seek(sample: Long) = delegate.seek(sample)
        override fun setVolume(volume: Float) = delegate.setVolume(volume)
        override fun setVocalOff(on: Boolean) = delegate.setVocalOff(on)
        override fun status(): EngineStatus {
            statusCalls.incrementAndGet()
            return delegate.status()
        }
        override fun pollEvent(): EngineEvent? {
            pollCalls.incrementAndGet()
            return delegate.pollEvent()
        }
        override fun stopDevice() = delegate.stopDevice()
        override fun listOutputDevices() = delegate.listOutputDevices()
        override fun setOutputDevice(deviceId: String?): Boolean = delegate.setOutputDevice(deviceId)
        override fun setEqTaps(taps: FloatArray?): Boolean = delegate.setEqTaps(taps)
        override fun close() {
            closeCalls.incrementAndGet()
            delegate.close()
        }
    }

    /** Pure in-memory fake engine for concurrency tests (no native library needed). */
    private class FakeEngine(private val versionName: String = "fake-xcore-1.0") : AudioEngine {
        val statusCalls = AtomicInteger()
        val closeCalls = AtomicInteger()
        val setTrackCalls = AtomicInteger()
        @Volatile var closed = false

        override val version: String = versionName
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("fake engine has no tracks")
        override fun setTrack(track: AudioTrack?, startSample: Long) {
            setTrackCalls.incrementAndGet()
        }
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) = Unit
        override fun pause(fadeMs: Int) = Unit
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus {
            statusCalls.incrementAndGet()
            return EngineStatus(PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0, -1)
        }
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() = Unit
        override fun close() {
            closeCalls.incrementAndGet()
            closed = true
        }
    }

    private class DeviceErrorEngine : AudioEngine {
        @Volatile var pendingErrors = 0
        @Volatile var playing = false
        @Volatile var closed = false

        override val version: String = "device-error-fake"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no tracks")
        override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) = Unit
        override fun pause(fadeMs: Int) = Unit
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus = EngineStatus(
            if (playing) PlayState.PLAYING else PlayState.STOPPED,
            false, 0, 0, 0, 48_000, 0, if (playing) 1L else 0L, 0, -1,
        )
        override fun pollEvent(): EngineEvent? {
            if (pendingErrors > 0) {
                pendingErrors--
                return EngineEvent.DeviceError(0L, -3)
            }
            return null
        }
        override fun stopDevice() = Unit
        override fun close() { closed = true }
    }

    private class HangingCloseEngine : AudioEngine {
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val closeCalls = AtomicInteger()

        override val version: String = "hanging-close"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no tracks")
        override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) = Unit
        override fun pause(fadeMs: Int) = Unit
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus =
            EngineStatus(PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0, -1)
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() = Unit
        override fun close() {
            closeCalls.incrementAndGet()
            entered.complete(Unit)
            runBlocking { release.await() }
        }
    }

    @Test
    fun deviceErrorEventMarksCapabilityUnavailableAndRecoveryRestoresReady(): Unit = runBlocking {
        val dir = tempDir()
        try {
            val engine = DeviceErrorEngine()
            val graph = DesktopGraph.create(profileDir = dir, audioEngineFactory = { engine })
            try {
                engine.pendingErrors = 1
                assertTrue(
                    awaitTrue { graph.capabilities.get(FeatureKey.AUDIO_ENGINE) is FeatureState.Unavailable },
                    "AUDIO_ENGINE must stop claiming Ready after a device failure",
                )
                val failed = assertIs<FeatureState.Unavailable>(graph.capabilities.get(FeatureKey.AUDIO_ENGINE))
                assertEquals(ReasonCode.HARDWARE_MISSING, failed.reasonCode)
                assertTrue(failed.message.contains("код") || failed.message.contains("code"), failed.message)
                assertEquals(-3, graph.player.ui.value.audioDeviceError)

                engine.playing = true
                assertTrue(
                    awaitTrue { graph.capabilities.get(FeatureKey.AUDIO_ENGINE) is FeatureState.Ready },
                    "AUDIO_ENGINE must return to Ready when playback output recovers",
                )
                assertNull(graph.player.ui.value.audioDeviceError)
            } finally {
                graph.shutdown()
            }
            assertTrue(engine.closed)
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun shutdownCallerBudgetIsHonoredWhenEngineCloseBlocks(): Unit = runBlocking {
        val dir = tempDir()
        try {
            val engine = HangingCloseEngine()
            val graph = DesktopGraph.create(profileDir = dir, audioEngineFactory = { engine })
            delay(50)
            val started = System.nanoTime()
            graph.shutdown(timeoutMs = 250)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue(elapsedMs < 1_500, "shutdown blocked ${elapsedMs} ms past its 250 ms budget")
            assertTrue(awaitTrue(2_000) { engine.entered.isCompleted }, "engine.close must still be attempted")
            engine.release.complete(Unit)
            assertTrue(graph.shutdownBlocking(2_000), "cleanup must finish after the blocking close returns")
            assertEquals(1, engine.closeCalls.get(), "engine.close called exactly once")
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun timedOutCleanupDoesNotCloseSuccessorGraphResources(): Unit = runBlocking {
        val dir1 = tempDir()
        val dir2 = tempDir()
        try {
            val firstEngine = FakeEngine()
            val first = DesktopGraph.create(profileDir = dir1, audioEngineFactory = { firstEngine })
            val barrierEntered = CompletableDeferred<Unit>()
            val barrierRelease = CompletableDeferred<Unit>()
            first.beforePersonalizationClose = {
                barrierEntered.complete(Unit)
                barrierRelease.await()
            }
            // Caller budget expires while A is blocked immediately before its W3 drain.
            assertFalse(first.shutdown(timeoutMs = 150))
            withTimeout(3_000) { barrierEntered.await() }
            assertFalse(first.isShutdownFinished)
            val secondEngine = FakeEngine()
            val second = DesktopGraph.create(profileDir = dir2, audioEngineFactory = { secondEngine })
            try {
                assertTrue(awaitTrue { second.capabilities.get(FeatureKey.AUDIO_ENGINE) is FeatureState.Ready })
                Telemetry.log("successor_before", source = "TEST")
                second.personalization.flushTelemetry(3_000)
                assertTrue(
                    second.personalization.store.allEvents(100).any { it.type == "successor_before" },
                    "successor marker before A cleanup must persist",
                )
                barrierRelease.complete(Unit)
                // Old cleanup finished; it must not have closed the successor graph's engine/HTTP or telemetry.
                assertTrue(first.shutdownBlocking(3_000), "first graph cleanup should complete")
                Telemetry.log("successor_after", source = "TEST")
                second.personalization.flushTelemetry(3_000)
                val types = second.personalization.store.allEvents(100).map { it.type }
                assertTrue("successor_before" in types, "pre-existing successor telemetry must survive A cleanup: $types")
                assertTrue("successor_after" in types, "successor telemetry after A cleanup must persist: $types")
                assertFalse(secondEngine.closed, "old cleanup must not close the successor engine")
                assertTrue(second.audioEngineAvailable)
                assertIs<FeatureState.Ready>(second.capabilities.get(FeatureKey.AUDIO_ENGINE))
                assertEquals(0, secondEngine.closeCalls.get())
            } finally {
                barrierRelease.complete(Unit)
                second.shutdown()
            }
            assertEquals(1, secondEngine.closeCalls.get())
            assertEquals(1, firstEngine.closeCalls.get())
        } finally {
            deleteRecursively(dir1)
            deleteRecursively(dir2)
        }
    }

    @Test
    fun realGraphPublishesHonestCapabilitiesAndShutsDownCleanlyTwice(): Unit = runBlocking {
        val xcoreProp = System.getProperty("xmusic.xcore.dir")?.trim()?.takeIf { it.isNotEmpty() }
            ?: fail("xmusic.xcore.dir is not set: run with -PxcoreDir=native/xcore/build/windows-x64 (root build forwards it to desktopTest)")
        assertTrue(
            Files.isDirectory(Path.of(xcoreProp)),
            "xcore directory does not exist: $xcoreProp",
        )

        val dir = tempDir()
        try {
            // Seed persisted audio settings to verify they are restored into the player.
            FilePrefs(dir.resolve("prefs.json")).apply {
                put("audio.volume", "0.35")
                put("audio.quality", "HIGH")
            }

            val firstEngine = CountingEngine(createAudioEngine())
            val graph = DesktopGraph.create(profileDir = dir, audioEngineFactory = { firstEngine })
            try {
                assertEquals(dir.toAbsolutePath().normalize(), graph.profileDir)
                assertEquals(dir.resolve("prefs.json"), graph.prefs.file)
                assertTrue(graph.audioEngineAvailable)
                assertNull(graph.audioEngineUnavailableReason)
                assertNull(graph.engineFailure)
                assertEquals(firstEngine.version, graph.xcoreVersion)
                assertTrue(graph.xcoreVersion.isNotBlank())

                // ---- honest capability table ----
                // Downloads storage initializes asynchronously on IO; it becomes Ready once the scan finishes.
                assertTrue(
                    awaitTrue { graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS) is FeatureState.Ready },
                    "OFFLINE_DOWNLOADS should become Ready: ${graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS)}",
                )
                val snapshot = graph.capabilities.snapshot.value
                assertEquals(FeatureKey.entries.toSet(), snapshot.knownKeys, "every FeatureKey must have an explicit state")
                val engineState = snapshot[FeatureKey.AUDIO_ENGINE]
                assertIs<FeatureState.Ready>(engineState)
                assertEquals(firstEngine.version, engineState.detail)
                val downloadsCap = snapshot[FeatureKey.OFFLINE_DOWNLOADS]
                assertIs<FeatureState.Ready>(downloadsCap)
                assertEquals("Local WebM/Opus", downloadsCap.detail)

                val expectedReasons = mapOf(
                    FeatureKey.FOCUS_LOCAL to ReasonCode.ADAPTER_NOT_WIRED,
                    FeatureKey.FOCUS_NPU to ReasonCode.PLATFORM_UNSUPPORTED,
                    FeatureKey.FOCUS_GPU to ReasonCode.HARDWARE_MISSING,
                    FeatureKey.FOCUS_HOST to ReasonCode.DISABLED_BY_USER,
                    FeatureKey.AUDIO_MOOD to ReasonCode.ADAPTER_NOT_WIRED,
                    FeatureKey.AUDIO_FEATURES to ReasonCode.ADAPTER_NOT_WIRED,
                    FeatureKey.CONNECT_SYNC to ReasonCode.DISABLED_BY_USER,
                    FeatureKey.YOUTUBE_SIGN_IN to ReasonCode.DISABLED_BY_USER,
                    FeatureKey.SUBTITLE_TRANSLATION to ReasonCode.NOT_IMPLEMENTED,
                    FeatureKey.UPDATES to ReasonCode.NOT_IMPLEMENTED,
                    FeatureKey.WIDGETS to ReasonCode.NOT_IMPLEMENTED,
                    FeatureKey.SYSTEM_TRAY to ReasonCode.ADAPTER_NOT_WIRED,
                    FeatureKey.GLOBAL_HOTKEYS to ReasonCode.ADAPTER_NOT_WIRED,
                    FeatureKey.MEDIA_SESSION to ReasonCode.ADAPTER_NOT_WIRED,
                    FeatureKey.SLEEP_INHIBIT to ReasonCode.ADAPTER_NOT_WIRED,
                )
                assertEquals(
                    FeatureKey.entries.toSet() - setOf(
                        FeatureKey.AUDIO_ENGINE,
                        FeatureKey.OFFLINE_DOWNLOADS,
                        FeatureKey.PERSONALIZATION_SYNC,
                        FeatureKey.EQUALIZER,
                        FeatureKey.TRACK_VIDEO,
                    ),
                    expectedReasons.keys,
                    "test table must cover every dynamic key",
                )
                // Working xcore: the EQ FIR path is Ready; a fresh profile without Connect reports sign-in honestly.
                val eqState = snapshot[FeatureKey.EQUALIZER]
                assertIs<FeatureState.Ready>(eqState, "EQUALIZER should be Ready with the real xcore FIR: $eqState")
                assertEquals("xcore-fir-4096", eqState.detail)
                // A fresh desktop profile is not paired with Connect: history is local-only, sync is unavailable.
                val personalizationSync = assertIs<FeatureState.Unavailable>(
                    snapshot[FeatureKey.PERSONALIZATION_SYNC],
                    "PERSONALIZATION_SYNC must be Unavailable on an unpaired profile",
                )
                assertEquals(ReasonCode.SIGN_IN_REQUIRED, personalizationSync.reasonCode)
                assertFalse(snapshot.isUsable(FeatureKey.PERSONALIZATION_SYNC))
                for ((key, reason) in expectedReasons) {
                    val state = snapshot[key]
                    assertIs<FeatureState.Unavailable>(state, "$key must be Unavailable, was $state")
                    assertEquals(reason, state.reasonCode, "$key reason code")
                    assertTrue(state.message.isNotBlank(), "$key must explain why it is unavailable")
                    assertFalse(snapshot.isUsable(key), "$key must not claim to be usable")
                    assertFalse(state.isReady, "$key must never be Ready")
                }
                // Wave 6 video capability is honest: Ready only when the verified worker handshake succeeds.
                val videoState = snapshot[FeatureKey.TRACK_VIDEO]
                if (DesktopVideoRuntime.available) {
                    assertIs<FeatureState.Ready>(videoState, "TRACK_VIDEO should be Ready with the built video worker: $videoState")
                } else {
                    val unavailable = assertIs<FeatureState.Unavailable>(videoState, "TRACK_VIDEO must be Unavailable without worker: $videoState")
                    assertEquals(ReasonCode.NOT_IMPLEMENTED, unavailable.reasonCode)
                }

                // ---- player wiring: downloads attached, guest-only, no connect/offload, prefs restored ----
                assertNotNull(graph.player.downloads, "desktop downloads store must be attached to the player")
                assertTrue(graph.downloads === graph.player.downloads, "graph and player share one downloads store")
                assertEquals(dir.resolve("downloads"), graph.downloads.directory)
                assertNull(graph.connect, "a default profile must not create a Connect client")
                assertFalse(graph.connectEnabled)
                assertFalse(graph.connectPersistent)
                assertIs<DesktopConnectConfig.Disabled>(graph.connectConfig)
                assertNull(graph.connectEndpointId)
                assertEquals(Quality.HIGH, graph.player.quality)
                assertEquals(0.35f, graph.player.ui.value.volume)
                assertFalse(graph.yt.signedIn.value, "guest InnerTube must not be signed in")
                assertTrue(graph.personalization.historyEnabled())
                assertTrue(graph.personalization.isPersistent, "the real profile must use the durable SQLite store")
                assertTrue(Files.isRegularFile(dir.resolve(DesktopPersonalizationStore.DB_NAME)))
                assertIs<DesktopPersonalizationStore>(graph.personalization.store)
                assertNull(graph.personalization.registry.active("residual_linear"), "fresh profile has no trained model")

                // A committed volume change is persisted through onVolumeChanged.
                graph.player.setVolume(0.5f, commit = true)
                assertEquals("0.5", graph.prefs.get(DesktopGraph.PREF_AUDIO_VOLUME))

                // Session-only secret is visible while the graph runs.
                graph.secrets.put("""{"device_token":"session-only"}""")
                assertEquals("""{"device_token":"session-only"}""", graph.secrets.get())
                assertFalse(graph.secrets.isPersistent)

                // ---- the player ticker is actually running before shutdown ----
                assertTrue(
                    awaitTrue { firstEngine.statusCalls.get() > 0 },
                    "player ticker should query engine.status() before shutdown",
                )

                // ---- shutdown ----
                graph.shutdown()
                assertEquals(1, firstEngine.closeCalls.get(), "engine.close() must be called exactly once")
                assertFalse(graph.audioEngineAvailable, "closed real engine is no longer usable")
                assertIs<FeatureState.Unknown>(graph.capabilities.get(FeatureKey.AUDIO_ENGINE))
                assertIs<FeatureState.Unknown>(graph.capabilities.get(FeatureKey.EQUALIZER))
                assertIs<FeatureState.Unknown>(graph.capabilities.get(FeatureKey.YOUTUBE_SIGN_IN))
                assertNull(graph.secrets.get(), "session secret must be cleared on shutdown")
                assertTrue(graph.integration.isClosed)
                assertEquals(PlayState.STOPPED, firstEngine.status().state)

                // Ticker stopped: no more status/poll calls after shutdown.
                val statusAfter = firstEngine.statusCalls.get()
                val pollAfter = firstEngine.pollCalls.get()
                delay(400)
                assertEquals(statusAfter, firstEngine.statusCalls.get(), "player ticker kept polling after shutdown")
                assertEquals(pollAfter, firstEngine.pollCalls.get(), "player ticker kept polling events after shutdown")
                assertFalse(graph.player.ui.value.playing)

                // Idempotent: calling shutdown again (suspend, blocking, Closeable) changes nothing.
                graph.shutdown()
                assertTrue(graph.shutdownBlocking())
                graph.close()
                assertEquals(1, firstEngine.closeCalls.get())
                assertTrue(Files.isRegularFile(dir.resolve("prefs.json")))
            } finally {
                graph.shutdownBlocking()
            }

            // ---- create/shutdown works twice in one process (HTTP client is recreated lazily) ----
            val secondEngine = CountingEngine(createAudioEngine())
            val second = DesktopGraph.create(profileDir = dir, audioEngineFactory = { secondEngine })
            try {
                assertTrue(second.audioEngineAvailable)
                assertIs<FeatureState.Ready>(second.capabilities.get(FeatureKey.AUDIO_ENGINE))
                assertEquals(0.5f, second.player.ui.value.volume, "persisted volume survives a graph restart")
                assertEquals(Quality.HIGH, second.player.quality)
                assertTrue(awaitTrue { secondEngine.statusCalls.get() > 0 })
                second.shutdown()
                assertEquals(1, secondEngine.closeCalls.get())
                val calls = secondEngine.statusCalls.get()
                delay(300)
                assertEquals(calls, secondEngine.statusCalls.get(), "second graph's ticker must stop too")
            } finally {
                second.shutdownBlocking()
            }
            assertEquals(1, secondEngine.closeCalls.get())
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun engineCreationFailureFallsBackToUnavailableEngineHonestly(): Unit = runBlocking {
        val dir = tempDir()
        try {
            val boom = IllegalStateException("xcore: failed to load native library (test)")
            val graph = DesktopGraph.create(profileDir = dir, audioEngineFactory = { throw boom })
            try {
                val engine = graph.engine
                assertIs<UnavailableAudioEngine>(engine)
                assertFalse(graph.audioEngineAvailable)
                assertEquals(boom, graph.engineFailure)
                assertEquals(boom, engine.cause)
                assertEquals(UnavailableAudioEngine.VERSION, graph.xcoreVersion)
                assertTrue(graph.audioEngineUnavailableReason.orEmpty().contains("failed to load native library"))

                val state = graph.capabilities.get(FeatureKey.AUDIO_ENGINE)
                assertIs<FeatureState.Unavailable>(state)
                assertEquals(ReasonCode.RUNTIME_MISSING, state.reasonCode)
                assertTrue(state.message.contains("failed to load native library"))
                assertFalse(state.isUsable)
                // Other features keep their normal honest states.
                assertIs<FeatureState.Unavailable>(graph.capabilities.get(FeatureKey.FOCUS_LOCAL))
                assertEquals(FeatureKey.entries.toSet(), graph.capabilities.snapshot.value.knownKeys)

                // No fake playback: STOPPED status, zero cursor, no events, commands are no-ops, createTrack throws.
                val status = engine.status()
                assertEquals(PlayState.STOPPED, status.state)
                assertEquals(0L, status.cursor)
                assertEquals(0L, status.framesPlayed)
                assertEquals(UnavailableAudioEngine.SAMPLE_RATE, status.sampleRate)
                assertFalse(status.buffering)
                assertNull(engine.pollEvent())
                engine.play()
                engine.pause()
                engine.seek(48_000)
                engine.setVolume(0.7f)
                engine.setVocalOff(true)
                engine.setNext(null)
                engine.setTrack(null, 0)
                engine.stopDevice()
                assertEquals(PlayState.STOPPED, engine.status().state)
                assertEquals(0L, engine.status().cursor)
                assertFailsWith<IllegalStateException> { engine.createTrack(1_000_000L, 0L) }

                // The player ticker still runs safely against the stand-in engine.
                delay(150)
                assertFalse(graph.player.ui.value.playing)

                graph.shutdown()
                assertTrue(engine.closed)
                graph.shutdownBlocking()
                assertTrue(engine.closed)
                assertIs<FeatureState.Unknown>(graph.capabilities.get(FeatureKey.AUDIO_ENGINE))
            } finally {
                graph.shutdownBlocking()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun concurrentShutdownCallersWaitForSingleCleanTeardown(): Unit = runBlocking {
        val dir = tempDir()
        try {
            val engine = FakeEngine()
            val graph = DesktopGraph.create(profileDir = dir, audioEngineFactory = { engine })
            try {
                assertIs<FeatureState.Ready>(graph.capabilities.get(FeatureKey.AUDIO_ENGINE))
                assertEquals("fake-xcore-1.0", graph.xcoreVersion)
                assertTrue(awaitTrue { engine.statusCalls.get() > 0 }, "ticker should poll the fake engine")

                // Four independent callers race shutdown; one performs teardown, the others wait for completion.
                val callers = List(4) { index ->
                    async(Dispatchers.Default) {
                        if (index % 2 == 0) graph.shutdown() else graph.shutdownBlocking(5_000)
                    }
                }
                callers.awaitAll()

                assertEquals(1, engine.closeCalls.get(), "engine.close() must run exactly once under concurrent shutdown")
                assertTrue(graph.shutdownBlocking())
                val statusAfter = engine.statusCalls.get()
                val trackCallsAfter = engine.setTrackCalls.get()
                delay(350)
                assertEquals(statusAfter, engine.statusCalls.get(), "ticker must stay stopped after concurrent shutdown")
                assertEquals(trackCallsAfter, engine.setTrackCalls.get(), "shutdown must not re-touch the engine")
                assertEquals(PlayState.STOPPED, engine.status().state)
                assertNotNull(graph.prefs.file)
            } finally {
                graph.shutdownBlocking()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun desktopGraphRefusesLegacyPythonProfileDirectory() {
        val dir = tempDir()
        try {
            val legacy = dir.resolve("xMusic")
            Files.createDirectories(legacy)
            // Simulate a Python profile location only if the actual environment variables point at our temp base:
            // direct create() can only be checked through DesktopProfile's guard with injected env.
            val fakeLegacy = DesktopProfile.isLegacyPythonProfileDir(
                java.nio.file.Paths.get("C:\\Users\\tester\\AppData\\Roaming\\xMusic"),
                DesktopOs.WINDOWS,
                mapOf("APPDATA" to "C:\\Users\\tester\\AppData\\Roaming"),
            )
            assertTrue(fakeLegacy)
            assertFalse(
                DesktopProfile.isLegacyPythonProfileDir(
                    java.nio.file.Paths.get("C:\\Users\\tester\\AppData\\Local\\xMusic-Unified"),
                    DesktopOs.WINDOWS,
                    mapOf("LOCALAPPDATA" to "C:\\Users\\tester\\AppData\\Local"),
                ),
            )
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun graphOwnsUpdaterAndRelaunchAndClosesUpdaterOnShutdown(): Unit = runBlocking {
        val dir = tempDir()
        try {
            val engine = FakeEngine()
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { engine },
                integrationFactory = { DesktopIntegration.noop() },
                restoreResume = false,
            )
            assertNotNull(graph.relaunch)
            assertNotNull(graph.updater)
            assertFalse(graph.updater.isClosed)
            assertIs<FeatureState.Unavailable>(graph.capabilities.get(FeatureKey.UPDATES))
            assertTrue(graph.shutdownBlocking(4_000), "graph cleanup must close the owned updater")
            assertTrue(graph.updater.isClosed)
            assertTrue(graph.updater.closeAndJoin(1_000), "updater close is idempotent")
            assertTrue(graph.shutdownBlocking(1_000), "second shutdown remains clean")
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun installedLayoutGraphPublishesUpdatesReadyWithoutNetworkBeforeStartupDelay(): Unit = runBlocking {
        val dir = tempDir()
        val root = TestZips.createInstalledRoot(dir, version = "0.5.0-unified")
        try {
            val profile = dir.resolve("profile")
            val emptyFeed = dir.resolve("empty-feed")
            Files.createDirectories(profile)
            Files.createDirectories(emptyFeed)
            Files.writeString(profile.resolve(UpdateFeedResolver.FEED_FILE_NAME), emptyFeed.toString(), Charsets.UTF_8)
            val engine = FakeEngine()
            val graph = DesktopGraph.create(
                profileDir = profile,
                audioEngineFactory = { engine },
                integrationFactory = { DesktopIntegration.noop() },
                restoreResume = false,
                installRoot = root,
                runningVersion = "0.5.0-unified",
            )
            try {
                val updates = graph.capabilities.get(FeatureKey.UPDATES)
                assertIs<FeatureState.Ready>(updates, "installed layout exposes updater capability")
                assertFalse(graph.updater.isClosed)
            } finally {
                assertTrue(graph.shutdownBlocking(4_000))
                assertTrue(graph.updater.isClosed)
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun smokeGraphUpdaterPerformsNoIoAndClosesCleanly(): Unit = runBlocking {
        val dir = tempDir()
        val profile = dir.resolve("smoke-profile")
        try {
            val graph = DesktopGraph.create(
                profileDir = profile,
                audioEngineFactory = { FakeEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                integrationFactory = { DesktopIntegration.noop() },
                restoreResume = false,
                smoke = true,
                afterUpdate = true,
            )
            try {
                assertNotNull(graph.updater)
                assertIs<FeatureState.Unavailable>(graph.capabilities.get(FeatureKey.UPDATES))
                assertNull(graph.updater.ui.value.checkMessage)
                graph.updater.checkNow(true)
                graph.updater.install()
                graph.updater.onForeground()
                assertFalse(Files.exists(profile.resolve("updates"), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                assertFalse(Files.exists(profile.resolve(UpdateFeedResolver.FEED_FILE_NAME)))
            } finally {
                assertTrue(graph.shutdownBlocking(4_000))
                assertTrue(graph.updater.isClosed)
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun createFailureClosesIntegrationShutsDownPlayerAndClosesEngineOnce() {
        val dir = tempDir()
        try {
            val engine = FakeEngine()
            val integration = DesktopIntegration()
            val config = DesktopConnectConfig.Configured(
                "ws://127.0.0.1:1/ws",
                "0123456789abcdef0123456789abcdef",
            )
            val boom = assertFailsWith<IllegalStateException> {
                DesktopGraph.create(
                    profileDir = dir,
                    audioEngineFactory = { engine },
                    connectConfig = config,
                    connectHttpFactory = { throw IllegalStateException("http-factory-boom") },
                    integrationFactory = { integration },
                )
            }
            assertEquals("http-factory-boom", boom.message)
            assertTrue(integration.isClosed, "create failure must close the integration (native threads)")
            assertEquals(1, engine.closeCalls.get(), "engine must be closed exactly once on create failure")
            assertTrue(engine.closed)
            // The player ticker must not keep polling a closed engine after the failed create.
            val calls = engine.statusCalls.get()
            Thread.sleep(300)
            assertEquals(calls, engine.statusCalls.get(), "player ticker leaked after failed create")
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun blockedWriterReturnsIncompleteThenClosesOnce(): Unit = runBlocking {
        val dir = tempDir()
        try {
            val engine = FakeEngine()
            val graph = DesktopGraph.create(profileDir = dir, audioEngineFactory = { engine })
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            graph.personalization.beforeTelemetryUninstall = {
                entered.complete(Unit)
                release.await()
            }
            val timedCaller = async(Dispatchers.Default) { graph.shutdownBlocking(150) }
            withTimeout(3_000) { entered.await() }
            assertFalse(timedCaller.await(), "caller deadline must report incomplete while the writer is blocked")
            assertFalse(graph.isShutdownFinished)
            assertTrue(graph.personalization.isPersistent, "SQLite must stay open while the drain is blocked")
            release.complete(Unit)
            assertTrue(graph.shutdownBlocking(5_000), "cleanup completes after the blocked writer is released")
            assertTrue(graph.isShutdownFinished)
            assertFalse(graph.personalization.isPersistent)
            assertEquals(1, engine.closeCalls.get(), "engine closes exactly once")
            DesktopPersonalizationStore(dir.resolve(DesktopPersonalizationStore.DB_NAME)).use { reopened ->
                assertTrue(reopened.usable, "database must be reopenable after completed shutdown")
            }
            assertTrue(graph.shutdownBlocking(), "successful completion remains true on later calls")
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun mediaUpdateFinishesBeforeIntegrationDestroy(): Unit = runBlocking {
        val dir = tempDir()
        try {
            val events = Collections.synchronizedList(ArrayList<String>())
            val updateEntered = CompletableDeferred<Unit>()
            val releaseUpdate = CompletableDeferred<Unit>()
            val firstUpdate = AtomicBoolean(false)
            val bridge = object : MediaSessionBridge, AutoCloseable {
                override val isSupported: Boolean = true
                override fun bindButtons(
                    onPlay: () -> Unit,
                    onPause: () -> Unit,
                    onNext: () -> Unit,
                    onPrev: () -> Unit,
                    onSeek: (Long) -> Unit,
                ): Boolean = true
                override fun update(state: MediaSessionState) {
                    events.add("update-start")
                    if (firstUpdate.compareAndSet(false, true)) {
                        updateEntered.complete(Unit)
                        runBlocking { releaseUpdate.await() }
                    }
                    events.add("update-end")
                }
                override fun clear() {
                    events.add("clear")
                }
                override fun close() {
                    events.add("close")
                }
            }
            val integration = DesktopIntegration(mediaSession = bridge)
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakeEngine() },
                integrationFactory = { integration },
            )
            try {
                val song = Song("vid-media", "Media Title")
                assertTrue(graph.player.parkIfIdle(ResumePoint(listOf(song), 0, 0L, false)) { true })
                withTimeout(3_000) { updateEntered.await() }
                val shutting = async(Dispatchers.Default) { graph.shutdownBlocking(5_000) }
                delay(150)
                assertFalse(events.contains("clear"), "integration.clear must wait for the in-flight update: $events")
                assertFalse(events.contains("close"), "integration close must wait for the in-flight update: $events")
                assertFalse(shutting.isCompleted, "shutdown must wait for the media update to finish")
                releaseUpdate.complete(Unit)
                assertTrue(shutting.await(), "shutdown completes once the update finishes")
            } finally {
                releaseUpdate.complete(Unit)
                graph.shutdownBlocking()
            }
            val updateEnd = events.indexOf("update-end")
            assertTrue(updateEnd >= 0, "update must have completed: $events")
            val clearIdx = events.indexOf("clear")
            assertTrue(clearIdx > updateEnd, "integration clear must happen after update-end: $events")
            val closeIdx = events.indexOf("close")
            if (closeIdx >= 0) assertTrue(closeIdx > updateEnd, "bridge close must happen after update-end: $events")
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun failedReopenNeverPublishesReadyAfterLanguageOrReconnect(): Unit = runBlocking {
        val dir = tempDir()
        val prevLang = Lang.current
        DesktopTestBroker().use { broker ->
            try {
                // Establish a healthy profile, then corrupt the DB so reopen fails closed.
                val prefs0 = FilePrefs(dir.resolve("prefs.json"))
                val seed = DesktopPersonalizationService(dir, prefs0) { null }
                seed.start()
                assertTrue(seed.closeAndDrain())
                Files.deleteIfExists(dir.resolve("${DesktopPersonalizationStore.DB_NAME}-wal"))
                Files.deleteIfExists(dir.resolve("${DesktopPersonalizationStore.DB_NAME}-shm"))
                Files.write(dir.resolve(DesktopPersonalizationStore.DB_NAME), ByteArray(8192) { 0x5A })
                val config = DesktopConnectConfig.Configured(broker.url(), "ep-w8-failed")
                val graph = DesktopGraph.create(
                    profileDir = dir,
                    audioEngineFactory = { FakeEngine() },
                    connectConfig = config,
                    connectSecretsFactory = { _, _ -> InMemorySecretStore() },
                )
                try {
                    assertTrue(graph.personalization.status.value.failed)
                    fun assertIoError(label: String) {
                        val state = assertIs<FeatureState.Unavailable>(
                            graph.capabilities.get(FeatureKey.PERSONALIZATION_SYNC),
                            "$label must be Unavailable(IO_ERROR), was ${graph.capabilities.get(FeatureKey.PERSONALIZATION_SYNC)}",
                        )
                        assertEquals(ReasonCode.IO_ERROR, state.reasonCode, label)
                        assertFalse(state.isUsable)
                    }
                    assertIoError("initial create")
                    Lang.set("en")
                    graph.refreshCapabilitiesForLanguage()
                    assertIoError("language en")
                    Lang.set("ru")
                    graph.refreshCapabilitiesForLanguage()
                    assertIoError("language ru")
                    graph.refreshPersonalizationCapability()
                    assertIoError("explicit refresh")
                    val client = assertNotNull(graph.connect)
                    assertTrue(client.pair("123456").isSuccess)
                    assertTrue(awaitTrue(5_000) { client.ui.value.linked }, "welcome must link the Connect client")
                    assertTrue(awaitTrue(2_000) { graph.personalization.status.value.failed })
                    assertIoError("after reconnect")
                    graph.refreshCapabilitiesForLanguage()
                    assertIoError("language after reconnect")
                    graph.refreshPersonalizationCapability()
                    assertIoError("explicit refresh after reconnect")
                    // Even with a live linked/ready Connect UI, failed storage stays IO_ERROR in the pure mapping.
                    val direct = personalizationSyncStateFor(
                        graph.personalization.status.value,
                        ConnectUi(linked = true, ready = true),
                    )
                    assertEquals(ReasonCode.IO_ERROR, assertIs<FeatureState.Unavailable>(direct).reasonCode)
                } finally {
                    graph.shutdownBlocking()
                    Lang.set(prevLang)
                }
            } finally {
                deleteRecursively(dir)
            }
        }
    }

    @Test
    fun readyEmptyWelcomeCancelsDesktopFallback(): Unit = runBlocking {
        var restores = 0
        var linkedAtStart: Boolean? = null
        // A ready welcome (even with an empty queue) ends the fallback attempt without local restore.
        val readyUi = MutableStateFlow(ConnectUi(linked = true, ready = false))
        val readyJob = launch(Dispatchers.Default) {
            delay(40)
            readyUi.value = ConnectUi(linked = true, ready = true)
        }
        assertFalse(
            awaitLinkedResumeFallback(readyUi, 2_000) {
                linkedAtStart = it
                restores++
            },
        )
        readyJob.join()
        assertEquals(0, restores)
        assertNull(linkedAtStart)
        // Unlink also ends the attempt without fallback.
        val unlinkUi = MutableStateFlow(ConnectUi(linked = true, ready = false))
        val unlinkJob = launch(Dispatchers.Default) {
            delay(40)
            unlinkUi.value = ConnectUi(linked = false, ready = false)
        }
        assertFalse(
            awaitLinkedResumeFallback(unlinkUi, 2_000) {
                linkedAtStart = it
                restores++
            },
        )
        unlinkJob.join()
        assertEquals(0, restores)
        // Only timeout while still linked and not ready performs the guarded fallback with linkedAtStart=true.
        val linkedOffline = MutableStateFlow(ConnectUi(linked = true, ready = false))
        assertTrue(
            awaitLinkedResumeFallback(linkedOffline, 80) {
                linkedAtStart = it
                restores++
            },
        )
        assertEquals(1, restores)
        assertEquals(true, linkedAtStart)
        // Already-ready state ends immediately.
        assertFalse(
            awaitLinkedResumeFallback(MutableStateFlow(ConnectUi(linked = true, ready = true)), 80) {
                restores++
            },
        )
        assertEquals(1, restores)
    }

    @Test
    fun finalSaveWaitsForPeriodicSaver(): Unit = runBlocking {
        val dir = tempDir()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            val song = Song("periodic-song", "Periodic Song")
            val saveStarted = CompletableDeferred<Unit>()
            val releaseSaver = CompletableDeferred<Unit>()
            val saveCount = AtomicInteger(0)
            val loop = launch(Dispatchers.Default) {
                runResumeSaveLoop(delayMs = 10) {
                    val point = ResumePoint(listOf(song), 0, 111L, false)
                    try {
                        saveCount.incrementAndGet()
                        DesktopResume.saveAuto(prefs, point)
                    } finally {
                        if (saveCount.get() == 1) {
                            saveStarted.complete(Unit)
                            releaseSaver.await() // barrier in the saver's finally block
                        }
                    }
                }
            }
            withTimeout(2_000) { saveStarted.await() }
            var finalSaveRan = false
            val shutdown = launch(Dispatchers.Default) {
                loop.cancelAndJoin()
                // Final save only runs after the periodic saver joined; newest position wins.
                DesktopResume.saveAuto(prefs, ResumePoint(listOf(song), 0, 222L, false))
                finalSaveRan = true
            }
            delay(120)
            assertFalse(finalSaveRan, "final save must wait until the in-flight periodic saver finishes")
            releaseSaver.complete(Unit)
            shutdown.join()
            assertTrue(finalSaveRan)
            val (point, _) = assertNotNull(DesktopResume.take(prefs))
            assertEquals(222L, point.positionMs, "newest position must win after the periodic saver joined")
            val countAfterShutdown = saveCount.get()
            delay(80)
            assertEquals(countAfterShutdown, saveCount.get(), "no periodic write may happen after close/cancel")
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun trayHideRestoreRunsOneHomeSessionPerReturn(): Unit = runBlocking {
        val dir = tempDir()
        try {
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakeEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
            )
            try {
                assertTrue(
                    awaitTrue(3_000) { graph.personalization.home.value.ui.value.predictionId != null },
                    "initial foreground must start one Home session",
                )
                graph.personalization.awaitIdle()
                val firstPrediction = graph.personalization.home.value.ui.value.predictionId
                // Repeated notifications while visible and ordinary focus gains keep the current Home session.
                graph.onWindowVisible()
                graph.onWindowVisible()
                graph.onForeground()
                graph.onForeground()
                graph.personalization.awaitIdle()
                assertEquals(firstPrediction, graph.personalization.home.value.ui.value.predictionId)
                assertEquals(1, predictionCount(graph))
                graph.onBackground()
                graph.onBackground()
                graph.personalization.awaitIdle()
                assertFalse(graph.personalization.home.value.isSessionActive())
                assertEquals(1, predictionCount(graph))
                // One hide -> background, next show -> fresh Home session (exactly one).
                graph.onWindowVisible()
                assertTrue(
                    awaitTrue(3_000) {
                        val p = graph.personalization.home.value.ui.value.predictionId
                        p != null && p != firstPrediction
                    },
                    "show after hide must start a fresh Home session",
                )
                graph.personalization.awaitIdle()
                assertEquals(2, predictionCount(graph))
                val secondPrediction = graph.personalization.home.value.ui.value.predictionId
                graph.onWindowVisible()
                graph.personalization.awaitIdle()
                assertEquals(secondPrediction, graph.personalization.home.value.ui.value.predictionId)
                assertEquals(2, predictionCount(graph))
                // A second hide/show cycle creates exactly one more session.
                graph.onBackground()
                graph.personalization.awaitIdle()
                graph.onWindowVisible()
                assertTrue(
                    awaitTrue(3_000) {
                        val p = graph.personalization.home.value.ui.value.predictionId
                        p != null && p != secondPrediction
                    },
                )
                graph.personalization.awaitIdle()
                assertEquals(3, predictionCount(graph))
            } finally {
                graph.shutdownBlocking()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun pausedLoadedTrackWithDeviceErrorNeverPlaysOnPowerResume(): Unit = runBlocking {
        val dir = tempDir()
        try {
            val audio = webmOpus("paused-error")
            val song = Song("paused-error", "Paused Error")
            seedLocalDownload(dir, song, audio)
            val engine = PausedRecordingEngine()
            var onSuspend: (() -> Unit)? = null
            var onResume: (() -> Unit)? = null
            val monitor = object : PowerEventMonitor {
                @Volatile private var running = false
                override val isSupported: Boolean get() = running
                override fun start(onSuspendCb: () -> Unit, onResumeCb: () -> Unit): Boolean {
                    onSuspend = onSuspendCb
                    onResume = onResumeCb
                    running = true
                    return true
                }
                override fun stop() {
                    running = false
                }
            }
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { engine },
                connectConfig = DesktopConnectConfig.Disabled,
                integrationFactory = { DesktopIntegration(powerEvents = monitor) },
            )
            try {
                assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
                graph.player.playSong(song)
                assertTrue(
                    awaitTrue(8_000) {
                        graph.player.ui.value.current?.videoId == song.videoId &&
                            engine.tracks.isNotEmpty() &&
                            engine.tracks.first().nextOffset == audio.size.toLong()
                    },
                    "offline track must load into a real player slot",
                )
                assertTrue(engine.playCalls.get() >= 1)
                graph.player.pause()
                assertTrue(awaitTrue(2_000) { !graph.player.ui.value.wantPlay && !graph.player.ui.value.playing })
                engine.pendingErrors = 1
                assertTrue(awaitTrue(2_000) { graph.player.ui.value.audioDeviceError == -3 })
                val playBeforeResume = engine.playCalls.get()
                val pauseBeforeSuspend = engine.pauseCalls.get()
                val suspendCb = assertNotNull(onSuspend)
                val resumeCb = assertNotNull(onResume)
                suspendCb.invoke()
                assertTrue(awaitTrue(2_000) { engine.pauseCalls.get() > pauseBeforeSuspend })
                assertEquals(0L, graph.powerResumeCount)
                resumeCb.invoke()
                assertTrue(awaitTrue(2_000) { graph.powerResumeCount == 1L })
                // Drain the player serial dispatcher so any queued work from suspend/resume would have run.
                graph.player.localResumePoint()
                delay(100)
                graph.player.localResumePoint()
                assertEquals(playBeforeResume, engine.playCalls.get(), "power resume must not call engine.play")
                assertFalse(graph.player.ui.value.wantPlay, "power resume must not set play intent")
                assertEquals(-3, graph.player.ui.value.audioDeviceError, "device error must remain until explicit retry")
                assertNull(graph.connect, "no remote command can be sent without a Connect client")
            } finally {
                graph.shutdownBlocking()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    private fun predictionCount(graph: DesktopGraph): Int =
        graph.personalization.store.allEvents(200).count { it.type == "prediction_created" }

    private fun fileKey(id: String): String =
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun webmOpus(tag: String, payloadSize: Int = 64): ByteArray {
        val header = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + "A_OPUS".toByteArray(Charsets.US_ASCII)
        val tagBytes = tag.toByteArray(Charsets.US_ASCII)
        val body = ByteArray(payloadSize) { i -> ((tag.hashCode() + i) and 0xFF).toByte() }
        return header + tagBytes + body
    }

    private fun seedLocalDownload(profileDir: Path, song: Song, bytes: ByteArray) {
        val downloadsDir = profileDir.resolve("downloads")
        Files.createDirectories(downloadsDir)
        Files.write(downloadsDir.resolve("${fileKey(song.videoId)}.audio"), bytes)
        val songJson = Json.encodeToString(Song.serializer(), song)
        val index = buildJsonObject {
            put("version", 1)
            put("smart", false)
            put("maxBytes", 1_073_741_824L)
            put(
                "saved",
                buildJsonObject {
                    put(
                        song.videoId,
                        buildJsonObject {
                            put("song", Json.parseToJsonElement(songJson))
                            put("bytes", bytes.size)
                            put("manual", true)
                        },
                    )
                },
            )
            put("groups", buildJsonObject {})
            put("plays", buildJsonObject {})
        }
        Files.writeString(downloadsDir.resolve("index.json"), index.toString(), Charsets.UTF_8)
    }

    private class RecordingTrack(override val id: Long, private val length: Long) : AudioTrack {
        private val data = ByteArray(length.toInt())
        @Volatile var nextOffset: Long = 0L
        @Volatile var released: Boolean = false
        override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Int {
            if (offset < 0 || off < 0 || len < 0 || off + len > data.size) return -1
            if (offset + len > length) return -1
            System.arraycopy(data, off, this.data, offset.toInt(), len)
            nextOffset = offset + len
            return 0
        }
        override fun nextFetch(maxLen: Int): LongRange? {
            val from = nextOffset
            if (from >= length) return null
            return from..minOf(length - 1, from + maxLen - 1L)
        }
        override fun setFetchLimitMs(ms: Long) = Unit
        override fun info(): TrackInfo = TrackInfo(
            headerReady = true, error = false, sampleRate = 48_000, channels = 2, preSkip = 0,
            clusters = 1, durationSamples = 48_000, contentLength = length,
            bytesResident = nextOffset, pcmBytes = 0, decodedUntil = 0,
        )
        override fun release() {
            released = true
        }
        override fun readBytes(offset: Long, dst: ByteArray, len: Int): Int = 0
        override fun clusterAt(sample: Long): ClusterInfo? = null
        override fun instWrite(epoch: Int, firstSample: Long, pcm: ShortArray, frames: Int, host: Boolean): Boolean = false
        override fun instReset(host: Boolean): Int = 0
        override fun instReadyUntil(from: Long, host: Boolean): Long = 0
        override fun hostInstSelected(): Boolean = false
    }

    private class PausedRecordingEngine : AudioEngine {
        val tracks = Collections.synchronizedList(ArrayList<RecordingTrack>())
        @Volatile var current: RecordingTrack? = null
        @Volatile var playingFlag = false
        @Volatile var pendingErrors = 0
        val playCalls = AtomicInteger()
        val pauseCalls = AtomicInteger()
        private val nextTrackId = AtomicInteger(7)
        override val version: String = "paused-recording-engine"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack =
            RecordingTrack(nextTrackId.incrementAndGet().toLong(), contentLength).also { tracks.add(it) }
        override fun setTrack(track: AudioTrack?, startSample: Long) {
            current = track as? RecordingTrack
        }
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) {
            playCalls.incrementAndGet()
            playingFlag = true
        }
        override fun pause(fadeMs: Int) {
            pauseCalls.incrementAndGet()
            playingFlag = false
        }
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus = EngineStatus(
            state = if (playingFlag) PlayState.PLAYING else PlayState.STOPPED,
            buffering = false,
            cursor = 4_800,
            framesPlayed = 100,
            underruns = 0,
            sampleRate = 48_000,
            vocalMix = 0,
            trackId = current?.id ?: 0L,
            softPauses = 0,
        )
        override fun pollEvent(): EngineEvent? {
            if (pendingErrors > 0) {
                pendingErrors--
                return EngineEvent.DeviceError(0L, -3)
            }
            return null
        }
        override fun stopDevice() = Unit
        override fun close() = Unit
    }
}
