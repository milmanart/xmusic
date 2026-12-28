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
    val networkFallback: Boolean = false,
    val issue: SaveIssue? = null,
)
