package win.milmanart.xmusic.audio

import java.util.concurrent.atomic.AtomicLong

private class XCoreEngine : AudioEngine {
    private val h: Long = XCoreNative.engineCreate(48000, 0).also { check(it != 0L) { "xcore engine" } }
    private val st = LongArray(9)
    private val ev = LongArray(3)

    override val version: String = XCoreNative.version()

    override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack {
        val t = XCoreNative.trackCreate(h, contentLength, indexEnd)
        check(t != 0L) { "xcore track" }
        return XCoreTrack(t)
    }

    override fun setTrack(track: AudioTrack?, startSample: Long) {
        XCoreNative.engineSetTrack(h, (track as XCoreTrack?)?.handle ?: 0L, startSample)
    }

    override fun setNext(track: AudioTrack?) {
        XCoreNative.engineSetNext(h, (track as XCoreTrack?)?.handle ?: 0L)
    }

    override fun play(fadeMs: Int) {
        XCoreNative.enginePlay(h, fadeMs)
    }

    override fun pause(fadeMs: Int) {
        XCoreNative.enginePause(h, fadeMs)
    }

    override fun seek(sample: Long) {
        XCoreNative.engineSeek(h, sample)
    }

    override fun setVolume(volume: Float) = XCoreNative.engineSetVolume(h, volume)
    override fun setVocalOff(on: Boolean) = XCoreNative.engineSetVocalOff(h, on)

    @Synchronized
    override fun status(): EngineStatus {
        XCoreNative.engineStatus(h, st)
        return EngineStatus(
            state = PlayState.entries[st[0].toInt().coerceIn(0, 3)],
            buffering = st[1] != 0L,
            cursor = st[2],
            framesPlayed = st[3],
            underruns = st[4],
            sampleRate = st[5].toInt(),
            vocalMix = st[6].toInt(),
            trackId = st[7],
            softPauses = st[8],
        )
    }

    @Synchronized
    override fun pollEvent(): EngineEvent? {
        if (!XCoreNative.enginePollEvent(h, ev)) return null
        return when (ev[0].toInt()) {
            1 -> EngineEvent.TrackEnded(ev[2])
            2 -> EngineEvent.TrackChanged(ev[2])
            3 -> EngineEvent.Buffering(ev[2], ev[1] != 0L)
            else -> EngineEvent.DeviceError(ev[2])
        }
    }

    override fun stopDevice() {
        XCoreNative.engineStop(h)
    }
}

private class XCoreTrack(handle: Long) : AudioTrack {
    private val ptr = AtomicLong(handle)
    val handle: Long get() = ptr.get()
    override val id: Long = XCoreNative.trackId(handle)
    private val out = LongArray(11)
    private val range = LongArray(2)

    override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Int {
        val p = ptr.get()
        return if (p == 0L) -1 else XCoreNative.trackFeed(p, offset, data, off, len)
    }

    @Synchronized
    override fun nextFetch(maxLen: Int): LongRange? {
        val p = ptr.get()
        if (p == 0L || !XCoreNative.trackNextFetch(p, maxLen, range)) return null
        return range[0] until range[1]
    }

    override fun setFetchLimitMs(ms: Long) {
        val p = ptr.get()
        if (p != 0L) XCoreNative.trackSetFetchLimitMs(p, ms)
    }

    @Synchronized
    override fun info(): TrackInfo {
        val p = ptr.get()
        if (p != 0L) XCoreNative.trackInfo(p, out)
        return TrackInfo(out[0] != 0L, out[1] != 0L, out[2].toInt(), out[3].toInt(), out[4].toInt(), out[5].toInt(),
            out[6], out[7], out[8], out[9], out[10])
    }

    override fun release() {
        val p = ptr.getAndSet(0L)
        if (p != 0L) XCoreNative.trackRelease(p)
    }
}

private val engine by lazy { XCoreEngine() }

actual fun createAudioEngine(): AudioEngine = engine
