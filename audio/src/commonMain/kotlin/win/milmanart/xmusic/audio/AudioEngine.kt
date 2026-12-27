package win.milmanart.xmusic.audio

import win.milmanart.xmusic.audio.dsp.EqFirDesigner
import win.milmanart.xmusic.audio.dsp.EqProfile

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
    /** Idempotently stops and releases native resources; later calls on this instance become safe no-ops. */
    fun close() {}

    // Default implementations keep platforms without device selection / EQ (iOS) compiling unchanged.

    /** Playback devices available to the engine; empty when the platform does not enumerate them. */
    fun listOutputDevices(): List<AudioOutputDevice> = emptyList()

    /** Selects a playback device by its stable id (null/"" = system default). Returns true when accepted. */
    fun setOutputDevice(deviceId: String?): Boolean = false

    /** Installs a FIR equalizer impulse response (null disables the EQ). Returns false when rejected. */
    fun setEqTaps(taps: FloatArray?): Boolean = false

    /** Designs and installs the FIR for [profile] (flat curves bypass the EQ entirely). */
    fun setEqProfile(profile: EqProfile, sampleRate: Int = 48_000): Boolean =
        setEqTaps(if (profile.isFlat) null else EqFirDesigner.design(profile.gainsDb, sampleRate, EqFirDesigner.DEFAULT_TAPS))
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

    // ---- phase M3: the vocal-removal offload (§7) ----

    /** Bytes already in RAM from [offset]: exactly [len] of them, or 0 when the range is not all there yet. */
    fun readBytes(offset: Long, dst: ByteArray, len: Int): Int

    /** The fragment (WebM Cluster / MP4 moof) that contains [sample], or null while the header is not ready. */
    fun clusterAt(sample: Long): ClusterInfo?

    /** Instrumental PCM (s16le stereo) on the track timeline, from [host] or the local separator. */
    fun instWrite(epoch: Int, firstSample: Long, pcm: ShortArray, frames: Int, host: Boolean = false): Boolean

    /** Drops one source's instrumental and advances its epoch. */
    fun instReset(host: Boolean = false): Int

    /** The first sample at or after [from] missing from this source's instrumental. */
    fun instReadyUntil(from: Long, host: Boolean = false): Long

    /** The mixer is using the PC buffer for this track. */
    fun hostInstSelected(): Boolean

    /** Copies up to [frames] decoded 48 kHz stereo int16 frames starting at [firstSample] into [dst]. */
    fun origRead(firstSample: Long, dst: ShortArray, frames: Int): Int = 0
}

/**
 * One fragment of the source as the engine's index knows it: [offset] is its first byte, [firstSample] the first
 * sample it decodes to and [endByte] the byte offset just past it (the next fragment or the end of the file).
 */
data class ClusterInfo(val offset: Long, val firstSample: Long, val endByte: Long)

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
    /** Written -> heard, ms (AAudio timestamps; Bluetooth included); -1 while unknown. */
    val outputLatencyMs: Int = -1,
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
    /** Output device failure; [code] is the engine error code (0 when reported by a device notification). */
    data class DeviceError(override val trackId: Long, val code: Int = 0) : EngineEvent
}

expect fun createAudioEngine(): AudioEngine
