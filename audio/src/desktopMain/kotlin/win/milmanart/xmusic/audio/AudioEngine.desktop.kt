package win.milmanart.xmusic.audio

import win.milmanart.xmusic.xlog
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** Internal state check used by the desktop-only decoder/probe adapter (not part of the common API). */
internal interface XCoreEngineHandle {
    fun isOpen(): Boolean

    /** Creates a local cached-file track through this engine's native handle under its lock (null on failure). */
    fun createCachedTrack(path: String, expectedBytes: Long, kind: Int): AudioTrack?
}

/**
 * Desktop xcore engine. Every native engine call holds [lock], and [close] swaps the handle to 0 under that same
 * lock and destroys the native engine before releasing it, so no native call can reach a destroyed pointer.
 */
private class XCoreEngine : AudioEngine, XCoreEngineHandle {
    private val lock = Any()
    private var ptr: Long = XCoreNative.engineCreate(48000, 0).also { check(it != 0L) { "xcore engine" } }
    private val st = LongArray(10)
    private val ev = LongArray(3)

    init {
        EngineTap.attach(ptr)
        activeEngines.add(this)
    }

    override val version: String = XCoreNative.version()

    override fun isOpen(): Boolean = synchronized(lock) { ptr != 0L }

    override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = synchronized(lock) {
        val h = ptr
        check(h != 0L) { "xcore engine closed" }
        val t = XCoreNative.trackCreate(h, contentLength, indexEnd)
        check(t != 0L) { "xcore track" }
        XCoreTrack(t)
    }

    override fun createCachedTrack(path: String, expectedBytes: Long, kind: Int): AudioTrack? = synchronized(lock) {
        val h = ptr
        if (h == 0L) return null
        val t = LocalTrackCreateSeam.create(h, path, expectedBytes, kind)
        if (t == 0L) null else XCoreTrack(t)
    }

    override fun setTrack(track: AudioTrack?, startSample: Long) {
        synchronized(lock) {
            val h = ptr
            if (h == 0L) return
            val t = track as XCoreTrack?
            val rc = if (t == null) {
                XCoreNative.engineSetTrack(h, 0L, startSample)
            } else {
                // Hold the track monitor while the native call uses its handle so release() cannot free it mid-call.
                // Lock order is always engine -> track; track methods never take the engine lock.
                t.withHandle(0L) { th -> XCoreNative.engineSetTrack(h, th, startSample) }
            }
            if (rc != 0) xlog("xcore: setTrack error $rc")
        }
    }

    override fun setNext(track: AudioTrack?) {
        synchronized(lock) {
            val h = ptr
            if (h == 0L) return
            val t = track as XCoreTrack?
            val rc = if (t == null) {
                XCoreNative.engineSetNext(h, 0L)
            } else {
                t.withHandle(0L) { th -> XCoreNative.engineSetNext(h, th) }
            }
            if (rc != 0) xlog("xcore: setNext error $rc")
        }
    }

    override fun play(fadeMs: Int) {
        synchronized(lock) {
            val h = ptr
            if (h == 0L) return
            val rc = XCoreNative.enginePlay(h, fadeMs)
            if (rc != 0) xlog("xcore: play failed ($rc)")
        }
    }

    override fun pause(fadeMs: Int) {
        synchronized(lock) {
            val h = ptr
            if (h == 0L) return
            val rc = XCoreNative.enginePause(h, fadeMs)
            if (rc != 0) xlog("xcore: pause error $rc")
        }
    }

    override fun seek(sample: Long) {
        synchronized(lock) {
            val h = ptr
            if (h == 0L) return
            val rc = XCoreNative.engineSeek(h, sample)
            if (rc != 0) xlog("xcore: seek failed ($rc)")
        }
    }

    override fun setVolume(volume: Float) {
        synchronized(lock) {
            val h = ptr
            if (h != 0L) XCoreNative.engineSetVolume(h, volume)
        }
    }

    override fun setVocalOff(on: Boolean) {
        synchronized(lock) {
            val h = ptr
            if (h != 0L) XCoreNative.engineSetVocalOff(h, on)
        }
    }

    override fun status(): EngineStatus = synchronized(lock) {
        val h = ptr
        if (h != 0L) XCoreNative.engineStatus(h, st) else st.fill(0L)
        EngineStatus(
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

    override fun pollEvent(): EngineEvent? {
        synchronized(lock) {
            val h = ptr
            if (h == 0L || !XCoreNative.enginePollEvent(h, ev)) return null
            return when (ev[0].toInt()) {
                1 -> EngineEvent.TrackEnded(ev[2])
                2 -> EngineEvent.TrackChanged(ev[2])
                3 -> EngineEvent.Buffering(ev[2], ev[1] != 0L)
                else -> EngineEvent.DeviceError(ev[2], ev[1].toInt())
            }
        }
    }

    override fun stopDevice() {
        synchronized(lock) {
            val h = ptr
            if (h != 0L) XCoreNative.engineStop(h)
        }
    }

    override fun listOutputDevices(): List<AudioOutputDevice> = synchronized(lock) {
        val h = ptr
        val flat = if (h != 0L) XCoreNative.engineListOutputDevices(h) else null
        if (flat == null) {
            emptyList()
        } else {
            val out = ArrayList<AudioOutputDevice>(flat.size / 3)
            var i = 0
            while (i + 2 < flat.size) {
                val id = flat[i]
                val name = flat[i + 1]
                val isDefault = flat[i + 2] == "1"
                if (id.isNotEmpty()) out.add(AudioOutputDevice(id, name.ifEmpty { id }, isDefault))
                i += 3
            }
            out
        }
    }

    override fun setOutputDevice(deviceId: String?): Boolean = synchronized(lock) {
        val h = ptr
        if (h == 0L) {
            false
        } else {
            XCoreNative.engineSetOutputDevice(h, deviceId?.takeIf { it.isNotEmpty() }) == 0
        }
    }

    override fun setEqTaps(taps: FloatArray?): Boolean = synchronized(lock) {
        val h = ptr
        if (h == 0L) false else XCoreNative.engineSetEqIr(h, taps) == 0
    }

    /** Idempotently stops and destroys the native engine; later calls on this instance become no-ops. */
    override fun close() {
        synchronized(lock) {
            val old = ptr
            if (old == 0L) return
            ptr = 0L
            // Detach while still holding the engine lock so EngineTap cannot start a call after destruction.
            EngineTap.detach(old)
            try {
                XCoreNative.engineStop(old)
            } catch (t: Throwable) {
                xlog("xcore: engineStop failed (${t::class.simpleName})")
            }
            try {
                XCoreNative.engineDestroy(old)
            } catch (t: Throwable) {
                xlog("xcore: engineDestroy failed (${t::class.simpleName})")
            }
        }
        activeEngines.remove(this)
    }
}

/**
 * Every call into the native track and [release] hold this object's monitor: the loader, the player and the offload
 * client (M3) call from different threads, and a call racing [release] would use freed native memory. The calls are
 * short (no I/O), so the monitor is never held for long.
 */
private class XCoreTrack(handle: Long) : AudioTrack {
    private val lock = Any()
    private var ptr: Long = handle
    override val id: Long = XCoreNative.trackId(handle)
    private val out = LongArray(11)
    private val range = LongArray(2)
    private val cluster = LongArray(3)

    /** Runs [block] with the live handle while holding the track monitor, or returns [fallback] once released. */
    fun <T> withHandle(fallback: T, block: (Long) -> T): T = synchronized(lock) {
        val p = ptr
        if (p == 0L) fallback else block(p)
    }

    override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Int = synchronized(lock) {
        val p = ptr
        if (p == 0L) -1 else XCoreNative.trackFeed(p, offset, data, off, len)
    }

    override fun nextFetch(maxLen: Int): LongRange? {
        synchronized(lock) {
            val p = ptr
            if (p == 0L || !XCoreNative.trackNextFetch(p, maxLen, range)) return null
            return range[0] until range[1]
        }
    }

    override fun setFetchLimitMs(ms: Long) {
        synchronized(lock) {
            val p = ptr
            if (p != 0L) XCoreNative.trackSetFetchLimitMs(p, ms)
        }
    }

    override fun info(): TrackInfo = synchronized(lock) {
        val p = ptr
        if (p != 0L) {
            XCoreNative.trackInfo(p, out)
        } else {
            out.fill(0L)
        }
        TrackInfo(out[0] != 0L, out[1] != 0L, out[2].toInt(), out[3].toInt(), out[4].toInt(), out[5].toInt(),
            out[6], out[7], out[8], out[9], out[10])
    }

    override fun release() {
        // Swap the handle under the monitor, then release the native reference outside every lock: the final
        // native drop may join the track's cancellable preparation worker, and no concurrent call can use p
        // once ptr is cleared (every other method checks ptr under the same monitor).
        val p = synchronized(lock) {
            val old = ptr
            ptr = 0L
            old
        }
        if (p != 0L) XCoreNative.trackRelease(p)
    }

    override fun readBytes(offset: Long, dst: ByteArray, len: Int): Int {
        synchronized(lock) {
            val p = ptr
            if (p == 0L || len <= 0) return 0
            return XCoreNative.trackReadBytes(p, offset, dst, minOf(len, dst.size))
        }
    }

    override fun clusterAt(sample: Long): ClusterInfo? {
        synchronized(lock) {
            val p = ptr
            if (p == 0L || !XCoreNative.trackClusterAt(p, sample, cluster)) return null
            return ClusterInfo(cluster[0], cluster[1], cluster[2])
        }
    }

    override fun instWrite(epoch: Int, firstSample: Long, pcm: ShortArray, frames: Int, host: Boolean): Boolean {
        synchronized(lock) {
            val p = ptr
            if (p == 0L || frames <= 0) return false
            return XCoreNative.trackInstWrite(p, epoch, firstSample, pcm, frames, host) == 0
        }
    }

    override fun instReset(host: Boolean): Int = synchronized(lock) {
        val p = ptr
        if (p == 0L) 0 else XCoreNative.trackInstReset(p, host)
    }

    override fun instReadyUntil(from: Long, host: Boolean): Long = synchronized(lock) {
        val p = ptr
        if (p == 0L) from else XCoreNative.trackInstReadyUntil(p, from, host)
    }

    override fun hostInstSelected(): Boolean = synchronized(lock) {
        val p = ptr
        p != 0L && XCoreNative.trackHostInstSelected(p)
    }

    override fun origRead(firstSample: Long, dst: ShortArray, frames: Int): Int = synchronized(lock) {
        val p = ptr
        if (p == 0L || frames <= 0) 0 else XCoreNative.trackOrigRead(p, firstSample, dst, frames)
    }

    /** Bounded desktop-only last error cause (0 when ok/released); mirrors xc_track_info.error. */
    fun errorCode(): Int = synchronized(lock) {
        val p = ptr
        if (p == 0L) 0 else TrackErrorCodeSeam.errorCode(p)
    }
}

/** Exact desktop-only error cause for a track (bounded typed code, never raw native text). */
internal fun xcoreTrackErrorCode(track: AudioTrack): Int = (track as? XCoreTrack)?.errorCode() ?: 0

private val activeEngines: MutableSet<XCoreEngine> =
    Collections.newSetFromMap(ConcurrentHashMap<XCoreEngine, Boolean>())

/** Returns a fresh native engine; each instance owns its own native handle and must be closed by its owner. */
actual fun createAudioEngine(): AudioEngine = XCoreEngine()

/** Idempotently stops and destroys every engine created through [createAudioEngine] that is still open. */
fun shutdownAudioEngine() {
    for (e in activeEngines.toList()) e.close()
}

/**
 * Debug builds only (the Focus echo hunt): captures what the engine really sends to the speaker, with the original
 * at the same cursor and the mix state, 6 floats per frame (outL, outR, origL, origR, g, hostMix).
 */
object EngineTap {
    private val lock = Any()
    private var handle: Long = 0L

    internal fun attach(engine: Long) {
        synchronized(lock) { handle = engine }
    }

    internal fun detach(engine: Long) {
        synchronized(lock) { if (handle == engine) handle = 0L }
    }

    fun start(frames: Long) {
        synchronized(lock) {
            val h = handle
            if (h != 0L) XCoreNative.engineTapStart(h, frames)
        }
    }

    /** The capture once full (null while it is still filling or never started). */
    fun read(frames: Int): FloatArray? = synchronized(lock) {
        val h = handle
        if (h == 0L || frames <= 0 || frames > Int.MAX_VALUE / 6) {
            null
        } else {
            val dst = FloatArray(frames * 6)
            val got = XCoreNative.engineTapRead(h, dst)
            if (got > 0) dst.copyOf((got * 6).toInt()) else null
        }
    }
}
