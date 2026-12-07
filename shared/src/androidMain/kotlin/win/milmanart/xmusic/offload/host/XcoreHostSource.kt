package win.milmanart.xmusic.offload.host

import win.milmanart.xmusic.audio.XCoreNative

/**
 * Android [HostSource]: a headless xcore track (`xc_host_track_*`) fed with the client's compressed bytes.
 * The host decodes Opus-in-WebM with the very same code the player uses (§4.1), so the host timeline and the
 * client timeline agree by construction (alignment 0) and the separator's segments line up with the client's.
 *
 * Thread-safe: every native call is serialized, and [close] releases the track exactly once (later calls become
 * no-ops instead of touching a freed handle).
 */
class XcoreHostSource(contentLength: Long, initSize: Long) : HostSource {
    private val lock = Any()
    private val contentLength = contentLength
    private var handle: Long = 0L
    private var closed = false

    init {
        // initSize (byte offset of the first cluster) ends the EBML header + Cues region, which is what xcore
        // calls `index_end`.
        if (contentLength > 0) {
            handle = XCoreNative.hostTrackCreate(contentLength, initSize.coerceAtLeast(0L))
        }
    }

    override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Boolean = synchronized(lock) {
        val h = handle
        if (h == 0L || closed) return false
        if (offset < 0 || off < 0 || len < 0 || off + len > data.size) return false
        if (offset > contentLength || offset + len > contentLength) return false
        if (len == 0) return true
        XCoreNative.trackFeed(h, offset, data, off, len) == 0
    }

    override fun decode(from: Long, to: Long): Long = synchronized(lock) {
        val h = handle
        if (h == 0L || closed) return from.coerceAtLeast(0L)
        val r = XCoreNative.hostTrackDecode(h, from, to)
        if (r < 0) from.coerceAtLeast(0L) else r  // native error: nothing decoded, the job waits for bytes
    }

    override fun read(first: Long, dst: ShortArray, frames: Int): Boolean = synchronized(lock) {
        val h = handle
        if (h == 0L || closed || frames <= 0 || dst.size < frames * 2) return false
        XCoreNative.trackOrigRead(h, first, dst, frames) == frames
    }

    override fun evict(keepFrom: Long, keepTo: Long) {
        synchronized(lock) {
            val h = handle
            if (h == 0L || closed) return
            XCoreNative.hostTrackEvict(h, keepFrom, keepTo)
        }
    }

    override val headerReady: Boolean get() = info()[0] != 0L

    override val durationSamples: Long get() = info()[6]

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            val h = handle
            handle = 0L
            if (h != 0L) XCoreNative.trackRelease(h)
        }
    }

    /** trackInfo() packed by the JNI bridge: [headerReady, error, sampleRate, channels, preSkip, clusters,
     * durationSamples, contentLength, bytesResident, pcmBytes, decodedUntil]. */
    private fun info(): LongArray = synchronized(lock) {
        val h = handle
        if (h == 0L || closed) LongArray(11) else LongArray(11).also { XCoreNative.trackInfo(h, it) }
    }
}

/** The Android [HostSourceFactory] for [FocusHostCore] (`shared/.../offload/host/`). */
object XcoreHostSourceFactory : HostSourceFactory {
    override fun create(contentLength: Long, initSize: Long): HostSource =
        XcoreHostSource(contentLength, initSize)
}
