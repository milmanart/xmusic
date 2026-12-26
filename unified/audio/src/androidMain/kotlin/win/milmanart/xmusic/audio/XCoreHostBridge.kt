package win.milmanart.xmusic.audio

/**
 * Narrow public bridge to xcore's headless host-track functions (`xc_host_track_*`) for `:offload`'s
 * `XcoreHostSource`. Keeps [XCoreNative] internal while exposing only the checked calls the host source needs.
 * Every function is a no-op / safe default when [handle] is 0.
 */
object XCoreHostBridge {
    fun hostTrackCreate(contentLength: Long, indexEnd: Long): Long =
        XCoreNative.hostTrackCreate(contentLength, indexEnd)

    /** Feeds [len] bytes at [offset] of a [contentLength]-byte stream; rejects out-of-range arguments. */
    fun feed(handle: Long, offset: Long, contentLength: Long, data: ByteArray, off: Int, len: Int): Boolean {
        if (handle == 0L) return false
        if (offset < 0 || off < 0 || len < 0 || off > data.size - len) return false
        if (offset > contentLength || len > contentLength - offset) return false
        if (len == 0) return true
        return XCoreNative.trackFeed(handle, offset, data, off, len) == 0
    }

    /** Returns the sample decoded up to, or `from` (>= 0) when nothing could be decoded. */
    fun decode(handle: Long, from: Long, to: Long): Long {
        if (handle == 0L) return from.coerceAtLeast(0L)
        val r = XCoreNative.hostTrackDecode(handle, from, to)
        return if (r < 0) from.coerceAtLeast(0L) else r
    }

    fun read(handle: Long, first: Long, dst: ShortArray, frames: Int): Boolean {
        if (handle == 0L || frames <= 0 || dst.size < frames * 2) return false
        return XCoreNative.trackOrigRead(handle, first, dst, frames) == frames
    }

    fun evict(handle: Long, keepFrom: Long, keepTo: Long) {
        if (handle != 0L) XCoreNative.hostTrackEvict(handle, keepFrom, keepTo)
    }

    /** Fills [out] with `trackInfo()`: [headerReady, error, sampleRate, channels, preSkip, clusters,
     * durationSamples, contentLength, bytesResident, pcmBytes, decodedUntil]. */
    fun info(handle: Long, out: LongArray) {
        if (handle != 0L && out.size >= 11) XCoreNative.trackInfo(handle, out)
    }

    fun release(handle: Long) {
        if (handle != 0L) XCoreNative.trackRelease(handle)
    }
}
