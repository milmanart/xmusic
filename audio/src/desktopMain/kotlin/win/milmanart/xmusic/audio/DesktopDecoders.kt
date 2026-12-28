package win.milmanart.xmusic.audio

import win.milmanart.xmusic.xlog
import java.nio.file.Files
import java.nio.file.Path

/** Decoder capability / cached-file probe kinds shared with native/xcore (one bit per kind). */
const val WEBM_OPUS: Int = 1
const val MP4_LC: Int = 2
const val MP4_HE: Int = 4
const val ADTS_LC: Int = 8
const val WAV: Int = 16
const val FLAC: Int = 32
const val MP3: Int = 64
const val OGG_OPUS: Int = 128
const val OGG_VORBIS: Int = 256

/** Error codes returned by the cached-audio probe: 0 ok, 1 invalid, 2 unsupported, 3 runtime missing, 4 I/O. */
const val PROBE_OK: Int = 0
const val PROBE_INVALID: Int = 1
const val PROBE_UNSUPPORTED: Int = 2
const val PROBE_RUNTIME_MISSING: Int = 3
const val PROBE_IO: Int = 4

private const val PROBE_MAX_BYTES: Long = 8L * 1024 * 1024 * 1024

/**
 * Result of probing an already staged private cached audio file. [kind] is exactly one bit on success and zero
 * on failure; [error] is zero on success or one of the PROBE_* codes. Contains no net types or paths.
 */
data class CachedAudioProbe(
    val kind: Int,
    val rate: Int,
    val channels: Int,
    val frames48: Long,
    val error: Int = 0,
)

/**
 * Small seam over the JNI probe entry points. A stale desktop DLL that lacks a new symbol throws LinkageError
 * (UnsatisfiedLinkError); that disables the new capability gracefully while legacy WebM remains available,
 * and the mismatch is logged once.
 */
internal class DecoderProbeBackend(
    private val maskFn: () -> Int,
    private val probeFn: (String, Long, LongArray) -> Int,
) {
    @Volatile
    private var mismatchLogged = false

    private fun logMismatch(t: Throwable) {
        if (!mismatchLogged) {
            mismatchLogged = true
            xlog(
                "xcore: decoder probe symbol missing (${t::class.simpleName}); " +
                    "new local decoder capability disabled, legacy WebM validation remains",
            )
        }
    }

    fun mask(): Int = try {
        maskFn()
    } catch (t: LinkageError) {
        logMismatch(t)
        WEBM_OPUS
    }

    fun probe(path: String, expectedBytes: Long, out: LongArray): Int = try {
        probeFn(path, expectedBytes, out)
    } catch (t: LinkageError) {
        logMismatch(t)
        PROBE_RUNTIME_MISSING
    }
}

internal val NativeDecoderBackend: DecoderProbeBackend = DecoderProbeBackend(
    maskFn = { XCoreNative.decoderMask() },
    probeFn = { path, expected, out -> XCoreNative.probeCachedAudio(path, expected, out) },
)

/**
 * Returns the native decoder mask for [engine]. A closed native engine reports 0; unknown AudioEngine test
 * doubles default conservatively to legacy WebM. Never throws into Compose.
 */
fun probeDesktopDecoders(engine: AudioEngine): Int = probeDesktopDecoders(engine, NativeDecoderBackend)

internal fun probeDesktopDecoders(engine: AudioEngine?, backend: DecoderProbeBackend): Int {
    return try {
        if (engine == null) return 0
        if (engine is XCoreEngineHandle) {
            if (!engine.isOpen()) return 0
            return backend.mask()
        }
        // Unknown engine test double: legacy WebM path is assumed available.
        WEBM_OPUS
    } catch (t: Throwable) {
        0
    }
}

/** Probes an already staged regular private file; never opens URLs or touches a playback device. */
fun probeCachedAudio(file: Path, expectedBytes: Long): CachedAudioProbe =
    probeCachedAudio(file, expectedBytes, NativeDecoderBackend)

internal fun probeCachedAudio(file: Path?, expectedBytes: Long, backend: DecoderProbeBackend): CachedAudioProbe {
    val bad = CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
    try {
        if (file == null || expectedBytes <= 0 || expectedBytes > PROBE_MAX_BYTES) return bad
        val text = file.toString()
        if (text.isEmpty() || text.length > 32767 || text.indexOf('\u0000') >= 0) return bad
        if (Files.exists(file)) {
            if (Files.isDirectory(file) || !Files.isRegularFile(file)) return bad
        }
        val out = LongArray(4)
        val rc = backend.probe(text, expectedBytes, out)
        if (rc != PROBE_OK) {
            val code = if (rc in PROBE_INVALID..PROBE_IO) rc else PROBE_INVALID
            return CachedAudioProbe(0, 0, 0, 0, code)
        }
        val kind = out[0].toInt()
        val rate = out[1].toInt()
        val channels = out[2].toInt()
        val frames48 = out[3]
        if (kind <= 0 || (kind and (kind - 1)) != 0) return bad
        if (rate <= 0 || (channels != 1 && channels != 2) || frames48 < 0) return bad
        return CachedAudioProbe(kind, rate, channels, frames48, PROBE_OK)
    } catch (t: Throwable) {
        return CachedAudioProbe(0, 0, 0, 0, PROBE_RUNTIME_MISSING)
    }
}
