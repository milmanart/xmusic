package win.milmanart.xmusic.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.ktor.http.encodeURLParameter
import io.ktor.http.encodeURLPathPart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.innertube.TrackMedia
import win.milmanart.xmusic.tr

/** Hover time before a row or card warms the stream of its song (the player already dedupes repeated ids). */
internal const val TRACK_HOVER_WARM_DELAY_MS: Long = 230L

/** How a like mark is shown in the UI: unknown (`null`), liked, not liked, and whether a write is in flight. */
@Stable
internal data class TrackLikeUi(
    val liked: Boolean? = null,
    val pending: Boolean = false,
    val revision: Long = 0L,
)

/**
 * The single owner of track like/media state for the desktop UI (rows, expanded player and side pane).
 *
 * - one entry per videoId: unknown / liked / not liked, pending and a revision that invalidates late GETs;
 * - the cache is bounded (256 completed entries per account/session instance);
 * - simultaneous reads of the same id are deduplicated;
 * - writes are optimistic (every visible copy updates at once), block repeated clicks while pending, invalidate the
 *   library cache once on success, and roll back with one notice on failure;
 * - closing the instance (logout, 401, account/session replacement) cancels active requests and suppresses notices
 *   from the previous session.
 */
@Stable
internal class TrackInteractions(
    private val scope: CoroutineScope,
    private val readMedia: suspend (String) -> TrackMedia,
    private val writeLike: suspend (String, Boolean) -> Boolean,
    private val warm: (String) -> Unit = {},
    private val onNotice: (String) -> Unit = {},
    private val onLibraryInvalidated: () -> Unit = {},
    val signedIn: Boolean = true,
    val signInAction: (() -> Unit)? = null,
    private val warmAllowed: (String) -> Boolean = { true },
    private val maxCompletedEntries: Int = 256,
) {
    private data class Entry(
        val liked: Boolean? = null,
        val pending: Boolean = false,
        val revision: Long = 0L,
        val media: TrackMedia? = null,
    )

    private val entries = mutableStateMapOf<String, Entry>()
    private val completedOrder = ArrayDeque<String>()
    private val readJobs = mutableMapOf<String, Job>()
    private val writeJobs = mutableMapOf<String, Job>()
    private var closed = false

    fun likeState(videoId: String): TrackLikeUi {
        val e = entries[videoId]
        return TrackLikeUi(liked = e?.liked, pending = e?.pending ?: false, revision = e?.revision ?: 0L)
    }

    /** Cached media for panels/rows (null until read; metadata fallback is only for non-like fields). */
    fun media(videoId: String): TrackMedia? = entries[videoId]?.media

    /** Ask for the track's media/like state; repeated calls while a read is in flight are a no-op. */
    fun requestLike(videoId: String) = requestMedia(videoId)

    /** Explicit refresh of one track; deduplicated while a read is already in flight. */
    fun refreshLike(videoId: String) = requestMedia(videoId, force = true)

    fun requestMedia(videoId: String, force: Boolean = false) {
        if (closed) return
        val id = videoId.trim()
        if (id.isEmpty()) return
        val current = entries[id]
        if (!force && current?.media != null) return
        if (!force && current?.liked != null) return
        if (readJobs[id]?.isActive == true) return
        val startRevision = current?.revision ?: 0L
        // A GET started during a pending write must never overwrite the optimistic or committed mark even when the
        // success path keeps the same revision. Pending-at-start and pending-at-commit both invalidate the like part.
        val pendingAtStart = current?.pending == true
        val job = scope.launch {
            val loaded = try {
                readMedia(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (closed) return@launch
            if (loaded != null) {
                val now = entries[id]
                val nowRevision = now?.revision ?: 0L
                val pendingAtCommit = now?.pending == true
                val applyLike = nowRevision == startRevision && !pendingAtStart && !pendingAtCommit
                if (now != null && applyLike) {
                    val merged = now.copy(liked = loaded.liked, media = loaded)
                    entries[id] = merged
                    if (merged.liked != null) markCompleted(id)
                } else if (now != null) {
                    // A late/stale GET never overrides a choice the user already made; metadata may still attach.
                    val keepLiked = now.liked
                    entries[id] = now.copy(media = if (keepLiked != null) loaded.copy(liked = keepLiked) else loaded)
                } else if (applyLike) {
                    val merged = Entry(liked = loaded.liked, media = loaded)
                    entries[id] = merged
                    if (merged.liked != null) markCompleted(id)
                }
            }
            // Failure keeps the mark unknown and never turns it into "not liked"; no notice is shown for a read.
        }
        readJobs[id] = job
        job.invokeOnCompletion { if (readJobs[id] === job) readJobs.remove(id) }
    }

    /**
     * Toggles a known like mark. Unknown state is requested first by the caller and never assumed to be false;
     * pending writes block repeated clicks.
     */
    fun toggleLike(videoId: String) {
        if (closed) return
        val id = videoId.trim()
        if (id.isEmpty()) return
        val current = entries[id] ?: return
        val previous = current.liked ?: return
        if (current.pending) return
        val next = !previous
        val rev = current.revision + 1L
        entries[id] = current.copy(
            liked = next,
            pending = true,
            revision = rev,
            media = current.media?.copy(liked = next),
        )
        completedOrder.remove(id)
        val job = scope.launch {
            val ok = try {
                writeLike(id, next)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
            if (closed) return@launch
            val now = entries[id]
            if (now == null || now.revision != rev) return@launch
            if (ok) {
                entries[id] = now.copy(liked = next, pending = false, media = now.media?.copy(liked = next))
                markCompleted(id)
                onLibraryInvalidated()
            } else {
                entries[id] = now.copy(
                    liked = previous,
                    pending = false,
                    revision = now.revision + 1L,
                    media = now.media?.copy(liked = previous),
                )
                markCompleted(id)
                onNotice(tr("Не удалось изменить отметку", "Couldn't update the like"))
            }
        }
        writeJobs[id] = job
        job.invokeOnCompletion { if (writeJobs[id] === job) writeJobs.remove(id) }
    }

    fun promptSignIn() {
        if (!closed) signInAction?.invoke()
    }

    /** Warms a stream after a sustained hover, honouring current/remote/download guards supplied by the host. */
    fun warmTrack(videoId: String) {
        if (closed) return
        val id = videoId.trim()
        if (id.isEmpty()) return
        if (!warmAllowed(id)) return
        runCatching { warm(id) }
    }

    /** Cancels active reads/writes and drops the cache; late completions become no-ops and never toast. */
    fun close() {
        if (closed) return
        closed = true
        (readJobs.values + writeJobs.values).forEach { it.cancel() }
        readJobs.clear()
        writeJobs.clear()
        completedOrder.clear()
        entries.clear()
    }

    /** Test seam: waits for all in-flight reads and writes to finish. */
    suspend fun awaitIdle() {
        while (true) {
            val active = (readJobs.values + writeJobs.values).filter { it.isActive }
            if (active.isEmpty()) return
            active.forEach { runCatching { it.join() } }
        }
    }

    private fun markCompleted(id: String) {
        completedOrder.remove(id)
        completedOrder.addLast(id)
        while (completedOrder.size > maxCompletedEntries.coerceAtLeast(0)) {
            val old = completedOrder.removeFirst()
            entries.remove(old)
        }
    }
}

/** Provided at the root of the desktop App; `null` keeps the legacy independent like calls. */
internal val LocalTrackInteractions = staticCompositionLocalOf<TrackInteractions?> { null }

/** Heart button of the expanded player / side pane that reads the shared like state. */
@Composable
internal fun TrackLikeButton(
    videoId: String,
    signedIn: Boolean,
    size: Dp,
    iconSize: Dp,
    modifier: Modifier = Modifier,
    onSignIn: (() -> Unit)? = null,
) {
    val interactions = LocalTrackInteractions.current ?: return
    val state = interactions.likeState(videoId)
    val liked = state.liked == true
    val guestAction = onSignIn ?: interactions.signInAction
    val desc = when {
        liked -> tr("Убрать из понравившихся", "Remove from liked")
        !signedIn && guestAction == null -> tr("Нравится (вход недоступен)", "Like (sign-in unavailable)")
        else -> tr("Нравится", "Like")
    }
    IconBtn(
        icon = if (liked) XIcons.Heart else XIcons.HeartOutline,
        desc = desc,
        size = size,
        iconSize = iconSize,
        on = liked,
        enabled = !state.pending && (if (signedIn) true else guestAction != null),
        modifier = modifier,
    ) {
        if (!signedIn) {
            guestAction?.invoke()
        } else if (state.liked == null) {
            interactions.requestLike(videoId)
        } else {
            interactions.toggleLike(videoId)
        }
    }
}

/** Heart of a track row (placed before `trailing`); shared state and "track-like" test tag. */
@Composable
internal fun TrackRowLikeButton(
    interactions: TrackInteractions,
    videoId: String,
    compact: Boolean,
) {
    val state = interactions.likeState(videoId)
    val liked = state.liked == true
    val guestAction = interactions.signInAction
    val desc = when {
        liked -> tr("Убрать из понравившихся", "Remove from liked")
        !interactions.signedIn && guestAction == null -> tr("Нравится (вход недоступен)", "Like (sign-in unavailable)")
        else -> tr("Нравится", "Like")
    }
    IconBtn(
        icon = if (liked) XIcons.Heart else XIcons.HeartOutline,
        desc = desc,
        size = if (compact) 32.dp else 36.dp,
        iconSize = if (compact) 16.dp else 18.dp,
        on = liked,
        enabled = !state.pending && (if (interactions.signedIn) true else guestAction != null),
        modifier = Modifier.testTag("track-like"),
    ) {
        if (!interactions.signedIn) {
            interactions.promptSignIn()
        } else if (state.liked == null) {
            interactions.requestLike(videoId)
        } else {
            interactions.toggleLike(videoId)
        }
    }
}

// ---- Safe catalog links -------------------------------------------------------------------------------------------

private fun isControlChar(c: Char): Boolean = c.code < 0x20 || c.code == 0x7F || c.code in 0x80..0x9F

/**
 * Builds one catalog path segment from a raw id: empty ids, `.` / `..` and control characters are refused;
 * Ktor's `encodeURLPathPart()` encodes the segment (not the whole URL) and the final segment is checked for
 * path separators or control characters before it is used.
 */
internal fun catalogPathSegment(id: String): String? {
    if (id.isEmpty() || id == "." || id == "..") return null
    if (id.any(::isControlChar)) return null
    val encoded = id.encodeURLPathPart()
    if (encoded.isEmpty() || encoded == "." || encoded == "..") return null
    if (encoded.any { it == '/' || it == '\\' || isControlChar(it) }) return null
    return encoded
}

/** Query parameter value (`v`) built with Ktor's `encodeURLParameter()`; empty/dot ids and controls refused. */
internal fun catalogQueryValue(id: String): String? {
    if (id.isEmpty() || id == "." || id == "..") return null
    if (id.any(::isControlChar)) return null
    val encoded = id.encodeURLParameter()
    if (encoded.isEmpty() || encoded == "." || encoded == "..") return null
    if (encoded.any { it == '/' || it == '\\' || it == '?' || it == '#' || isControlChar(it) }) return null
    return encoded
}

internal fun catalogProfileUrl(id: String): String? =
    catalogPathSegment(id)?.let { "https://music.youtube.com/channel/$it" }

internal fun catalogPodcastUrl(id: String): String? =
    catalogPathSegment(id)?.let { "https://music.youtube.com/browse/$it" }

internal fun catalogWatchUrl(videoId: String): String? =
    catalogQueryValue(videoId)?.let { "https://music.youtube.com/watch?v=$it" }

/** Catalog external URL of a tile kind that opens outside the app (profile/podcast/upload). */
internal fun catalogTileUrl(tile: Tile): String? = when (tile.kind) {
    Tile.Kind.PROFILE -> catalogProfileUrl(tile.id)
    Tile.Kind.PODCAST -> catalogPodcastUrl(tile.id)
    Tile.Kind.UPLOAD -> catalogWatchUrl(tile.id)
    else -> null
}

internal const val ML_KIT_TRANSLATION_URL: String = "https://developers.google.com/ml-kit/language/translation"
