package win.milmanart.xmusic.desktop

import io.ktor.client.HttpClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioOutputDevice
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.ClusterInfo
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.audio.TrackInfo
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.JsChallengeSolver
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.personalization.ChoiceOrigin
import win.milmanart.xmusic.personalization.Telemetry
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopWave2WiringTest {
    private class FakeSecretStore(
        var stored: String? = null,
        override val isPersistent: Boolean = true,
    ) : DesktopSecretStore {
        val closeCalls = AtomicInteger()
        val getCalls = AtomicInteger()
        override fun get(): String? { getCalls.incrementAndGet(); return stored }
        override fun put(json: String) { stored = json }
        override fun clear() { stored = null }
        override fun close() { closeCalls.incrementAndGet(); stored = null }
    }

    private open class FakeGraphYt(
        http: HttpClient,
        prefs: Prefs,
        solver: JsChallengeSolver?,
    ) : InnerTube(http, prefs, solver) {
        var cookieLog = ArrayList<String?>()
        override fun setCookie(raw: String?) {
            cookieLog.add(raw)
            super.setCookie(raw)
        }
    }

    private class FakeEngine(
        override val version: String = "fake-wiring-engine",
    ) : AudioEngine {
        val closeCalls = AtomicInteger()
        @Volatile var eqAccept: (FloatArray?) -> Boolean = { true }
        @Volatile var eqCalls = AtomicInteger()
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
        override fun setEqTaps(taps: FloatArray?): Boolean {
            eqCalls.incrementAndGet()
            return eqAccept(taps)
        }
        override fun close() { closeCalls.incrementAndGet() }
    }

    private class TrapDevicesEngine : AudioEngine {
        val closeCalls = AtomicInteger()
        val deviceCalls = AtomicInteger()
        override val version: String = "trap-devices"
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
        override fun listOutputDevices(): List<AudioOutputDevice> {
            deviceCalls.incrementAndGet()
            error("smoke must not enumerate devices")
        }
        override fun setOutputDevice(deviceId: String?): Boolean {
            deviceCalls.incrementAndGet()
            error("smoke must not select devices")
        }
        override fun setEqTaps(taps: FloatArray?): Boolean = true
        override fun close() { closeCalls.incrementAndGet() }
    }

    private class FakeHotkeys : GlobalHotkeyManager, AutoCloseable {
        override var isSupported: Boolean = true
        override var isActive: Boolean = false
        val registerCalls = AtomicInteger()
        val unregisterCalls = AtomicInteger()
        val closeCalls = AtomicInteger()
        override fun register(bindings: Map<String, () -> Unit>): Boolean {
            registerCalls.incrementAndGet(); isActive = true; return true
        }
        override fun unregisterAll() { unregisterCalls.incrementAndGet(); isActive = false }
        override fun close() { closeCalls.incrementAndGet() }
    }

    private class RecordingEngine : AudioEngine {
        val tracks = Collections.synchronizedList(ArrayList<RecTrack>())
        @Volatile var current: RecTrack? = null
        private val nextId = AtomicInteger(3)
        override val version: String = "recording-engine"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack =
            RecTrack(nextId.incrementAndGet().toLong(), contentLength).also { tracks.add(it) }
        override fun setTrack(track: AudioTrack?, startSample: Long) { current = track as? RecTrack }
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) = Unit
        override fun pause(fadeMs: Int) = Unit
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus = EngineStatus(
            PlayState.STOPPED, false, 4_800, 0, 0, 48_000, 0, current?.id ?: 0L, 0, -1,
        )
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() = Unit
        override fun close() = Unit
    }

    private class RecTrack(override val id: Long, private val length: Long) : AudioTrack {
        @Volatile var nextOffset: Long = 0L
        override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Int {
            if (offset < 0 || off < 0 || len < 0 || off + len > data.size || offset + len > length) return -1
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
        override fun release() = Unit
        override fun readBytes(offset: Long, dst: ByteArray, len: Int): Int = 0
        override fun clusterAt(sample: Long): ClusterInfo? = null
        override fun instWrite(epoch: Int, firstSample: Long, pcm: ShortArray, frames: Int, host: Boolean): Boolean = false
        override fun instReset(host: Boolean): Int = 0
        override fun instReadyUntil(from: Long, host: Boolean): Long = 0
        override fun hostInstSelected(): Boolean = false
    }

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-wave2-wiring-test-")
    private fun delete(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            kotlinx.coroutines.delay(20)
        }
        return condition()
    }

    private fun fileKey(id: String): String =
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun seedLocalDownload(profileDir: Path, song: Song, bytes: ByteArray) {
        val downloadsDir = profileDir.resolve("downloads")
        Files.createDirectories(downloadsDir)
        Files.write(downloadsDir.resolve("${fileKey(song.videoId)}.audio"), bytes)
        val songJson = Json.encodeToString(Song.serializer(), song)
        val index = buildJsonObject {
            put("version", 1)
            put("smart", false)
            put("maxBytes", 1_073_741_824L)
            put("saved", buildJsonObject {
                put(song.videoId, buildJsonObject {
                    put("song", Json.parseToJsonElement(songJson))
                    put("bytes", bytes.size)
                    put("manual", true)
                })
            })
            put("groups", buildJsonObject {})
            put("plays", buildJsonObject {})
        }
        Files.writeString(downloadsDir.resolve("index.json"), index.toString(), Charsets.UTF_8)
    }

    private fun webmOpus(tag: String): ByteArray {
        val header = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + "A_OPUS".toByteArray(Charsets.US_ASCII)
        val body = ByteArray(64) { i -> ((tag.hashCode() + i) and 0xFF).toByte() }
        return header + tag.toByteArray(Charsets.US_ASCII) + body
    }

    @Test
    fun localChoiceUsesPcOriginAfterTrackerRotation() = runBlocking {
        val dir = tempDir()
        try {
            val songA = Song("pc-local-a", "PC Local A")
            val songB = Song("pc-local-b", "PC Local B")
            seedLocalDownload(dir, songA, webmOpus("pc-local-a"))
            seedLocalDownload(dir, songB, webmOpus("pc-local-b"))
            val engine = RecordingEngine()
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { engine },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { FakeSecretStore() },
                innerTubeFactory = { http, prefs, solver -> FakeGraphYt(http, prefs, solver) },
            )
            try {
                assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
                graph.player.pauseLocal()
                graph.player.playQueue(listOf(songA), 0)
                assertTrue(
                    awaitTrue { graph.personalization.store.recentChoices(10).isNotEmpty() },
                    "local choice must be recorded",
                )
                graph.personalization.awaitIdle()
                assertEquals(
                    listOf(ChoiceOrigin.PC_LOCAL),
                    graph.personalization.store.recentChoices(10).map { it.origin },
                    "desktop host must record PC_LOCAL choices",
                )

                // Rotate the tracker boundary via erase; the new tracker must be attached to the same player.
                val newGen = graph.personalization.requestErase().await().getOrThrow()
                graph.personalization.awaitIdle()
                assertTrue(graph.personalization.status.value.generation >= newGen)
                assertTrue(graph.personalization.store.recentChoices(10).isEmpty())
                graph.player.pauseLocal()
                graph.player.playQueue(listOf(songB), 0)
                assertTrue(
                    awaitTrue { graph.personalization.store.recentChoices(10).any { it.trackId == songB.videoId } },
                    "choice after tracker rotation must be recorded by the rotated tracker",
                )
                graph.personalization.awaitIdle()
                val choices = graph.personalization.store.recentChoices(10)
                assertEquals(
                    listOf(ChoiceOrigin.PC_LOCAL),
                    choices.map { it.origin },
                    "rotated tracker keeps PC_LOCAL origin",
                )
            } finally {
                graph.shutdownBlocking()
            }
        } finally {
            delete(dir)
        }
    }

    @Test
    fun warmerAndDownloadsShareGraphDependencies() = runBlocking {
        val dir = tempDir()
        try {
            var solverCalls = 0
            var secretCalls = 0
            var ytCalls = 0
            var createdYt: FakeGraphYt? = null
            var httpSeen: HttpClient? = null
            var prefsSeen: Prefs? = null
            val ytStore = FakeSecretStore()
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakeEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { solverCalls++; DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { secretCalls++; ytStore },
                innerTubeFactory = { http, prefs, solver ->
                    ytCalls++
                    httpSeen = http
                    prefsSeen = prefs
                    FakeGraphYt(http, prefs, solver).also { createdYt = it }
                },
            )
            try {
                assertEquals(1, solverCalls, "one solver per graph")
                assertEquals(1, secretCalls, "one separate YouTube secret store per graph")
                assertEquals(1, ytCalls, "one InnerTube per graph")
                assertNotNull(createdYt)
                assertTrue(graph.yt === createdYt, "Player/Downloads/Auth share the graph InnerTube")
                assertTrue(httpSeen === graph.http)
                assertTrue(prefsSeen === graph.prefs)
                assertTrue(ytStore.getCalls.get() >= 1, "auth runtime restores from the isolated YouTube store")

                assertNotNull(graph.player.streamWarmer, "graph must wire the InnerTube stream warmer")
                assertTrue(graph.downloads === graph.player.downloads, "one downloads queue shared with the player")
                assertEquals(Quality.AUTO, graph.player.quality)

                // Downloads read the live player quality through the qualityProvider injected at graph creation.
                val field = graph.downloads.javaClass.getDeclaredField("qualityProvider").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                val provider = field.get(graph.downloads) as () -> Quality
                graph.player.quality = Quality.HIGH
                assertEquals(Quality.HIGH, provider())
                graph.player.quality = Quality.LOW
                assertEquals(Quality.LOW, provider())
                graph.player.quality = Quality.AUTO
                assertEquals(Quality.AUTO, provider())
            } finally {
                graph.shutdownBlocking()
            }
            assertEquals(1, ytStore.closeCalls.get(), "YouTube secret store closed once after consumers stop")
        } finally {
            delete(dir)
        }
    }

    @Test
    fun remoteQualityDoesNotEchoAndPersists() = runBlocking {
        val dir = tempDir()
        try {
            val engine = FakeEngine()
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { engine },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { FakeSecretStore() },
                innerTubeFactory = { http, prefs, solver -> FakeGraphYt(http, prefs, solver) },
            )
            try {
                val original = graph.player.onQualityChanged
                var changes = 0
                graph.player.onQualityChanged = { q ->
                    changes++
                    original?.invoke(q)
                }
                assertEquals(Quality.AUTO, graph.playbackQuality.value)
                graph.player.setQuality(Quality.HIGH, applyNow = true)
                assertEquals(Quality.HIGH, graph.playbackQuality.value)
                assertEquals("HIGH", graph.prefs.get(DesktopGraph.PREF_AUDIO_QUALITY))
                assertEquals(1, changes, "one local quality change, no collector echo")
                // A follow-up command from another component updates once and does not bounce back.
                graph.player.setQuality(Quality.LOW, applyNow = true)
                assertEquals(Quality.LOW, graph.playbackQuality.value)
                assertEquals("LOW", graph.prefs.get(DesktopGraph.PREF_AUDIO_QUALITY))
                assertEquals(2, changes)
                assertEquals("LOW", FilePrefs(dir.resolve("prefs.json")).get(DesktopGraph.PREF_AUDIO_QUALITY))
            } finally {
                graph.shutdownBlocking()
            }
            // Restart restores the persisted quality without invoking any change callback.
            val graph2 = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakeEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { FakeSecretStore() },
                innerTubeFactory = { http, prefs, solver -> FakeGraphYt(http, prefs, solver) },
            )
            try {
                assertEquals(Quality.LOW, graph2.player.quality)
                assertEquals(Quality.LOW, graph2.playbackQuality.value)
            } finally {
                graph2.shutdownBlocking()
            }
        } finally {
            delete(dir)
        }
    }

    @Test
    fun languageRefreshKeepsLiveStates() = runBlocking {
        val dir = tempDir()
        val prevLang = Lang.current
        try {
            Lang.set("ru")
            val failingEq = FakeEngine(version = "eq-failing-engine").apply { eqAccept = { false } }
            val media = object : MediaSessionBridge {
                override val isSupported: Boolean = true
                override fun bindButtons(
                    onPlay: () -> Unit, onPause: () -> Unit, onNext: () -> Unit, onPrev: () -> Unit, onSeek: (Long) -> Unit,
                ): Boolean = false
                override fun update(state: MediaSessionState) = Unit
                override fun clear() = Unit
            }
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { failingEq },
                connectConfig = DesktopConnectConfig.Disabled,
                integrationFactory = { DesktopIntegration(mediaSession = media) },
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { FakeSecretStore() },
                innerTubeFactory = { http, prefs, solver -> FakeGraphYt(http, prefs, solver) },
            )
            // DesktopGraph.create refreshes AppLanguage from the temp profile (system default); pin Russian here
            // so the localized-message refresh assertion is independent of the runner locale.
            Lang.set("ru")
            graph.refreshCapabilitiesForLanguage()
            try {
                val eq = graph.capabilities.get(FeatureKey.EQUALIZER)
                assertIs<FeatureState.Unavailable>(eq)
                assertEquals(ReasonCode.PROBE_FAILED, eq.reasonCode)
                val yt = graph.capabilities.get(FeatureKey.YOUTUBE_SIGN_IN)
                assertIs<FeatureState.Unavailable>(yt)
                assertEquals(ReasonCode.DISABLED_BY_USER, yt.reasonCode)
                val mediaCap = graph.capabilities.get(FeatureKey.MEDIA_SESSION)
                assertIs<FeatureState.Unavailable>(mediaCap)
                assertEquals(ReasonCode.ADAPTER_NOT_WIRED, mediaCap.reasonCode, "bind=false protection stays active")
                val ruYtMessage = yt.message

                Lang.set("en")
                graph.refreshCapabilitiesForLanguage()
                val eqEn = assertIs<FeatureState.Unavailable>(graph.capabilities.get(FeatureKey.EQUALIZER))
                assertEquals(ReasonCode.PROBE_FAILED, eqEn.reasonCode, "language refresh keeps EQ failure")
                assertFalse(eqEn.isReady)
                val ytEn = assertIs<FeatureState.Unavailable>(graph.capabilities.get(FeatureKey.YOUTUBE_SIGN_IN))
                assertEquals(ReasonCode.DISABLED_BY_USER, ytEn.reasonCode)
                assertTrue(ytEn.message != ruYtMessage, "localized message refreshed without losing state")
                assertIs<FeatureState.Unavailable>(graph.capabilities.get(FeatureKey.MEDIA_SESSION))
                assertEquals(ReasonCode.ADAPTER_NOT_WIRED, graph.capabilities.get(FeatureKey.MEDIA_SESSION).reasonCodeOrNull)
                assertEquals(ReasonCode.ADAPTER_NOT_WIRED, graph.capabilities.get(FeatureKey.GLOBAL_HOTKEYS).reasonCodeOrNull)
                assertEquals(ReasonCode.SIGN_IN_REQUIRED, graph.capabilities.get(FeatureKey.PERSONALIZATION_SYNC).reasonCodeOrNull)

                Lang.set("ru")
                graph.refreshCapabilitiesForLanguage()
                assertEquals(ReasonCode.PROBE_FAILED, (graph.capabilities.get(FeatureKey.EQUALIZER) as FeatureState.Unavailable).reasonCode)
                assertEquals(ReasonCode.DISABLED_BY_USER, (graph.capabilities.get(FeatureKey.YOUTUBE_SIGN_IN) as FeatureState.Unavailable).reasonCode)
                assertEquals(ReasonCode.ADAPTER_NOT_WIRED, (graph.capabilities.get(FeatureKey.MEDIA_SESSION) as FeatureState.Unavailable).reasonCode)
                assertFalse(graph.capabilities.get(FeatureKey.MEDIA_SESSION).isReady)
            } finally {
                graph.shutdownBlocking()
            }
        } finally {
            Lang.set(prevLang)
            delete(dir)
        }
    }

    @Test
    fun smokeSkipsAuthAndRegistration() = runBlocking {
        val dir = tempDir()
        try {
            val engine = TrapDevicesEngine()
            val hotkeys = FakeHotkeys()
            val integration = DesktopIntegration(hotkeys = hotkeys)
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { engine },
                connectConfig = DesktopConnectConfig.Disabled,
                integrationFactory = { integration },
                restoreResume = false,
                smoke = true,
                solverFactory = { throw AssertionError("smoke must not create/search a JS solver") },
                youtubeSecretsFactory = { throw AssertionError("smoke must not touch the YouTube secret store") },
                innerTubeFactory = { _, _, _ -> throw AssertionError("smoke must not call the InnerTube factory") },
            )
            try {
                assertNull(graph.accounts, "smoke has no account runtime")
                assertFalse(graph.yt.signedIn.value)
                assertEquals(0, engine.deviceCalls.get(), "smoke must not enumerate/select output devices")
                assertEquals(0, hotkeys.registerCalls.get(), "smoke must not register global hotkeys")
                val ytState = assertIs<FeatureState.Unavailable>(graph.capabilities.get(FeatureKey.YOUTUBE_SIGN_IN))
                assertEquals(ReasonCode.ADAPTER_NOT_WIRED, ytState.reasonCode)
                assertFalse(ytState.isReady)
                assertEquals(0, hotkeys.unregisterCalls.get(), "smoke does not touch the OS hotkey manager")
                assertFalse(Files.exists(dir.resolve("secrets").resolve("youtube.v1.dpapi")))
            } finally {
                graph.shutdownBlocking()
            }
            assertEquals(0, hotkeys.registerCalls.get(), "smoke shutdown must not register anything")
            assertTrue(engine.closeCalls.get() == 1)
        } finally {
            delete(dir)
        }
    }

    @Test
    fun failedCreateAndDoubleCloseReleaseOwnersOnce() = runBlocking {
        val prevLang = Lang.current
        try {
            val endpointId = "0123456789abcdef0123456789abcdef"
            // Failure before attach: Connect HTTP factory throws; every partial owner is closed exactly once.
            val dirBefore = tempDir()
            try {
                val engine = FakeEngine()
                val connectStore = FakeSecretStore()
                val ytStore = FakeSecretStore()
                val hotkeys = FakeHotkeys()
                val boom = kotlin.runCatching {
                    DesktopGraph.create(
                        profileDir = dirBefore,
                        audioEngineFactory = { engine },
                        connectConfig = DesktopConnectConfig.Configured("ws://127.0.0.1:1/ws", endpointId),
                        connectHttpFactory = { throw IllegalStateException("before-attach-boom") },
                        connectSecretsFactory = { _, _ -> connectStore },
                        integrationFactory = { DesktopIntegration(hotkeys = hotkeys) },
                        solverFactory = { DesktopJsSolver(denoPath = null) },
                        youtubeSecretsFactory = { ytStore },
                        innerTubeFactory = { http, prefs, solver -> FakeGraphYt(http, prefs, solver) },
                    )
                }.exceptionOrNull()
                assertEquals("before-attach-boom", boom?.message)
                assertEquals(1, engine.closeCalls.get(), "engine closed once on failed create")
                assertEquals(1, connectStore.closeCalls.get(), "Connect store closed once on failed factory")
                assertEquals(1, ytStore.closeCalls.get(), "YouTube store closed once on failed create")
                assertEquals(1, hotkeys.closeCalls.get(), "integration closed once on failed create")
            } finally {
                delete(dirBefore)
            }

            // Failure after attach: cookie restoration throws after the Connect session attached its account runtime.
            val dirAfter = tempDir()
            try {
                val engine = FakeEngine()
                val connectStore = FakeSecretStore()
                val ytStore = FakeSecretStore(stored = "SAPISID=sid; __Secure-3PAPISID=psid")
                val hotkeys = FakeHotkeys()
                val boom = kotlin.runCatching {
                    DesktopGraph.create(
                        profileDir = dirAfter,
                        audioEngineFactory = { engine },
                        connectConfig = DesktopConnectConfig.Configured("ws://127.0.0.1:1/ws", endpointId),
                        connectHttpFactory = { HttpClient() },
                        connectSecretsFactory = { _, _ -> connectStore },
                        integrationFactory = { DesktopIntegration(hotkeys = hotkeys) },
                        solverFactory = { DesktopJsSolver(denoPath = null) },
                        youtubeSecretsFactory = { ytStore },
                        innerTubeFactory = { http, prefs, solver ->
                            object : InnerTube(http, prefs, solver) {
                                override fun setCookie(raw: String?) {
                                    if (raw != null) throw IllegalStateException("after-attach-boom")
                                    super.setCookie(raw)
                                }
                            }
                        },
                    )
                }.exceptionOrNull()
                assertEquals("after-attach-boom", boom?.message, "original exception preserved")
                assertEquals(1, engine.closeCalls.get(), "engine closed once after attach failure")
                assertEquals(1, connectStore.closeCalls.get(), "Connect store closed once after attach failure")
                assertEquals(1, ytStore.closeCalls.get(), "YouTube store closed once after attach failure")
                assertEquals(1, hotkeys.closeCalls.get(), "integration closed once after attach failure")
            } finally {
                delete(dirAfter)
            }

            // Successful graph: double close releases every owner once and leaves Unknown runtime capabilities.
            val dirOk = tempDir()
            try {
                val engine = FakeEngine()
                val ytStore = FakeSecretStore()
                val hotkeys = FakeHotkeys()
                val graph = DesktopGraph.create(
                    profileDir = dirOk,
                    audioEngineFactory = { engine },
                    connectConfig = DesktopConnectConfig.Disabled,
                    integrationFactory = { DesktopIntegration(hotkeys = hotkeys) },
                    solverFactory = { DesktopJsSolver(denoPath = null) },
                    youtubeSecretsFactory = { ytStore },
                    innerTubeFactory = { http, prefs, solver -> FakeGraphYt(http, prefs, solver) },
                )
                try {
                    assertNotNull(graph.capabilities.get(FeatureKey.EQUALIZER))
                    assertNotNull(graph.capabilities.get(FeatureKey.YOUTUBE_SIGN_IN))
                    assertTrue(graph.shutdown())
                    assertTrue(graph.shutdownBlocking())
                    graph.close()
                    assertEquals(1, engine.closeCalls.get(), "engine closed exactly once")
                    assertEquals(1, ytStore.closeCalls.get(), "YouTube store closed exactly once")
                    assertEquals(1, hotkeys.closeCalls.get(), "integration closed exactly once")
                    assertNull(graph.yt.onUnauthorized, "401 callback detached")
                    assertNull(graph.player.streamWarmer, "stream warmer detached")
                    assertNull(graph.accounts?.auth?.onNotice, "auth notice callback detached")
                    assertIs<FeatureState.Unknown>(graph.capabilities.get(FeatureKey.AUDIO_ENGINE))
                    assertIs<FeatureState.Unknown>(graph.capabilities.get(FeatureKey.EQUALIZER))
                    assertIs<FeatureState.Unknown>(graph.capabilities.get(FeatureKey.YOUTUBE_SIGN_IN))
                    // Late refresh/foreground/publication calls do not resurrect states.
                    graph.refreshCapabilitiesForLanguage()
                    graph.onForeground()
                    graph.refreshIntegrationCapabilities()
                    assertIs<FeatureState.Unknown>(graph.capabilities.get(FeatureKey.EQUALIZER))
                    assertIs<FeatureState.Unknown>(graph.capabilities.get(FeatureKey.YOUTUBE_SIGN_IN))
                    assertIs<FeatureState.Unknown>(graph.capabilities.get(FeatureKey.AUDIO_ENGINE))
                } finally {
                    runCatching { graph.shutdownBlocking() }
                }
            } finally {
                delete(dirOk)
            }
        } finally {
            Lang.set(prevLang)
        }
        Unit
    }
}
