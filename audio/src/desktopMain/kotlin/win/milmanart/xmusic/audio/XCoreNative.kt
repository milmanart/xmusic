package win.milmanart.xmusic.audio

import java.io.File

/**
 * JNI bindings to the desktop xcore shared library (xcore/desktop/xcore_jni_desktop.cpp). Handles are native
 * pointers. The class and package name must stay `win.milmanart.xmusic.audio.XCoreNative` so the JNI symbols
 * `Java_win_milmanart_xmusic_audio_XCoreNative_*` resolve.
 *
 * The library is loaded on first use: `-Dxmusic.xcore.dir=<dir>` loads `xcore.dll` (or `libxcore.dylib` /
 * `libxcore.so`) from that directory; otherwise `System.loadLibrary("xcore")` is used.
 */
internal object XCoreNative {
    init {
        load()
    }

    private fun load() {
        val os = System.getProperty("os.name").orEmpty()
        val fileName = when {
            os.contains("Mac", ignoreCase = true) || os.contains("Darwin", ignoreCase = true) -> "libxcore.dylib"
            os.contains("Win", ignoreCase = true) -> "xcore.dll"
            else -> "libxcore.so"
        }
        val candidates = linkedSetOf<File>()
        System.getProperty("xmusic.xcore.dir")?.trim()?.takeIf { it.isNotEmpty() }?.let { candidates += File(it) }
        System.getProperty("compose.application.resources.dir")?.trim()?.takeIf { it.isNotEmpty() }?.let {
            candidates += File(it)
        }
        val codeDir = runCatching {
            val location = XCoreNative::class.java.protectionDomain?.codeSource?.location ?: return@runCatching null
            val file = File(location.toURI())
            if (file.isFile) file.parentFile else file
        }.getOrNull()
        if (codeDir != null) {
            candidates += codeDir
            candidates += File(codeDir, "resources")
            codeDir.parentFile?.let { candidates += File(it, "resources") }
        }
        // Direct desktop run from the repository checkout (Compose `run`, IDE).
        candidates += File("native/xcore/build/windows-x64")
        candidates += File("../native/xcore/build/windows-x64")
        val tried = mutableListOf<String>()
        for (dir in candidates) {
            val file = File(dir, fileName)
            tried += file.absolutePath
            if (!file.isFile) continue
            try {
                System.load(file.absolutePath)
                return
            } catch (t: Throwable) {
                throw IllegalStateException("xcore: failed to load native library from ${file.absolutePath}", t)
            }
        }
        try {
            System.loadLibrary("xcore")
        } catch (t: Throwable) {
            throw IllegalStateException(
                "xcore: failed to load native library '$fileName' (tried: ${tried.joinToString(", ")}; " +
                    "java.library.path=${System.getProperty("java.library.path").orEmpty()}); " +
                    "set -Dxmusic.xcore.dir=<directory containing xcore.dll> (Gradle: -PxcoreDir=...)",
                t,
            )
        }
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
    /** Windows local cached private-file track (ADTS/WAV/FLAC/MP3/Ogg Opus/Ogg Vorbis); 0 on rejection. */
    external fun trackCreateCached(e: Long, path: String, expectedBytes: Long, kind: Int): Long
    external fun trackRelease(t: Long)
    external fun trackId(t: Long): Long
    external fun trackFeed(t: Long, offset: Long, data: ByteArray, off: Int, len: Int): Int
    external fun trackNextFetch(t: Long, maxLen: Int, out: LongArray): Boolean
    external fun trackSetFetchLimitMs(t: Long, ms: Long)
    external fun trackErrorCode(t: Long): Int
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
    external fun decoderMask(): Int
    external fun probeCachedAudio(path: String, expectedBytes: Long, out: LongArray): Int
    external fun mdxForward(pcm48: ShortArray, n48: Int, specOut: FloatArray): Boolean
    external fun mdxInverse(specIn: FloatArray, compensate: Float, pcm48Out: ShortArray, n48Out: Int): Boolean
}
