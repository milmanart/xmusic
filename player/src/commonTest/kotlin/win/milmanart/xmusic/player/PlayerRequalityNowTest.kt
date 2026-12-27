package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.ClusterInfo
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.audio.TrackInfo
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.DeviceInfo
import win.milmanart.xmusic.connect.SecretStore
import win.milmanart.xmusic.innertube.AudioTier
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.StreamInfo
import win.milmanart.xmusic.platformLocked
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private suspend fun awaitNow(timeoutMs: Long = 6_000, cond: () -> Boolean) {
    val deadline = Platform.monoMs() + timeoutMs
    while (!cond()) {
        if (Platform.monoMs() > deadline) error("condition not reached in $timeoutMs ms")
        delay(20)
    }
}

class PlayerRequalityNowTest {
    private class MemoryPrefs : Prefs {
        private val map = LinkedHashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    private class MemorySecrets : SecretStore {
        private var value: String? = null
        override fun get(): String? = value
        override fun put(json: String) { value = json }
        override fun clear() { value = null }
    }

    private class NowTrack(override val id: Long, private val length: Long) : AudioTrack {
        override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Int = 0
        override fun nextFetch(maxLen: Int): LongRange? = null
        override fun setFetchLimitMs(ms: Long) = Unit
        override fun info(): TrackInfo = TrackInfo(
            headerReady = true, error = false, sampleRate = 48_000, channels = 2, preSkip = 0,
            clusters = 0, durationSamples = 180_000L * 48L, contentLength = length,
            bytesResident = 0, pcmBytes = 0, decodedUntil = 0,
        )
        override fun release() = Unit
        override fun readBytes(offset: Long, dst: ByteArray, len: Int): Int = 0
        override fun clusterAt(sample: Long): ClusterInfo? = null
        override fun instWrite(epoch: Int, firstSample: Long, pcm: ShortArray, frames: Int, host: Boolean): Boolean = false
        override fun instReset(host: Boolean): Int = 0
        override fun instReadyUntil(from: Long, host: Boolean): Long = 0
        override fun hostInstSelected(): Boolean = false
    }

    private class NowEngine : AudioEngine {
        private val lock = Any()
        private var nextId = 1L
        private val events = ArrayList<EngineEvent>()
        private val created = ArrayList<NowTrack>()
        private val setTrackCalls = ArrayList<Pair<AudioTrack?, Long>>()
        @Volatile var active: AudioTrack? = null
        @Volatile var playing = false
        @Volatile var cursorMs = 0L

        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack {
            val t = NowTrack(platformLocked(lock) { nextId++ }, contentLength)
            platformLocked(lock) { created.add(t) }
            return t
        }
        override fun setTrack(track: AudioTrack?, startSample: Long) {
            platformLocked(lock) { setTrackCalls.add(track to startSample) }
            active = track
        }
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) { playing = true }
        override fun pause(fadeMs: Int) { playing = false }
        override fun seek(sample: Long) { cursorMs = sample / 48 }
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus = EngineStatus(
            state = if (playing) PlayState.PLAYING else PlayState.PAUSED,
            buffering = false,
            cursor = cursorMs * 48L,
            framesPlayed = 0,
            underruns = 0,
            sampleRate = 48_000,
            vocalMix = 0,
            trackId = active?.id ?: 0L,
            softPauses = 0,
            outputLatencyMs = 0,
        )
        override fun pollEvent(): EngineEvent? = platformLocked(lock) {
            if (events.isEmpty()) null else events.removeAt(0)
        }
        fun fire(event: EngineEvent) = platformLocked(lock) { events.add(event) }
        fun createdCount(): Int = platformLocked(lock) { created.size }
        fun setTrackSnapshot(): List<Pair<AudioTrack?, Long>> = platformLocked(lock) { setTrackCalls.toList() }
        override fun stopDevice() = Unit
        override fun close() = Unit
        override val version = "fake"
    }

    private class NowDownloads(private val offline: Boolean = false) : Downloads {
        override val state = MutableStateFlow(DownloadState())
        override fun refreshStorage() = Unit
        override fun smart(enabled: Boolean) = Unit
        override fun setMaxBytes(bytes: Long) = Unit
        override fun save(songs: List<Song>, group: String, title: String) = Unit
        override fun remove(id: String) = Unit
        override fun heard(song: Song) = Unit
        override fun open(id: String): OfflineFile? = if (!offline) null else object : OfflineFile {
            override val length: Long = 16L
            override fun read(offset: Long, buffer: ByteArray, count: Int) = Unit
            override fun close() = Unit
        }
    }

    private fun onlineStream(videoId: String): StreamInfo = StreamInfo(
        videoId = videoId,
        itag = 251,
        url = "https://example.invalid/stream",
        contentLength = 16L,
        kbps = 160,
        durationMs = 180_000L,
        indexEnd = 0L,
        client = "visionos",
        userAgent = "xMusic/test",
        availableAtMs = 0L,
        expiresAtMs = Long.MAX_VALUE,
        loudnessDb = null,
    )

    private fun newConnectClient(http: HttpClient, prefs: Prefs): ConnectClient = ConnectClient(
        http = http,
        secrets = MemorySecrets(),
        prefs = prefs,
        device = { DeviceInfo("test", "desktop", "test", "1.0") },
        urlProvider = { "ws://127.0.0.1:9/" },
        userAgent = "xMusic/test",
    )

    @Test
    fun setQualityApplyNowReopensAtCurrentPosition() = runBlocking {
        val http = HttpClient()
        val engine = NowEngine()
        val player = Player(InnerTube(http), http, engine)
        player.streamResolver = { videoId, _, _ -> onlineStream(videoId) }
        player.radioProvider = { emptyList() }
        val qualities = ArrayList<Quality>()
        player.onQualityChanged = { qualities.add(it) }
        try {
            val song = Song("sssssssssss", "Song", durationMs = 180_000)
            engine.cursorMs = 50_000
            player.playQueue(listOf(song), 0)
            awaitNow { engine.createdCount() == 1 && player.ui.value.load == Load.Idle }
            engine.cursorMs = 42_000
            awaitNow { player.progress.value.positionMs == 42_000L }
            val createdBefore = engine.createdCount()
            val callsBefore = engine.setTrackSnapshot().size
            player.setQuality(Quality.HIGH, applyNow = true)
            awaitNow { engine.createdCount() > createdBefore && engine.setTrackSnapshot().size > callsBefore }
            val call = engine.setTrackSnapshot()[callsBefore]
            assertTrue(call.first != null, "setQuality(applyNow) must install a reopened stream")
            assertEquals(42_000L * 48L, call.second, "reopened stream must start at the current position")
            assertEquals(Quality.HIGH, player.quality)
            assertEquals(listOf(Quality.HIGH), qualities)
            assertEquals(0, player.ui.value.index)
            assertEquals(song.videoId, player.ui.value.current?.videoId)
            assertTrue(player.ui.value.wantPlay, "reopening must keep the play state")
            assertEquals(42_000L, player.progress.value.positionMs)
            awaitNow { player.ui.value.playing && player.ui.value.load == Load.Idle }
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun setQualityApplyNowSkipsSameQualityUnlessForced() = runBlocking {
        val http = HttpClient()
        val engine = NowEngine()
        val player = Player(InnerTube(http), http, engine)
        player.streamResolver = { videoId, _, _ -> onlineStream(videoId) }
        player.radioProvider = { emptyList() }
        try {
            val song = Song("sssssssssss", "Song", durationMs = 180_000)
            player.playQueue(listOf(song), 0)
            awaitNow { engine.createdCount() == 1 && player.ui.value.load == Load.Idle }
            player.setQuality(Quality.HIGH, applyNow = true)
            awaitNow { engine.createdCount() == 2 && player.ui.value.load == Load.Idle }
            val created = engine.createdCount()
            val setTracks = engine.setTrackSnapshot().size

            player.setQuality(Quality.HIGH, applyNow = true)
            delay(400)
            assertEquals(created, engine.createdCount(), "same quality must not reopen the stream")
            assertEquals(setTracks, engine.setTrackSnapshot().size, "same quality must not call setTrack")

            player.setQuality(Quality.HIGH, applyNow = true, force = true)
            awaitNow { engine.createdCount() > created }
            awaitNow { player.ui.value.load == Load.Idle }
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun setQualityApplyNowSkipsOfflineStream() = runBlocking {
        val http = HttpClient()
        val engine = NowEngine()
        val player = Player(InnerTube(http), http, engine)
        player.downloads = NowDownloads(offline = true)
        player.radioProvider = { emptyList() }
        val qualities = ArrayList<Quality>()
        player.onQualityChanged = { qualities.add(it) }
        try {
            val song = Song("sssssssssss", "Song", durationMs = 180_000)
            player.playQueue(listOf(song), 0)
            awaitNow { engine.createdCount() == 1 && player.ui.value.load == Load.Idle && player.ui.value.playing }
            val created = engine.createdCount()
            val setTracks = engine.setTrackSnapshot().size
            player.setQuality(Quality.HIGH, applyNow = true)
            assertEquals(Quality.HIGH, player.quality)
            delay(400)
            assertEquals(created, engine.createdCount(), "offline stream must not be reopened on quality change")
            assertEquals(setTracks, engine.setTrackSnapshot().size)
            assertEquals(song.videoId, player.ui.value.current?.videoId)
            assertEquals(listOf(Quality.HIGH), qualities)
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun twoBufferingStallsInvokeAudioNetworkStall() = runBlocking {
        val http = HttpClient()
        val engine = NowEngine()
        val player = Player(InnerTube(http), http, engine)
        player.downloads = NowDownloads(offline = true)
        player.radioProvider = { emptyList() }
        try {
            player.playQueue(listOf(Song("sssssssssss", "Song", durationMs = 180_000)), 0)
            awaitNow { engine.active != null && player.ui.value.load == Load.Idle && player.ui.value.playing }
            assertEquals(AudioTier.HIGH, player.audioNetwork.tier(Quality.AUTO))
            val trackId = requireNotNull(engine.active).id
            engine.fire(EngineEvent.Buffering(trackId, on = true))
            engine.fire(EngineEvent.Buffering(trackId, on = true))
            awaitNow { player.audioNetwork.tier(Quality.AUTO) == AudioTier.NORMAL }
            assertEquals(AudioTier.NORMAL, player.audioNetwork.tier(Quality.AUTO))
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun remotePlayNextPreservesFifoOrder() = runBlocking {
        val http = HttpClient()
        val prefs = MemoryPrefs()
        val engine = NowEngine()
        val player = Player(InnerTube(http, prefs), http, engine)
        val connect = newConnectClient(http, prefs)
        val json = Json { encodeDefaults = true }
        try {
            player.attachConnect(connect)
            val x = Song("xxxxxxxxxxx", "X", durationMs = 180_000)
            val y = Song("yyyyyyyyyyy", "Y", durationMs = 180_000)
            val a = Song("aaaaaaaaaaa", "A", durationMs = 180_000)
            val b = Song("bbbbbbbbbbb", "B", durationMs = 180_000)
            player.restore(ResumePoint(listOf(x, y), 0, 0L, playing = false))
            awaitNow { player.ui.value.current?.videoId == x.videoId }
            val onCmd = requireNotNull(connect.onCmd)
            assertTrue(onCmd("play_next", buildJsonObject {
                put("item", json.encodeToJsonElement(Song.serializer(), a))
            }))
            assertTrue(onCmd("play_next", buildJsonObject {
                put("item", json.encodeToJsonElement(Song.serializer(), b))
            }))
            assertEquals(
                listOf(x.videoId, a.videoId, b.videoId, y.videoId),
                player.ui.value.queue.map { it.videoId },
                "remote play_next must keep FIFO order behind the current track",
            )
        } finally {
            player.shutdown()
            connect.close()
            http.close()
        }
    }
}
