package win.milmanart.xmusic.offload.host

/** Compressed bytes in, decoded 48 kHz stereo s16 out, on the track timeline (§4.1). */
interface HostSource : AutoCloseable {
    fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Boolean       // false = rejected (out of range)
    /** Decodes toward [from, to); returns the first sample still missing (== to when complete). */
    fun decode(from: Long, to: Long): Long
    /** Copies [first, first+frames) into dst (interleaved stereo), zeros outside [0, end). False if not decoded. */
    fun read(first: Long, dst: ShortArray, frames: Int): Boolean
    fun evict(keepFrom: Long, keepTo: Long)
    val headerReady: Boolean
    val durationSamples: Long   // 0 while unknown
}

fun interface HostSourceFactory { fun create(contentLength: Long, initSize: Long): HostSource }
