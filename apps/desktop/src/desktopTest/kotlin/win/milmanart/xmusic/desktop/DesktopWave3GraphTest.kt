package win.milmanart.xmusic.desktop

import io.ktor.client.HttpClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.audio.ADTS_LC
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.CachedAudioProbe
import win.milmanart.xmusic.audio.DecoderCapabilitySnapshot
import win.milmanart.xmusic.audio.DecoderProbeBackend
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.FLAC
import win.milmanart.xmusic.audio.MP3
import win.milmanart.xmusic.audio.MP4_LC
import win.milmanart.xmusic.audio.OGG_OPUS
import win.milmanart.xmusic.audio.OGG_VORBIS
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.audio.PROBE_INVALID
import win.milmanart.xmusic.audio.PROBE_OK
import win.milmanart.xmusic.audio.PROBE_RUNTIME_MISSING
import win.milmanart.xmusic.audio.WAV
import win.milmanart.xmusic.audio.WEBM_OPUS
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.innertube.AudioFormat
import win.milmanart.xmusic.innertube.AudioTier
import win.milmanart.xmusic.innertube.FileIdentity
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.JsChallengeSolver
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.StreamInfo
import win.milmanart.xmusic.innertube.StreamSupport
import win.milmanart.xmusic.innertube.YouTubeAccountInfo
import win.milmanart.xmusic.player.DownloadedStream
import win.milmanart.xmusic.player.Player
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopWave3GraphTest {
    private val fullKinds = WEBM_OPUS or MP4_LC or ADTS_LC or WAV or FLAC or MP3 or OGG_OPUS or OGG_VORBIS

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-w3f-graph-test-")

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 5_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            delay(15)
        }
        return condition()
    }

    private class FakeEngine(override val version: String = "fake-w3f-engine") : AudioEngine {
        val closeCalls = AtomicInteger()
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
        override fun setEqTaps(taps: FloatArray?): Boolean = true
        override fun listOutputDevices() = emptyList<win.milmanart.xmusic.audio.AudioOutputDevice>()
        override fun close() {
            closeCalls.incrementAndGet()
        }
    }

    private class FakeSecretStore(
        @Volatile var stored: String? = null,
        override val isPersistent: Boolean = true,
    ) : DesktopSecretStore {
        val closeCalls = AtomicInteger()
        override fun get(): String? = stored
        override fun put(json: String) {
            stored = json
        }
        override fun clear() {
            stored = null
        }
        override fun close() {
            closeCalls.incrementAndGet()
            stored = null
        }
    }

    private open class FakeYt(
        http: HttpClient,
        prefs: Prefs? = null,
        solver: JsChallengeSolver? = null,
    ) : InnerTube(http, prefs, solver) {
        val cookieLog = Collections.synchronizedList(ArrayList<String?>())
        override fun setCookie(raw: String?) {
            cookieLog.add(raw)
            super.setCookie(raw)
        }

        override suspend fun accountInfo(): YouTubeAccountInfo? =
            YouTubeAccountInfo("Test User", "user@example.com", "@testuser", null)

        override suspend fun probePremium(probeVideoId: String): Boolean = false
    }

    private fun fieldOf(target: Any, name: String): Any? {
        var cls: Class<*>? = target::class.java
        while (cls != null) {
            try {
                val field = cls.getDeclaredField(name)
                field.isAccessible = true
                return field.get(target)
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        error("field $name not found on ${target::class.java.name}")
    }

    private fun setIntField(target: Any, name: String, value: Int) {
        val field = target::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.setInt(target, value)
    }

    private fun streamSupportOf(yt: InnerTube): StreamSupport = fieldOf(yt, "streamSupport") as StreamSupport

    private fun sessionEpochOf(player: Player): Long = fieldOf(player, "sessionEpoch") as Long

    private fun enricherEpochOf(enricher: DesktopTrackEnricher): Long = fieldOf(enricher, "epoch") as Long

    private fun seedAacProfile(dir: Path, id: String) = runBlocking {
        val fmt = AudioFormat("aac", "mp4", 140, 128, 44_100, "lc")
        val data = "ftypmp42".toByteArray(Charsets.US_ASCII) + "seeded-aac".toByteArray(Charsets.US_ASCII) + ByteArray(64) { it.toByte() }
        val store = DesktopDownloads(
            profileDir = dir,
            downloadAudio = { _, _, _, _ -> 0L },
            qualityProvider = { Quality.HIGH },
            toast = {},
            downloadDetailed = { videoId, _, _, _, write ->
                var off = 0
                while (off < data.size) {
                    val n = minOf(32, data.size - off)
                    write(data.copyOfRange(off, off + n), n)
                    off += n
                }
                DownloadedStream(
                    data.size.toLong(),
                    fmt,
                    FileIdentity(videoId, 140, "aac", "mp4", "lc", data.size.toLong(), 0L, "seed-v1"),
                )
            },
            maskProvider = { fullKinds },
            cachedProbe = { _, _ -> CachedAudioProbe(MP4_LC, 44_100, 2, 44_100, 0) },
        )
        try {
            assertEquals(DownloadsInitState.READY, store.awaitInitialized())
            store.save(listOf(Song(id, "Seeded AAC")))
            store.awaitIdle()
            assertEquals(listOf(id), store.state.value.saved.map { it.song.videoId })
        } finally {
            store.closeAndJoin()
        }
    }

    @Test
    fun maskChangesActivateSupportRevokeOnlyConfirmedBitsAndPropagateDownloadsAndCapabilities() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            seedAacProfile(dir, "aac-graph")
            val mask = AtomicInteger(fullKinds)
            val providerCalls = AtomicInteger()
            val providerThreads = Collections.synchronizedList(ArrayList<String>())
            val callerThread = Thread.currentThread().name
            val engine = FakeEngine()
            var innerTubeCalls = 0
            var createdYt: InnerTube? = null
            var ytFactoryCalls = 0
            val ytStore = FakeSecretStore()
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { engine },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { ytStore },
                innerTubeFactory = { http, prefs, solver ->
                    innerTubeCalls++
                    FakeYt(http, prefs, solver).also { createdYt = it }
                },
                decoderMaskProvider = { _ ->
                    providerCalls.incrementAndGet()
                    providerThreads.add(Thread.currentThread().name)
                    mask.get()
                },
                decoderAdapterAvailable = { true },
            )
            try {
                // Shared resolver/player/auth instances are not duplicated.
                assertEquals(1, innerTubeCalls, "exactly one InnerTube factory call")
                assertNotNull(createdYt)
                assertTrue(graph.yt === createdYt)
                assertTrue(graph.downloads === graph.player.downloads)
                assertNotNull(graph.accounts)
                assertTrue(graph.player.metadataEnricher is DesktopTrackEnricher)

                // Initial probe is on a worker; support is enabled as the last activation.
                assertEquals(1, providerCalls.get())
                assertTrue(providerThreads.none { it == callerThread }, "initial probe runs off the caller thread")
                assertEquals(StreamSupport(aacLc = true, heAac = false), streamSupportOf(graph.yt))
                assertEquals(1L, graph.yt.streamSupportRevision)
                assertEquals(fullKinds, graph.decoderMask.value)
                assertTrue(graph.decoderAdapterAvailable)

                assertTrue(
                    awaitTrue { graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS) is FeatureState.Ready },
                    "OFFLINE_DOWNLOADS should be Ready with actual formats: ${graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS)}",
                )
                val ready = assertIs<FeatureState.Ready>(graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS))
                assertEquals(
                    "WebM/Opus, MP4/AAC, ADTS/AAC, PCM (WAV), FLAC, MP3, Opus (Ogg), Vorbis (Ogg)",
                    ready.detail,
                )

                assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
                graph.downloads.awaitIdle()
                assertEquals(listOf("aac-graph"), graph.downloads.state.value.saved.map { it.song.videoId })
                assertTrue(graph.downloads.state.value.unavailableIds.isEmpty())

                // A single failure while the bit is still proven must not revoke support.
                val revisionBefore = graph.yt.streamSupportRevision
                graph.player.onDecoderFailure!!.invoke(AudioFormat("aac", "mp4", 140, 128, 44_100, "lc"))
                assertTrue(awaitTrue { providerCalls.get() >= 2 }, "decoder failure triggers one off-UI re-probe")
                assertTrue(awaitTrue { !graph.decoderReprobePending })
                delay(80)
                assertEquals(fullKinds, graph.decoderMask.value)
                assertEquals(StreamSupport(aacLc = true, heAac = false), streamSupportOf(graph.yt))
                assertEquals(revisionBefore, graph.yt.streamSupportRevision, "proven bit is not revoked by one corrupt file")
                assertIs<FeatureState.Ready>(graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS))
                assertTrue(graph.downloads.state.value.unavailableIds.isEmpty())

                // Confirmed runtime loss: repeated failures coalesce into one re-probe, revoke only the lost bit.
                val callsBeforeRevoke = providerCalls.get()
                val revokeCallerThread = Thread.currentThread().name
                mask.set(WEBM_OPUS)
                val aac = AudioFormat("aac", "mp4", 140, 128, 44_100, "lc")
                repeat(5) { graph.player.onDecoderFailure!!.invoke(aac) }
                assertTrue(awaitTrue { graph.decoderMask.value == WEBM_OPUS }, "confirmed lost AAC bit is revoked")
                assertTrue(awaitTrue { !graph.decoderReprobePending })
                assertTrue(awaitTrue { graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS) is FeatureState.Degraded })
                delay(80)
                assertEquals(
                    callsBeforeRevoke + 1,
                    providerCalls.get(),
                    "burst of failures coalesces into one queued re-probe with no delayed redundant pass",
                )
                assertTrue(providerThreads.drop(callsBeforeRevoke).none { it == revokeCallerThread }, "re-probe runs off the caller thread")
                assertEquals(StreamSupport(aacLc = false, heAac = false), streamSupportOf(graph.yt))
                assertEquals(2L, graph.yt.streamSupportRevision, "mode change gets its own monotonic revision")
                assertEquals(WEBM_OPUS, graph.decoderMask.value)

                val degraded = assertIs<FeatureState.Degraded>(graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS))
                assertEquals(ReasonCode.RUNTIME_MISSING, degraded.reasonCode)
                assertTrue(degraded.message.contains("AAC"), degraded.message)
                assertTrue(degraded.fallbackDetail.contains("WebM/Opus"), degraded.fallbackDetail)
                assertEquals(listOf("WebM/Opus"), desktopFormatLabels(graph.decoderMask.value, true))
                assertTrue(desktopFormatNotice(graph.decoderMask.value, true)!!.contains("MP4/AAC"))

                // Saved AAC is not erased: it becomes unavailable in the store snapshot.
                graph.downloads.awaitIdle()
                assertEquals(setOf("aac-graph"), graph.downloads.state.value.unavailableIds)
                assertEquals(listOf("aac-graph"), graph.downloads.state.value.saved.map { it.song.videoId })
                assertNull(graph.downloads.open("aac-graph"))
            } finally {
                graph.shutdown()
            }
            assertEquals(1, engine.closeCalls.get())
            assertTrue(ytStore.closeCalls.get() >= 1)
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun noAdapterOrMissingEngineIsDeterministicAndHonest() = runBlocking<Unit> {
        // No DLL / engine construction failure: mask 0, no probe provider call, support off, RUNTIME_MISSING.
        val dir = tempDir()
        try {
            val providerCalls = AtomicInteger()
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { throw IllegalStateException("xcore: failed to load native library (test)") },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { FakeSecretStore() },
                innerTubeFactory = { http, prefs, solver -> FakeYt(http, prefs, solver) },
                decoderMaskProvider = { providerCalls.incrementAndGet(); WEBM_OPUS or MP4_LC },
                decoderAdapterAvailable = { error("adapter detection must not run for an unavailable engine") },
            )
            try {
                assertIs<UnavailableAudioEngine>(graph.engine)
                assertEquals(0, graph.decoderMask.value)
                assertFalse(graph.decoderAdapterAvailable)
                assertEquals(0, providerCalls.get(), "unavailable engine applies mask 0 before any provider/WebM fallback")
                assertEquals(StreamSupport(false, false), streamSupportOf(graph.yt))
                assertEquals(0L, graph.yt.streamSupportRevision)
                assertFalse(graph.audioEngineAvailable)
                assertIs<FeatureState.Unavailable>(graph.capabilities.get(FeatureKey.AUDIO_ENGINE))
                assertEquals(ReasonCode.RUNTIME_MISSING, graph.capabilities.get(FeatureKey.AUDIO_ENGINE).reasonCodeOrNull)
                // Storage reaches READY asynchronously; OFFLINE_DOWNLOADS must be Unavailable(RUNTIME_MISSING), never Ready.
                assertTrue(
                    awaitTrue {
                        val cap = graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS)
                        cap is FeatureState.Unavailable && cap.reasonCode == ReasonCode.RUNTIME_MISSING
                    },
                    "missing engine must degrade OFFLINE_DOWNLOADS: ${graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS)}",
                )
                assertTrue(graph.shutdown())
                assertTrue(graph.shutdown())
            } finally {
                runCatching { graph.shutdownBlocking() }
            }
        } finally {
            deleteRecursively(dir)
        }

        // Legacy/test wrapper seam (CountingEngine-like fake engine default): ready "Local WebM/Opus", no AAC claim.
        val dir2 = tempDir()
        try {
            val graph = DesktopGraph.create(
                profileDir = dir2,
                audioEngineFactory = { FakeEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { FakeSecretStore() },
                innerTubeFactory = { http, prefs, solver -> FakeYt(http, prefs, solver) },
            )
            try {
                assertEquals(WEBM_OPUS, graph.decoderMask.value)
                assertFalse(graph.decoderAdapterAvailable)
                assertEquals(StreamSupport(false, false), streamSupportOf(graph.yt))
                assertEquals(0L, graph.yt.streamSupportRevision)
                assertTrue(awaitTrue { graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS) is FeatureState.Ready })
                val cap = assertIs<FeatureState.Ready>(graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS))
                assertEquals("Local WebM/Opus", cap.detail)
                assertTrue(desktopFormatLabels(graph.decoderMask.value, graph.decoderAdapterAvailable).isEmpty())
                assertNull(desktopFormatNotice(graph.decoderMask.value, graph.decoderAdapterAvailable))
            } finally {
                graph.shutdownBlocking()
            }
        } finally {
            deleteRecursively(dir2)
        }

        // Injected adapter-aware mask with missing LC: Degraded(RUNTIME_MISSING) with localized missing/actual lists.
        val dir3 = tempDir()
        try {
            val graph = DesktopGraph.create(
                profileDir = dir3,
                audioEngineFactory = { FakeEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { FakeSecretStore() },
                innerTubeFactory = { http, prefs, solver -> FakeYt(http, prefs, solver) },
                decoderMaskProvider = { WEBM_OPUS },
                decoderAdapterAvailable = { true },
            )
            try {
                assertTrue(
                    awaitTrue { graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS) is FeatureState.Degraded },
                    "adapter present without AAC is degraded: ${graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS)}",
                )
                val degraded = assertIs<FeatureState.Degraded>(graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS))
                assertEquals(ReasonCode.RUNTIME_MISSING, degraded.reasonCode)
                assertTrue(degraded.message.contains("AAC"), degraded.message)
                assertEquals("WebM/Opus", degraded.fallbackDetail)
                assertEquals(StreamSupport(false, false), streamSupportOf(graph.yt))
            } finally {
                graph.shutdownBlocking()
            }
        } finally {
            deleteRecursively(dir3)
        }
    }

    @Test
    fun sessionGenerationTransitionsIncludingTrueToTrueInvalidateEnricherAndPlayerWork() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val store = FakeSecretStore(stored = "SAPISID=sid1; __Secure-3PAPISID=psid1")
            val engine = FakeEngine()
            var createdYt: FakeYt? = null
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { engine },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { store },
                innerTubeFactory = { http, prefs, solver -> FakeYt(http, prefs, solver).also { createdYt = it } },
                decoderMaskProvider = { WEBM_OPUS or MP4_LC },
                decoderAdapterAvailable = { true },
            )
            try {
                val accounts = assertNotNull(graph.accounts)
                val yt = assertNotNull(createdYt)
                assertTrue(awaitTrue { accounts.accountUi.value.signedIn && accounts.accountUi.value.sessionGeneration >= 1L })
                val enricher = assertIs<DesktopTrackEnricher>(graph.player.metadataEnricher)
                val genBefore = accounts.accountUi.value.sessionGeneration
                val playerEpochBefore = sessionEpochOf(graph.player)
                val enricherEpochBefore = enricherEpochOf(enricher)
                val cookiesBefore = yt.cookieLog.size

                // Signed-in replacement (true -> true) with a different cookie increments the session generation.
                store.stored = "SAPISID=sid2; __Secure-3PAPISID=psid2"
                accounts.auth.restore()
                assertTrue(
                    awaitTrue {
                        accounts.accountUi.value.signedIn && accounts.accountUi.value.sessionGeneration > genBefore
                    },
                    "true->true replacement must produce a new session generation while staying signed in",
                )
                assertTrue(yt.cookieLog.size > cookiesBefore)
                assertTrue(
                    awaitTrue(timeoutMs = 15_000L) {
                        sessionEpochOf(graph.player) > playerEpochBefore &&
                            enricherEpochOf(enricher) > enricherEpochBefore
                    },
                    "session transition must call enricher.invalidate and player.onCatalogSessionChanged",
                )
                assertEquals(playerEpochBefore + 1, sessionEpochOf(graph.player))
                assertEquals(enricherEpochBefore + 1, enricherEpochOf(enricher))
                assertTrue(graph.player.metadataEnricher === enricher, "single enricher instance stays attached")
                // No duplicate auth/player instances were created.
                assertTrue(accounts === graph.accounts)
            } finally {
                graph.shutdownBlocking()
            }
            assertEquals(1, engine.closeCalls.get())
            assertNull(graph.player.metadataEnricher)
            assertNull(graph.player.onDecoderFailure)
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun boundCallbacksUseGraphResolutionLanguageGenerationAndMonotonicClock() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val prevLang = Lang.current
            Lang.set("en")
            val engine = FakeEngine()
            var createdYt: FakeYt? = null
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { engine },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { FakeSecretStore() },
                innerTubeFactory = { http, prefs, solver -> FakeYt(http, prefs, solver).also { createdYt = it } },
                decoderMaskProvider = { WEBM_OPUS or MP4_LC },
                decoderAdapterAvailable = { true },
            )
            try {
                val yt = assertNotNull(createdYt)
                Lang.set("en")
                val enricher = assertIs<DesktopTrackEnricher>(graph.player.metadataEnricher)
                val boundLookup = assertNotNull(fieldOf(enricher, "boundLookup"))
                val boundArtist = assertNotNull(fieldOf(enricher, "boundArtist"))
                val boundFindArtist = assertNotNull(fieldOf(enricher, "boundFindArtist"))
                assertNotNull(fieldOf(enricher, "lookup"))
                assertNotNull(fieldOf(enricher, "artist"))
                assertNotNull(fieldOf(enricher, "findArtist"))

                val generationFn = fieldOf(enricher, "generation") as () -> Long
                val languageFn = fieldOf(enricher, "language") as () -> String
                val nowFn = fieldOf(enricher, "nowMs") as () -> Long
                assertEquals(yt.catalogGeneration, generationFn())
                assertEquals("en", languageFn())
                assertTrue(nowFn() > 0L)

                // Wrong expected generation is rejected before any HTTP: proves callbacks forward expectedGeneration.
                val stale = yt.catalogGeneration + 777L
                @Suppress("UNCHECKED_CAST")
                val lookupFn = boundLookup as suspend (String, Long, String) -> Song?
                @Suppress("UNCHECKED_CAST")
                val artistFn = boundArtist as suspend (String, Long, String) -> win.milmanart.xmusic.innertube.TrackArtist?
                @Suppress("UNCHECKED_CAST")
                val findFn = boundFindArtist as suspend (String, Long, String) -> String?
                assertTrue(runCatching { lookupFn("dQw4w9WgXcQ", stale, "en") }.isFailure, "stale boundLookup must fail closed")
                assertTrue(runCatching { artistFn("UC1234567890123456789012", stale, "en") }.isFailure, "stale boundArtist must fail closed")
                assertTrue(runCatching { findFn("Artist", stale, "en") }.isFailure, "stale boundFindArtist must fail closed")
            } finally {
                graph.shutdownBlocking()
                Lang.set(prevLang)
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun constructionFailureClosesPartialOwnersAndShutdownTwiceIsIdempotent() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val engine = FakeEngine()
            val ytStore = FakeSecretStore()
            val boom = runCatching {
                DesktopGraph.create(
                    profileDir = dir,
                    audioEngineFactory = { engine },
                    connectConfig = DesktopConnectConfig.Disabled,
                    integrationFactory = { throw IllegalStateException("integration-boom") },
                    solverFactory = { DesktopJsSolver(denoPath = null) },
                    youtubeSecretsFactory = { ytStore },
                    innerTubeFactory = { http, prefs, solver -> FakeYt(http, prefs, solver) },
                    decoderMaskProvider = { WEBM_OPUS or MP4_LC },
                    decoderAdapterAvailable = { true },
                )
            }.exceptionOrNull()
            assertEquals("integration-boom", boom?.message)
            assertEquals(1, engine.closeCalls.get(), "engine closed once after partial construction failure")
            assertEquals(1, ytStore.closeCalls.get(), "YouTube store closed once after partial construction failure")
        } finally {
            deleteRecursively(dir)
        }

        val dir2 = tempDir()
        try {
            val engine = FakeEngine()
            val ytStore = FakeSecretStore()
            val graph = DesktopGraph.create(
                profileDir = dir2,
                audioEngineFactory = { engine },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { ytStore },
                innerTubeFactory = { http, prefs, solver -> FakeYt(http, prefs, solver) },
                decoderMaskProvider = { WEBM_OPUS or MP4_LC },
                decoderAdapterAvailable = { true },
            )
            val enricher = graph.player.metadataEnricher
            assertNotNull(enricher)
            assertNotNull(graph.player.onDecoderFailure)
            assertTrue(graph.shutdown())
            assertNull(graph.player.metadataEnricher, "enricher detached on shutdown")
            assertNull(graph.player.onDecoderFailure, "decoder failure callback detached on shutdown")
            assertNull(graph.player.streamWarmer)
            assertIs<FeatureState.Unknown>(graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS))
            assertTrue(graph.shutdown())
            assertTrue(graph.shutdownBlocking())
            graph.close()
            assertEquals(1, engine.closeCalls.get(), "shutdown twice closes engine exactly once")
            assertEquals(1, ytStore.closeCalls.get())
            // Late decoder failure after shutdown cannot schedule a probe.
            assertNull(graph.player.onDecoderFailure)
            assertNull(runBlocking { graph.previewArtist("UC1234567890123456789012") }, "enricher is closed after shutdown")
        } finally {
            deleteRecursively(dir2)
        }
    }

    @Test
    fun smokeSkipsProbeAuthSolverSecretsAndNetworkAndKeepsLegacyReady() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val engine = FakeEngine()
            val decoderCalls = AtomicInteger()
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { engine },
                connectConfig = DesktopConnectConfig.Disabled,
                restoreResume = false,
                smoke = true,
                solverFactory = { throw AssertionError("smoke must not create a JS solver") },
                youtubeSecretsFactory = { throw AssertionError("smoke must not touch the YouTube secret store") },
                innerTubeFactory = { _, _, _ -> throw AssertionError("smoke must not call the InnerTube factory") },
                decoderMaskProvider = { decoderCalls.incrementAndGet(); WEBM_OPUS or MP4_LC },
                decoderAdapterAvailable = { throw AssertionError("smoke must keep the deterministic legacy seam") },
            )
            try {
                assertEquals(0, decoderCalls.get(), "smoke skips decoder probing")
                assertEquals(WEBM_OPUS, graph.decoderMask.value)
                assertFalse(graph.decoderAdapterAvailable)
                assertNull(graph.accounts, "smoke has no account runtime")
                assertFalse(graph.yt.signedIn.value)
                assertEquals(StreamSupport(false, false), streamSupportOf(graph.yt))
                assertEquals(0L, graph.yt.streamSupportRevision)
                assertTrue(
                    awaitTrue { graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS) is FeatureState.Ready },
                    "smoke downloads capability must be Ready: ${graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS)}",
                )
                assertEquals(
                    "Local WebM/Opus",
                    assertIs<FeatureState.Ready>(graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS)).detail,
                )
                assertTrue(Files.exists(graph.downloads.directory), "downloads storage initializes inside the disposable profile")
                assertTrue(desktopFormatLabels(graph.decoderMask.value, graph.decoderAdapterAvailable).isEmpty())
                assertNull(desktopFormatNotice(graph.decoderMask.value, graph.decoderAdapterAvailable))
            } finally {
                graph.shutdownBlocking()
            }
            assertEquals(1, engine.closeCalls.get())
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun persistenceAndQualityWritesStaySingleAndExplicit() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            prefs.put(DesktopGraph.PREF_AUDIO_QUALITY, "LOW")
            val engine = FakeEngine()
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { engine },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { FakeSecretStore() },
                innerTubeFactory = { http, prefs, solver -> FakeYt(http, prefs, solver) },
                decoderMaskProvider = { WEBM_OPUS or MP4_LC },
                decoderAdapterAvailable = { true },
            )
            try {
                assertEquals(Quality.LOW, graph.player.quality)
                assertEquals(Quality.LOW, graph.playbackQuality.value)
                assertEquals("LOW", graph.prefs.get(DesktopGraph.PREF_AUDIO_QUALITY))
                val original = graph.player.onQualityChanged
                var changes = 0
                graph.player.onQualityChanged = { q ->
                    changes++
                    original?.invoke(q)
                }
                graph.player.setQuality(Quality.HIGH, applyNow = true)
                assertEquals(Quality.HIGH, graph.playbackQuality.value)
                assertEquals("HIGH", graph.prefs.get(DesktopGraph.PREF_AUDIO_QUALITY))
                assertEquals(1, changes, "one user quality change writes once")
                graph.player.setQuality(Quality.HIGH, applyNow = true)
                assertEquals(1, changes, "same quality is a no-op, no duplicate write")
                assertEquals("HIGH", FilePrefs(dir.resolve("prefs.json")).get(DesktopGraph.PREF_AUDIO_QUALITY))
            } finally {
                graph.shutdownBlocking()
            }
            // Restart restores the persisted quality without rewriting or invoking change callbacks.
            val graph2 = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakeEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { FakeSecretStore() },
                innerTubeFactory = { http, prefs, solver -> FakeYt(http, prefs, solver) },
                decoderMaskProvider = { WEBM_OPUS or MP4_LC },
                decoderAdapterAvailable = { true },
            )
            try {
                assertEquals(Quality.HIGH, graph2.player.quality)
                assertEquals(Quality.HIGH, graph2.playbackQuality.value)
                assertEquals("HIGH", graph2.prefs.get(DesktopGraph.PREF_AUDIO_QUALITY))
                assertEquals(StreamSupport(aacLc = true, heAac = false), streamSupportOf(graph2.yt))
            } finally {
                graph2.shutdownBlocking()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun missingProbeOnlyAndFactoryOnlyExportsUseLatchedZeroIoSnapshot() = runBlocking<Unit> {
        // Mixed DLL: mask export is present, probeCachedAudio export is missing.
        var probeOnlyProbeCalls = 0
        val probeOnly = DecoderProbeBackend(
            maskFn = { WEBM_OPUS or MP4_LC },
            probeFn = { _, _, _ ->
                probeOnlyProbeCalls++
                throw UnsatisfiedLinkError("probeCachedAudio")
            },
            factoryProbeFn = { true },
        )
        val probeSnap = probeOnly.capabilitySnapshot()
        assertEquals(DecoderCapabilitySnapshot(WEBM_OPUS, adapterAvailable = false), probeSnap)
        assertTrue(probeOnly.disabled)
        assertEquals(1, probeOnlyProbeCalls, "capability snapshot exercised probeJni once and latched")
        assertEquals(WEBM_OPUS, probeOnly.mask())
        assertTrue(probeOnly.capabilitySnapshot().mask == WEBM_OPUS)
        assertEquals(1, probeOnlyProbeCalls, "latched missing probe symbol is not called again")

        val dir = tempDir()
        try {
            var providerCalls = 0
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakeEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { FakeSecretStore() },
                innerTubeFactory = { http, prefs, solver -> FakeYt(http, prefs, solver) },
                decoderCapabilityProvider = {
                    providerCalls++
                    probeOnly.capabilitySnapshot()
                },
            )
            try {
                assertEquals(1, providerCalls, "graph derives initial mask/adapter from one latched snapshot")
                assertEquals(WEBM_OPUS, graph.decoderMask.value)
                assertFalse(graph.decoderAdapterAvailable)
                assertEquals(StreamSupport(aacLc = false, heAac = false), streamSupportOf(graph.yt))
                assertEquals(0L, graph.yt.streamSupportRevision)
                assertTrue(
                    awaitTrue { graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS) is FeatureState.Ready },
                    "probe-only missing falls back to legacy Local WebM/Opus",
                )
                assertEquals(
                    "Local WebM/Opus",
                    assertIs<FeatureState.Ready>(graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS)).detail,
                )
            } finally {
                graph.shutdownBlocking()
            }
        } finally {
            deleteRecursively(dir)
        }

        // Mixed DLL: both probe exports are present but the local factory export is missing.
        var factoryProbeCalls = 0
        val factoryOnly = DecoderProbeBackend(
            maskFn = { fullKinds },
            probeFn = { _, _, out ->
                out[0] = WAV.toLong()
                out[1] = 48_000L
                out[2] = 2L
                out[3] = 1_000L
                PROBE_OK
            },
            factoryProbeFn = {
                factoryProbeCalls++
                throw UnsatisfiedLinkError("trackCreateCached")
            },
        )
        val factorySnap = factoryOnly.capabilitySnapshot()
        assertEquals(WEBM_OPUS or MP4_LC, factorySnap.mask, "local bits suppressed, WebM/MP4 stay usable")
        assertTrue(factorySnap.adapterAvailable, "probe adapter remains ready when only local factory is missing")
        assertFalse(factoryOnly.disabled)
        assertTrue(factoryProbeCalls == 0 || factoryProbeCalls == 1)
        val out = LongArray(4)
        assertEquals(PROBE_RUNTIME_MISSING, factoryOnly.probe("C:\\x.wav", 100L, out))
        assertTrue(out.all { it == 0L }, "stale local probe result must be cleared")

        val dir2 = tempDir()
        try {
            var providerCalls = 0
            val graph = DesktopGraph.create(
                profileDir = dir2,
                audioEngineFactory = { FakeEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { FakeSecretStore() },
                innerTubeFactory = { http, prefs, solver -> FakeYt(http, prefs, solver) },
                decoderCapabilityProvider = {
                    providerCalls++
                    factoryOnly.capabilitySnapshot()
                },
            )
            try {
                assertEquals(1, providerCalls)
                assertEquals(WEBM_OPUS or MP4_LC, graph.decoderMask.value)
                assertTrue(graph.decoderAdapterAvailable)
                assertEquals(StreamSupport(aacLc = true, heAac = false), streamSupportOf(graph.yt))
                assertTrue(
                    awaitTrue { graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS) is FeatureState.Degraded },
                    "missing local decoders must be reported honestly: ${graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS)}",
                )
                val degraded = assertIs<FeatureState.Degraded>(graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS))
                assertEquals(ReasonCode.RUNTIME_MISSING, degraded.reasonCode)
                assertEquals(listOf("WebM/Opus", "MP4/AAC"), desktopFormatLabels(graph.decoderMask.value, true))
                assertTrue(desktopFormatNotice(graph.decoderMask.value, true)!!.contains("Vorbis (Ogg)"))
                assertFalse(degraded.fallbackDetail.contains("Vorbis (Ogg)"))
            } finally {
                graph.shutdownBlocking()
            }
        } finally {
            deleteRecursively(dir2)
        }
    }

    @Test
    fun explicitRefreshDuringInFlightProbeSchedulesImmediateFollowUp() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val mask = AtomicInteger(fullKinds and OGG_VORBIS.inv())
            val providerCalls = AtomicInteger()
            val secondProbeEntered = CountDownLatch(1)
            val releaseSecondProbe = CountDownLatch(1)
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakeEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { FakeSecretStore() },
                innerTubeFactory = { http, prefs, solver -> FakeYt(http, prefs, solver) },
                decoderCapabilityProvider = { _ ->
                    when (providerCalls.incrementAndGet()) {
                        1 -> DecoderCapabilitySnapshot(fullKinds, adapterAvailable = true)
                        2 -> {
                            val stale = mask.get()
                            secondProbeEntered.countDown()
                            releaseSecondProbe.await(5, TimeUnit.SECONDS)
                            DecoderCapabilitySnapshot(stale, adapterAvailable = true)
                        }
                        else -> DecoderCapabilitySnapshot(mask.get(), adapterAvailable = true)
                    }
                },
            )
            try {
                assertEquals(fullKinds, graph.decoderMask.value)
                assertEquals(1, providerCalls.get())

                // Start an explicit probe that will publish the stale (loss) snapshot only after it unblocks.
                graph.refreshDecoderCapabilities()
                assertTrue(secondProbeEntered.await(5, TimeUnit.SECONDS), "second probe must be in flight")
                // Capability recovers while probe #2 is still mid-flight. A burst of explicit refreshes must not be
                // dropped; they coalesce into one immediate follow-up pass after the in-flight probe completes.
                mask.set(fullKinds)
                graph.refreshDecoderCapabilities()
                graph.refreshDecoderCapabilities()
                releaseSecondProbe.countDown()
                assertTrue(awaitTrue { !graph.decoderReprobePending })
                assertTrue(awaitTrue { graph.decoderMask.value == fullKinds }, "refresh during in-flight probe must apply updated mask")
                assertEquals(3, providerCalls.get(), "burst of explicit refreshes coalesces into one follow-up pass")
            } finally {
                releaseSecondProbe.countDown()
                graph.shutdownBlocking()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun explicitRefreshAndReprobeRestoreConfirmedCapabilityBits() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val mask = AtomicInteger(fullKinds)
            val providerCalls = AtomicInteger()
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakeEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { FakeSecretStore() },
                innerTubeFactory = { http, prefs, solver -> FakeYt(http, prefs, solver) },
                decoderMaskProvider = {
                    providerCalls.incrementAndGet()
                    mask.get()
                },
                decoderAdapterAvailable = { true },
            )
            try {
                assertEquals(fullKinds, graph.decoderMask.value)
                assertTrue(awaitTrue { graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS) is FeatureState.Ready })
                val revisionBefore = graph.yt.streamSupportRevision

                // Loss of a local decoder bit is reported through the expanded honest baseline.
                val withoutVorbis = fullKinds and OGG_VORBIS.inv()
                mask.set(withoutVorbis)
                graph.player.onDecoderFailure!!.invoke(AudioFormat("vorbis", "ogg", 0, 0, 44_100, ""))
                assertTrue(awaitTrue { graph.decoderMask.value == withoutVorbis })
                assertTrue(awaitTrue { !graph.decoderReprobePending })
                assertTrue(awaitTrue { graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS) is FeatureState.Degraded })
                assertTrue(desktopFormatNotice(graph.decoderMask.value, true)!!.contains("Vorbis (Ogg)"))

                // Explicit refresh restores a confirmed bit.
                mask.set(fullKinds)
                graph.refreshDecoderCapabilities()
                assertTrue(awaitTrue { graph.decoderMask.value == fullKinds }, "explicit refresh restores confirmed capability")
                assertTrue(awaitTrue { !graph.decoderReprobePending })
                assertTrue(awaitTrue { graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS) is FeatureState.Ready })

                // Explicit refresh also revokes when the fresh snapshot proves loss.
                val withoutAac = fullKinds and MP4_LC.inv()
                mask.set(withoutAac)
                graph.refreshDecoderCapabilities()
                assertTrue(awaitTrue { graph.decoderMask.value == withoutAac })
                assertTrue(awaitTrue { !graph.decoderReprobePending })
                assertTrue(awaitTrue { streamSupportOf(graph.yt) == StreamSupport(aacLc = false, heAac = false) })
                assertTrue(awaitTrue { graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS) is FeatureState.Degraded })

                // Failure-triggered reprobe no longer early-returns for an absent bit and restores confirmed support.
                mask.set(fullKinds)
                graph.player.onDecoderFailure!!.invoke(AudioFormat("aac", "mp4", 140, 128, 44_100, "lc"))
                assertTrue(awaitTrue { graph.decoderMask.value == fullKinds }, "reprobe allows confirmed restoration")
                assertTrue(awaitTrue { !graph.decoderReprobePending })
                assertTrue(awaitTrue { streamSupportOf(graph.yt) == StreamSupport(aacLc = true, heAac = false) })
                assertTrue(awaitTrue { graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS) is FeatureState.Ready })
                assertTrue(graph.yt.streamSupportRevision > revisionBefore)
                assertTrue(providerCalls.get() >= 4)
            } finally {
                graph.shutdownBlocking()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun shutdownDuringQueuedDebounceClearsReprobeSchedulerFlags() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val providerCalls = AtomicInteger()
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakeEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { FakeSecretStore() },
                innerTubeFactory = { http, prefs, solver -> FakeYt(http, prefs, solver) },
                decoderMaskProvider = { providerCalls.incrementAndGet(); fullKinds },
                decoderAdapterAvailable = { true },
            )
            try {
                assertEquals(1, providerCalls.get())
                graph.decoderReprobeDebounceMs = 5_000L
                graph.player.onDecoderFailure!!.invoke(AudioFormat("aac", "mp4", 140, 128, 44_100, "lc"))
                assertTrue(graph.decoderReprobePending, "decoder failure queues a debounced probe")
                assertTrue(graph.shutdown())
                assertFalse(graph.decoderReprobePending, "shutdown during queued debounce must clear scheduler flags")
                delay(80)
                assertEquals(1, providerCalls.get(), "cancelled debounce must not probe after shutdown")
                assertFalse(graph.decoderReprobePending)
            } finally {
                runCatching { graph.shutdownBlocking() }
            }
        } finally {
            deleteRecursively(dir)
        }
    }
}
