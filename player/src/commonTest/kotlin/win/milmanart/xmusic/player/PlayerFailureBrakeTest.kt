package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.ClusterInfo
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.audio.TrackInfo
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.platformLocked
import win.milmanart.xmusic.tr
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private suspend fun awaitBrake(timeoutMs: Long = 12_000, cond: () -> Boolean) {
    val deadline = Platform.monoMs() + timeoutMs
    while (!cond()) {
        if (Platform.monoMs() > deadline) error("condition not reached in $timeoutMs ms")
        delay(25)
    }
}

class PlayerFailureBrakeTest {
    private companion object {
        const val FATAL_LENGTH = 777L
    }

    private class BrakeTrack(
        override val id: Long,
        private val length: Long,
    ) : AudioTrack {
        override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Int = 0
        override fun nextFetch(maxLen: Int): LongRange? =
            if (length == FATAL_LENGTH) LongRange(0, 15) else null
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

    private class BrakeEngine : AudioEngine {
        private val lock = Any()
        private var nextId = 1L
        private val events = ArrayList<EngineEvent>()
        @Volatile var active: AudioTrack? = null
        @Volatile var nextTrack: AudioTrack? = null
        @Volatile var cursorMs = 0L
        @Volatile var playing = false
        @Volatile var nullNextSets = 0
        @Volatile var pauses = 0

        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack =
            BrakeTrack(platformLocked(lock) { nextId++ }, contentLength)
        override fun setTrack(track: AudioTrack?, startSample: Long) { active = track }
        override fun setNext(track: AudioTrack?) {
            if (track == null) platformLocked(lock) { nullNextSets++ }
            nextTrack = track
        }
        override fun play(fadeMs: Int) { playing = true }
        override fun pause(fadeMs: Int) {
            pauses++
            playing = false
        }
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
        override fun stopDevice() = Unit
        override fun close() = Unit
        override val version = "fake"
    }

    private class BrakeDownloads(
        private val fatalIds: Set<String> = emptySet(),
        private val fatalGate: CompletableDeferred<Unit>? = null,
        private val throwOnOpen: Boolean = false,
    ) : Downloads {
        private val lock = Any()
        private val attempted = ArrayList<String>()
        override val state = MutableStateFlow(DownloadState())
        override fun refreshStorage() = Unit
        override fun smart(enabled: Boolean) = Unit
        override fun setMaxBytes(bytes: Long) = Unit
        override fun save(songs: List<Song>, group: String, title: String) = Unit
        override fun remove(id: String) = Unit
        override fun heard(song: Song) = Unit
        override fun open(id: String): OfflineFile {
            platformLocked(lock) { attempted.add(id) }
            if (throwOnOpen) throw IllegalStateException("resolve failed")
            val fatal = id in fatalIds
            return object : OfflineFile {
                override val length: Long = if (fatal) FATAL_LENGTH else 16L
                override fun read(offset: Long, buffer: ByteArray, count: Int) {
                    if (fatal) {
                        if (fatalGate != null) runBlocking { fatalGate.await() }
                        throw IllegalStateException("read failed")
                    }
                }
                override fun close() = Unit
            }
        }
        fun attempts(): Int = platformLocked(lock) { attempted.size }
        fun wasOpened(id: String): Boolean = platformLocked(lock) { id in attempted }
    }

    @Test
    fun stopsAfterThreeConsecutiveResolveErrors() = runBlocking {
        val http = HttpClient()
        val engine = BrakeEngine()
        val downloads = BrakeDownloads(throwOnOpen = true)
        val player = Player(InnerTube(http), http, engine)
        player.downloads = downloads
        player.radioProvider = { emptyList() }
        val toasts = ArrayList<String>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            player.toasts.collect { toasts.add(it) }
        }
        try {
            val songs = (1..5).map { Song("track$it", "Track $it", durationMs = 180_000) }
            player.playQueue(songs, 0)
            awaitBrake(timeoutMs = 12_000) { player.ui.value.load is Load.Error && !player.ui.value.wantPlay }
            assertEquals(3, downloads.attempts(), "exactly three resolve attempts before the brake stops playback")
            assertEquals(2, player.ui.value.index, "stopped on the third failed track")
            assertIs<Load.Error>(player.ui.value.load)
            assertFalse(player.ui.value.wantPlay)
            val stopMessage = tr(
                "Воспроизведение остановлено после нескольких ошибок подряд",
                "Playback stopped after consecutive track errors",
            )
            awaitBrake(timeoutMs = 2_000) { platformLocked(toasts) { toasts.contains(stopMessage) } }
            assertTrue(platformLocked(toasts) { toasts.contains(stopMessage) }, "stop toast expected, got $toasts")
        } finally {
            collector.cancel()
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun streamLoaderFatalNonLoginTriggersSkipOrStop() = runBlocking {
        // 1) Fatal stream on the current track skips to the next playable track instead of hanging.
        run {
            val http = HttpClient()
            val engine = BrakeEngine()
            val fatalId = "fatalaaaaa1"
            val healthyId = "healthybbb2"
            val downloads = BrakeDownloads(fatalIds = setOf(fatalId))
            val player = Player(InnerTube(http), http, engine)
            player.downloads = downloads
            player.radioProvider = { emptyList() }
            try {
                player.playQueue(
                    listOf(Song(fatalId, "Fatal", durationMs = 180_000), Song(healthyId, "Healthy", durationMs = 180_000)),
                    0,
                )
                awaitBrake { player.ui.value.index == 1 && player.ui.value.current?.videoId == healthyId }
                awaitBrake { player.ui.value.load == Load.Idle && player.ui.value.wantPlay }
                assertEquals(healthyId, player.ui.value.current?.videoId)
                assertFalse(player.ui.value.load is Load.Error)
                assertTrue(player.ui.value.wantPlay)
            } finally {
                player.shutdown()
                http.close()
            }
        }

        // 2) Fatal stream on the preloaded next track only drops nxt and leaves the current track untouched.
        run {
            val http = HttpClient()
            val engine = BrakeEngine()
            val healthyId = "healthybbb3"
            val fatalId = "fatalaaaaa4"
            val gate = CompletableDeferred<Unit>()
            val downloads = BrakeDownloads(fatalIds = setOf(fatalId), fatalGate = gate)
            val player = Player(InnerTube(http), http, engine)
            player.downloads = downloads
            player.radioProvider = { emptyList() }
            try {
                engine.cursorMs = 100_000
                player.playQueue(
                    listOf(Song(healthyId, "Healthy", durationMs = 180_000), Song(fatalId, "Fatal", durationMs = 180_000)),
                    0,
                )
                awaitBrake { player.ui.value.current?.videoId == healthyId && player.ui.value.load == Load.Idle }
                awaitBrake { engine.active != null }
                engine.cursorMs = 170_000
                awaitBrake { engine.nextTrack != null }
                awaitBrake { downloads.wasOpened(fatalId) }
                // Move away from the queue end so the dropped preload is not immediately retried.
                engine.cursorMs = 100_000
                val nullBefore = engine.nullNextSets
                gate.complete(Unit)
                awaitBrake { engine.nullNextSets > nullBefore && engine.nextTrack == null }
                delay(300)
                assertEquals(null, engine.nextTrack)
                assertEquals(0, player.ui.value.index)
                assertEquals(healthyId, player.ui.value.current?.videoId)
                assertTrue(player.ui.value.wantPlay)
                assertFalse(player.ui.value.load is Load.Error, "fatal nxt must not mark the current track as failed")
            } finally {
                gate.complete(Unit)
                player.shutdown()
                http.close()
            }
        }
    }
}
