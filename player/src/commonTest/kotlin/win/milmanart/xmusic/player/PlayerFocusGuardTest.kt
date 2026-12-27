package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.ClusterInfo
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.audio.TrackInfo
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.DeviceInfo
import win.milmanart.xmusic.connect.RemoteQueue
import win.milmanart.xmusic.connect.RemoteState
import win.milmanart.xmusic.connect.SecretStore
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.offload.OffloadClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlayerFocusGuardTest {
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

    private class FakeTrack(override val id: Long, private val length: Long) : AudioTrack {
        override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Int = 0
        override fun nextFetch(maxLen: Int): LongRange? = null
        override fun setFetchLimitMs(ms: Long) = Unit
        override fun info(): TrackInfo = TrackInfo(
            headerReady = true, error = false, sampleRate = 48_000, channels = 2, preSkip = 0,
            clusters = 0, durationSamples = 48_000, contentLength = length,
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

    private class RecordingEngine : AudioEngine {
        val vocalCalls = ArrayList<Boolean>()
        @Volatile var currentTrack: FakeTrack? = null
        override val version: String = "recording"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack =
            FakeTrack(1L, contentLength).also { currentTrack = it }
        override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) = Unit
        override fun pause(fadeMs: Int) = Unit
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) { vocalCalls.add(on) }
        override fun status(): EngineStatus = EngineStatus(
            state = PlayState.STOPPED, buffering = false, cursor = 0, framesPlayed = 0, underruns = 0,
            sampleRate = 48_000, vocalMix = 0, trackId = currentTrack?.id ?: 0L, softPauses = 0,
        )
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() = Unit
        override fun close() = Unit
    }

    private class FakeDownloads : Downloads {
        override val state = kotlinx.coroutines.flow.MutableStateFlow(DownloadState())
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
    fun remoteFocusCommandAndTakeoverAreBlockedWithoutOffload() = runBlocking {
        val http = HttpClient()
        val prefs = MemoryPrefs()
        val engine = RecordingEngine()
        val player = Player(InnerTube(http, prefs), http, engine)
        val connect = newConnectClient(http, prefs)
        try {
            player.downloads = FakeDownloads()
            player.attachConnect(connect)
            val onCmd = requireNotNull(connect.onCmd)
            val onTake = requireNotNull(connect.onTake)

            assertFalse(
                onCmd("set_vocal_off", buildJsonObject { put("on", true) }),
                "desktop without offload must refuse remote Focus enable",
            )
            assertTrue(engine.vocalCalls.isEmpty(), "refused Focus command must not touch the engine")
            assertFalse(player.ui.value.vocalOff)

            val song = Song("s1", "Song")
            val took = onTake(
                RemoteState(rev = 1, activeDeviceId = "other", trackId = "s1", queueVer = 1, index = 0, vocalOff = true),
                RemoteQueue(ver = 1, items = listOf(song)),
                false,
            )
            assertTrue(took, "takeover with a local queue should succeed")
            assertFalse(player.ui.value.vocalOff, "desktop without offload must not inherit Focus from takeover")
            assertTrue(engine.vocalCalls.isEmpty(), "takeover without offload must not enable Focus on the engine")
        } finally {
            player.shutdown()
            connect.close()
            http.close()
        }
    }

    @Test
    fun remoteFocusCommandAndTakeoverWorkWhenOffloadIsAttached() = runBlocking {
        val http = HttpClient()
        val prefs = MemoryPrefs()
        val engine = RecordingEngine()
        val player = Player(InnerTube(http, prefs), http, engine)
        val connect = newConnectClient(http, prefs)
        val offload = OffloadClient({ null }, null)
        try {
            player.downloads = FakeDownloads()
            player.attachOffload(offload)
            player.attachConnect(connect)
            val onCmd = requireNotNull(connect.onCmd)
            val onTake = requireNotNull(connect.onTake)

            assertTrue(onCmd("set_vocal_off", buildJsonObject { put("on", true) }))
            assertTrue(player.ui.value.vocalOff)
            assertEquals(listOf(true), engine.vocalCalls)
            assertTrue(onCmd("set_vocal_off", buildJsonObject { put("on", false) }))
            assertFalse(player.ui.value.vocalOff)
            assertEquals(listOf(true, false), engine.vocalCalls)

            val song = Song("s1", "Song")
            val took = onTake(
                RemoteState(rev = 2, activeDeviceId = "other", trackId = "s1", queueVer = 1, index = 0, vocalOff = true),
                RemoteQueue(ver = 1, items = listOf(song)),
                false,
            )
            assertTrue(took)
            assertTrue(player.ui.value.vocalOff, "takeover should inherit session Focus when offload is attached")
            assertEquals(true, engine.vocalCalls.last())
        } finally {
            player.shutdown()
            offload.close()
            connect.close()
            http.close()
        }
    }
}
