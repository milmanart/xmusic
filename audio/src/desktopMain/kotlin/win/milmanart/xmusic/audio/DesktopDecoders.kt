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
private const val LOCAL_TRACK_MAX_BYTES: Long = 128L * 1024 * 1024
private const val PROBE_SYMBOL_MISSING: Int = -1

/** Local cached-file decoder bits; cleared from masks/probes if a stale DLL lacks trackCreateCached. */
internal const val LOCAL_DECODER_BITS: Int = ADTS_LC or WAV or FLAC or MP3 or OGG_OPUS or OGG_VORBIS

/** Complete capability mask required by full-rig acceptance (HE remains explicitly excluded). */
internal const val REQUIRED_FULL_RIG_MASK: Int =
    WEBM_OPUS or MP4_LC or ADTS_LC or WAV or FLAC or MP3 or OGG_OPUS or OGG_VORBIS

/** Missing bits from [mask] under the full-rig acceptance contract. */
internal fun missingRequiredCapabilities(mask: Int): Int = REQUIRED_FULL_RIG_MASK and mask.inv()

/** Desktop-only typed error causes mirrored from native TrackInfo.error (XC_ERR_* values). */
const val LOCAL_ERROR_INVALID: Int = -4
const val LOCAL_ERROR_IO: Int = -5
const val LOCAL_ERROR_UNSUPPORTED: Int = -6
const val LOCAL_ERROR_RUNTIME: Int = -2

/** Typed local cached-playback failure (mandatory local decoder unavailable, invalid file or unsupported kind). */
class LocalDecoderException(message: String) : Exception(message)

/**
 * Full-rig/lc requirement flag normalization shared by the desktop tests and native child-process launchers.
 * Every supported source is ORed: a false/0 value in one source never suppresses a true/1 value in another.
 * The two flags are aliases for the full acceptance gate (matching native full_rig_required() OR semantics).
 */
internal fun requirementFlagTruthy(value: String?): Boolean {
    val v = value?.trim() ?: return false
    return v == "1" || v.equals("true", ignoreCase = true)
}

internal fun requirementFlagsRequired(
    fullRigProp: String?,
    lcProp: String?,
    fullRigEnv: String?,
    lcEnv: String?,
): Boolean = requirementFlagTruthy(fullRigProp) || requirementFlagTruthy(lcProp) ||
    requirementFlagTruthy(fullRigEnv) || requirementFlagTruthy(lcEnv)

internal fun fullRigRequired(): Boolean = requirementFlagsRequired(
    System.getProperty("xmusic.require.fullRig"),
    System.getProperty("xmusic.require.lc"),
    System.getenv("XMUSIC_REQUIRE_FULL_RIG"),
    System.getenv("XMUSIC_REQUIRE_LC"),
)

/**
 * Child-process environment propagation for the native xcore_tests fixture writer/suites. Returns the
 * requirement env entries ("1" normalized) or an empty map for explicit reduced mode (all sources false/unset).
 */
internal fun nativeRequirementEnvironment(
    fullRigProp: String?,
    lcProp: String?,
    fullRigEnv: String?,
    lcEnv: String?,
): Map<String, String> {
    if (!requirementFlagsRequired(fullRigProp, lcProp, fullRigEnv, lcEnv)) return emptyMap()
    return mapOf("XMUSIC_REQUIRE_FULL_RIG" to "1", "XMUSIC_REQUIRE_LC" to "1")
}

internal fun applyNativeRequirementEnvironment(
    env: MutableMap<String, String>,
    fullRigProp: String? = System.getProperty("xmusic.require.fullRig"),
    lcProp: String? = System.getProperty("xmusic.require.lc"),
    fullRigEnv: String? = System.getenv("XMUSIC_REQUIRE_FULL_RIG"),
    lcEnv: String? = System.getenv("XMUSIC_REQUIRE_LC"),
): Boolean {
    val required = nativeRequirementEnvironment(fullRigProp, lcProp, fullRigEnv, lcEnv)
    if (required.isEmpty()) return false
    env.putAll(required)
    return true
}

/**
 * Seam over the JNI `trackCreateCached` symbol. A stale DLL that lacks the symbol throws LinkageError; the
 * missing-symbol latch disables local cached-track creation for the process without crashing and reports null.
 */
internal object LocalTrackCreateSeam {
    private val nativeFn: (Long, String, Long, Int) -> Long = { e, path, bytes, kind ->
        XCoreNative.trackCreateCached(e, path, bytes, kind)
    }

    @Volatile
    var fn: (Long, String, Long, Int) -> Long = nativeFn

    @Volatile
    var symbolMissing: Boolean = false
        private set

    private val logged = java.util.concurrent.atomic.AtomicBoolean(false)

    fun create(e: Long, path: String, expectedBytes: Long, kind: Int): Long {
        if (symbolMissing) return 0L
        return try {
            fn(e, path, expectedBytes, kind)
        } catch (t: LinkageError) {
            latchMissing(t)
            0L
        }
    }

    /**
     * H9 zero-I/O export check: invokes the JNI binding with invalid engine/size arguments; the native stub
     * rejects them before touching any engine or file and a missing export throws LinkageError. Latches the
     * missing-factory suppression for the process without crashing.
     */
    fun verifySymbol(): Boolean {
        if (symbolMissing) return false
        return try {
            fn(0L, "", 0L, 0)
            true
        } catch (t: LinkageError) {
            latchMissing(t)
            false
        }
    }

    private fun latchMissing(t: Throwable) {
        symbolMissing = true
        if (logged.compareAndSet(false, true)) {
            xlog("xcore: local cached-track symbol missing (${t::class.simpleName}); " +
                "local decoder playback disabled")
        }
    }

    internal fun reset() {
        fn = nativeFn
        symbolMissing = false
        logged.set(false)
    }
}

/**
 * Seam over the JNI `trackErrorCode` symbol. A mixed/stale DLL may lack this newer export while still providing
 * `trackCreateCached`; a missing symbol latches and degrades to 0 (unknown/ok) instead of throwing LinkageError
 * into a Player error-recovery path.
 */
internal object TrackErrorCodeSeam {
    private val nativeFn: (Long) -> Int = { p -> XCoreNative.trackErrorCode(p) }

    @Volatile
    var fn: (Long) -> Int = nativeFn

    @Volatile
    var symbolMissing: Boolean = false
        private set

    private val logged = java.util.concurrent.atomic.AtomicBoolean(false)

    fun errorCode(p: Long): Int {
        if (p == 0L || symbolMissing) return 0
        return try {
            fn(p)
        } catch (t: LinkageError) {
            symbolMissing = true
            if (logged.compareAndSet(false, true)) {
                xlog("xcore: trackErrorCode symbol missing (${t::class.simpleName}); " +
                    "typed local error cause unavailable")
            }
            0
        }
    }

    internal fun reset() {
        fn = nativeFn
        symbolMissing = false
        logged.set(false)
    }
}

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

/** One latched, zero-I/O capability snapshot for the desktop decoder adapter. */
data class DecoderCapabilitySnapshot(
    val mask: Int,
    /** True only when decoderMask + probeCachedAudio bind and are usable for a real native engine. */
    val adapterAvailable: Boolean,
)

/**
 * Seam over the JNI probe entry points. A stale desktop DLL that lacks either new symbol throws LinkageError;
 * the missing-symbol latch disables BOTH new-capability entry points together (H1) while legacy WebM
 * validation remains available (M1) and the mismatch is logged once. A missing local-factory export
 * (`trackCreateCached`) is latched independently and clears only local cached bits, keeping WebM/MP4 usable.
 */
class DecoderProbeBackend(
    private val maskFn: () -> Int,
    private val probeFn: (String, Long, LongArray) -> Int,
    /** Optional zero-I/O factory-export check; null keeps the process-wide [LocalTrackCreateSeam] state. */
    private val factoryProbeFn: (() -> Boolean)? = null,
) {
    @Volatile
    private var symbolMissing: Boolean = false

    @Volatile
    private var localFactoryMissing: Boolean = false

    @Volatile
    private var localFactoryChecked: Boolean = false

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

    private fun localFactoryAvailable(): Boolean {
        if (LocalTrackCreateSeam.symbolMissing || localFactoryMissing) return false
        if (localFactoryChecked) return true
        val probe = factoryProbeFn ?: run {
            localFactoryChecked = true
            return true
        }
        return try {
            val ok = probe()
            if (!ok) localFactoryMissing = true else localFactoryChecked = true
            ok
        } catch (t: LinkageError) {
            localFactoryMissing = true
            xlog("xcore: local cached-track symbol missing (${t::class.simpleName}); local decoder playback disabled")
            false
        } catch (_: Throwable) {
            localFactoryMissing = true
            false
        }
    }

    fun mask(): Int {
        if (symbolMissing) return WEBM_OPUS
        val raw = try {
            maskFn()
        } catch (t: LinkageError) {
            latchMissing(t)
            WEBM_OPUS
        }
        // Mixed/stale DLL: a missing trackCreateCached symbol disables local cached playback even if the
        // mask export still advertises local bits; WebM/MP4 capability stays usable.
        return if (!localFactoryAvailable()) raw and LOCAL_DECODER_BITS.inv() else raw
    }

    /**
     * H9: authoritative zero-I/O capability query exercising all three JNI entry points (decoderMask,
     * probeCachedAudio and trackCreateCached with invalid arguments rejected before any filesystem access).
     * Both probe exports are latched together before the initial mask is published; a missing factory export
     * suppresses only local cached bits while keeping the probe adapter and WebM/MP4 usable.
     */
    fun capabilitySnapshot(): DecoderCapabilitySnapshot {
        localFactoryAvailable()
        val mask = mask()
        if (symbolMissing) return DecoderCapabilitySnapshot(WEBM_OPUS, adapterAvailable = false)
        return try {
            val out = LongArray(4)
            probeFn("", 0L, out)
            DecoderCapabilitySnapshot(mask, adapterAvailable = true)
        } catch (t: LinkageError) {
            latchMissing(t)
            DecoderCapabilitySnapshot(WEBM_OPUS, adapterAvailable = false)
        } catch (_: Throwable) {
            DecoderCapabilitySnapshot(WEBM_OPUS, adapterAvailable = false)
        }
    }

    /** Backwards-compatible mask-only view of [capabilitySnapshot]. */
    fun capabilityMask(): Int = capabilitySnapshot().mask

    fun probe(path: String, expectedBytes: Long, out: LongArray): Int {
        if (symbolMissing) return PROBE_SYMBOL_MISSING
        val rc = try {
            probeFn(path, expectedBytes, out)
        } catch (t: LinkageError) {
            latchMissing(t)
            PROBE_SYMBOL_MISSING
        }
        if (rc == PROBE_OK && !localFactoryAvailable()) {
            val kind = if (out.isNotEmpty()) out[0].toInt() else 0
            if ((kind and LOCAL_DECODER_BITS) != 0) {
                for (i in out.indices) out[i] = 0L
                return PROBE_RUNTIME_MISSING
            }
        }
        return rc
    }
}

internal val NativeDecoderBackend: DecoderProbeBackend = DecoderProbeBackend(
    maskFn = { XCoreNative.decoderMask() },
    probeFn = { path, expected, out -> XCoreNative.probeCachedAudio(path, expected, out) },
    factoryProbeFn = { LocalTrackCreateSeam.verifySymbol() },
)

/** True for the real native XCore engine handle (not a test double or unavailable fallback). */
fun isNativeDecoderEngine(engine: AudioEngine?): Boolean = engine is XCoreEngineHandle

/**
 * One latched, zero-I/O capability snapshot for [engine]. A closed/unavailable engine reports mask 0 with
 * no adapter; unknown AudioEngine test doubles stay on the conservative legacy WebM-only seam. Never throws
 * into Compose.
 */
fun probeDesktopDecoderCapability(engine: AudioEngine?): DecoderCapabilitySnapshot {
    return try {
        if (engine == null) return DecoderCapabilitySnapshot(0, adapterAvailable = false)
        if (engine is XCoreEngineHandle) {
            if (!engine.isOpen()) return DecoderCapabilitySnapshot(0, adapterAvailable = false)
            return NativeDecoderBackend.capabilitySnapshot()
        }
        // Unknown engine test double: legacy WebM path is assumed available, no new probe adapter.
        DecoderCapabilitySnapshot(WEBM_OPUS, adapterAvailable = false)
    } catch (_: Throwable) {
        DecoderCapabilitySnapshot(0, adapterAvailable = false)
    }
}

/**
 * Returns the native decoder mask for [engine]. A closed native engine reports 0; unknown AudioEngine test
 * doubles default conservatively to legacy WebM. Never throws into Compose.
 */
fun probeDesktopDecoders(engine: AudioEngine): Int = probeDesktopDecoderCapability(engine).mask

internal fun probeDesktopDecoders(engine: AudioEngine?, backend: DecoderProbeBackend): Int {
    return try {
        if (engine == null) return 0
        if (engine is XCoreEngineHandle) {
            if (!engine.isOpen()) return 0
            return backend.capabilitySnapshot().mask
        }
        // Unknown engine test double: legacy WebM path is assumed available.
        WEBM_OPUS
    } catch (_: Throwable) {
        0
    }
}

/** H9/F wiring: true only when both new JNI probe exports bind, without touching any file. */
fun nativeDecoderAdapterReady(): Boolean {
    return try {
        NativeDecoderBackend.capabilitySnapshot().adapterAvailable
    } catch (_: Throwable) {
        false
    }
}

/** Probes an already staged regular private file; never opens URLs or touches a playback device. */
fun probeCachedAudio(file: Path, expectedBytes: Long): CachedAudioProbe =
    probeCachedAudio(file, expectedBytes, NativeDecoderBackend, null)

/**
 * H8: private-cache probe with an explicit trusted staging root. Legacy stale-DLL structural validation is
 * permitted only when the caller supplies this trusted root; the public two-argument overload fails closed for
 * legacy validation.
 */
fun probeCachedAudio(file: Path, expectedBytes: Long, trustedRoot: Path): CachedAudioProbe =
    probeCachedAudio(file, expectedBytes, NativeDecoderBackend, trustedRoot)

/**
 * Returns the bounded desktop-only last error cause for a local cached track (0 when ok or non-local), so I can
 * distinguish invalid (-4), I/O (-5), unsupported (-6) and runtime-missing (-2) after TrackInfo.error turns true
 * instead of deleting a good cached row from the Boolean alone.
 */
fun localTrackErrorCode(track: AudioTrack): Int = xcoreTrackErrorCode(track)

/**
 * Creates a local cached-file track for WAV/FLAC/MP3/ADTS-LC/Ogg-Opus/Ogg-Vorbis through the existing private
 * [XCoreEngine] native handle under its lock. Only a derived private cache [file] is accepted (never a source
 * library path). Returns the engine's usual track handle; throws [LocalDecoderException] when mandatory local
 * playback cannot be provided (unsupported kind/argument, closed/unknown engine, missing old-DLL symbol or
 * rejected source). File validation/indexing runs on the native preparation worker and surfaces as
 * TrackInfo.error after header polling.
 *
 * Contract for I: probeDesktopDecoders(engine) + probeCachedAudio are authoritative. I must check the current
 * mask and a matching probe bit before calling this factory. Compile-time-unavailable or invalid kinds throw
 * synchronously; a compiled kind whose runtime capability disappeared (ADTS when MF LC is unavailable, or a
 * transient Vorbis backend failure) may still return a handle whose worker reports TrackInfo.error with a typed
 * `localTrackErrorCode(track)` cause (never fall back to WebM range feeding for it).
 */
fun createCachedAudioTrack(engine: AudioEngine, file: Path, expectedBytes: Long, kind: Int): AudioTrack {
    if (kind != ADTS_LC && kind != WAV && kind != FLAC && kind != MP3 && kind != OGG_OPUS && kind != OGG_VORBIS) {
        throw LocalDecoderException("unsupported local audio kind")
    }
    if (expectedBytes <= 0L || expectedBytes > LOCAL_TRACK_MAX_BYTES) {
        throw LocalDecoderException("invalid local audio size")
    }
    val rawPath = normalizePrivatePath(file) ?: throw LocalDecoderException("invalid local audio path")
    if (engine !is XCoreEngineHandle || !engine.isOpen()) {
        throw LocalDecoderException("local audio engine unavailable")
    }
    return engine.createCachedTrack(rawPath, expectedBytes, kind)
        ?: throw LocalDecoderException("local decoder unavailable")
}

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

// L2: POSIX path validity checks path segments, not substrings (track..1.webm is a valid filename).
internal fun posixNormalizedPathOk(raw: String, norm: String): Boolean =
    norm == raw && norm.split('/').none { it == "." || it == ".." }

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
        // L2: reject "." / ".." path segments, not valid names containing two consecutive dots (track..1).
        if (!posixNormalizedPathOk(raw, norm)) return null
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

// M9: EBML lacing integers are not element sizes; all-ones values are valid (one-byte 0xFF encodes
// first size 127 or signed delta +64 after the bias). Only element-size parsing treats all-ones as unknown.
private data class EbmlLaceVint(val value: Long, val len: Int)

private fun readEbmlLaceVint(b: ByteArray, pos: Int, limit: Int): EbmlLaceVint? {
    if (pos < 0 || pos >= limit) return null
    val first = b[pos].toInt() and 0xFF
    if (first == 0) return null
    var len = 1
    var mask = 0x80
    while ((first and mask) == 0) {
        len++
        mask = mask shr 1
    }
    if (len > 8 || pos + len > limit) return null
    var value = (first and (mask - 1)).toLong()
    for (i in 1 until len) {
        value = (value shl 8) or (b[pos + i].toLong() and 0xFFL)
    }
    if (value < 0L) return null
    return EbmlLaceVint(value, len)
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

private data class LegacyWebmMeta(
    val rc: Int,
    val frames48: Long = 0,
    val trackNumber: Long = 0,
    val channels: Int = 0,
    val preSkip: Int = 0,
)

private data class LegacyHeader(
    val id: Long,
    val size: Long,
    val len: Int,
    val unknown: Boolean,
    val bodyStart: Long,
    val end: Long,
)

private class LegacyReader(private val ch: SeekableByteChannel, val size: Long) {
    var budget: Long = 64L * 1024 * 1024
    var ioError: Boolean = false

    fun read(pos: Long, len: Int): ByteArray? {
        if (pos < 0L || len < 0 || pos > size || len.toLong() > size - pos) return null
        if (len.toLong() > budget) return null
        budget -= len.toLong()
        val out = ByteArray(len)
        return try {
            ch.position(pos)
            val bb = ByteBuffer.wrap(out)
            var got = 0
            while (got < len) {
                val n = ch.read(bb)
                if (n <= 0) {
                    ioError = true
                    return null
                }
                got += n
            }
            out
        } catch (_: Throwable) {
            ioError = true
            null
        }
    }

    fun header(pos: Long): LegacyHeader? {
        if (pos < 0L || pos >= size) return null
        val n = minOf(12L, size - pos).toInt()
        val b = read(pos, n) ?: return null
        val id = readEbmlVint(b, 0, n, true) ?: return null
        val sz = readEbmlVint(b, id.len, n, false) ?: return null
        val len = id.len + sz.len
        if (len > n) return null
        val body = pos + len.toLong()
        if (body < pos) return null
        if (sz.unknown) return LegacyHeader(id.value, 0L, len, true, body, size)
        if (sz.value < 0L || sz.value > size - body) return null
        return LegacyHeader(id.value, sz.value, len, false, body, body + sz.value)
    }

    // L6: structural unknown-size cluster boundary walk. Returns boundary offset, -1 when none,
    // Long.MIN_VALUE on I/O, -2 when an unprovable/unknown-size child is encountered.
    fun findNextCluster(from: Long, limit: Long): Long {
        if (from < 0L || limit > size) return -2L
        var pos = from
        var guard = 0
        while (pos < limit) {
            if (++guard > 200_000) return -2L
            val h = header(pos) ?: return if (ioError) Long.MIN_VALUE else -2L
            if (h.id == 0x1F43B675L) return pos
            if (h.unknown || h.end > limit || h.end <= pos) return -2L
            pos = h.end
        }
        return -1L
    }
}

private fun legacyErr(rd: LegacyReader, rc: Int = PROBE_INVALID): Int = if (rd.ioError) PROBE_IO else rc

private fun parseLegacyInfo(body: ByteArray, meta: MutableState<LegacyWebmMeta>, durationState: LegacyInfoState): Int {
    var p = 0
    val limit = body.size
    durationState.timecodeScale = 1_000_000L
    durationState.durationUnits = 0.0
    durationState.haveDuration = false
    while (p < limit) {
        val ch = readEbmlEl(body, p, limit, limit.toLong(), false) ?: return PROBE_INVALID
        if (ch.unknown) return PROBE_INVALID
        when (ch.id) {
            0x2AD7B1L -> {
                val v = ebmlUInt(body, ch.bodyStart, ch.bodyEnd) ?: return PROBE_INVALID
                if (v <= 0L) return PROBE_INVALID
                durationState.timecodeScale = v
            }
            0x4489L -> {
                val v = ebmlFloat(body, ch.bodyStart, ch.bodyEnd) ?: return PROBE_INVALID
                if (!v.isFinite() || v < 0.0) return PROBE_INVALID
                durationState.durationUnits = v
                durationState.haveDuration = true
            }
        }
        p = ch.next
    }
    return PROBE_OK
}

private class LegacyInfoState {
    var timecodeScale: Long = 1_000_000L
    var durationUnits: Double = 0.0
    var haveDuration: Boolean = false
}

private class MutableState<T>(var value: T)

private fun parseLegacyTracks(body: ByteArray, out: MutableState<LegacyWebmMeta>): Int {
    val limit = body.size
    var p = 0
    var count = 0
    var trackNumber = 0L
    var channels = 0
    var preSkip = 0
    while (p < limit) {
        val tr = readEbmlEl(body, p, limit, limit.toLong(), false) ?: return PROBE_INVALID
        if (tr.unknown) return PROBE_INVALID
        if (tr.id == 0xAEL) {
            count++
            var trackType = -1L
            var codec = ""
            var priv: ByteArray? = null
            var number = 0L
            var q = tr.bodyStart
            while (q < tr.bodyEnd) {
                val ch = readEbmlEl(body, q, tr.bodyEnd, limit.toLong(), false) ?: return PROBE_INVALID
                if (ch.unknown) return PROBE_INVALID
                when (ch.id) {
                    0x83L -> trackType = ebmlUInt(body, ch.bodyStart, ch.bodyEnd) ?: return PROBE_INVALID
                    0x86L -> {
                        var cn = ch.bodyEnd
                        while (cn > ch.bodyStart && body[cn - 1] == 0.toByte()) cn--
                        codec = String(body, ch.bodyStart, cn - ch.bodyStart, Charsets.ISO_8859_1)
                    }
                    0x63A2L -> priv = body.copyOfRange(ch.bodyStart, ch.bodyEnd)
                    0xD7L -> number = ebmlUInt(body, ch.bodyStart, ch.bodyEnd) ?: return PROBE_INVALID
                }
                q = ch.next
            }
            if (trackType != 2L || codec != "A_OPUS") return PROBE_UNSUPPORTED
            val pv = priv ?: return PROBE_INVALID
            if (pv.size < 19 || String(pv, 0, 8, Charsets.ISO_8859_1) != "OpusHead") return PROBE_INVALID
            channels = pv[9].toInt() and 0xFF
            preSkip = (pv[10].toInt() and 0xFF) or ((pv[11].toInt() and 0xFF) shl 8)
            val mapping = pv[18].toInt() and 0xFF
            if (channels !in 1..2 || mapping != 0) return PROBE_UNSUPPORTED
            if (number <= 0L) return PROBE_INVALID
            trackNumber = number
        }
        p = tr.next
    }
    if (count != 1) return PROBE_UNSUPPORTED
    out.value = out.value.copy(trackNumber = trackNumber, channels = channels, preSkip = preSkip)
    return PROBE_OK
}

internal fun validateLegacyBlock(buf: ByteArray, start: Int, end: Int, trackNumber: Long): Boolean {
    if (start < 0 || end > buf.size || start >= end) return false
    var p = start
    val tv = readEbmlVint(buf, p, end, false) ?: return false
    if (tv.unknown || tv.value != trackNumber) return false
    p += tv.len
    if (p + 3 > end) return false
    val flags = buf[p + 2].toInt() and 0xFF
    p += 3
    val lacing = (flags shr 1) and 3
    val payload = end - p
    if (payload <= 0 || payload > 1_048_576) return false
    if (lacing == 0) return true
    if (p >= end) return false
    val count = (buf[p].toInt() and 0xFF) + 1
    p++
    if (p >= end) return false
    // M9: a lacing flag with declared frame count 1 is malformed/ambiguous.
    if (count <= 1) return false
    // RFC 9559 Matroska lacing: 1 = Xiph, 2 = fixed-size, 3 = EBML-sized.
    if (lacing == 2) {
        val total = end - p
        if (total < count || total % count != 0) return false
        return total / count > 0
    }
    if (lacing == 1) {
        var sizes = 0L
        for (i in 0 until count - 1) {
            var s = 0L
            var done = false
            while (p < end) {
                val v = buf[p++].toInt() and 0xFF
                s += v
                if (v != 255) { done = true; break }
            }
            if (!done || s <= 0L) return false
            sizes += s
        }
        if (sizes >= (end - p).toLong()) return false
        return true
    }
    if (lacing == 3) {
        // EBML lacing: first size unsigned, subsequent sizes are signed deltas around the bias.
        val total = end - p
        if (total <= 0) return false
        var sizes = 0L
        var prevSize = 0L
        for (i in 0 until count - 1) {
            val v = readEbmlLaceVint(buf, p, end) ?: return false
            if (v.len < 1 || v.len > 8) return false
            p += v.len
            val size = if (i == 0) {
                v.value
            } else {
                val bias = (1L shl (7 * v.len - 1)) - 1L
                val delta = v.value - bias
                if (delta > 0L && prevSize > Long.MAX_VALUE - delta) return false
                if (delta < 0L && prevSize < Long.MIN_VALUE - delta) return false
                prevSize + delta
            }
            if (size <= 0L || size > total.toLong()) return false
            prevSize = size
            if (sizes > total.toLong() - size) return false
            sizes += size
        }
        if (sizes >= (end - p).toLong()) return false
        return true
    }
    return false
}

private fun validateLegacyCluster(rd: LegacyReader, start: Long, end: Long, trackNumber: Long): Int {
    val len = end - start
    if (len <= 0L || len > 16L * 1024 * 1024) return PROBE_INVALID
    val data = rd.read(start, len.toInt()) ?: return legacyErr(rd)
    val cluster = readEbmlEl(data, 0, data.size, data.size.toLong(), false) ?: return PROBE_INVALID
    if (cluster.id != 0x1F43B675L) return PROBE_INVALID
    var blocks = 0
    var q = cluster.bodyStart
    while (q < cluster.bodyEnd) {
        val ch = readEbmlEl(data, q, cluster.bodyEnd, data.size.toLong(), false) ?: return PROBE_INVALID
        if (ch.unknown) return PROBE_INVALID
        when (ch.id) {
            0xA3L -> {
                if (!validateLegacyBlock(data, ch.bodyStart, ch.bodyEnd, trackNumber)) return PROBE_INVALID
                blocks++
            }
            0xA0L -> {
                var bq = ch.bodyStart
                var sawBlock = false
                while (bq < ch.bodyEnd) {
                    val gc = readEbmlEl(data, bq, ch.bodyEnd, data.size.toLong(), false) ?: return PROBE_INVALID
                    if (gc.unknown) return PROBE_INVALID
                    if (gc.id == 0xA1L) {
                        if (!validateLegacyBlock(data, gc.bodyStart, gc.bodyEnd, trackNumber)) return PROBE_INVALID
                        sawBlock = true
                        blocks++
                    }
                    bq = gc.next
                }
                if (!sawBlock) return PROBE_INVALID
            }
        }
        q = ch.next
    }
    return if (blocks > 0) PROBE_OK else PROBE_INVALID
}

// Bounded structural scan: no decoder call (a stale DLL's host API can hang or replace errors with
// silence). Explicit limitations: Opus payload damage with valid framing and lacing TOC errors beyond
// bounds. Desktop callers supply a pinned private-file handle lease (linkCount == 1, no reparse/cloud,
// ancestor chain held) around this call, so hardlink/parent-swap provenance is proven before entry;
// delayed first packets and valid short/silent streams are accepted structurally.
private fun scanLegacyWebm(rd: LegacyReader): LegacyWebmMeta {
    val ebml = rd.header(0) ?: return LegacyWebmMeta(legacyErr(rd))
    if (ebml.id != 0x1A45DFA3L || ebml.unknown || ebml.size > (1L shl 20)) return LegacyWebmMeta(PROBE_INVALID)
    val seg = rd.header(ebml.end) ?: return LegacyWebmMeta(legacyErr(rd))
    if (seg.id != 0x18538067L) return LegacyWebmMeta(PROBE_INVALID)
    val segData = seg.bodyStart
    val segEnd = if (seg.unknown) rd.size else seg.end
    if (segEnd > rd.size || segEnd < segData) return LegacyWebmMeta(PROBE_INVALID)
    val info = LegacyInfoState()
    var meta = LegacyWebmMeta(PROBE_OK)
    var haveInfo = false
    var haveTracks = false
    var beforeCluster = true
    var firstSpan: Pair<Long, Long>? = null
    var lastSpan: Pair<Long, Long>? = null
    fun noteSpan(a: Long, b: Long) {
        val sp = a to b
        if (firstSpan == null) firstSpan = sp
        lastSpan = sp
    }
    var pos = segData
    var children = 0
    while (pos < segEnd) {
        if (++children > 200_000) return LegacyWebmMeta(PROBE_INVALID)
        val h = rd.header(pos) ?: return LegacyWebmMeta(legacyErr(rd))
        if (h.unknown && h.id != 0x1F43B675L) return LegacyWebmMeta(PROBE_INVALID)
        if (!h.unknown && (h.end > segEnd || h.end <= pos)) return LegacyWebmMeta(PROBE_INVALID)
        if (h.id == 0x1F43B675L) {
            beforeCluster = false
            if (!haveTracks) return LegacyWebmMeta(PROBE_INVALID)
            if (h.unknown) {
                val next = rd.findNextCluster(h.bodyStart, segEnd)
                if (next == Long.MIN_VALUE) return LegacyWebmMeta(PROBE_IO)
                if (next == -2L) return LegacyWebmMeta(PROBE_INVALID)
                if (next == -1L) {
                    noteSpan(pos, segEnd)
                    pos = segEnd
                } else {
                    if (next <= h.bodyStart) return LegacyWebmMeta(PROBE_INVALID)
                    noteSpan(pos, next)
                    pos = next
                }
            } else {
                noteSpan(pos, h.end)
                pos = h.end
            }
            continue
        }
        when (h.id) {
            0x1549A966L -> {
                if (!beforeCluster || h.size <= 0 || h.size > (1L shl 20)) return LegacyWebmMeta(PROBE_INVALID)
                val body = rd.read(h.bodyStart, h.size.toInt()) ?: return LegacyWebmMeta(legacyErr(rd))
                val rc = parseLegacyInfo(body, MutableState(meta), info)
                if (rc != PROBE_OK) return LegacyWebmMeta(rc)
                haveInfo = true
            }
            0x1654AE6BL -> {
                if (!beforeCluster || h.size <= 0 || h.size > (4L shl 20)) return LegacyWebmMeta(PROBE_INVALID)
                val body = rd.read(h.bodyStart, h.size.toInt()) ?: return LegacyWebmMeta(legacyErr(rd))
                val state = MutableState(meta)
                val rc = parseLegacyTracks(body, state)
                if (rc != PROBE_OK) return LegacyWebmMeta(rc)
                meta = state.value
                haveTracks = true
            }
            0x18538067L -> return LegacyWebmMeta(PROBE_INVALID)
            else -> {}
        }
        pos = h.end
    }
    // L6: missing Info is accepted with default TimecodeScale (matches shared reader/probe); Tracks required.
    if (!haveTracks) return LegacyWebmMeta(PROBE_INVALID)
    val fs = firstSpan ?: return LegacyWebmMeta(PROBE_INVALID)
    val ls = lastSpan ?: return LegacyWebmMeta(PROBE_INVALID)
    val firstRc = validateLegacyCluster(rd, fs.first, fs.second, meta.trackNumber)
    if (firstRc != PROBE_OK) return LegacyWebmMeta(firstRc)
    if (ls != fs) {
        val lastRc = validateLegacyCluster(rd, ls.first, ls.second, meta.trackNumber)
        if (lastRc != PROBE_OK) return LegacyWebmMeta(lastRc)
    }
    @Suppress("UNUSED_VARIABLE")
    val unusedInfo = haveInfo
    var frames48 = 0L
    if (info.haveDuration && info.durationUnits > 0.0) {
        val durMsD = info.durationUnits * info.timecodeScale.toDouble() / 1.0e6
        if (durMsD.isFinite() && durMsD > 0.0) {
            val durMs = minOf(durMsD.toLong(), 24L * 3600 * 1000)
            frames48 = durMs * 48
        }
    }
    return meta.copy(rc = PROBE_OK, frames48 = frames48)
}

private fun rejectAncestorLinks(file: Path, trustedRoot: Path): Boolean {
    try {
        val root = trustedRoot.toAbsolutePath().normalize()
        val target = file.toAbsolutePath().normalize()
        if (!target.startsWith(root) || target == root) return false
        val fsRoot = target.root ?: return false
        fun checkDir(p: Path): Boolean {
            val at = Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            // Windows junctions are reported as isOther (not isSymbolicLink) by Java NIO.
            return at.isDirectory && !at.isSymbolicLink && !at.isOther && !Files.isSymbolicLink(p)
        }
        if (!checkDir(fsRoot)) return false
        var cur = fsRoot
        for (name in fsRoot.relativize(root)) {
            if (name.toString() == "..") return false
            cur = cur.resolve(name)
            if (!checkDir(cur)) return false
        }
        val parent = target.parent ?: return false
        if (!parent.startsWith(cur)) return false
        for (name in cur.relativize(parent)) {
            val s = name.toString()
            if (s == "." || s == "..") return false
            cur = cur.resolve(name)
            if (!checkDir(cur)) return false
        }
        return true
    } catch (_: Throwable) {
        return false
    }
}

private fun legacyHardlinkUnsafe(file: Path): Boolean {
    return try {
        val v = Files.getAttribute(file, "unix:nlink", LinkOption.NOFOLLOW_LINKS)
        v is Number && v.toLong() > 1L
    } catch (_: Throwable) {
        false
    }
}

// Fixed-path stale-DLL validation: bounded structural EBML/WebM check only (R19). It never calls the old
// hostTrackDecode/first-missing loop and never trusts a stale decoder's silence substitution. H8: only
// permitted under a caller-supplied trusted private staging root; hardlinks remain unprovable on platforms
// without a link-count attribute (F must supply staging provenance/identity).
private fun legacyWebmProbe(file: Path, rawPath: String, expectedBytes: Long, trustedRoot: Path?): CachedAudioProbe {
    @Suppress("UNUSED_VARIABLE")
    val ignored = rawPath
    if (trustedRoot == null) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
    var channel: SeekableByteChannel? = null
    try {
        if (!rejectAncestorLinks(file, trustedRoot)) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        val attrs = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.isOther) {
            return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        }
        if (legacyHardlinkUnsafe(file)) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        val size = attrs.size()
        if (size <= 0 || size > PROBE_MAX_BYTES) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        if (size != expectedBytes) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        val ch = Files.newByteChannel(
            file,
            setOf<OpenOption>(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS),
        )
        channel = ch
        if (ch.size() != expectedBytes) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        // H8: reopen identity check on the opened handle path (same-size replacement between stat and open).
        val attrsAfter = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attrsAfter.isRegularFile || attrsAfter.isSymbolicLink || attrsAfter.isOther ||
            attrsAfter.size() != expectedBytes || attrsAfter.fileKey() != attrs.fileKey()
        ) {
            return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        }
        if (!rejectAncestorLinks(file, trustedRoot)) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        val rd = LegacyReader(ch, size)
        val magic = rd.read(0L, minOf(8L, size).toInt()) ?: return CachedAudioProbe(0, 0, 0, 0, legacyErr(rd))
        if (magic.size < 8) return CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        val isEbml = magic[0] == 0x1A.toByte() && magic[1] == 0x45.toByte() &&
            magic[2] == 0xDF.toByte() && magic[3] == 0xA3.toByte()
        if (!isEbml) {
            val t = String(magic, 4, 4, Charsets.ISO_8859_1)
            val iso = t == "ftyp" || t == "free" || t == "skip" || t == "styp" || t == "sidx"
            return CachedAudioProbe(0, 0, 0, 0, if (iso) PROBE_RUNTIME_MISSING else PROBE_INVALID)
        }
        val meta = scanLegacyWebm(rd)
        if (meta.rc != PROBE_OK) return CachedAudioProbe(0, 0, 0, 0, meta.rc)
        return CachedAudioProbe(WEBM_OPUS, 48_000, meta.channels, meta.frames48, PROBE_OK)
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

internal fun probeCachedAudio(
    file: Path?,
    expectedBytes: Long,
    backend: DecoderProbeBackend,
    trustedRoot: Path? = null,
): CachedAudioProbe {
    val bad = CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
    try {
        if (file == null || expectedBytes <= 0 || expectedBytes > PROBE_MAX_BYTES) return bad
        val rawPath = normalizePrivatePath(file) ?: return bad
        if (backend.disabled) {
            return legacyWebmProbe(file, rawPath, expectedBytes, trustedRoot)
        }
        // M-A: do not call Files.readAttributes before native probe; Java would traverse an ancestor junction
        // before native checks OPEN_REPARSE_POINT handles/identity. Native also checks regular file/size.
        val out = LongArray(4)
        val rc = backend.probe(rawPath, expectedBytes, out)
        if (rc == PROBE_SYMBOL_MISSING) {
            return legacyWebmProbe(file, rawPath, expectedBytes, trustedRoot)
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
