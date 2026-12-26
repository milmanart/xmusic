package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Song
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
}
