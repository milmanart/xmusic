package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.innertube.InnerTube

class PlayerVolumeTest {
    private class FakeEngine : AudioEngine {
        var appliedVolume = -1f
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no stream")
        override fun setTrack(track: AudioTrack?, startSample: Long) {}
        override fun setNext(track: AudioTrack?) {}
        override fun play(fadeMs: Int) {}
        override fun pause(fadeMs: Int) {}
        override fun seek(sample: Long) {}
        override fun setVolume(volume: Float) { appliedVolume = volume }
        override fun setVocalOff(on: Boolean) {}
        override fun status() = EngineStatus(PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0)
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() {}
        override val version = "fake"
    }

    @Test
    fun localVolumeDrivesEngineUiAndPersistsOnCommit() {
        val engine = FakeEngine()
        val player = Player(InnerTube(HttpClient()), HttpClient(), engine)
        val persisted = mutableListOf<Float>()
        player.onVolumeChanged = { persisted.add(it) }

        player.restoreVolume(0.4f)
        assertEquals(0.4f, engine.appliedVolume)
        assertEquals(0.4f, player.ui.value.volume)
        assertTrue(persisted.isEmpty(), "restore must not publish/persist")

        // Live drag: engine and slider follow immediately, persistence/publish only on release.
        player.setVolume(0.72f, commit = false)
        assertEquals(0.72f, engine.appliedVolume)
        assertEquals(0.72f, player.ui.value.volume)
        assertTrue(persisted.isEmpty())
        player.setVolume(0.72f, commit = true)
        assertEquals(listOf(0.72f), persisted)
        assertEquals(0.72f, player.ui.value.volume)

        // Hardware key step clamps to 0..1 and commits.
        player.adjustVolume(0.5f)
        assertEquals(1f, engine.appliedVolume)
        assertEquals(1f, player.ui.value.volume)
        player.adjustVolume(-2f)
        assertEquals(0f, engine.appliedVolume)
        assertEquals(0f, player.ui.value.volume)
        assertEquals(listOf(0.72f, 1f, 0f), persisted)

        // Invalid values are ignored; NaN never poisons the engine.
        player.setVolume(Float.NaN)
        player.setVolume(2f)
        assertEquals(1f, engine.appliedVolume)
        player.setVolume(-1f)
        assertEquals(0f, engine.appliedVolume)
        assertFalse(player.ui.value.volume.isNaN())
    }

    @Test
    fun systemVolumeBridgeKeepsEngineUnityAndUsesItsSteps() {
        val engine = FakeEngine()
        val player = Player(InnerTube(HttpClient()), HttpClient(), engine)
        var stored = 0.4f
        var sets = 0
        val bridge = object : LocalVolumeBridge {
            override fun get(): Float = stored
            override fun set(volume: Float): Float {
                sets++
                stored = (kotlin.math.round(volume.coerceIn(0f, 1f) * 15f) / 15f).coerceIn(0f, 1f)
                return stored
            }
        }
        player.attachVolumeBridge(bridge)
        assertEquals(1f, engine.appliedVolume, "engine stays at unity when the system stream owns volume")
        assertEquals(0.4f, player.ui.value.volume)

        player.setVolume(0.7f, commit = false)
        assertEquals(1f, engine.appliedVolume)
        assertEquals(stored, player.ui.value.volume)
        assertEquals(1, sets)

        // Hardware/system volume changes reported by the bridge listener update the shared value.
        player.setVolume(1f, commit = true)
        assertEquals(1f, player.ui.value.volume)
        stored = 0.2f
        // bridge.get() is only read by the system observer path through onLocalVolumeChanged.
        player.onLocalVolumeChanged(0.2f)
        assertEquals(1f, player.ui.value.volume, "immediate echo within the anti-echo window is ignored")
    }
}
