package win.milmanart.xmusic.player

import win.milmanart.xmusic.innertube.FileIdentity

/**
 * Per-selection recovery bookkeeping. It is kept across `startAt` replacements for the same logical
 * selection (requality, same-file refresh, changed representation) and reset only when the current
 * selection/occurrence actually changes.
 */
data class RecoveryState(
    val tried: Set<FileIdentity> = emptySet(),
    val switched: Int = 0,
    val localBypassed: Boolean = false,
)

/** At most two changed representations may be opened for one selection. */
const val MAX_RECOVERY_SWITCHES = 2

/**
 * Typed loader/open failures. Their messages are bounded safe codes only; no URL, path, response
 * body or arbitrary exception text is ever carried here.
 */
sealed class StreamFailure(code: String, cause: Throwable? = null) : Exception(code, cause) {
    /** The representation itself is unusable (bad container, decoder error, mismatched byte range). */
    class InvalidRepresentation(code: String = "invalid_representation", cause: Throwable? = null) :
        StreamFailure(code, cause)

    /** Transport retries and the no-progress budget for the current representation were exhausted. */
    class TransportExhausted(code: String = "transport_exhausted", cause: Throwable? = null) :
        StreamFailure(code, cause)

    /** Same-file URL refresh was refused or could not be completed within its bounded budget. */
    class RefreshExhausted(val identity: FileIdentity) : StreamFailure("refresh_exhausted")

    /** A resolution/refresh completed after its session/support stamp had changed. */
    class StaleResult : StreamFailure("stale_result")

    /** Reading/feeding the private offline copy failed (may be bypassed once for ordinary playback). */
    class LocalRead(cause: Throwable? = null) : StreamFailure("local_read_failed", cause)

    /** Creating/initializing the local decoder representation failed. */
    class LocalPlayback(cause: Throwable? = null) : StreamFailure("local_playback_failed", cause)
}

/** The requested offline copy does not exist in a local-only (downloads) playback context. */
internal class LocalCopyMissingException : Exception("local_copy_missing")

/** Opening the local OfflineFile itself failed; carries only an optional bounded legacy code token. */
internal class LocalOpenFailedException(val safeToken: String?, cause: Throwable? = null) :
    Exception(safeToken ?: "local_open_failed", cause)

/** A resolution/refresh result was rejected because the session/support stamp changed while suspended. */
internal class StaleOpenException : Exception("stale_open")

/**
 * Bounded safe ASCII code token: lowercase letters/digits/space/underscore/hyphen, at most 32 chars.
 * Used only for local host exceptions that already carry short codes; never for raw errors/URLs.
 */
internal fun boundedSafeToken(raw: String?): String? {
    val text = raw?.trim() ?: return null
    if (text.isEmpty() || text.length > 32) return null
    if (text.first() !in 'a'..'z') return null
    for (ch in text) {
        if (ch in 'a'..'z' || ch in '0'..'9' || ch == ' ' || ch == '_' || ch == '-') continue
        return null
    }
    return text
}
