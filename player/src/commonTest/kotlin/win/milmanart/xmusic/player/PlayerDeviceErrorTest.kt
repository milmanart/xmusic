package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.platformLocked
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.innertube.InnerTube
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlayerDeviceErrorTest {
    private class ErrorEngine : AudioEngine {
        @Volatile var pendingErrors = 0
        @Volatile var playing = false

        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no stream")
        override fun setTrack(track: AudioTrack?, startSample: Long) {}
        override fun setNext(track: AudioTrack?) {}
        override fun play(fadeMs: Int) {}
        override fun pause(fadeMs: Int) {}
        override fun seek(sample: Long) {}
        override fun setVolume(volume: Float) {}
        override fun setVocalOff(on: Boolean) {}
        override fun status(): EngineStatus = EngineStatus(
            state = if (playing) PlayState.PLAYING else PlayState.PAUSED,
            buffering = false,
            cursor = 0,
            framesPlayed = 0,
            underruns = 0,
            sampleRate = 48_000,
            vocalMix = 0,
            trackId = if (playing) 7L else 0L,
            softPauses = 0,
        )
        override fun pollEvent(): EngineEvent? {
            if (pendingErrors > 0) {
                pendingErrors--
                return EngineEvent.DeviceError(7L, -3)
            }
            return null
        }
        override fun stopDevice() {}
        override fun close() {}
        override val version = "fake"
    }

    @Test
    fun deviceErrorReachesUiAndCallbackAndClearsWhenPlaybackRecovers() = runBlocking {
        val engine = ErrorEngine()
        val player = Player(InnerTube(HttpClient()), HttpClient(), engine)
        val seen = mutableListOf<Int?>()
        val lock = Any()
        player.onAudioDeviceError = { code -> platformLocked(lock) { seen.add(code) } }
        try {
            engine.pendingErrors = 1
            val deadline = Platform.monoMs() + 3_000
            while (player.ui.value.audioDeviceError == null && Platform.monoMs() < deadline) delay(25)
            assertEquals(-3, player.ui.value.audioDeviceError)

            // Retry must go through the serial player dispatcher and must not clear the error before recovery.
            player.retryAudioDevice()
            delay(120)
            assertEquals(-3, player.ui.value.audioDeviceError, "retry must not clear the error prematurely")

            engine.playing = true
            val deadline2 = Platform.monoMs() + 3_000
            while (player.ui.value.audioDeviceError != null && Platform.monoMs() < deadline2) delay(25)
            assertEquals(null, player.ui.value.audioDeviceError)
            val snapshot = platformLocked(lock) { seen.toList() }
            assertTrue(snapshot.contains(-3), "callback must receive the error code: $snapshot")
            assertEquals(null, snapshot.last(), "callback must report recovery: $snapshot")
        } finally {
            player.shutdown()
        }
    }
}
