package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioOutputDevice
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState

/**
 * Honest stand-in for [AudioEngine] when the native xcore library cannot be loaded (missing `xcore.dll` /
 * `libxcore.dylib` / wrong ABI / failed engine creation).
 *
 * It never fakes playback: [status] always reports [PlayState.STOPPED] with a zero cursor, [pollEvent] is
 * always null, every command is a safe no-op and [createTrack] throws so the player surfaces a real error
 * instead of pretending to play. The owning [DesktopGraph] registers `AUDIO_ENGINE` as
 * `Unavailable(RUNTIME_MISSING, ...)` in the `CapabilityRegistry`.
 *
 * @param reason short human-readable failure summary (root exception class + message, no secrets/URLs).
 * @param cause original load/creation failure, kept for diagnostics.
 */
class UnavailableAudioEngine(
    val reason: String,
    val cause: Throwable? = null,
) : AudioEngine {
    @Volatile
    var closed: Boolean = false
        private set

    override val version: String = VERSION

    override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack =
        throw IllegalStateException("xcore audio engine is unavailable: $reason", cause)

    override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
    override fun setNext(track: AudioTrack?) = Unit
    override fun play(fadeMs: Int) = Unit
    override fun pause(fadeMs: Int) = Unit
    override fun seek(sample: Long) = Unit
    override fun setVolume(volume: Float) = Unit
    override fun setVocalOff(on: Boolean) = Unit
    override fun stopDevice() = Unit

    override fun status(): EngineStatus = EngineStatus(
        state = PlayState.STOPPED,
        buffering = false,
        cursor = 0L,
        framesPlayed = 0L,
        underruns = 0L,
        sampleRate = SAMPLE_RATE,
        vocalMix = 0,
        trackId = 0L,
        softPauses = 0L,
        outputLatencyMs = -1,
    )

    override fun pollEvent(): EngineEvent? = null

    override fun listOutputDevices(): List<AudioOutputDevice> = emptyList()
    override fun setOutputDevice(deviceId: String?): Boolean = false
    override fun setEqTaps(taps: FloatArray?): Boolean = false

    override fun close() {
        closed = true
    }

    companion object {
        const val VERSION = "unavailable"
        const val SAMPLE_RATE = 48_000
    }
}
