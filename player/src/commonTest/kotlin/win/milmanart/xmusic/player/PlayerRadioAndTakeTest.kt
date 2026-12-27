package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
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
import win.milmanart.xmusic.connect.PlaybackMetadata
import win.milmanart.xmusic.connect.RemoteQueue
import win.milmanart.xmusic.connect.RemoteState
import win.milmanart.xmusic.connect.SecretStore
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.personalization.ChoiceSource
import win.milmanart.xmusic.personalization.SelectionMeta
import win.milmanart.xmusic.platformLocked
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private suspend fun awaitRadio(timeoutMs: Long = 6_000, cond: () -> Boolean) {
    val deadline = Platform.monoMs() + timeoutMs
    while (!cond()) {
        if (Platform.monoMs() > deadline) error("condition not reached in $timeoutMs ms")
        delay(20)
    }
}

class PlayerRadioAndTakeTest {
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

    private class RadioTrack(override val id: Long, private val length: Long) : AudioTrack {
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

    private class RadioEngine : AudioEngine {
        private val lock = Any()
        private var nextId = 1L
        private val events = ArrayList<EngineEvent>()
        @Volatile var active: AudioTrack? = null
        @Volatile var playing = false

        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack =
            RadioTrack(platformLocked(lock) { nextId++ }, contentLength)
        override fun setTrack(track: AudioTrack?, startSample: Long) { active = track }
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) { playing = true }
        override fun pause(fadeMs: Int) { playing = false }
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus = EngineStatus(
            state = if (playing) PlayState.PLAYING else PlayState.PAUSED,
            buffering = false,
            cursor = 0,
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
        override fun stopDevice() = Unit
        override fun close() = Unit
        override val version = "fake"
    }

    private class RadioDownloads : Downloads {
        override val state = MutableStateFlow(DownloadState())
        override fun refreshStorage() = Unit
        override fun smart(enabled: Boolean) = Unit
        override fun setMaxBytes(bytes: Long) = Unit
        override fun save(songs: List<Song>, group: String, title: String) = Unit
        override fun remove(id: String) = Unit
        override fun heard(song: Song) = Unit
        override fun open(id: String): OfflineFile = object : OfflineFile {
            override val length: Long = 16L
            override fun read(offset: Long, buffer: ByteArray, count: Int) = Unit
            override fun close() = Unit
        }
    }

    private fun newConnectClient(http: HttpClient, prefs: Prefs): ConnectClient = ConnectClient(
        http = http,
        secrets = MemorySecrets(),
        prefs = prefs,
        device = { DeviceInfo("test", "desktop", "test", "1.0") },
        urlProvider = { "ws://127.0.0.1:9/" },
        userAgent = "xMusic/test",
    )

    @Test
    fun staleRadioResponseIgnoredAfterNewPlay() = runBlocking {
        val http = HttpClient()
        val engine = RadioEngine()
        val player = Player(InnerTube(http), http, engine)
        player.downloads = RadioDownloads()
        val gate = CompletableDeferred<List<Song>>()
        val lock = Any()
        var calls = 0
        val appended = "ddddddddddd"
        player.radioProvider = { _ ->
            val n = platformLocked(lock) {
                calls++
                calls
            }
            if (n == 1) gate.await() else listOf(Song(appended, "D", durationMs = 180_000))
        }
        try {
            val a = Song("aaaaaaaaaaa", "A", durationMs = 180_000)
            val stale = Song("ccccccccccc", "C", durationMs = 180_000)
            player.playSong(a, SelectionMeta(source = ChoiceSource.SEARCH))
            awaitRadio { player.ui.value.current?.videoId == a.videoId && platformLocked(lock) { calls } >= 1 }
            val oldGen = player.radioGenerationNow()

            // Re-play the same song: radioFor stays "a", so only the generation rejects the old radio response.
            player.playSong(a, SelectionMeta(source = ChoiceSource.SEARCH))
            awaitRadio { platformLocked(lock) { calls } >= 2 }
            awaitRadio { player.ui.value.queue.any { it.videoId == appended } }
            val newGen = player.radioGenerationNow()
            assertTrue(newGen > oldGen, "a new play must bump the radio generation")

            gate.complete(listOf(stale))
            delay(600)
            assertEquals(
                listOf(a.videoId, appended),
                player.ui.value.queue.map { it.videoId },
                "stale radio response from an older generation must be ignored",
            )
        } finally {
            gate.complete(emptyList())
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun takeOverSynthesizesSingleTrackWhenMissingFromQueue() = runBlocking {
        val http = HttpClient()
        val prefs = MemoryPrefs()
        val engine = RadioEngine()
        val player = Player(InnerTube(http, prefs), http, engine)
        val connect = newConnectClient(http, prefs)
        try {
            player.downloads = RadioDownloads()
            player.radioProvider = { emptyList() }
            player.attachConnect(connect)
            val onTake = requireNotNull(connect.onTake)
            val state = RemoteState(
                rev = 1,
                activeDeviceId = "other",
                trackId = "xyz",
                index = 0,
                playbackMeta = PlaybackMetadata(durationMs = 123_000),
            )
            val took = onTake(state, RemoteQueue(ver = 1, context = null, items = emptyList()), false)
            assertTrue(took, "take-over must synthesise a single-track queue when the track is missing")
            assertEquals(
                listOf(Song(videoId = "xyz", title = "xyz", durationMs = 123_000)),
                player.ui.value.queue,
            )
            assertEquals(0, player.ui.value.index)
            assertEquals("xyz", player.ui.value.current?.videoId)
        } finally {
            player.shutdown()
            connect.close()
            http.close()
        }
    }

    @Test
    fun publishStatePreservesRadioContext() = runBlocking {
        val http = HttpClient()
        val prefs = MemoryPrefs()
        val engine = RadioEngine()
        val player = Player(InnerTube(http, prefs), http, engine)
        player.radioProvider = { emptyList() }
        val connect = newConnectClient(http, prefs)
        try {
            player.downloads = RadioDownloads()
            player.attachConnect(connect)
            val a = Song("aaaaaaaaaaa", "A", durationMs = 180_000)
            player.playSong(a, SelectionMeta(source = ChoiceSource.SEARCH))
            awaitRadio { player.ui.value.current?.videoId == a.videoId && player.remoteQueueContext() == "radio" }

            val onYield = requireNotNull(connect.onYield)
            val yielded = onYield()
            val queue1 = yielded["queue"] as JsonObject
            assertEquals("radio", (queue1["context"] as? JsonPrimitive)?.contentOrNull)

            val b = Song("bbbbbbbbbbb", "B", durationMs = 180_000)
            player.playQueue(listOf(b), 0, SelectionMeta(source = ChoiceSource.PLAYLIST))
            awaitRadio { player.ui.value.current?.videoId == b.videoId && player.remoteQueueContext() == null }
            assertNull(player.remoteQueueContext(), "a plain queue must not be published as radio")
            val yielded2 = onYield()
            val queue2 = yielded2["queue"] as JsonObject
            assertNull((queue2["context"] as? JsonPrimitive)?.contentOrNull)
        } finally {
            player.shutdown()
            connect.close()
            http.close()
        }
    }

    @Test
    fun restoreClearsRadioContextAndBumpsGeneration() = runBlocking {
        val http = HttpClient()
        val engine = RadioEngine()
        val player = Player(InnerTube(http), http, engine)
        player.downloads = RadioDownloads()
        player.radioProvider = { emptyList() }
        try {
            val a = Song("aaaaaaaaaaa", "A", durationMs = 180_000)
            val b = Song("bbbbbbbbbbb", "B", durationMs = 180_000)
            val stale = Song("ccccccccccc", "C", durationMs = 180_000)
            player.playSong(a, SelectionMeta(source = ChoiceSource.SEARCH))
            awaitRadio { player.ui.value.current?.videoId == a.videoId && player.remoteQueueContext() == "radio" }
            val oldGen = player.radioGenerationNow()

            player.restore(ResumePoint(listOf(b), 0, 0L, playing = false))
            awaitRadio {
                player.ui.value.current?.videoId == b.videoId &&
                    player.radioGenerationNow() > oldGen &&
                    player.remoteQueueContext() == null
            }
            assertNull(player.remoteQueueContext(), "restore must drop the previous radio context")

            player.applyRadioResult(a.videoId, oldGen, listOf(stale))
            delay(150)
            assertEquals(
                listOf(b.videoId),
                player.ui.value.queue.map { it.videoId },
                "radio response from before restore must be ignored",
            )
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun takeOverSyncsRadioContextAndGeneration() = runBlocking {
        val http = HttpClient()
        val prefs = MemoryPrefs()
        val engine = RadioEngine()
        val player = Player(InnerTube(http, prefs), http, engine)
        val connect = newConnectClient(http, prefs)
        val lock = Any()
        val requested = ArrayList<String>()
        player.downloads = RadioDownloads()
        player.radioProvider = { id ->
            platformLocked(lock) { requested.add(id) }
            emptyList()
        }
        try {
            player.attachConnect(connect)
            val onTake = requireNotNull(connect.onTake)
            val a = Song("aaaaaaaaaaa", "A", durationMs = 180_000)
            player.playSong(a, SelectionMeta(source = ChoiceSource.SEARCH))
            awaitRadio { player.ui.value.current?.videoId == a.videoId && player.remoteQueueContext() == "radio" }
            delay(150)
            platformLocked(lock) { requested.clear() }
            val genBefore = player.radioGenerationNow()

            val x = Song("xxxxxxxxxxx", "X", durationMs = 180_000)
            val y = Song("yyyyyyyyyyy", "Y", durationMs = 180_000)
            val z = Song("zzzzzzzzzzz", "Z", durationMs = 180_000)
            val w = Song("wwwwwwwwwww", "W", durationMs = 180_000)
            val radioQueue = listOf(x, y, z, w)
            val state = RemoteState(rev = 2, activeDeviceId = "other", trackId = w.videoId, index = 3)
            val took = onTake(state, RemoteQueue(ver = 2, context = "radio", items = radioQueue), false)
            assertTrue(took, "take-over of a radio queue must succeed")
            assertTrue(player.radioGenerationNow() > genBefore, "take-over must invalidate old radio responses")
            assertEquals("radio", player.remoteQueueContext(), "take-over must preserve the radio queue context")
            // radioFor is the first item (X), so the tick continues radio from the last item W.
            awaitRadio { platformLocked(lock) { requested.contains(w.videoId) } }
            assertEquals(3, player.ui.value.index)

            val b = Song("bbbbbbbbbbb", "B", durationMs = 180_000)
            val genAfterRadio = player.radioGenerationNow()
            val tookPlain = onTake(
                RemoteState(rev = 3, activeDeviceId = "other", trackId = b.videoId, index = 0),
                RemoteQueue(ver = 3, context = null, items = listOf(b)),
                false,
            )
            assertTrue(tookPlain)
            awaitRadio { player.ui.value.current?.videoId == b.videoId && player.radioGenerationNow() > genAfterRadio }
            assertNull(player.remoteQueueContext(), "non-radio take-over must clear radio context")
            delay(300)
            assertFalse(
                platformLocked(lock) { requested.contains(b.videoId) },
                "non-radio take-over must not continue radio",
            )
        } finally {
            player.shutdown()
            connect.close()
            http.close()
        }
    }
}
