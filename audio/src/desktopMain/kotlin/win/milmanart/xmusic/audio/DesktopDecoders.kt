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

private data class EbmlVint(val value: Long, val len: Int, val unknown: Boolean)

private fun readEbmlVint(b: ByteArray, pos: Int, limit: Int, isId: Boolean): EbmlVint? {
    if (pos < 0 || pos >= limit) return null
    val first = b[pos].toInt() and 0xFF
    if (first == 0) return null
    var len = 1
    var mask = 0x80
    while ((first and mask) == 0) {
        len++
        mask = mask shr 1
    }
    val maxLen = if (isId) 4 else 8
    if (len > maxLen || pos + len > limit) return null
    var value = 0L
    if (isId) {
        for (i in 0 until len) value = (value shl 8) or (b[pos + i].toLong() and 0xFFL)
        return EbmlVint(value, len, false)
    }
    value = (first and (mask - 1)).toLong()
    var allOnes = (first and (mask - 1)) == (mask - 1)
    for (i in 1 until len) {
        val v = b[pos + i].toInt() and 0xFF
        value = (value shl 8) or v.toLong()
        if (v != 0xFF) allOnes = false
    }
    if (value < 0) return null
    return EbmlVint(value, len, allOnes)
}

private data class EbmlEl(val id: Long, val bodyStart: Int, val bodyEnd: Int, val next: Int, val unknown: Boolean)

private fun readEbmlEl(b: ByteArray, pos: Int, limit: Int, totalSize: Long, clipBody: Boolean): EbmlEl? {
    val id = readEbmlVint(b, pos, limit, true) ?: return null
    val size = readEbmlVint(b, pos + id.len, limit, false) ?: return null
    val bodyStart = pos + id.len + size.len
    if (bodyStart > limit) return null
    if (size.unknown) {
        return EbmlEl(id.value, bodyStart, limit, limit, true)
    }
    if (size.value > totalSize || bodyStart.toLong() > totalSize - size.value) return null
    val rawEndLong = bodyStart.toLong() + size.value
    if (rawEndLong > Int.MAX_VALUE) return null
    val rawEnd = rawEndLong.toInt()
    if (!clipBody && rawEnd > limit) return null
    val bodyEnd = minOf(rawEnd, limit)
    return EbmlEl(id.value, bodyStart, bodyEnd, if (rawEnd > limit) limit else rawEnd, false)
}

private fun ebmlUInt(b: ByteArray, start: Int, end: Int): Long? {
    val n = end - start
    if (n <= 0 || n > 8) return null
    var v = 0L
    for (i in start until end) v = (v shl 8) or (b[i].toLong() and 0xFFL)
    return if (v < 0) null else v
}

private fun ebmlFloat(b: ByteArray, start: Int, end: Int): Double? {
    val n = end - start
    return when (n) {
        4 -> java.nio.ByteBuffer.wrap(b, start, 4).order(java.nio.ByteOrder.BIG_ENDIAN).float.toDouble()
        8 -> java.nio.ByteBuffer.wrap(b, start, 8).order(java.nio.ByteOrder.BIG_ENDIAN).double
        else -> null
    }
}

private data class LegacyWebmMeta(val rc: Int, val frames48: Long = 0)

private fun scanLegacyWebmHeader(bytes: ByteArray, totalSize: Long): LegacyWebmMeta {
    val limit = bytes.size
    val ebml = readEbmlEl(bytes, 0, limit, totalSize, false) ?: return LegacyWebmMeta(PROBE_INVALID)
    if (ebml.id != 0x1A45DFA3L || ebml.unknown) return LegacyWebmMeta(PROBE_INVALID)
    val seg = readEbmlEl(bytes, ebml.next, limit, totalSize, true) ?: return LegacyWebmMeta(PROBE_INVALID)
    if (seg.id != 0x18538067L) return LegacyWebmMeta(PROBE_INVALID)
    var timecodeScale = 1_000_000L
    var durationUnits = 0.0
    var haveDuration = false
    var trackCount = 0
    var haveTracks = false
    var pos = seg.bodyStart
    val segLimit = seg.bodyEnd
    while (pos < segLimit) {
        val el = readEbmlEl(bytes, pos, segLimit, totalSize, false) ?: return LegacyWebmMeta(PROBE_INVALID)
        if (el.id == 0x1F43B675L) break  // first Cluster: Info/Tracks must precede it
        if (el.unknown) return LegacyWebmMeta(PROBE_INVALID)
        if (el.id == 0x1549A966L) {  // Info
            var q = el.bodyStart
            while (q < el.bodyEnd) {
                val ch = readEbmlEl(bytes, q, el.bodyEnd, totalSize, false) ?: return LegacyWebmMeta(PROBE_INVALID)
                if (ch.unknown) return LegacyWebmMeta(PROBE_INVALID)
                if (ch.id == 0x2AD7B1L) {
                    val v = ebmlUInt(bytes, ch.bodyStart, ch.bodyEnd) ?: return LegacyWebmMeta(PROBE_INVALID)
                    if (v <= 0) return LegacyWebmMeta(PROBE_INVALID)
                    timecodeScale = v
                } else if (ch.id == 0x4489L) {
                    val v = ebmlFloat(bytes, ch.bodyStart, ch.bodyEnd) ?: return LegacyWebmMeta(PROBE_INVALID)
                    if (!v.isFinite() || v < 0.0) return LegacyWebmMeta(PROBE_INVALID)
                    durationUnits = v
                    haveDuration = true
                }
                q = ch.next
            }
        } else if (el.id == 0x1654AE6BL) {  // Tracks
            haveTracks = true
            var q = el.bodyStart
            while (q < el.bodyEnd) {
                val tr = readEbmlEl(bytes, q, el.bodyEnd, totalSize, false) ?: return LegacyWebmMeta(PROBE_INVALID)
                if (tr.unknown) return LegacyWebmMeta(PROBE_INVALID)
                if (tr.id == 0xAEL) {
                    trackCount++
                    var trackType = -1L
                    var codec = ""
                    var tq = tr.bodyStart
                    while (tq < tr.bodyEnd) {
                        val ch = readEbmlEl(bytes, tq, tr.bodyEnd, totalSize, false)
                            ?: return LegacyWebmMeta(PROBE_INVALID)
                        if (ch.unknown) return LegacyWebmMeta(PROBE_INVALID)
                        if (ch.id == 0x83L) {
                            trackType = ebmlUInt(bytes, ch.bodyStart, ch.bodyEnd) ?: return LegacyWebmMeta(PROBE_INVALID)
                        } else if (ch.id == 0x86L) {
                            var cn = ch.bodyEnd
                            while (cn > ch.bodyStart && bytes[cn - 1] == 0.toByte()) cn--
                            codec = String(bytes, ch.bodyStart, cn - ch.bodyStart, Charsets.ISO_8859_1)
                        }
                        tq = ch.next
                    }
                    if (trackType != 2L || codec != "A_OPUS") return LegacyWebmMeta(PROBE_UNSUPPORTED)
                }
                q = tr.next
            }
            if (trackCount != 1) return LegacyWebmMeta(PROBE_UNSUPPORTED)
        }
        pos = el.next
    }
    if (!haveTracks) return LegacyWebmMeta(PROBE_INVALID)
    var frames48 = 0L
    if (haveDuration && durationUnits > 0.0) {
        val durMsD = durationUnits * timecodeScale.toDouble() / 1.0e6
        if (durMsD.isFinite() && durMsD > 0.0) {
            val durMs = minOf(durMsD.toLong(), 24L * 3600 * 1000)
            frames48 = durMs * 48
        }
    }
    return LegacyWebmMeta(PROBE_OK, frames48)
}

private fun rejectAncestorLinks(file: Path): Boolean {
    var p: Path? = file.parent
    while (p != null) {
        try {
            val at = Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (!at.isDirectory || at.isSymbolicLink || Files.isSymbolicLink(p)) return false
        } catch (_: Throwable) {
            return false
        }
        p = p.parent
    }
    return true
}

// Fixed-path legacy WebM validation used ONLY when a stale DLL lacks the new probe symbol (M1). It rejects
// ancestor links, verifies the container/tracks/duration, feeds header+leading cluster ranges through the old
// host-track API, requires an actual Opus decode, and classifies non-EBML garbage separately from ISO-BMFF.
private fun legacyWebmProbe(file: Path, rawPath: String, expectedBytes: Long): CachedAudioProbe {
    @Suppress("UNUSED_VARIABLE")
    val ignored = rawPath
    var channel: SeekableByteChannel? = null
    try {
        if (!rejectAncestorLinks(file)) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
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
        if (ch.size() != expectedBytes) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        val prefixLen = minOf(size, 8L * 1024 * 1024).toInt()
        val prefix = ByteArray(prefixLen)
        ch.position(0L)
        val pb = ByteBuffer.wrap(prefix)
        var readPrefix = 0
        while (readPrefix < prefixLen) {
            val n = ch.read(pb)
            if (n <= 0) return CachedAudioProbe(0, 0, 0, 0, PROBE_IO)
            readPrefix += n
        }
        if (prefixLen < 8) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        val isEbml = prefix[0] == 0x1A.toByte() && prefix[1] == 0x45.toByte() &&
            prefix[2] == 0xDF.toByte() && prefix[3] == 0xA3.toByte()
        if (!isEbml) {
            val t = String(prefix, 4, 4, Charsets.ISO_8859_1)
            val iso = t == "ftyp" || t == "free" || t == "skip" || t == "styp" || t == "sidx"
            return CachedAudioProbe(0, 0, 0, 0, if (iso) PROBE_RUNTIME_MISSING else PROBE_INVALID)
        }
        val meta = scanLegacyWebmHeader(prefix, size)
        if (meta.rc != PROBE_OK) return CachedAudioProbe(0, 0, 0, 0, meta.rc)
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
            var fed = 0L
            var decoded = 0L
            while (steps < 4096) {
                XCoreNative.trackInfo(handle, info)
                if (info[1] != 0L) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
                if (info[0] != 0L) {
                    decoded = XCoreNative.hostTrackDecode(handle, 0, 960)
                    if (decoded > 0) break
                }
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
                fed += len
                if (fed > 16L * 1024 * 1024) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
                steps++
            }
            if (decoded <= 0) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
            XCoreNative.trackInfo(handle, info)
            if (info[0] == 0L || info[1] != 0L) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
            val channels = info[3].toInt()
            if (channels != 1 && channels != 2) return CachedAudioProbe(0, 0, 0, 0, PROBE_UNSUPPORTED)
            return CachedAudioProbe(WEBM_OPUS, 48_000, channels, meta.frames48, PROBE_OK)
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
        // M-A: do not call Files.readAttributes before native probe; Java would traverse an ancestor junction
        // before native checks OPEN_REPARSE_POINT handles/identity. Native also checks regular file/size.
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
