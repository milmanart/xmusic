package win.milmanart.xmusic.audio

import win.milmanart.xmusic.xlog
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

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
private const val PROBE_SYMBOL_MISSING: Int = -1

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
 * Seam over the JNI probe entry points. A stale desktop DLL that lacks either new symbol throws LinkageError;
 * the missing-symbol latch disables BOTH new-capability entry points together (H1) while legacy WebM
 * validation remains available (M1) and the mismatch is logged once.
 */
internal class DecoderProbeBackend(
    private val maskFn: () -> Int,
    private val probeFn: (String, Long, LongArray) -> Int,
) {
    @Volatile
    private var symbolMissing: Boolean = false

    @Volatile
    private var mismatchLogged: Boolean = false

    val disabled: Boolean get() = symbolMissing

    private fun latchMissing(t: Throwable) {
        symbolMissing = true
        if (!mismatchLogged) {
            mismatchLogged = true
            xlog(
                "xcore: decoder probe symbol missing (${t::class.simpleName}); " +
                    "new local decoder capability disabled, legacy WebM validation remains",
            )
        }
    }

    fun mask(): Int {
        if (symbolMissing) return WEBM_OPUS
        return try {
            maskFn()
        } catch (t: LinkageError) {
            latchMissing(t)
            WEBM_OPUS
        }
    }

    fun probe(path: String, expectedBytes: Long, out: LongArray): Int {
        if (symbolMissing) return PROBE_SYMBOL_MISSING
        return try {
            probeFn(path, expectedBytes, out)
        } catch (t: LinkageError) {
            latchMissing(t)
            PROBE_SYMBOL_MISSING
        }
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

private fun isReservedComponent(comp: String): Boolean {
    if (comp.isEmpty()) return true
    if (comp.endsWith(' ') || comp.endsWith('.')) return true
    val base = comp.substringBefore('.').trimEnd(' ').uppercase()
    if (base.isEmpty()) return true
    if (base in setOf("CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$")) return true
    if (base.length == 4 && (base.startsWith("COM") || base.startsWith("LPT")) &&
        base[3] in '1'..'9'
    ) return true
    return false
}

// Path forms are rejected BEFORE any filesystem access: local absolute drive path, no UNC/device path, no
// ADS/traversal/relative forms, no reserved device names, no NUL, bounded length.
private fun normalizePrivatePath(file: Path?): String? {
    if (file == null) return null
    val raw = try {
        file.toString()
    } catch (_: Throwable) {
        return null
    }
    if (raw.isEmpty() || raw.length > 32767 || raw.indexOf('\u0000') >= 0) return null
    if (!file.isAbsolute) return null
    val os = System.getProperty("os.name").orEmpty()
    if (os.contains("Win", ignoreCase = true)) {
        if (raw.length < 4) return null
        val drive = raw[0]
        if (!((drive in 'A'..'Z') || (drive in 'a'..'z'))) return null
        if (raw[1] != ':' || raw[2] != '\\') return null
        if (raw.startsWith("\\\\")) return null
        if (raw.endsWith("\\")) return null
        if (raw.indexOf('\u0000') >= 0) return null
        for (i in 3 until raw.length) {
            val c = raw[i]
            if (c < ' ' || c == ':' || c == '*' || c == '?' || c == '"' || c == '<' || c == '>' || c == '|') return null
            if (c == '/' ) return null
        }
        val parts = raw.substring(3).split('\\')
        if (parts.any { it.isEmpty() || it == "." || it == ".." || isReservedComponent(it) }) return null
        // Normalized path must equal the raw path (no alias components).
        val norm = try {
            file.normalize().toString()
        } catch (_: Throwable) {
            return null
        }
        if (norm != raw) return null
    } else {
        val norm = try {
            file.normalize().toString()
        } catch (_: Throwable) {
            return null
        }
        if (norm != raw || norm.contains("..")) return null
    }
    return raw
}

// Fixed-path legacy WebM validation used ONLY when a stale DLL lacks the new probe symbol (M1). Reads ranges
// via the old host-track API, never follows the final link, and never validates MP4/AAC.
private fun legacyWebmProbe(file: Path, rawPath: String, expectedBytes: Long): CachedAudioProbe {
    @Suppress("UNUSED_VARIABLE")
    val ignored = rawPath
    var channel: SeekableByteChannel? = null
    try {
        val attrs = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attrs.isRegularFile || attrs.isSymbolicLink) {
            return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        }
        val size = attrs.size()
        if (size <= 0 || size > PROBE_MAX_BYTES) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        if (size != expectedBytes) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        val ch = Files.newByteChannel(
            file,
            setOf<OpenOption>(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS),
        )
        channel = ch
        val magic = ByteArray(4)
        val mb = ByteBuffer.wrap(magic)
        var got = 0
        while (got < 4) {
            val n = ch.read(mb)
            if (n <= 0) break
            got += n
        }
        val isEbml = got == 4 && magic[0] == 0x1A.toByte() && magic[1] == 0x45.toByte() &&
            magic[2] == 0xDF.toByte() && magic[3] == 0xA3.toByte()
        if (!isEbml) {
            // MP4 and other containers need the new AAC/MP4 capability which this stale DLL lacks.
            return CachedAudioProbe(0, 0, 0, 0, PROBE_RUNTIME_MISSING)
        }
        val handle = try {
            XCoreNative.hostTrackCreate(size, 0L)
        } catch (_: LinkageError) {
            return CachedAudioProbe(0, 0, 0, 0, PROBE_RUNTIME_MISSING)
        }
        if (handle == 0L) return CachedAudioProbe(0, 0, 0, 0, PROBE_RUNTIME_MISSING)
        try {
            val info = LongArray(11)
            val range = LongArray(2)
            var steps = 0
            while (steps < 4096) {
                XCoreNative.trackInfo(handle, info)
                if (info[1] != 0L) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
                if (info[0] != 0L) break
                if (!XCoreNative.trackNextFetch(handle, 65536, range)) {
                    return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
                }
                val from = range[0]
                val to = range[1]
                if (from < 0 || to <= from || to > size || to - from > (4L * 1024 * 1024)) {
                    return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
                }
                val len = (to - from).toInt()
                val buf = ByteArray(len)
                ch.position(from)
                val bb = ByteBuffer.wrap(buf)
                var read = 0
                while (read < len) {
                    val n = ch.read(bb)
                    if (n <= 0) return CachedAudioProbe(0, 0, 0, 0, PROBE_IO)
                    read += n
                }
                val rc = XCoreNative.trackFeed(handle, from, buf, 0, len)
                if (rc != 0) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
                steps++
            }
            XCoreNative.trackInfo(handle, info)
            if (info[0] == 0L || info[1] != 0L) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
            val channels = info[3].toInt()
            if (channels != 1 && channels != 2) return CachedAudioProbe(0, 0, 0, 0, PROBE_UNSUPPORTED)
            val frames = if (info[6] > 0L) info[6] else 0L
            return CachedAudioProbe(WEBM_OPUS, 48_000, channels, frames, PROBE_OK)
        } finally {
            try {
                XCoreNative.trackRelease(handle)
            } catch (_: Throwable) {
            }
        }
    } catch (_: LinkageError) {
        return CachedAudioProbe(0, 0, 0, 0, PROBE_RUNTIME_MISSING)
    } catch (_: java.nio.file.NoSuchFileException) {
        return CachedAudioProbe(0, 0, 0, 0, PROBE_IO)
    } catch (_: java.nio.file.AccessDeniedException) {
        return CachedAudioProbe(0, 0, 0, 0, PROBE_IO)
    } catch (_: java.io.IOException) {
        return CachedAudioProbe(0, 0, 0, 0, PROBE_IO)
    } catch (_: Throwable) {
        return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
    } finally {
        try {
            channel?.close()
        } catch (_: Throwable) {
        }
    }
}

internal fun probeCachedAudio(file: Path?, expectedBytes: Long, backend: DecoderProbeBackend): CachedAudioProbe {
    val bad = CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
    try {
        if (file == null || expectedBytes <= 0 || expectedBytes > PROBE_MAX_BYTES) return bad
        val rawPath = normalizePrivatePath(file) ?: return bad
        if (backend.disabled) {
            return legacyWebmProbe(file, rawPath, expectedBytes)
        }
        val attrs = try {
            Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: java.nio.file.NoSuchFileException) {
            return CachedAudioProbe(0, 0, 0, 0, PROBE_IO)
        } catch (_: java.nio.file.AccessDeniedException) {
            return CachedAudioProbe(0, 0, 0, 0, PROBE_IO)
        } catch (_: java.io.IOException) {
            return CachedAudioProbe(0, 0, 0, 0, PROBE_IO)
        }
        if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.isDirectory) return bad
        if (attrs.size() != expectedBytes) return bad
        val out = LongArray(4)
        val rc = backend.probe(rawPath, expectedBytes, out)
        if (rc == PROBE_SYMBOL_MISSING) {
            return legacyWebmProbe(file, rawPath, expectedBytes)
        }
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
    } catch (_: OutOfMemoryError) {
        return CachedAudioProbe(0, 0, 0, 0, PROBE_RUNTIME_MISSING)
    } catch (_: LinkageError) {
        return CachedAudioProbe(0, 0, 0, 0, PROBE_RUNTIME_MISSING)
    } catch (_: java.nio.file.InvalidPathException) {
        return bad
    } catch (_: SecurityException) {
        return CachedAudioProbe(0, 0, 0, 0, PROBE_IO)
    } catch (_: Throwable) {
        return bad
    }
}
