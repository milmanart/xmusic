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
import win.milmanart.xmusic.personalization.ChoiceOrigin
import win.milmanart.xmusic.personalization.ChoiceSource
import win.milmanart.xmusic.personalization.ChoiceTracker
import win.milmanart.xmusic.personalization.ContextSnapshot
import win.milmanart.xmusic.personalization.InMemoryPersonalizationStore
import win.milmanart.xmusic.personalization.QualificationStatus
import win.milmanart.xmusic.personalization.Season
import win.milmanart.xmusic.personalization.SelectionMeta
import win.milmanart.xmusic.platformLocked
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private suspend fun awaitOrigin(timeoutMs: Long = 5_000, cond: () -> Boolean) {
    val deadline = Platform.monoMs() + timeoutMs
    while (!cond()) {
        if (Platform.monoMs() > deadline) error("condition not reached in $timeoutMs ms")
        delay(20)
    }
}

class PlayerDesktopOriginTest {
    private class TestTrack(
        override val id: Long,
        private val length: Long,
        private val durationMs: Long,
        private val released: MutableList<Long>,
        private val lock: Any,
    ) : AudioTrack {
        override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Int = 0
        override fun nextFetch(maxLen: Int): LongRange? = null
        override fun setFetchLimitMs(ms: Long) = Unit
        override fun info(): TrackInfo = TrackInfo(
            headerReady = true, error = false, sampleRate = 48_000, channels = 2, preSkip = 0,
            clusters = 0, durationSamples = durationMs * 48L, contentLength = length,
            bytesResident = 0, pcmBytes = 0, decodedUntil = 0,
        )
        override fun release() {
            platformLocked(lock) { released.add(id) }
        }
        override fun readBytes(offset: Long, dst: ByteArray, len: Int): Int = 0
        override fun clusterAt(sample: Long): ClusterInfo? = null
        override fun instWrite(epoch: Int, firstSample: Long, pcm: ShortArray, frames: Int, host: Boolean): Boolean = false
        override fun instReset(host: Boolean): Int = 0
        override fun instReadyUntil(from: Long, host: Boolean): Long = 0
        override fun hostInstSelected(): Boolean = false
    }

    private class OriginEngine : AudioEngine {
        private val lock = Any()
        private var nextId = 1L
        private val events = ArrayList<EngineEvent>()
        val released = ArrayList<Long>()
        val created = ArrayList<TestTrack>()
        val setTrackCalls = ArrayList<Pair<AudioTrack?, Long>>()
        @Volatile var active: AudioTrack? = null
        @Volatile var nextTrack: AudioTrack? = null
        @Volatile var cursorMs = 0L
        @Volatile var playing = false

        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack {
            val id = platformLocked(lock) { nextId++ }
            val t = TestTrack(id, contentLength, 180_000L, released, lock)
            platformLocked(lock) { created.add(t) }
            return t
        }
        override fun setTrack(track: AudioTrack?, startSample: Long) {
            platformLocked(lock) { setTrackCalls.add(track to startSample) }
            active = track
        }
        override fun setNext(track: AudioTrack?) { nextTrack = track }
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

    private class OfflineDownloads : Downloads {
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

    private fun snapshot(now: Long) = ContextSnapshot(
        snapshotId = "snap-$now",
        capturedUtcMs = now,
        tzOffsetMin = 0,
        localDate = "2026-12-27",
        localHour = 10,
        localMinute = 0,
        dayOfWeek = 7,
        isWeekend = true,
        month = 12,
        season = Season.WINTER,
    )

    @Test
    fun desktopPlayerRecordsPcLocalForLocalPlayAndAutoplay() = runBlocking {
        val http = HttpClient()
        val engine = OriginEngine()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = OfflineDownloads()
        player.radioProvider = { emptyList() }
        val store = InMemoryPersonalizationStore()
        var now = 1_000_000L
        val tracker = ChoiceTracker(store, { snapshot(now) }, { now })
        player.attachChoiceTracker(tracker)
        try {
            val s1 = Song("aaaaaaaaaaa", "One", durationMs = 180_000)
            val s2 = Song("bbbbbbbbbbb", "Two", durationMs = 180_000)
            player.playSong(s1, SelectionMeta(source = ChoiceSource.SEARCH))
            awaitOrigin { store.recentChoices().any { it.trackId == s1.videoId } }
            val first = store.recentChoices().first { it.trackId == s1.videoId }
            assertEquals(ChoiceOrigin.PC_LOCAL, first.origin)
            assertEquals(QualificationStatus.PENDING, first.qualificationStatus)

            // Audible playback qualifies the PC_LOCAL choice with full weight.
            var cursor = 0L
            var wall = 0L
            var qualified = first
            repeat(70) {
                cursor += 500L
                wall += 500L
                val c = tracker.onTick(
                    trackId = s1.videoId,
                    playing = true,
                    buffering = false,
                    volume = 1f,
                    cursorMs = cursor,
                    durationMs = 180_000L,
                    nowMonoMs = wall,
                )
                if (c != null && c.trackId == s1.videoId) qualified = c
            }
            assertEquals(QualificationStatus.QUALIFIED, qualified.qualificationStatus)
            assertEquals(1.0, qualified.effectiveWeight)
            assertEquals(ChoiceOrigin.PC_LOCAL, qualified.origin)

            // Gapless autoplay of the enqueued song is recorded as PC_LOCAL autoplay too.
            player.enqueue(s2)
            awaitOrigin { player.ui.value.queue.size == 2 }
            engine.cursorMs = 170_000
            awaitOrigin { engine.nextTrack != null }
            engine.fireTrackChanged()
            awaitOrigin { store.recentChoices().any { it.trackId == s2.videoId } }
            val second = store.recentChoices().first { it.trackId == s2.videoId }
            assertEquals(ChoiceOrigin.PC_LOCAL, second.origin)
            assertEquals(ChoiceSource.AUTOPLAY, second.source)
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun nextNoOpOnSingleTrackRepeatOneDoesNotRecordSkip() = runBlocking {
        val http = HttpClient()
        val engine = OriginEngine()
        val player = Player(InnerTube(http), http, engine)
        player.downloads = OfflineDownloads()
        player.radioProvider = { emptyList() }
        val store = InMemoryPersonalizationStore()
        val now = 1_000_000L
        val tracker = ChoiceTracker(store, { snapshot(now) }, { now })
        player.attachChoiceTracker(tracker)
        try {
            player.setRepeat("one")
            awaitOrigin { player.ui.value.repeat == "one" }
            val song = Song("aaaaaaaaaaa", "Only", durationMs = 180_000)
            player.playQueue(listOf(song), 0, SelectionMeta(source = ChoiceSource.PLAYLIST))
            awaitOrigin { store.recentChoices().any { it.trackId == song.videoId } }
            val choice = store.recentChoices().first { it.trackId == song.videoId }
            assertEquals(QualificationStatus.PENDING, choice.qualificationStatus)

            player.next()
            delay(300)
            assertEquals(
                QualificationStatus.PENDING,
                store.getChoice(choice.choiceId)?.qualificationStatus,
                "no-op Next must not finalize the choice as a skip",
            )
            assertTrue(
                store.eventsForChoice(choice.choiceId).none { it.type == "skip" },
                "no-op Next must not emit a skip event",
            )
            assertEquals(0, player.ui.value.index)
            assertEquals(song.videoId, player.ui.value.current?.videoId)
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun phonePlayerKeepsPhoneLocalDefault() = runBlocking {
        val http = HttpClient()
        val engine = OriginEngine()
        val player = Player(InnerTube(http), http, engine)
        player.downloads = OfflineDownloads()
        player.radioProvider = { emptyList() }
        val store = InMemoryPersonalizationStore()
        val now = 1_000_000L
        val tracker = ChoiceTracker(store, { snapshot(now) }, { now })
        player.attachChoiceTracker(tracker)
        try {
            val s1 = Song("aaaaaaaaaaa", "One", durationMs = 180_000)
            player.playSong(s1, SelectionMeta(source = ChoiceSource.SEARCH))
            awaitOrigin { store.recentChoices().any { it.trackId == s1.videoId } }
            val choice = store.recentChoices().first { it.trackId == s1.videoId }
            assertEquals(ChoiceOrigin.PHONE_LOCAL, choice.origin)
        } finally {
            player.shutdown()
            http.close()
        }
    }
}
