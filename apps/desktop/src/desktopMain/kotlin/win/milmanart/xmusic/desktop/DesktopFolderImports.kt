package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.innertube.AudioFormat
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.FolderState
import win.milmanart.xmusic.player.FolderStatus
import win.milmanart.xmusic.player.SaveIssue
import java.nio.file.Path

/** Local folder imports reserve 32 MiB of free disk space on top of the copied bytes. */
internal const val LOCAL_IMPORT_HEADROOM_BYTES: Long = 32L * 1024 * 1024

/** The in-memory folder index is refreshed by a save when it is older than 5 minutes. */
internal const val FOLDER_INDEX_FRESHNESS_MS: Long = 5L * 60L * 1000L

/** Only the sanitized basename is ever exposed through FolderState. */
internal fun sanitizeFolderDisplayName(root: Path?): String? {
    if (root == null) return null
    val raw = try {
        root.fileName?.toString() ?: root.root?.toString() ?: root.toString()
    } catch (_: Throwable) {
        return null
    }
    val cleaned = buildString(raw.length) {
        for (ch in raw) {
            if (ch < ' ' || ch == '\u007f' || ch == '/' || ch == '\\' || ch == ':') continue
            append(ch)
        }
    }.trim()
    if (cleaned.isEmpty()) return null
    return if (cleaned.length > 80) cleaned.substring(0, 80) else cleaned
}

internal fun buildFolderState(
    name: String?,
    status: FolderStatus,
    networkFallback: Boolean,
    issue: SaveIssue?,
    networkFallbackRequested: Boolean = networkFallback,
): FolderState = FolderState(
    name = name,
    status = status,
    networkFallback = networkFallback,
    issue = issue,
    networkFallbackRequested = networkFallbackRequested,
)

internal fun saveIssueForCachedFailure(reason: CachedFormatFailure): SaveIssue = when (reason) {
    CachedFormatFailure.INVALID,
    CachedFormatFailure.FORMAT_MISMATCH,
    CachedFormatFailure.KIND_MISMATCH,
    CachedFormatFailure.BAD_PROBE,
    CachedFormatFailure.PROBE_FAILED,
    -> SaveIssue.INVALID

    CachedFormatFailure.UNSUPPORTED,
    CachedFormatFailure.MASK_OFF,
    -> SaveIssue.UNSUPPORTED

    CachedFormatFailure.RUNTIME_MISSING -> SaveIssue.RUNTIME
    CachedFormatFailure.IO -> SaveIssue.IO
}

/**
 * Match/probe unsuitability that may use the network only with explicit hybrid consent:
 * missing/ambiguous matches, unsupported/runtime-unavailable codecs and malformed matched files.
 * Cancellation, stale root, lost permission, incomplete scans, I/O, space and network failures never fall back.
 */
internal fun folderIssueAllowsHybridFallback(issue: SaveIssue): Boolean = when (issue) {
    SaveIssue.NO_MATCH,
    SaveIssue.AMBIGUOUS,
    SaveIssue.UNSUPPORTED,
    SaveIssue.RUNTIME,
    SaveIssue.INVALID,
    -> true

    SaveIssue.SPACE,
    SaveIssue.IO,
    SaveIssue.NETWORK,
    -> false
}

/** Folder rows are always source "folder", itag 0, premium false, with the probe-reported stable format. */
internal fun folderRowFormat(format: AudioFormat): AudioFormat = format.copy(
    codec = format.codec.trim().lowercase(),
    container = format.container.trim().lowercase(),
    itag = 0,
    kbps = 0,
    profile = format.profile.trim().lowercase(),
)

/** Fills the catalog duration only when the catalog lacked one (durationMs <= 0) using probe frames at 48 kHz. */
internal fun fillCatalogSongDuration(song: Song, frames48: Long): Song {
    if (song.durationMs > 0L || frames48 <= 0L) return song
    val durationMs = (frames48 * 1000L + 24L) / 48_000L
    if (durationMs <= 0L) return song
    return song.copy(durationMs = durationMs)
}

internal sealed interface FolderPolicy {
    data class NoFolder(val networkAllowed: Boolean) : FolderPolicy
    data class Configured(val root: Path, val networkFallback: Boolean) : FolderPolicy
    data class Blocked(val issue: SaveIssue) : FolderPolicy
}

/**
 * Pure policy decision for a save route: blocked settings never silently mean network-only; no root means the
 * original network mode; a configured root prefers the folder and needs explicit consent for network fallback.
 */
internal fun evaluateFolderPolicy(
    blockedNoNetwork: Boolean,
    root: Path?,
    networkFallback: Boolean,
): FolderPolicy = when {
    blockedNoNetwork -> FolderPolicy.Blocked(SaveIssue.INVALID)
    root == null -> FolderPolicy.NoFolder(networkAllowed = true)
    else -> FolderPolicy.Configured(root, networkFallback)
}
