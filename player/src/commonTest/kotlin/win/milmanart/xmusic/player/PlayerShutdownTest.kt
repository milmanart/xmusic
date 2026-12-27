package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.platformLocked
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlayerShutdownTest {
    private class RecordingEngine : AudioEngine {
        @Volatile var polls = 0
        @Volatile var appliedVolume = 1f
        @Volatile var closed = false
        val setTrackCalls = mutableListOf<Pair<AudioTrack?, Long>>()
        val setNextCalls = mutableListOf<AudioTrack?>()
        val plays = mutableListOf<Int>()

        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no stream in this test")
        override fun setTrack(track: AudioTrack?, startSample: Long) { setTrackCalls.add(track to startSample) }
        override fun setNext(track: AudioTrack?) { setNextCalls.add(track) }
        override fun play(fadeMs: Int) { plays.add(fadeMs) }
        override fun pause(fadeMs: Int) {}
        override fun seek(sample: Long) {}
        override fun setVolume(volume: Float) { appliedVolume = volume }
        override fun setVocalOff(on: Boolean) {}
        override fun status() = EngineStatus(PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0)
        override fun pollEvent(): EngineEvent? {
            polls++
            return null
        }
        override fun stopDevice() {}
        override fun close() { closed = true }
        override val version = "fake"
    }

    @Test
    fun shutdownStopsLoopsRejectsCommandsAndIsIdempotent() = runBlocking {
        val engine = RecordingEngine()
        val player = Player(InnerTube(HttpClient()), HttpClient(), engine)

        val start = Platform.monoMs()
        while (engine.polls == 0 && Platform.monoMs() - start < 3_000) delay(25)
        assertTrue(engine.polls > 0, "the ticker loop should run before shutdown")

        player.shutdown()
        assertFalse(engine.closed, "shutdown must not close the engine; the owner closes it afterwards")
        assertEquals(1, engine.setTrackCalls.size)
        assertEquals(null, engine.setTrackCalls[0].first)
        assertEquals(0L, engine.setTrackCalls[0].second)
        assertEquals(1, engine.setNextCalls.size)
        assertEquals(null, engine.setNextCalls[0])

        val pollsAfter = engine.polls
        val trackCallsAfter = engine.setTrackCalls.size
        player.shutdown()  // idempotent
        delay(400)
        assertEquals(pollsAfter, engine.polls, "ticker must stay stopped after shutdown")
        assertEquals(trackCallsAfter, engine.setTrackCalls.size, "second shutdown must not touch the engine")

        // New commands and loads are ignored after shutdown.
        player.setVolume(0.25f)
        player.play()
        player.restore(ResumePoint(listOf(Song("aaaaaaaaaaa", "One")), 0, 0, false))
        delay(150)
        assertEquals(1f, engine.appliedVolume)
        assertTrue(engine.plays.isEmpty())
        assertTrue(player.ui.value.queue.isEmpty())
    }

    private class BlockingStatusEngine : AudioEngine {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        @Volatile var trackCleared = false

        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no stream in this test")
        override fun setTrack(track: AudioTrack?, startSample: Long) { if (track == null) trackCleared = true }
        override fun setNext(track: AudioTrack?) {}
        override fun play(fadeMs: Int) {}
        override fun pause(fadeMs: Int) {}
        override fun seek(sample: Long) {}
        override fun setVolume(volume: Float) {}
        override fun setVocalOff(on: Boolean) {}
        override fun status(): EngineStatus {
            entered.complete(Unit)
            runBlocking { release.await() }
            return EngineStatus(PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0)
        }
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() {}
        override fun close() {}
        override val version = "blocking"
    }

    @Test
    fun cancelledCallerStillCompletesShutdownCleanup() = runBlocking {
        val engine = BlockingStatusEngine()
        val player = Player(InnerTube(HttpClient()), HttpClient(), engine)
        val enteredDeadline = Platform.monoMs() + 3_000
        while (!engine.entered.isCompleted && Platform.monoMs() < enteredDeadline) delay(20)
        assertTrue(engine.entered.isCompleted, "ticker should be inside status()")

        val job = launch(Dispatchers.Default) { player.shutdown() }
        delay(40)
        job.cancel()
        delay(40)
        assertFalse(engine.trackCleared, "cleanup must be waiting for the ticker")

        engine.release.complete(Unit)
        job.join()
        assertTrue(engine.trackCleared, "shutdown cleanup must finish even when the caller was cancelled")
        assertFalse(job.isActive)
        player.shutdown()  // idempotent after cancelled first call
        assertTrue(engine.trackCleared)
    }

    @Test
    fun warmTrackDoesNotStartWarmerAfterShutdown() = runBlocking {
        val http = HttpClient()
        val engine = RecordingEngine()
        val player = Player(InnerTube(http), http, engine)
        val lock = Any()
        val calls = ArrayList<String>()
        player.streamWarmer = { id, _, _ -> platformLocked(lock) { calls.add(id) } }
        try {
            player.warmTrack("vid1")
            val deadline = Platform.monoMs() + 2_000
            while (platformLocked(lock) { calls.isEmpty() } && Platform.monoMs() < deadline) delay(20)
            assertEquals(listOf("vid1"), platformLocked(lock) { calls.toList() })

            player.shutdown()
            player.warmTrack("vid2")
            delay(200)
            assertEquals(listOf("vid1"), platformLocked(lock) { calls.toList() }, "warmTrack after shutdown must be ignored")
        } finally {
            player.shutdown()
            http.close()
        }
    }
}
