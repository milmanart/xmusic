package win.milmanart.xmusic.audio

/** JNI bindings to libxcore.so (xcore/android/xcore_jni.cpp). Handles are native pointers. */
object XCoreNative {
    init {
        System.loadLibrary("xcore")
    }

    external fun version(): String
    external fun engineCreate(sampleRate: Int, periodMs: Int): Long
    external fun engineDestroy(e: Long)
    external fun engineStart(e: Long): Int
    external fun engineStop(e: Long): Int
    external fun engineSetTrack(e: Long, t: Long, startSample: Long): Int
    external fun engineSetNext(e: Long, t: Long): Int
    external fun enginePlay(e: Long, fadeMs: Int): Int
    external fun enginePause(e: Long, fadeMs: Int): Int
    external fun engineSeek(e: Long, sample: Long): Int
    external fun engineSetVolume(e: Long, v: Float)
    external fun engineSetVocalOff(e: Long, on: Boolean)
    external fun engineTapStart(e: Long, frames: Long)
    external fun engineTapRead(e: Long, dst: FloatArray): Long
    external fun engineStatus(e: Long, out: LongArray)
    external fun enginePollEvent(e: Long, out: LongArray): Boolean
    /** Flat triples [id, name, "1"|"0", ...] for every playback device; null when the JNI call failed. */
    external fun engineListOutputDevices(e: Long): Array<String>?
    external fun engineSetOutputDevice(e: Long, deviceId: String?): Int
    external fun engineSetEqIr(e: Long, taps: FloatArray?): Int

    external fun trackCreate(e: Long, contentLength: Long, indexEnd: Long): Long
    external fun trackRelease(t: Long)
    external fun trackId(t: Long): Long
    external fun trackFeed(t: Long, offset: Long, data: ByteArray, off: Int, len: Int): Int
    external fun trackNextFetch(t: Long, maxLen: Int, out: LongArray): Boolean
    external fun trackSetFetchLimitMs(t: Long, ms: Long)
    external fun trackInfo(t: Long, out: LongArray)
    external fun trackReadBytes(t: Long, offset: Long, dst: ByteArray, len: Int): Int
    external fun trackClusterAt(t: Long, sample: Long, out: LongArray): Boolean
    external fun trackInitSize(t: Long): Long
    external fun trackInstWrite(t: Long, epoch: Int, first: Long, pcm: ShortArray, frames: Int, host: Boolean): Int
    external fun trackInstReset(t: Long, host: Boolean): Int
    external fun trackInstReadyUntil(t: Long, from: Long, host: Boolean): Long
    external fun trackHostInstSelected(t: Long): Boolean
    external fun trackOrigRead(t: Long, first: Long, dst: ShortArray, frames: Int): Int
    external fun hostTrackCreate(contentLength: Long, indexEnd: Long): Long
    external fun hostTrackDecode(t: Long, from: Long, to: Long): Long
    external fun hostTrackEvict(t: Long, keepFrom: Long, keepTo: Long)
    external fun mdxForward(pcm48: ShortArray, n48: Int, specOut: FloatArray): Boolean
    external fun mdxInverse(specIn: FloatArray, compensate: Float, pcm48Out: ShortArray, n48Out: Int): Boolean
}
