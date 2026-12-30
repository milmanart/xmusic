package win.milmanart.xmusic.player

import win.milmanart.xmusic.innertube.AudioFormat
import win.milmanart.xmusic.innertube.FileIdentity

data class DownloadedStream(
    val bytes: Long,
    val format: AudioFormat,
    val identity: FileIdentity? = null,
)

enum class FolderStatus { NONE, SCANNING, READY, PARTIAL, UNAVAILABLE, BLOCKED }

enum class SaveIssue { NO_MATCH, AMBIGUOUS, UNSUPPORTED, RUNTIME, INVALID, SPACE, IO, NETWORK }

data class FolderState(
    val name: String? = null,
    val status: FolderStatus = FolderStatus.NONE,
    /** Effective hybrid consent (network routing may use the fallback only while this is true). */
    val networkFallback: Boolean = false,
    val issue: SaveIssue? = null,
    /** Last requested hybrid consent, including a grant still awaiting durable persistence. */
    val networkFallbackRequested: Boolean = networkFallback,
)
