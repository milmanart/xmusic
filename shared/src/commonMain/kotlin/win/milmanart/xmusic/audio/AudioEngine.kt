package win.milmanart.xmusic.audio

/** The native audio core (xcore). One engine per process. */
interface AudioEngine {
    fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack
    fun setTrack(track: AudioTrack?, startSample: Long)
    fun setNext(track: AudioTrack?)
    fun play(fadeMs: Int = 15)
    fun pause(fadeMs: Int = 120)
    fun seek(sample: Long)
    fun setVolume(volume: Float)
    fun setVocalOff(on: Boolean)
    fun status(): EngineStatus
    fun pollEvent(): EngineEvent?
    fun stopDevice()
    val version: String
}

/** One stream in RAM: the loader feeds it bytes, the engine decodes and plays it. */
interface AudioTrack {
    val id: Long
    fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Int
    /** Next byte range to download, [first, last] inclusive — or null if nothing is needed right now. */
    fun nextFetch(maxLen: Int): LongRange?
    fun setFetchLimitMs(ms: Long)
    fun info(): TrackInfo
    fun release()
}

enum class PlayState { STOPPED, PAUSED, PLAYING, ENDED }

data class EngineStatus(
    val state: PlayState,
    val buffering: Boolean,
    val cursor: Long,
    val framesPlayed: Long,
    val underruns: Long,
    val sampleRate: Int,
    val vocalMix: Int,
    val trackId: Long,
    val softPauses: Long,
)

data class TrackInfo(
    val headerReady: Boolean,
    val error: Boolean,
    val sampleRate: Int,
    val channels: Int,
    val preSkip: Int,
    val clusters: Int,
    val durationSamples: Long,
    val contentLength: Long,
    val bytesResident: Long,
    val pcmBytes: Long,
    val decodedUntil: Long,
)

sealed interface EngineEvent {
    val trackId: Long

    data class TrackEnded(override val trackId: Long) : EngineEvent
    data class TrackChanged(override val trackId: Long) : EngineEvent
    data class Buffering(override val trackId: Long, val on: Boolean) : EngineEvent
    data class DeviceError(override val trackId: Long) : EngineEvent
}

expect fun createAudioEngine(): AudioEngine
