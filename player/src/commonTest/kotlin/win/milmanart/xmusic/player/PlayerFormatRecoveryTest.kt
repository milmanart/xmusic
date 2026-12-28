package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.time.TimeSource
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.ClusterInfo
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.audio.TrackInfo
import win.milmanart.xmusic.connect.PlaybackStream
import win.milmanart.xmusic.innertube.AudioFormat
import win.milmanart.xmusic.innertube.AudioTier
import win.milmanart.xmusic.innertube.FileIdentity
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.InnerTubeException
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.StreamInfo
import win.milmanart.xmusic.innertube.StreamSupport
import win.milmanart.xmusic.innertube.TrackArtist
import win.milmanart.xmusic.innertube.TrackMetadataEnricher
import win.milmanart.xmusic.platformLocked
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal suspend fun awaitRecovery(timeoutMs: Long = 6_000, cond: () -> Boolean) {
    val started = TimeSource.Monotonic.markNow()
    while (!cond()) {
        if (started.elapsedNow().inWholeMilliseconds > timeoutMs) error("condition not reached in $timeoutMs ms")
        delay(20)
    }
}

internal class WaveTrack(
    override val id: Long,
    val streamLength: Long,
    val indexEnd: Long,
    durationSamples: Long = 180_000L * 48L,
) : AudioTrack {
    @Volatile var error: Boolean = false
    @Volatile var headerReady: Boolean = true
    @Volatile var durationSamples: Long = durationSamples
    @Volatile var decodedUntil: Long = 0L
    @Volatile var pcmBytes: Long = 0L
    @Volatile var nextRange: LongRange? = null
    @Volatile var feedResult: Int = 0
    @Volatile var released: Boolean = false

    override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Int = feedResult
    override fun nextFetch(maxLen: Int): LongRange? = nextRange
    override fun setFetchLimitMs(ms: Long) = Unit
    override fun info(): TrackInfo = TrackInfo(
        headerReady = headerReady, error = error, sampleRate = 48_000, channels = 2, preSkip = 0,
        clusters = 0, durationSamples = durationSamples, contentLength = streamLength,
        bytesResident = 0, pcmBytes = pcmBytes, decodedUntil = decodedUntil,
    )
    override fun release() { released = true }
    override fun readBytes(offset: Long, dst: ByteArray, len: Int): Int = 0
    override fun clusterAt(sample: Long): ClusterInfo? = null
    override fun instWrite(epoch: Int, firstSample: Long, pcm: ShortArray, frames: Int, host: Boolean): Boolean = false
    override fun instReset(host: Boolean): Int = 0
    override fun instReadyUntil(from: Long, host: Boolean): Long = 0
    override fun hostInstSelected(): Boolean = false
}

internal class WaveEngine : AudioEngine {
    private val lock = Any()
    private var nextId = 1L
    private val events = ArrayList<EngineEvent>()
    private val created = ArrayList<WaveTrack>()
    private val releasedIds = ArrayList<Long>()
    private val setTrackList = ArrayList<Pair<AudioTrack?, Long>>()
    private val setNextList = ArrayList<AudioTrack?>()
    @Volatile private var activeTrack: WaveTrack? = null
    @Volatile private var nextTrackValue: WaveTrack? = null
    @Volatile var cursorMs: Long = 0L
    @Volatile var playing: Boolean = false
    @Volatile var framesPlayed: Long = 0L
    @Volatile var trackDurationMs: Long = 180_000L
    @Volatile var configureTrack: ((WaveTrack, Int) -> Unit)? = null
    @Volatile var nullNextSets: Int = 0

    override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack {
        val (id, index) = platformLocked(lock) {
            val newId = nextId++
            val idx = created.size + 1
            newId to idx
        }
        val track = WaveTrack(id, contentLength, indexEnd, trackDurationMs * 48L)
        configureTrack?.invoke(track, index)
        platformLocked(lock) { created.add(track) }
        return track
    }

    override fun setTrack(track: AudioTrack?, startSample: Long) {
        platformLocked(lock) { setTrackList.add(track to startSample) }
        activeTrack = track as? WaveTrack
    }

    override fun setNext(track: AudioTrack?) {
        if (track == null) platformLocked(lock) { nullNextSets += 1 }
        platformLocked(lock) { setNextList.add(track) }
        nextTrackValue = track as? WaveTrack
    }

    override fun play(fadeMs: Int) { playing = true }
    override fun pause(fadeMs: Int) { playing = false }
    override fun seek(sample: Long) { cursorMs = sample / 48 }
    override fun setVolume(volume: Float) = Unit
    override fun setVocalOff(on: Boolean) = Unit
    override fun status(): EngineStatus = EngineStatus(
        state = if (playing) PlayState.PLAYING else PlayState.PAUSED,
        buffering = false,
        cursor = cursorMs * 48L,
        framesPlayed = framesPlayed,
        underruns = 0,
        sampleRate = 48_000,
        vocalMix = 0,
        trackId = activeTrack?.id ?: 0L,
        softPauses = 0,
        outputLatencyMs = 0,
    )
    override fun pollEvent(): EngineEvent? = platformLocked(lock) {
        if (events.isEmpty()) null else events.removeAt(0)
    }
    override fun stopDevice() = Unit
    override fun close() = Unit
    override val version: String = "wave-fake"

    fun fire(event: EngineEvent) = platformLocked(lock) { events.add(event) }
    fun promoteNext(): WaveTrack {
        val t = nextTrackValue ?: error("no preloaded next track")
        activeTrack = t
        nextTrackValue = null
        cursorMs = 0
        platformLocked(lock) { events.add(EngineEvent.TrackChanged(t.id)) }
        return t
    }
    fun tracks(): List<WaveTrack> = platformLocked(lock) { created.toList() }
    fun createdCount(): Int = platformLocked(lock) { created.size }
    fun active(): WaveTrack? = activeTrack
    fun next(): WaveTrack? = nextTrackValue
    fun setTrackCalls(): List<Pair<AudioTrack?, Long>> = platformLocked(lock) { setTrackList.toList() }
    fun releasedIds(): List<Long> = platformLocked(lock) { releasedIds.toList() }
}

internal class WaveOfflineFile(
    override val length: Long = 16L,
    override val format: AudioFormat? = null,
    override val source: String = "network",
) : OfflineFile {
    @Volatile var reads: Int = 0
    @Volatile var closed: Int = 0
    @Volatile var createTrack: ((AudioEngine) -> AudioTrack?)? = null
    @Volatile var onRead: ((Long, Int) -> Unit)? = null

    override fun read(offset: Long, buffer: ByteArray, count: Int) {
        reads++
        onRead?.invoke(offset, count)
    }
    override fun close() { closed++ }
    override fun createLocalTrack(engine: AudioEngine): AudioTrack? = createTrack?.invoke(engine)
}

internal class WaveDownloads(
    smart: Boolean = false,
    val smartState: MutableStateFlow<DownloadState> = MutableStateFlow(DownloadState(smart = smart)),
) : Downloads {
    private val lock = Any()
    val files = LinkedHashMap<String, WaveOfflineFile>()
    val attempts = ArrayList<String>()
    val heardSongs = ArrayList<Song>()
    val heardAllowNetwork = ArrayList<Boolean>()
    @Volatile var throwOnOpen: Boolean = false
    override val state: MutableStateFlow<DownloadState> = smartState

    override fun refreshStorage() = Unit
    override fun smart(enabled: Boolean) = Unit
    override fun setMaxBytes(bytes: Long) = Unit
    override fun save(songs: List<Song>, group: String, title: String) = Unit
    override fun remove(id: String) = Unit
    override fun heard(song: Song) {
        platformLocked(lock) {
            heardSongs.add(song)
            heardAllowNetwork.add(true)
        }
    }
    override fun heard(song: Song, allowNetwork: Boolean) {
        platformLocked(lock) {
            heardSongs.add(song)
            heardAllowNetwork.add(allowNetwork)
        }
    }
    override fun open(id: String): OfflineFile? {
        platformLocked(lock) { attempts.add(id) }
        if (throwOnOpen) throw IllegalStateException("resolve failed")
        return platformLocked(lock) { files[id] }
    }
    fun attemptsFor(id: String): Int = platformLocked(lock) { attempts.count { it == id } }
    fun totalAttempts(): Int = platformLocked(lock) { attempts.size }
}

internal class WaveEnricher : TrackMetadataEnricher {
    private val lock = Any()
    val calls = ArrayList<Song>()
    @Volatile var handler: suspend (Song, Int) -> Song? = { _, _ -> null }
    override suspend fun enrich(song: Song): Song? {
        val index = platformLocked(lock) {
            calls.add(song)
            calls.size
        }
        return handler(song, index)
    }
    override suspend fun preview(artistId: String): TrackArtist? = null
    fun callList(): List<Song> = platformLocked(lock) { calls.toList() }
    fun callCount(): Int = platformLocked(lock) { calls.size }
}

internal fun waveStream(
    videoId: String,
    itag: Int = 251,
    codec: String = "opus",
    container: String = "webm",
    profile: String = "",
    kbps: Int = 160,
    contentLength: Long = 1000L,
    indexEnd: Long = 0L,
    lastModified: String = "v1",
    durationMs: Long = 180_000L,
    availableAtMs: Long = 0L,
    sampleRateHz: Int = 48_000,
): StreamInfo = StreamInfo(
    videoId = videoId,
    itag = itag,
    url = "https://example.invalid/audio",
    contentLength = contentLength,
    kbps = kbps,
    durationMs = durationMs,
    indexEnd = indexEnd,
    client = "visionos",
    userAgent = "xMusic/test",
    availableAtMs = availableAtMs,
    expiresAtMs = Long.MAX_VALUE,
    loudnessDb = null,
    codec = codec,
    container = container,
    sampleRateHz = sampleRateHz,
    profile = profile,
    best = null,
    lastModified = lastModified,
)

class PlayerFormatRecoveryTest {
    @Test
    fun terminalFailureOnIdleInDownloadsContextStopsWithoutNetwork() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val downloads = WaveDownloads()
        val file = WaveOfflineFile(length = 512L)
        var localTrack: WaveTrack? = null
        file.createTrack = { e -> (e.createTrack(512L, 0L) as WaveTrack).also { localTrack = it } }
        downloads.files["aaaaaaaaaaa"] = file
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = downloads
        var resolverCalls = 0
        player.streamResolverDetailed = { _, _, _, _, _, _, _ ->
            resolverCalls++
            error("network must not be used in downloads context")
        }
        try {
            player.playQueue(listOf(Song("aaaaaaaaaaa", "A", durationMs = 180_000)), 0, context = "downloads")
            awaitRecovery { engine.active() != null && player.ui.value.load == Load.Idle }
            assertNotNull(localTrack)
            localTrack!!.error = true
            awaitRecovery { player.ui.value.load is Load.Error && !player.ui.value.wantPlay }
            assertNull(player.ui.value.details)
            assertNull(player.ui.value.badge)
            assertFalse(player.ui.value.premium)
            assertFalse(player.ui.value.wantPlay)
            assertEquals(0, resolverCalls)
            awaitRecovery { file.closed == 1 }
            assertTrue(localTrack!!.released, "failed current track must be released")
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun equalSizeIdentityChangeCreatesNewHandleAndAacFallbackIsUsed() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val downloads = WaveDownloads()
        val calls = ArrayList<Set<FileIdentity>>()
        val bypasses = ArrayList<Boolean>()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = downloads
        player.streamResolverDetailed = { videoId, _, _, _, _, exclude, bypass ->
            calls.add(exclude)
            bypasses.add(bypass)
            when (calls.size) {
                1 -> waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
                2 -> waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v2")
                else -> waveStream(
                    videoId, itag = 141, codec = "aac", container = "mp4", profile = "lc",
                    kbps = 256, contentLength = 1000L, lastModified = "v3",
                )
            }
        }
        engine.configureTrack = { track, index ->
            when (index) {
                1 -> track.error = false
                2 -> track.error = true
                else -> track.error = false
            }
        }
        try {
            player.playQueue(listOf(Song("aaaaaaaaaaa", "A", durationMs = 180_000)), 0)
            awaitRecovery { engine.createdCount() == 1 && player.ui.value.load == Load.Idle }
            engine.cursorMs = 42_000L
            awaitRecovery { player.progress.value.positionMs == 42_000L }
            engine.tracks()[0].error = true

            awaitRecovery { engine.createdCount() == 3 && player.ui.value.details?.actual?.itag == 141 }
            awaitRecovery { !(player.ui.value.load is Load.Error) && player.ui.value.wantPlay }
            assertEquals(3, calls.size, "initial + two changed representations")
            assertTrue(calls[0].isEmpty())
            val firstId = waveStream("aaaaaaaaaaa", itag = 251, contentLength = 1000L, lastModified = "v1").identity
            val secondId = waveStream("aaaaaaaaaaa", itag = 251, contentLength = 1000L, lastModified = "v2").identity
            assertEquals(setOf(firstId), calls[1])
            assertTrue(bypasses[1])
            assertEquals(setOf(firstId, secondId), calls[2])
            assertTrue(bypasses[2])

            val trackIds = engine.tracks().map { it.id }.distinct()
            assertEquals(3, trackIds.size, "every representation change uses a new native handle")
            val setTracks = engine.setTrackCalls()
            assertEquals(0L, setTracks[0].second)
            assertTrue(setTracks[1].second != setTracks[0].second)
            // Position is preserved in samples across the equal-size identity change (42 s).
            assertEquals(42_000L * 48L, setTracks[2].second)

            val ui = player.ui.value
            assertEquals("AAC 256", ui.badge)
            assertTrue(ui.premium, "itag 141 is Premium evidence")
            val actual = ui.details?.actual
            assertEquals(AudioFormat(codec = "aac", container = "mp4", itag = 141, kbps = 256, sampleRateHz = 48_000, profile = "lc"), actual)
            assertFalse(ui.details?.remote == true)
            assertEquals(PlaybackStream("AAC", 256, true), connectPlaybackStream(ui.details))

            val remote = remotePlaybackDetails(PlaybackStream("Opus", 160, premium = true))
            assertNotNull(remote)
            assertTrue(remote.remote)
            assertEquals(0, remote.actual.itag)
            assertEquals(0, remote.actual.sampleRateHz)
            assertEquals("opus", remote.actual.codec)
            assertEquals("", remote.actual.container)
            assertEquals(160, remote.actual.kbps)
            assertNull(remote.best)
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun twoChangedRepresentationsMaxThenExhaustsOnce() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val downloads = WaveDownloads()
        var calls = 0
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = downloads
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            calls++
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v$calls")
        }
        engine.configureTrack = { track, _ -> track.error = true }
        val toasts = ArrayList<String>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { player.toasts.collect { toasts.add(it) } }
        try {
            player.playQueue(listOf(Song("aaaaaaaaaaa", "A", durationMs = 180_000)), 0)
            awaitRecovery { player.ui.value.load is Load.Error && !player.ui.value.wantPlay }
            assertEquals(3, calls, "no fourth representation after two switches")
            assertEquals(3, engine.createdCount())
            assertNull(player.ui.value.details)
            val stopMessage = win.milmanart.xmusic.tr(
                "Воспроизведение остановлено после нескольких ошибок подряд",
                "Playback stopped after consecutive track errors",
            )
            delay(150)
            assertFalse(platformLocked(toasts) { toasts.contains(stopMessage) }, "only exhaustion counts once")
            assertEquals(0, player.ui.value.index)
        } finally {
            collector.cancel()
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun threeTrackBrakeCountsExhaustionOncePerTrack() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val downloads = WaveDownloads()
        val resolved = ArrayList<String>()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = downloads
        player.streamResolverDetailed = { videoId, _, _, _, _, exclude, _ ->
            resolved.add(videoId)
            if (exclude.isNotEmpty()) throw InnerTubeException("resolution_failed", unplayable = true)
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        engine.configureTrack = { track, _ -> track.error = true }
        val toasts = ArrayList<String>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { player.toasts.collect { toasts.add(it) } }
        try {
            val songs = (1..4).map { Song("track00000$it", "Track $it", durationMs = 180_000L) }
            player.playQueue(songs, 0)
            awaitRecovery { player.ui.value.load is Load.Error && !player.ui.value.wantPlay }
            assertEquals(2, player.ui.value.index, "stopped on the third failed track")
            assertEquals(3, engine.createdCount(), "each track opens once despite its recovery attempts")
            assertEquals(
                listOf(songs[0].videoId, songs[0].videoId, songs[1].videoId, songs[1].videoId, songs[2].videoId, songs[2].videoId),
                resolved,
                "only exhaustion counts once per track; the fourth track is never opened",
            )
            val stopMessage = win.milmanart.xmusic.tr(
                "Воспроизведение остановлено после нескольких ошибок подряд",
                "Playback stopped after consecutive track errors",
            )
            awaitRecovery { platformLocked(toasts) { toasts.contains(stopMessage) } }
        } finally {
            collector.cancel()
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun loginRequiredStopsOnSignInPath() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val downloads = WaveDownloads()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = downloads
        player.streamResolverDetailed = { _, _, _, _, _, _, _ ->
            throw InnerTubeException("LOGIN_REQUIRED", unplayable = true, playabilityStatus = "LOGIN_REQUIRED")
        }
        try {
            player.playQueue(listOf(Song("aaaaaaaaaaa", "A", durationMs = 180_000)), 0)
            awaitRecovery { player.ui.value.load == Load.YouTubeSignInRequired }
            assertFalse(player.ui.value.wantPlay)
            assertNull(player.ui.value.details)
            assertNull(player.ui.value.badge)
            assertFalse(player.ui.value.premium)
            assertEquals(0, engine.createdCount())
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun pausedExhaustionDoesNotAutoAdvance() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val downloads = WaveDownloads()
        val resolvedIds = ArrayList<String>()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = downloads
        player.streamResolverDetailed = { videoId, _, _, _, _, exclude, _ ->
            resolvedIds.add(videoId)
            if (exclude.isNotEmpty()) throw InnerTubeException("resolution_failed", unplayable = true)
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        try {
            val fatal = Song("fatalaaaaa1", "Fatal", durationMs = 180_000)
            val next = Song("healthybbb2", "Healthy", durationMs = 180_000)
            player.playQueue(listOf(fatal, next), 0)
            awaitRecovery { engine.createdCount() == 1 && player.ui.value.load == Load.Idle && engine.playing }
            engine.cursorMs = 30_000L
            player.pause()
            awaitRecovery { !player.ui.value.wantPlay }
            engine.tracks()[0].error = true
            awaitRecovery { player.ui.value.load is Load.Error }
            delay(300)
            assertFalse(player.ui.value.wantPlay, "paused exhaustion must not auto-advance")
            assertEquals(0, player.ui.value.index)
            assertEquals(fatal.videoId, player.ui.value.current?.videoId)
            assertEquals(listOf(fatal.videoId, fatal.videoId), resolvedIds, "next queue item must not be opened")
            assertFalse(engine.playing)
            assertEquals(1, engine.createdCount(), "recovery resolution failed before creating a new track")
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun rapidQualityChangesKeepLatestChoicePausedStateAndCursor() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val downloads = WaveDownloads()
        val highStarted = CompletableDeferred<Unit>()
        val highGate = CompletableDeferred<StreamInfo>()
        val highStream = waveStream("aaaaaaaaaaa", itag = 774, kbps = 256, contentLength = 1000L, lastModified = "high")
        val lowStream = waveStream("aaaaaaaaaaa", itag = 250, kbps = 128, contentLength = 1000L, lastModified = "low")
        val autoStream = waveStream("aaaaaaaaaaa", itag = 251, kbps = 160, contentLength = 1000L, lastModified = "auto")
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = downloads
        player.streamResolverDetailed = { _, q, _, _, _, _, _ ->
            when (q) {
                Quality.HIGH -> {
                    highStarted.complete(Unit)
                    withContext(NonCancellable) { highGate.await() }
                }
                Quality.LOW -> lowStream
                Quality.AUTO -> autoStream
            }
        }
        try {
            player.playQueue(listOf(Song("aaaaaaaaaaa", "A", durationMs = 180_000)), 0)
            awaitRecovery { engine.createdCount() == 1 && player.ui.value.load == Load.Idle }
            engine.cursorMs = 55_000L
            awaitRecovery { player.progress.value.positionMs == 55_000L }
            player.pause()
            awaitRecovery { !player.ui.value.wantPlay }

            player.setQuality(Quality.HIGH, applyNow = true)
            highStarted.await()
            player.setQuality(Quality.LOW, applyNow = true)
            awaitRecovery { player.ui.value.details?.actual?.itag == 250 && engine.createdCount() == 2 }
            highGate.complete(highStream)
            delay(350)
            assertEquals(2, engine.createdCount(), "stale HIGH response must not create or install a track")
            val ui = player.ui.value
            assertEquals(250, ui.details?.actual?.itag)
            assertEquals("Opus 128", ui.badge)
            assertFalse(ui.wantPlay, "paused intent must survive requality")
            assertFalse(engine.playing)
            val lastCall = engine.setTrackCalls().last()
            val expected = 55_000L * 48L
            assertTrue(kotlin.math.abs(lastCall.second - expected) <= 200L * 48L, "cursor within ±200 ms, got ${lastCall.second}")
            assertEquals(0, ui.index)
            assertEquals("aaaaaaaaaaa", ui.current?.videoId)
        } finally {
            highGate.complete(highStream)
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun staleSupportRevisionRejectsSuccessAndFailure() = runBlocking {
        val http = HttpClient()
        val yt = InnerTube(http)
        val engine = WaveEngine()
        val downloads = WaveDownloads()
        val gate = CompletableDeferred<StreamInfo>()
        val started = CompletableDeferred<Unit>()
        val player = Player(yt, http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = downloads
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            started.complete(Unit)
            gate.await()
            waveStream(videoId, itag = 141, codec = "aac", container = "mp4", profile = "lc", kbps = 256)
        }
        try {
            player.playQueue(listOf(Song("aaaaaaaaaaa", "A", durationMs = 180_000)), 0)
            started.await()
            yt.setStreamSupport(StreamSupport(aacLc = true))
            yt.setStreamSupport(StreamSupport(aacLc = false))
            yt.setStreamSupport(StreamSupport(aacLc = true))
            gate.complete(waveStream("aaaaaaaaaaa", itag = 141, codec = "aac", container = "mp4", profile = "lc"))
            awaitRecovery { player.ui.value.load != Load.Resolving }
            delay(150)
            assertEquals(0, engine.createdCount(), "stale success must not be installed")
            assertNull(player.ui.value.details)
            assertNull(player.ui.value.badge)
            assertFalse(player.ui.value.wantPlay)
        } finally {
            gate.complete(waveStream("aaaaaaaaaaa"))
            player.shutdown()
            http.close()
        }

        val http2 = HttpClient()
        val yt2 = InnerTube(http2)
        val engine2 = WaveEngine()
        val gate2 = CompletableDeferred<Unit>()
        val started2 = CompletableDeferred<Unit>()
        val player2 = Player(yt2, http2, engine2, hostDeviceKind = HostDeviceKind.PC)
        player2.downloads = WaveDownloads()
        player2.streamResolverDetailed = { _, _, _, _, _, _, _ ->
            started2.complete(Unit)
            gate2.await()
            throw InnerTubeException("resolution_failed", unplayable = true)
        }
        try {
            player2.playQueue(listOf(Song("bbbbbbbbbbb", "B", durationMs = 180_000)), 0)
            started2.await()
            yt2.setStreamSupport(StreamSupport(aacLc = true))
            yt2.setStreamSupport(StreamSupport(aacLc = false))
            yt2.setStreamSupport(StreamSupport(aacLc = true))
            gate2.complete(Unit)
            awaitRecovery { player2.ui.value.load != Load.Resolving }
            delay(150)
            assertFalse(player2.ui.value.load is Load.Error, "stale failure must not be reported")
            assertEquals(0, engine2.createdCount())
        } finally {
            gate2.complete(Unit)
            player2.shutdown()
            http2.close()
        }
    }

    @Test
    fun deniedPreloadIsDiscardedAndExplicitNextStillWorks() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val downloads = WaveDownloads()
        var bCalls = 0
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = downloads
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            if (videoId == "bbbbbbbbbbb") bCalls++
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        engine.configureTrack = { track, index ->
            if (index == 2) track.error = true
        }
        try {
            val a = Song("aaaaaaaaaaa", "A", durationMs = 180_000)
            val b = Song("bbbbbbbbbbb", "B", durationMs = 180_000)
            engine.cursorMs = 170_000L
            player.playQueue(listOf(a, b), 0)
            awaitRecovery { engine.createdCount() == 2 && bCalls == 1 }
            awaitRecovery { engine.next() == null && engine.nullNextSets > 0 }
            delay(500) // several ticks at the queue end
            assertEquals(1, bCalls, "failed preload must stay denied for this occurrence")
            assertEquals(2, engine.createdCount())
            assertEquals(0, player.ui.value.index)
            assertEquals(a.videoId, player.ui.value.current?.videoId)
            assertFalse(player.ui.value.load is Load.Error)
            assertTrue(player.ui.value.wantPlay)

            player.next()
            awaitRecovery { player.ui.value.index == 1 && engine.createdCount() == 3 }
            awaitRecovery { player.ui.value.current?.videoId == b.videoId && !(player.ui.value.load is Load.Error) }
            assertEquals(2, bCalls)
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun staleRecoveryResultForOldTrackDoesNotMutateCurrent() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val downloads = WaveDownloads()
        val recoveryGate = CompletableDeferred<StreamInfo>()
        val recoveryStarted = CompletableDeferred<Unit>()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = downloads
        player.streamResolverDetailed = { videoId, _, _, _, _, exclude, _ ->
            if (videoId == "aaaaaaaaaaa" && exclude.isNotEmpty()) {
                recoveryStarted.complete(Unit)
                recoveryGate.await()
                waveStream(videoId, itag = 250, kbps = 128, contentLength = 1000L, lastModified = "a2")
            } else {
                waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
            }
        }
        try {
            val a = Song("aaaaaaaaaaa", "A", durationMs = 180_000)
            val b = Song("bbbbbbbbbbb", "B", durationMs = 180_000)
            player.playQueue(listOf(a, b), 0)
            awaitRecovery { engine.createdCount() == 1 && player.ui.value.load == Load.Idle }
            engine.tracks()[0].error = true
            recoveryStarted.await()
            player.next()
            awaitRecovery { player.ui.value.current?.videoId == b.videoId && engine.createdCount() == 2 }
            awaitRecovery { player.ui.value.load == Load.Idle && player.ui.value.wantPlay }
            recoveryGate.complete(waveStream("aaaaaaaaaaa", itag = 250, kbps = 128, lastModified = "a2"))
            delay(300)
            assertEquals(2, engine.createdCount(), "stale recovery must not create or install a track")
            assertEquals(b.videoId, player.ui.value.current?.videoId)
            assertEquals(1, player.ui.value.index)
            assertEquals(251, player.ui.value.details?.actual?.itag)
        } finally {
            recoveryGate.complete(waveStream("aaaaaaaaaaa"))
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun replacementIntentInvalidatesPendingOpenSynchronously() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val downloads = WaveDownloads()
        val gate = CompletableDeferred<StreamInfo>()
        val started = CompletableDeferred<Unit>()
        val resolved = ArrayList<String>()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = downloads
        player.radioProvider = { emptyList() }
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            resolved.add(videoId)
            if (videoId == "aaaaaaaaaaa") {
                started.complete(Unit)
                gate.await()
            }
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        try {
            val a = Song("aaaaaaaaaaa", "A", durationMs = 180_000)
            val b = Song("bbbbbbbbbbb", "B", durationMs = 180_000)
            player.playSong(a)
            started.await()
            player.playSong(b)
            // Release the old resolution before the new selection's coroutine has necessarily run.
            gate.complete(waveStream(a.videoId, itag = 251, contentLength = 1000L, lastModified = "v1"))
            awaitRecovery { player.ui.value.current?.videoId == b.videoId && engine.createdCount() == 1 }
            awaitRecovery { player.ui.value.load == Load.Idle }
            delay(200)
            assertEquals(b.videoId, player.ui.value.current?.videoId)
            assertEquals(1, engine.createdCount(), "stale open must be invalidated synchronously at replacement intent")
            assertEquals(listOf(a.videoId, b.videoId), resolved)
            assertEquals("radio", player.ui.value.queueContext)
        } finally {
            gate.complete(waveStream("aaaaaaaaaaa"))
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun oneLogicalListenAcrossRequality() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        engine.trackDurationMs = 1_600L
        val downloads = WaveDownloads(smart = true)
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = downloads
        var calls = 0
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            calls++
            waveStream(videoId, itag = if (calls == 1) 251 else 774, kbps = if (calls == 1) 160 else 256,
                contentLength = 1000L, lastModified = "v${if (calls == 1) 1 else 2}", durationMs = 1_600L)
        }
        var clock = 1_000_000L
        player.monoMsOverride = { clock }
        val advancer = launch {
            repeat(40) {
                clock += 130L
                engine.cursorMs += 130L
                delay(60)
            }
        }
        try {
            player.playQueue(listOf(Song("aaaaaaaaaaa", "A", durationMs = 1_600)), 0)
            awaitRecovery { engine.createdCount() == 1 && player.ui.value.load == Load.Idle }
            awaitRecovery { downloads.heardSongs.isNotEmpty() }
            assertEquals(1, downloads.heardSongs.size)
            assertEquals(listOf(true), downloads.heardAllowNetwork)
            assertEquals("aaaaaaaaaaa", downloads.heardSongs[0].videoId)

            player.setQuality(Quality.HIGH, applyNow = true)
            awaitRecovery { engine.createdCount() == 2 && player.ui.value.details?.actual?.itag == 774 }
            delay(700)
            assertEquals(1, downloads.heardSongs.size, "requality must not add a second smart play")
        } finally {
            advancer.cancel()
            player.shutdown()
            http.close()
        }
    }
}
