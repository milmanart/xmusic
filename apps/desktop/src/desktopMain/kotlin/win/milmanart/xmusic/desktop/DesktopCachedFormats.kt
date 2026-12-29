package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.audio.ADTS_LC
import win.milmanart.xmusic.audio.CachedAudioProbe
import win.milmanart.xmusic.audio.FLAC
import win.milmanart.xmusic.audio.MP3
import win.milmanart.xmusic.audio.MP4_HE
import win.milmanart.xmusic.audio.MP4_LC
import win.milmanart.xmusic.audio.OGG_OPUS
import win.milmanart.xmusic.audio.OGG_VORBIS
import win.milmanart.xmusic.audio.PROBE_INVALID
import win.milmanart.xmusic.audio.PROBE_IO
import win.milmanart.xmusic.audio.PROBE_OK
import win.milmanart.xmusic.audio.PROBE_RUNTIME_MISSING
import win.milmanart.xmusic.audio.PROBE_UNSUPPORTED
import win.milmanart.xmusic.audio.WAV
import win.milmanart.xmusic.audio.WEBM_OPUS
import win.milmanart.xmusic.audio.probeCachedAudio
import win.milmanart.xmusic.innertube.AudioFormat
import win.milmanart.xmusic.innertube.StreamSupport
import win.milmanart.xmusic.tr
import java.nio.file.Path

/**
 * Typed internal outcome of validating a private cached audio file. The public [inspectCached] collapses failures
 * to null; the store keeps the distinction between an invalid file (safe to replace) and a temporarily unavailable
 * decoder/runtime (keep the saved copy, publish it as unavailable, retry after support returns).
 */
internal enum class CachedFormatFailure {
    INVALID,
    UNSUPPORTED,
    RUNTIME_MISSING,
    IO,
    MASK_OFF,
    KIND_MISMATCH,
    FORMAT_MISMATCH,
    BAD_PROBE,
    PROBE_FAILED,
    ;

    val isTemporarilyUnsupported: Boolean
        get() = this == UNSUPPORTED || this == RUNTIME_MISSING || this == IO || this == MASK_OFF
}

/** Probe evidence retained alongside a valid cached format (kind, source rate, channels, 48 kHz frames). */
internal data class CachedProbeEvidence(
    val kind: Int,
    val rate: Int,
    val channels: Int,
    val frames48: Long,
)

internal sealed interface CachedInspectResult {
    data class Valid(
        val format: AudioFormat,
        val evidence: CachedProbeEvidence? = null,
        val legacy: Boolean = false,
    ) : CachedInspectResult

    data class Failed(val reason: CachedFormatFailure) : CachedInspectResult
}

/** One canonical §1.3 wire pair and the native decoder/probe bit that proves it. */
internal data class CachedFormatKind(
    val kind: Int,
    val codec: String,
    val container: String,
    val profile: String,
)

internal val CACHED_FORMAT_KINDS: List<CachedFormatKind> = listOf(
    CachedFormatKind(WEBM_OPUS, "opus", "webm", ""),
    CachedFormatKind(MP4_LC, "aac", "mp4", "lc"),
    CachedFormatKind(MP4_HE, "aac", "mp4", "he"),
    CachedFormatKind(ADTS_LC, "aac", "adts", "lc"),
    CachedFormatKind(WAV, "pcm", "wav", ""),
    CachedFormatKind(FLAC, "flac", "flac", ""),
    CachedFormatKind(MP3, "mp3", "mp3", ""),
    CachedFormatKind(OGG_OPUS, "opus", "ogg", ""),
    CachedFormatKind(OGG_VORBIS, "vorbis", "ogg", ""),
)

/** Actual supported 3b decoder matrix promised by the desktop build; optional HE is never part of it. */
internal val DESKTOP_3B_SUPPORTED_KINDS: Set<Int> = setOf(
    WEBM_OPUS, MP4_LC, ADTS_LC, WAV, FLAC, MP3, OGG_OPUS, OGG_VORBIS,
)

/** Backwards-compatible name for the expanded supported 3b baseline (HE remains optional and separately labeled). */
internal val DESKTOP_3A_BASELINE_KINDS: Set<Int> = DESKTOP_3B_SUPPORTED_KINDS

internal fun cachedFormatForKind(kind: Int): CachedFormatKind? = CACHED_FORMAT_KINDS.firstOrNull { it.kind == kind }

/** Canonicalizes codec/container/profile and rejects missing, contradictory or out-of-range evidence. */
internal fun normalizeStoredAudioFormat(format: AudioFormat): AudioFormat? {
    if (format.itag < 0 || format.kbps < 0 || format.sampleRateHz < 0) return null
    val codec = format.codec.trim().lowercase()
    val container = format.container.trim().lowercase()
    val profile = format.profile.trim().lowercase()
    val kind = CACHED_FORMAT_KINDS.firstOrNull {
        it.codec == codec && it.container == container && it.profile == profile
    } ?: return null
    return format.copy(codec = kind.codec, container = kind.container, profile = kind.profile)
}

internal fun cachedKindForFormat(format: AudioFormat): Int? {
    val normalized = normalizeStoredAudioFormat(format) ?: return null
    return CACHED_FORMAT_KINDS.firstOrNull {
        it.codec == normalized.codec && it.container == normalized.container && it.profile == normalized.profile
    }?.kind
}

/** Required decoder bit for a stored format; null format keeps the validated legacy WebM/Opus default. */
internal fun formatRequiredKind(format: AudioFormat?): Int? {
    if (format == null) return WEBM_OPUS
    return cachedKindForFormat(format)
}

internal fun isFormatUnavailable(format: AudioFormat?, mask: Int): Boolean {
    val kind = formatRequiredKind(format) ?: return true
    return (mask and kind) == 0
}

/**
 * Validates [path] (which must already be a staged private regular file of exactly [bytes]) through [probe] and
 * the active decoder [mask]. Never infers a format from an extension, file name, ftyp or requested itag: a valid
 * single probe bit, agreement with the stored/expected format/profile and an active mask bit are all required.
 */
internal fun inspectCached(
    path: Path,
    bytes: Long,
    expected: AudioFormat?,
    mask: Int,
    probe: (Path, Long) -> CachedAudioProbe,
): AudioFormat? = (inspectCachedDetailed(path, bytes, expected, mask, probe) as? CachedInspectResult.Valid)?.format

/**
 * Canonical path for the native probe without resolving the candidate leaf (and thus without erasing
 * final/intermediate link evidence). When [trustedRoot] is supplied only that root is normalized via
 * toRealPath() (fixing 8.3 short staging-root aliases) and the original child components are kept.
 */
internal fun canonicalProbePath(path: Path, trustedRoot: Path? = null): Path {
    val normalized = path.toAbsolutePath().normalize()
    if (trustedRoot != null) {
        val root = trustedRoot.toAbsolutePath().normalize()
        if (normalized.startsWith(root)) {
            val realRoot = runCatching { root.toRealPath() }.getOrElse { root }
            val relative = runCatching { root.relativize(normalized) }.getOrNull()
            if (relative != null && relative.nameCount > 0) return realRoot.resolve(relative)
            return realRoot
        }
    }
    // No filesystem lookup here: resolving the parent by path would follow a link before the probe's
    // containment checks. Callers with a trusted private root pass it explicitly; others keep the normalized path.
    return normalized
}

/** Public entry point using the native xcore cached-file probe (injected probe used by tests/internal callers). */
fun inspectCached(path: Path, bytes: Long, expected: AudioFormat?, mask: Int): AudioFormat? =
    inspectCached(path, bytes, expected, mask) { file, length -> probeCachedAudio(canonicalProbePath(file), length) }

internal fun inspectCachedDetailed(
    path: Path,
    bytes: Long,
    expected: AudioFormat?,
    mask: Int,
    probe: (Path, Long) -> CachedAudioProbe,
): CachedInspectResult {
    if (bytes <= 0L) return CachedInspectResult.Failed(CachedFormatFailure.INVALID)
    val expectedNormalized = if (expected != null) {
        normalizeStoredAudioFormat(expected) ?: return CachedInspectResult.Failed(CachedFormatFailure.FORMAT_MISMATCH)
    } else null
    val expectedKind = expectedNormalized?.let { cachedKindForFormat(it) }
    if (expectedKind != null && (mask and expectedKind) == 0) {
        return CachedInspectResult.Failed(CachedFormatFailure.MASK_OFF)
    }
    val result = try {
        probe(path, bytes)
    } catch (t: LinkageError) {
        return CachedInspectResult.Failed(CachedFormatFailure.RUNTIME_MISSING)
    } catch (_: Throwable) {
        return CachedInspectResult.Failed(CachedFormatFailure.PROBE_FAILED)
    }
    if (result.error != PROBE_OK) {
        val reason = when (result.error) {
            PROBE_INVALID -> CachedFormatFailure.INVALID
            PROBE_UNSUPPORTED -> CachedFormatFailure.UNSUPPORTED
            PROBE_RUNTIME_MISSING -> CachedFormatFailure.RUNTIME_MISSING
            PROBE_IO -> CachedFormatFailure.IO
            else -> CachedFormatFailure.INVALID
        }
        // No secondary legacy/header fallback here: generic runtime-missing (OOM, MF loss, portable stub)
        // must stay temporarily unavailable. Confirmed missing-symbol structural fallback lives only in the
        // native probe backend and requires the pinned private staging lease supplied by DesktopDownloads.
        return CachedInspectResult.Failed(reason)
    }
    val kind = result.kind
    val pair = cachedFormatForKind(kind)
        ?: return CachedInspectResult.Failed(CachedFormatFailure.BAD_PROBE)
    if ((mask and kind) == 0) return CachedInspectResult.Failed(CachedFormatFailure.MASK_OFF)
    val evidence = CachedProbeEvidence(
        kind = kind,
        rate = result.rate,
        channels = result.channels,
        frames48 = result.frames48,
    )
    if (expectedNormalized != null) {
        if (expectedKind != kind) return CachedInspectResult.Failed(CachedFormatFailure.KIND_MISMATCH)
        return CachedInspectResult.Valid(expectedNormalized, evidence = evidence)
    }
    return CachedInspectResult.Valid(
        AudioFormat(
            codec = pair.codec,
            container = pair.container,
            itag = 0,
            kbps = 0,
            sampleRateHz = if (result.rate > 0) result.rate else 0,
            profile = pair.profile,
        ),
        evidence = evidence,
    )
}

/**
 * Legacy header-only WebM/Opus validation for the synthetic/legacy seam. [header] must be read through a
 * verified private-file lease by the caller; this helper never opens a path itself.
 */
internal fun inspectLegacyWebmHeader(header: ByteArray, expected: AudioFormat, mask: Int): CachedInspectResult {
    if ((mask and WEBM_OPUS) == 0) return CachedInspectResult.Failed(CachedFormatFailure.MASK_OFF)
    val normalized = normalizeStoredAudioFormat(expected)
        ?: return CachedInspectResult.Failed(CachedFormatFailure.FORMAT_MISMATCH)
    if (cachedKindForFormat(normalized) != WEBM_OPUS) {
        return CachedInspectResult.Failed(CachedFormatFailure.KIND_MISMATCH)
    }
    return if (isOpusWebmHeader(header)) {
        CachedInspectResult.Valid(normalized, legacy = true)
    } else {
        CachedInspectResult.Failed(CachedFormatFailure.INVALID)
    }
}

internal fun desktopFormatLabel(kind: Int): String = when (kind) {
    WEBM_OPUS -> "WebM/Opus"
    MP4_LC -> "MP4/AAC"
    MP4_HE -> "MP4/AAC HE"
    ADTS_LC -> "ADTS/AAC"
    WAV -> "PCM (WAV)"
    FLAC -> "FLAC"
    MP3 -> "MP3"
    OGG_OPUS -> "Opus (Ogg)"
    OGG_VORBIS -> "Vorbis (Ogg)"
    else -> "Audio"
}

internal fun desktopActualFormatKinds(mask: Int): List<CachedFormatKind> =
    CACHED_FORMAT_KINDS.filter { (mask and it.kind) != 0 }

internal fun desktopFormatLabels(mask: Int, adapterAvailable: Boolean): List<String> =
    if (!adapterAvailable) emptyList() else desktopActualFormatKinds(mask).map { desktopFormatLabel(it.kind) }

internal fun desktopSupportedDetail(mask: Int): String =
    desktopActualFormatKinds(mask).joinToString(", ") { desktopFormatLabel(it.kind) }

internal fun missingBaselineKinds(mask: Int): List<CachedFormatKind> =
    CACHED_FORMAT_KINDS.filter { it.kind in DESKTOP_3A_BASELINE_KINDS && (mask and it.kind) == 0 }

internal fun missingLocalFormatKinds(mask: Int): List<CachedFormatKind> =
    missingBaselineKinds(mask).filter { (it.kind and (ADTS_LC or WAV or FLAC or MP3 or OGG_OPUS or OGG_VORBIS)) != 0 }

internal fun desktopBaselineComplete(mask: Int): Boolean = missingBaselineKinds(mask).isEmpty()

/**
 * Localized reduced-format notice; null when the full supported 3b baseline is available (or the legacy seam is
 * active). Stream-only loss keeps the dedicated AAC message; missing local decoders are reported separately.
 */
internal fun desktopFormatNotice(mask: Int, adapterAvailable: Boolean): String? {
    if (!adapterAvailable) return null
    val missing = missingBaselineKinds(mask)
    if (missing.isEmpty()) return null
    val webmOk = (mask and WEBM_OPUS) != 0
    if (missing.size == 1 && missing.single().kind == MP4_LC && webmOk) {
        return tr("AAC недоступен. Для потоков используется WebM/Opus", "AAC unavailable. Streams use WebM/Opus")
    }
    val missingLocal = missingLocalFormatKinds(mask)
    val streamMissing = missing.filter { it.kind !in missingLocal.map { local -> local.kind }.toSet() }
    val streamLabels = streamMissing.joinToString(", ") { desktopFormatLabel(it.kind) }
    val localLabels = missingLocal.joinToString(", ") { desktopFormatLabel(it.kind) }
    return when {
        streamLabels.isNotEmpty() && localLabels.isNotEmpty() ->
            tr(
                "Недоступные форматы: $streamLabels; локальные декодеры: $localLabels",
                "Unavailable formats: $streamLabels; local decoders: $localLabels",
            )
        localLabels.isNotEmpty() ->
            tr("Недоступные локальные декодеры: $localLabels", "Unavailable local decoders: $localLabels")
        else -> tr("Недоступные форматы: $streamLabels", "Unavailable formats: $streamLabels")
    }
}

/** Stream support bits come only from real mask bits; HE stays false unless the native mask proved it. */
internal fun streamSupportForMask(mask: Int): StreamSupport = StreamSupport(
    aacLc = (mask and MP4_LC) != 0,
    heAac = (mask and MP4_HE) != 0,
)
