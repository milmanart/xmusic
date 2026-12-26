package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.connect.RemoteState
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val QUEUE = listOf(
    Song("aaaaaaaaaaa", "One", durationMs = 200_000),
    Song("bbbbbbbbbbb", "Two", durationMs = 180_000),
    Song("ccccccccccc", "Three", durationMs = 240_000),
)

class ServerResumeTest {
    private val me = "phone"
    private val pc = "pc"

    @Test
    fun continuesFromTheFrozenPlaceWhenNobodyHoldsPlayback() {
        val st = RemoteState(activeDeviceId = null, trackId = "bbbbbbbbbbb", index = 1, positionMs = 93_456)
        val plan = assertNotNull(serverResumePlan(st, QUEUE, me, setOf(me)))
        assertEquals(1, plan.index)
        assertEquals(93_456, plan.positionMs, "the position is never moved back")
        assertEquals(QUEUE, plan.items)
    }

    @Test
    fun anotherOnlineDeviceHoldingPlaybackIsLeftAlone() {
        val playing = RemoteState(activeDeviceId = pc, trackId = "bbbbbbbbbbb", index = 1, isPlaying = true)
        assertNull(serverResumePlan(playing, QUEUE, me, setOf(me, pc)), "plays on the PC: «играет на X»")
        val paused = playing.copy(isPlaying = false)
        assertNull(serverResumePlan(paused, QUEUE, me, setOf(me, pc)), "paused on an online PC: the mirror shows it")
    }

    @Test
    fun anOfflineActiveDeviceOrThisPhoneIsResumed() {
        val st = RemoteState(activeDeviceId = pc, trackId = "ccccccccccc", index = 2, positionMs = 5_000, isPlaying = true)
        assertEquals(2, serverResumePlan(st, QUEUE, me, setOf(me))?.index, "the PC is offline")
        val mine = st.copy(activeDeviceId = me)
        assertEquals(2, serverResumePlan(mine, QUEUE, me, setOf(me, pc))?.index, "this phone was the active one")
    }

    @Test
    fun theTrackIsFoundByIdWhenTheIndexIsFromAnotherWindow() {
        val st = RemoteState(trackId = "ccccccccccc", index = 0, positionMs = 1_000)
        assertEquals(2, serverResumePlan(st, QUEUE, me, setOf(me))?.index)
        assertNull(serverResumePlan(st.copy(trackId = "zzzzzzzzzzz"), QUEUE, me, setOf(me)), "a track not in the queue")
    }

    @Test
    fun nothingToContinue() {
        assertNull(serverResumePlan(RemoteState(trackId = null), QUEUE, me, setOf(me)))
        assertNull(serverResumePlan(RemoteState(trackId = "aaaaaaaaaaa"), emptyList(), me, setOf(me)))
    }

    @Test
    fun aPositionPastTheEndStaysInsideTheTrack() {
        val st = RemoteState(trackId = "aaaaaaaaaaa", index = 0, positionMs = 500_000)
        assertEquals(199_999, serverResumePlan(st, QUEUE, me, setOf(me))?.positionMs)
    }

    /** A paused restore shows the track at its place, loads no stream, and seek only moves the place. */
    @Test
    fun aParkedTrackIsShownButNotLoaded() = runBlocking {
        val engine = FakeEngine()
        val player = Player(InnerTube(HttpClient()), HttpClient(), engine)
        player.restore(ResumePoint(QUEUE, 1, 93_000, playing = false))
        waitFor { player.ui.value.current?.videoId == "bbbbbbbbbbb" }
        val u = player.ui.value
        assertFalse(u.wantPlay)
        assertFalse(u.playing)
        assertEquals(Load.Idle, u.load)
        assertEquals(93_000, player.progress.value.positionMs)
        assertEquals(180_000, player.progress.value.durationMs)
        assertEquals(0, engine.created, "no stream is opened before «play»")

        player.seekTo(40_000)
        waitFor { player.progress.value.positionMs == 40_000L }
        assertEquals(0, engine.created)
        assertEquals(40_000, player.resumePoint()?.positionMs, "the auto-save keeps the parked place")
        delay(600)  // a few ticks: nothing moves the parked place
        assertEquals(40_000, player.progress.value.positionMs)
        assertEquals(1, player.ui.value.index)
        assertTrue(engine.played == 0)
    }

    private suspend fun waitFor(cond: () -> Boolean) {
        repeat(100) {
            if (cond()) return
            delay(20)
        }
        error("condition not reached")
    }

    private class FakeEngine : AudioEngine {
        var created = 0
        var played = 0
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack {
            created++
            error("no stream in this test")
        }
        override fun setTrack(track: AudioTrack?, startSample: Long) {}
        override fun setNext(track: AudioTrack?) {}
        override fun play(fadeMs: Int) { played++ }
        override fun pause(fadeMs: Int) {}
        override fun seek(sample: Long) {}
        override fun setVolume(volume: Float) {}
        override fun setVocalOff(on: Boolean) {}
        override fun status() = EngineStatus(PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0)
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() {}
        override val version = "fake"
    }
}
