package win.milmanart.xmusic.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.audio.createAudioEngine
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.innertube.Quality
import java.nio.file.Files
import java.nio.file.Path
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
            val firstEngine = HangingCloseEngine()
            val first = DesktopGraph.create(profileDir = dir1, audioEngineFactory = { firstEngine })
            delay(50)
            first.shutdown(timeoutMs = 150)  // owner budget expires while engine.close is still blocked
            val secondEngine = FakeEngine()
            val second = DesktopGraph.create(profileDir = dir2, audioEngineFactory = { secondEngine })
            try {
                assertTrue(awaitTrue { second.capabilities.get(FeatureKey.AUDIO_ENGINE) is FeatureState.Ready })
                firstEngine.release.complete(Unit)
                // Old cleanup finished; it must not have closed the successor graph's engine or HTTP client.
                assertTrue(first.shutdownBlocking(2_000), "first graph cleanup should complete")
                assertFalse(secondEngine.closed, "old cleanup must not close the successor engine")
                assertTrue(second.audioEngineAvailable)
                assertIs<FeatureState.Ready>(second.capabilities.get(FeatureKey.AUDIO_ENGINE))
                assertEquals(0, secondEngine.closeCalls.get())
            } finally {
                second.shutdown()
            }
            assertEquals(1, secondEngine.closeCalls.get())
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
                    FeatureKey.EQUALIZER to ReasonCode.NOT_IMPLEMENTED,
                    FeatureKey.FOCUS_LOCAL to ReasonCode.ADAPTER_NOT_WIRED,
                    FeatureKey.FOCUS_NPU to ReasonCode.ADAPTER_NOT_WIRED,
                    FeatureKey.FOCUS_GPU to ReasonCode.ADAPTER_NOT_WIRED,
                    FeatureKey.FOCUS_HOST to ReasonCode.NOT_IMPLEMENTED,
                    FeatureKey.AUDIO_MOOD to ReasonCode.ADAPTER_NOT_WIRED,
                    FeatureKey.AUDIO_FEATURES to ReasonCode.ADAPTER_NOT_WIRED,
                    FeatureKey.CONNECT_SYNC to ReasonCode.DISABLED_BY_USER,
                    FeatureKey.YOUTUBE_SIGN_IN to ReasonCode.ADAPTER_NOT_WIRED,
                    FeatureKey.TRACK_VIDEO to ReasonCode.NOT_IMPLEMENTED,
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
                    ),
                    expectedReasons.keys,
                    "test table must cover every dynamic key",
                )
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
}
