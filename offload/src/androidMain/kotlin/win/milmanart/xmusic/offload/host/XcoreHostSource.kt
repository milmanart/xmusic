package win.milmanart.xmusic.offload.host

import win.milmanart.xmusic.audio.XCoreHostBridge

/**
 * Android [HostSource]: a headless xcore track (`xc_host_track_*`) fed with the client's compressed bytes.
 * The host decodes Opus-in-WebM with the very same code the player uses (§4.1), so the host timeline and the
 * client timeline agree by construction (alignment 0) and the separator's segments line up with the client's.
 *
 * Thread-safe: every native call is serialized, and [close] releases the track exactly once (later calls become
 * no-ops instead of touching a freed handle). Native calls go through the public [XCoreHostBridge] of `:audio`.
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
            handle = XCoreHostBridge.hostTrackCreate(contentLength, initSize.coerceAtLeast(0L))
        }
    }

    override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Boolean = synchronized(lock) {
        val h = handle
        if (h == 0L || closed) return false
        XCoreHostBridge.feed(h, offset, contentLength, data, off, len)
    }

    override fun decode(from: Long, to: Long): Long = synchronized(lock) {
        val h = handle
        if (h == 0L || closed) return from.coerceAtLeast(0L)
        XCoreHostBridge.decode(h, from, to)
    }

    override fun read(first: Long, dst: ShortArray, frames: Int): Boolean = synchronized(lock) {
        val h = handle
        if (h == 0L || closed) return false
        XCoreHostBridge.read(h, first, dst, frames)
    }

    override fun evict(keepFrom: Long, keepTo: Long) {
        synchronized(lock) {
            val h = handle
            if (h == 0L || closed) return
            XCoreHostBridge.evict(h, keepFrom, keepTo)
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
            if (h != 0L) XCoreHostBridge.release(h)
        }
    }

    /** trackInfo() packed by the JNI bridge: [headerReady, error, sampleRate, channels, preSkip, clusters,
     * durationSamples, contentLength, bytesResident, pcmBytes, decodedUntil]. */
    private fun info(): LongArray = synchronized(lock) {
        val h = handle
        if (h == 0L || closed) LongArray(11) else LongArray(11).also { XCoreHostBridge.info(h, it) }
    }
}

/** The Android [HostSourceFactory] for [FocusHostCore] (`shared/.../offload/host/`). */
object XcoreHostSourceFactory : HostSourceFactory {
    override fun create(contentLength: Long, initSize: Long): HostSource =
        XcoreHostSource(contentLength, initSize)
}
