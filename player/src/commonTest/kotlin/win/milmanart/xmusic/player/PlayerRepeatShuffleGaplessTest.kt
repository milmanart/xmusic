package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private suspend fun awaitGapless(timeoutMs: Long = 6_000, cond: () -> Boolean) {
    val deadline = Platform.monoMs() + timeoutMs
    while (!cond()) {
        if (Platform.monoMs() > deadline) error("condition not reached in $timeoutMs ms")
        delay(20)
    }
}

class PlayerRepeatShuffleGaplessTest {
    private class GaplessTrack(
        override val id: Long,
        private val durationMs: Long,
        private val onRelease: (Long) -> Unit,
    ) : AudioTrack {
        override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Int = 0
        override fun nextFetch(maxLen: Int): LongRange? = null
        override fun setFetchLimitMs(ms: Long) = Unit
        override fun info(): TrackInfo = TrackInfo(
            headerReady = true, error = false, sampleRate = 48_000, channels = 2, preSkip = 0,
            clusters = 0, durationSamples = durationMs * 48L, contentLength = 16L,
            bytesResident = 0, pcmBytes = 0, decodedUntil = 0,
        )
        override fun release() = onRelease(id)
        override fun readBytes(offset: Long, dst: ByteArray, len: Int): Int = 0
        override fun clusterAt(sample: Long): ClusterInfo? = null
        override fun instWrite(epoch: Int, firstSample: Long, pcm: ShortArray, frames: Int, host: Boolean): Boolean = false
        override fun instReset(host: Boolean): Int = 0
        override fun instReadyUntil(from: Long, host: Boolean): Long = 0
        override fun hostInstSelected(): Boolean = false
    }

    private class GaplessEngine : AudioEngine {
        private val lock = Any()
        private var nextId = 1L
        private val events = ArrayList<EngineEvent>()
        private val created = ArrayList<GaplessTrack>()
        private val released = ArrayList<Long>()
        private val setTrackCalls = ArrayList<Pair<AudioTrack?, Long>>()
        @Volatile var active: AudioTrack? = null
        @Volatile var nextTrack: AudioTrack? = null
        @Volatile var cursorMs = 0L
        @Volatile var playing = false
        @Volatile var nullNextSets = 0

        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack {
            val id = platformLocked(lock) { nextId++ }
            val t = GaplessTrack(id, 180_000L) { releasedId -> platformLocked(lock) { released.add(releasedId) } }
            platformLocked(lock) { created.add(t) }
            return t
        }
        override fun setTrack(track: AudioTrack?, startSample: Long) {
            platformLocked(lock) { setTrackCalls.add(track to startSample) }
            active = track
        }
        override fun setNext(track: AudioTrack?) {
            if (track == null) platformLocked(lock) { nullNextSets++ }
            nextTrack = track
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
        fun createdIds(): List<Long> = platformLocked(lock) { created.map { it.id } }
        fun wasReleased(id: Long): Boolean = platformLocked(lock) { id in released }
        fun fireTrackChanged() {
            val t = nextTrack ?: error("no preloaded next track")
            active = t
            nextTrack = null
            cursorMs = 0
            platformLocked(lock) { events.add(EngineEvent.TrackChanged(t.id)) }
        }
        override fun stopDevice() = Unit
        override fun close() = Unit
        override val version = "fake"
    }

    private class GaplessDownloads : Downloads {
        private val lock = Any()
        private val opened = ArrayList<String>()
        override val state = MutableStateFlow(DownloadState())
        override fun refreshStorage() = Unit
        override fun smart(enabled: Boolean) = Unit
        override fun setMaxBytes(bytes: Long) = Unit
        override fun save(songs: List<Song>, group: String, title: String) = Unit
        override fun remove(id: String) = Unit
        override fun heard(song: Song) = Unit
        override fun open(id: String): OfflineFile {
            platformLocked(lock) { opened.add(id) }
            return object : OfflineFile {
                override val length: Long = 16L
                override fun read(offset: Long, buffer: ByteArray, count: Int) = Unit
                override fun close() = Unit
            }
        }
        fun openedIds(): List<String> = platformLocked(lock) { opened.toList() }
    }

    @Test
    fun repeatOneGaplessKeepsSameIndex() = runBlocking {
        val http = HttpClient()
        val engine = GaplessEngine()
        val downloads = GaplessDownloads()
        val player = Player(InnerTube(http), http, engine)
        player.downloads = downloads
        try {
            player.setRepeat("one")
            awaitGapless { player.ui.value.repeat == "one" }
            val a = Song("aaaaaaaaaaa", "A", durationMs = 180_000)
            val b = Song("bbbbbbbbbbb", "B", durationMs = 180_000)
            engine.cursorMs = 170_000
            player.playQueue(listOf(a, b), 0)
            awaitGapless { engine.nextTrack != null }
            val opened = downloads.openedIds()
            assertEquals(2, opened.count { it == a.videoId }, "repeat-one must preload the same track again: $opened")
            assertEquals(0, opened.count { it == b.videoId }, "repeat-one must not preload the next queue item: $opened")
            val firstTrack = engine.createdIds().first()
            engine.fireTrackChanged()
            awaitGapless { engine.wasReleased(firstTrack) }
            assertEquals(0, player.ui.value.index)
            assertEquals(a.videoId, player.ui.value.current?.videoId)
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun repeatAllWrapsToZeroOnLastTrack() = runBlocking {
        val http = HttpClient()
        val engine = GaplessEngine()
        val downloads = GaplessDownloads()
        val player = Player(InnerTube(http), http, engine)
        player.downloads = downloads
        try {
            player.setRepeat("all")
            awaitGapless { player.ui.value.repeat == "all" }
            val a = Song("aaaaaaaaaaa", "A", durationMs = 180_000)
            val b = Song("bbbbbbbbbbb", "B", durationMs = 180_000)
            engine.cursorMs = 170_000
            player.playQueue(listOf(a, b), 1)
            awaitGapless { engine.nextTrack != null }
            val opened = downloads.openedIds()
            assertEquals(1, opened.count { it == a.videoId }, "repeat-all on the last track must preload index 0: $opened")
            val firstTrack = engine.createdIds().first()
            engine.fireTrackChanged()
            awaitGapless { engine.wasReleased(firstTrack) }
            assertEquals(0, player.ui.value.index)
            assertEquals(a.videoId, player.ui.value.current?.videoId)
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun changingRepeatOrShuffleDropsPreloadedNext() = runBlocking {
        val http = HttpClient()
        val engine = GaplessEngine()
        val downloads = GaplessDownloads()
        val player = Player(InnerTube(http), http, engine)
        player.downloads = downloads
        try {
            val a = Song("aaaaaaaaaaa", "A", durationMs = 180_000)
            val b = Song("bbbbbbbbbbb", "B", durationMs = 180_000)
            engine.cursorMs = 170_000
            player.playQueue(listOf(a, b), 0)
            awaitGapless { engine.nextTrack != null }

            // Move away from the end so the dropped preload is not immediately re-created by the next tick.
            engine.cursorMs = 100_000
            val nullBefore = engine.nullNextSets
            player.setRepeat("all")
            awaitGapless { player.ui.value.repeat == "all" && engine.nullNextSets > nullBefore }
            assertNull(engine.nextTrack, "setRepeat must drop the preloaded next track")

            engine.cursorMs = 170_000
            awaitGapless { engine.nextTrack != null }
            engine.cursorMs = 100_000
            val nullBefore2 = engine.nullNextSets
            player.setShuffle(true)
            awaitGapless { player.ui.value.shuffle && engine.nullNextSets > nullBefore2 }
            assertNull(engine.nextTrack, "setShuffle must drop the preloaded next track")
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun radioTrimShiftsPreloadedIndexForGaplessTrackChanged() = runBlocking {
        val http = HttpClient()
        val engine = GaplessEngine()
        val downloads = GaplessDownloads()
        val player = Player(InnerTube(http), http, engine)
        player.downloads = downloads
        player.radioProvider = { emptyList() }
        try {
            val songs = (0 until 130).map { i ->
                Song("s" + i.toString().padStart(10, '0'), "Song $i", durationMs = 180_000)
            }
            engine.cursorMs = 170_000
            player.playQueue(songs, 120)
            awaitGapless { engine.nextTrack != null }
            val opened = downloads.openedIds()
            assertEquals(songs[120].videoId, opened[0])
            assertEquals(songs[121].videoId, opened[1], "preload must target the next queue item")

            val appended = Song("zzzzzzzzzzz", "Appended", durationMs = 180_000)
            player.applyRadioResult(songs.last().videoId, player.radioGenerationNow(), listOf(appended))
            assertEquals(111, player.ui.value.queue.size, "trimPlayed keeps 100 played tracks plus current and tail")
            assertEquals(100, player.ui.value.index)
            assertEquals(songs[120].videoId, player.ui.value.current?.videoId)

            val firstTrack = engine.createdIds().first()
            engine.fireTrackChanged()
            awaitGapless { engine.wasReleased(firstTrack) }
            awaitGapless { player.ui.value.index == 101 }
            assertEquals(
                songs[121].videoId,
                player.ui.value.current?.videoId,
                "gapless landing must follow the shifted preloaded index",
            )
            engine.cursorMs = 4_000
            awaitGapless { player.progress.value.positionMs == 4_000L }
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun playNextDuringShuffleShiftsPreloadedIndex() = runBlocking {
        val http = HttpClient()
        val engine = GaplessEngine()
        val downloads = GaplessDownloads()
        val player = Player(InnerTube(http), http, engine)
        player.downloads = downloads
        player.radioProvider = { emptyList() }
        try {
            player.setShuffle(true)
            awaitGapless { player.ui.value.shuffle }
            engine.cursorMs = 100_000
            val a = Song("aaaaaaaaaaa", "A", durationMs = 180_000)
            val b = Song("bbbbbbbbbbb", "B", durationMs = 180_000)
            val c = Song("ccccccccccc", "C", durationMs = 180_000)
            val d = Song("ddddddddddd", "D", durationMs = 180_000)
            val e = Song("eeeeeeeeeee", "E", durationMs = 180_000)
            val f = Song("fffffffffff", "F", durationMs = 180_000)
            player.playQueue(listOf(a, b, c, d), 0)
            awaitGapless { player.ui.value.current?.videoId == a.videoId && player.ui.value.load == Load.Idle }

            player.playNext(e)
            awaitGapless {
                player.ui.value.queue.map { it.videoId } == listOf(a.videoId, e.videoId, b.videoId, c.videoId, d.videoId)
            }
            // Deterministic shuffle pick: nextIndexFor(size=5, index=0, shuffle=true, randomInt={2}) = 3 -> C.
            player.shufflePick = { 2 }
            engine.cursorMs = 170_000
            awaitGapless { engine.nextTrack != null }
            assertEquals(1, downloads.openedIds().count { it == c.videoId }, "shuffle preload must open the planned pick C")

            player.playNext(f)
            awaitGapless {
                player.ui.value.queue.map { it.videoId } ==
                    listOf(a.videoId, e.videoId, f.videoId, b.videoId, c.videoId, d.videoId)
            }
            val firstTrack = engine.createdIds().first()
            engine.fireTrackChanged()
            awaitGapless { engine.wasReleased(firstTrack) }
            awaitGapless { player.ui.value.index == 4 }
            assertEquals(
                c.videoId,
                player.ui.value.current?.videoId,
                "play-next before the preloaded shuffle pick must shift its index",
            )
            engine.cursorMs = 3_000
            awaitGapless { player.progress.value.positionMs == 3_000L }
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun playNextOnRepeatAllReanchorsPreloadedWrap() = runBlocking {
        val http = HttpClient()
        val engine = GaplessEngine()
        val downloads = GaplessDownloads()
        val player = Player(InnerTube(http), http, engine)
        player.downloads = downloads
        player.radioProvider = { emptyList() }
        try {
            player.setRepeat("all")
            awaitGapless { player.ui.value.repeat == "all" }
            engine.cursorMs = 170_000
            val a = Song("aaaaaaaaaaa", "A", durationMs = 180_000)
            val b = Song("bbbbbbbbbbb", "B", durationMs = 180_000)
            val e = Song("eeeeeeeeeee", "E", durationMs = 180_000)
            player.playQueue(listOf(a, b), 1)
            awaitGapless { engine.nextTrack != null }
            assertEquals(1, downloads.openedIds().count { it == a.videoId }, "repeat-all wrap preloads index 0")
            val preloaded = engine.createdIds()[1]

            player.playNext(e)
            awaitGapless {
                player.ui.value.queue.map { it.videoId } == listOf(a.videoId, b.videoId, e.videoId)
            }
            awaitGapless { engine.wasReleased(preloaded) }
            awaitGapless { engine.nextTrack != null }
            val firstTrack = engine.createdIds().first()
            engine.fireTrackChanged()
            awaitGapless { engine.wasReleased(firstTrack) }
            awaitGapless { player.ui.value.index == 2 }
            assertEquals(e.videoId, player.ui.value.current?.videoId)
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun nextUsesPlannedShuffleNextWithoutReopening() = runBlocking {
        val http = HttpClient()
        val engine = GaplessEngine()
        val downloads = GaplessDownloads()
        val player = Player(InnerTube(http), http, engine)
        player.downloads = downloads
        player.radioProvider = { emptyList() }
        try {
            player.setShuffle(true)
            awaitGapless { player.ui.value.shuffle }
            player.shufflePick = { 2 }
            engine.cursorMs = 170_000
            val a = Song("aaaaaaaaaaa", "A", durationMs = 180_000)
            val b = Song("bbbbbbbbbbb", "B", durationMs = 180_000)
            val c = Song("ccccccccccc", "C", durationMs = 180_000)
            val d = Song("ddddddddddd", "D", durationMs = 180_000)
            player.playQueue(listOf(a, b, c, d), 0)
            awaitGapless { engine.nextTrack != null }
            // nextIndexFor(size=4, index=0, shuffle=true, randomInt={2}) = 3 -> D.
            assertEquals(1, downloads.openedIds().count { it == d.videoId })
            val created = engine.createdIds().size
            val preloadedId = engine.createdIds()[1]

            player.next()
            awaitGapless { player.ui.value.index == 3 && player.ui.value.current?.videoId == d.videoId }
            awaitGapless { engine.active?.id == preloadedId }
            assertEquals(created, engine.createdIds().size, "Next in shuffle must reuse the preloaded planned track")
            assertEquals(1, downloads.openedIds().count { it == d.videoId })
            assertTrue(player.ui.value.playing)
        } finally {
            player.shutdown()
            http.close()
        }
    }
}
