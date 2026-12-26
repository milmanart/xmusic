package win.milmanart.xmusic.audio

import win.milmanart.xmusic.xlog
import java.util.concurrent.atomic.AtomicLong

private class XCoreEngine : AudioEngine {
    private val ptr = AtomicLong(XCoreNative.engineCreate(48000, 0).also { check(it != 0L) { "xcore engine" } })

    init {
        EngineTap.handle = ptr.get()
    }
    private val st = LongArray(10)
    private val ev = LongArray(3)

    override val version: String = XCoreNative.version()

    override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack {
        val h = ptr.get()
        check(h != 0L) { "xcore engine closed" }
        val t = XCoreNative.trackCreate(h, contentLength, indexEnd)
        check(t != 0L) { "xcore track" }
        return XCoreTrack(t)
    }

    override fun setTrack(track: AudioTrack?, startSample: Long) {
        val h = ptr.get()
        if (h == 0L) return
        val rc = XCoreNative.engineSetTrack(h, (track as XCoreTrack?)?.handle ?: 0L, startSample)
        if (rc != 0) xlog("xcore: setTrack error $rc")
    }

    override fun setNext(track: AudioTrack?) {
        val h = ptr.get()
        if (h == 0L) return
        val rc = XCoreNative.engineSetNext(h, (track as XCoreTrack?)?.handle ?: 0L)
        if (rc != 0) xlog("xcore: setNext error $rc")
    }

    override fun play(fadeMs: Int) {
        val h = ptr.get()
        if (h == 0L) return
        val rc = XCoreNative.enginePlay(h, fadeMs)
        if (rc != 0) xlog("xcore: play failed ($rc)")
    }

    override fun pause(fadeMs: Int) {
        val h = ptr.get()
        if (h == 0L) return
        val rc = XCoreNative.enginePause(h, fadeMs)
        if (rc != 0) xlog("xcore: pause error $rc")
    }

    override fun seek(sample: Long) {
        val h = ptr.get()
        if (h == 0L) return
        val rc = XCoreNative.engineSeek(h, sample)
        if (rc != 0) xlog("xcore: seek failed ($rc)")
    }

    override fun setVolume(volume: Float) {
        val h = ptr.get()
        if (h != 0L) XCoreNative.engineSetVolume(h, volume)
    }

    override fun setVocalOff(on: Boolean) {
        val h = ptr.get()
        if (h != 0L) XCoreNative.engineSetVocalOff(h, on)
    }

    @Synchronized
    override fun status(): EngineStatus {
        val h = ptr.get()
        if (h != 0L) XCoreNative.engineStatus(h, st) else st.fill(0L)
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
            outputLatencyMs = st[9].toInt(),
        )
    }

    @Synchronized
    override fun pollEvent(): EngineEvent? {
        val h = ptr.get()
        if (h == 0L || !XCoreNative.enginePollEvent(h, ev)) return null
        return when (ev[0].toInt()) {
            1 -> EngineEvent.TrackEnded(ev[2])
            2 -> EngineEvent.TrackChanged(ev[2])
            3 -> EngineEvent.Buffering(ev[2], ev[1] != 0L)
            else -> EngineEvent.DeviceError(ev[2])
        }
    }

    override fun stopDevice() {
        val h = ptr.get()
        if (h != 0L) XCoreNative.engineStop(h)
    }

    @Synchronized
    fun close() {
        val h = ptr.getAndSet(0L)
        if (h != 0L) {
            if (EngineTap.handle == h) EngineTap.handle = 0L
            XCoreNative.engineStop(h)
            XCoreNative.engineDestroy(h)
        }
    }
}

/**
 * Every call into the native track and [release] hold this object's monitor: the loader, the player and the offload
 * client (M3) call from different threads, and a call racing [release] would use freed native memory. The calls are
 * short (no I/O), so the monitor is never held for long.
 */
private class XCoreTrack(handle: Long) : AudioTrack {
    private val ptr = AtomicLong(handle)
    val handle: Long get() = ptr.get()
    override val id: Long = XCoreNative.trackId(handle)
    private val out = LongArray(11)
    private val range = LongArray(2)
    private val cluster = LongArray(3)

    @Synchronized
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

    @Synchronized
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

    @Synchronized
    override fun release() {
        val p = ptr.getAndSet(0L)
        if (p != 0L) XCoreNative.trackRelease(p)
    }

    @Synchronized
    override fun readBytes(offset: Long, dst: ByteArray, len: Int): Int {
        val p = ptr.get()
        if (p == 0L || len <= 0) return 0
        return XCoreNative.trackReadBytes(p, offset, dst, minOf(len, dst.size))
    }

    @Synchronized
    override fun clusterAt(sample: Long): ClusterInfo? {
        val p = ptr.get()
        if (p == 0L || !XCoreNative.trackClusterAt(p, sample, cluster)) return null
        return ClusterInfo(cluster[0], cluster[1], cluster[2])
    }

    @Synchronized
    override fun instWrite(epoch: Int, firstSample: Long, pcm: ShortArray, frames: Int, host: Boolean): Boolean {
        val p = ptr.get()
        if (p == 0L || frames <= 0) return false
        return XCoreNative.trackInstWrite(p, epoch, firstSample, pcm, frames, host) == 0
    }

    @Synchronized
    override fun instReset(host: Boolean): Int {
        val p = ptr.get()
        return if (p == 0L) 0 else XCoreNative.trackInstReset(p, host)
    }

    @Synchronized
    override fun instReadyUntil(from: Long, host: Boolean): Long {
        val p = ptr.get()
        return if (p == 0L) from else XCoreNative.trackInstReadyUntil(p, from, host)
    }

    @Synchronized
    override fun hostInstSelected(): Boolean {
        val p = ptr.get()
        return p != 0L && XCoreNative.trackHostInstSelected(p)
    }

    @Synchronized
    override fun origRead(firstSample: Long, dst: ShortArray, frames: Int): Int {
        val p = ptr.get()
        return if (p == 0L || frames <= 0) 0 else XCoreNative.trackOrigRead(p, firstSample, dst, frames)
    }
}

private val engine by lazy { XCoreEngine() }

actual fun createAudioEngine(): AudioEngine = engine

/**
 * Debug builds only (the Focus echo hunt): captures what the engine really sends to the speaker, with the original
 * at the same cursor and the mix state, 6 floats per frame (outL, outR, origL, origR, g, hostMix).
 */
object EngineTap {
    @Volatile internal var handle: Long = 0L

    fun start(frames: Long) {
        val h = handle
        if (h != 0L) XCoreNative.engineTapStart(h, frames)
    }

    /** The capture once full (null while it is still filling or never started). */
    fun read(frames: Int): FloatArray? {
        val h = handle
        if (h == 0L) return null
        val dst = FloatArray(frames * 6)
        val got = XCoreNative.engineTapRead(h, dst)
        return if (got > 0) dst.copyOf((got * 6).toInt()) else null
    }
}
