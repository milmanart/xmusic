package win.milmanart.xmusic.desktop

import java.util.LinkedHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import win.milmanart.xmusic.innertube.Shelf
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.innertube.TrackArtist
import win.milmanart.xmusic.innertube.TrackMetadataEnricher
import win.milmanart.xmusic.innertube.mergeMissing
import win.milmanart.xmusic.innertube.needsRepair

private const val MAX_TITLE_CHARS = 300
private const val MAX_ARTIST_CHARS = 200
private const val MAX_ALBUM_CHARS = 300
private const val MAX_ID_CHARS = 64
private const val MAX_THUMB_CHARS = 1000
private const val MAX_SUBTITLE_CHARS = 300
private const val MAX_DESCRIPTION_CHARS = 600
private const val MAX_AUDIENCE_CHARS = 200
private const val MAX_ARTISTS = 12
private const val MAX_ARTIST_SONGS = 3
private const val MAX_ALBUM_TILES = 3

private const val SONG_CACHE_MAX = 128
private const val ARTIST_CACHE_MAX = 48
private const val POSITIVE_TTL_MS = 10L * 60L * 1000L
private const val NEGATIVE_TTL_MS = 30L * 1000L
private const val REQUEST_TIMEOUT_MS = 5_000L
private const val MAX_ACTIVE_REQUESTS = 2
private const val CLOSE_JOIN_TIMEOUT_MS = 2_000L

private val PLACEHOLDER_ARTISTS = setOf(
    "unknown",
    "unknown artist",
    "unknown artists",
    "неизвестный исполнитель",
    "неизвестный артист",
    "неизвестно",
)

private val STATS_ROW = Regex(
    """(?:\b(?:likes?|views?|отметок|нравится|просмотр\w*|j['’]aime|me gusta|mi piace|いいね|再生回数|좋아요|조회수)\b.*\d|\d[\d\s\u00a0.,]*\s*(?:тыс|млн|млрд|k|m|b)\b)""",
    RegexOption.IGNORE_CASE,
)

private data class Session(val generation: Long, val language: String, val epoch: Long)

private data class CacheKey(val generation: Long, val language: String, val epoch: Long, val id: String)

private sealed interface Outcome<out T> {
    data class Value<T>(val value: T) : Outcome<T>
    data object Negative : Outcome<Nothing>
    data object Cancelled : Outcome<Nothing>
}

private class CacheEntry<T>(val value: T?, val expiresAtMs: Long)

private class Inflight<T>(
    val key: CacheKey,
    val deferred: CompletableDeferred<Outcome<T>> = CompletableDeferred(),
    var waiters: Int = 0,
    var job: Job? = null,
    var settled: Boolean = false,
)

private sealed interface Ready<out T> {
    data class Hit<T>(val value: T?) : Ready<T>
    data class Pending<T>(val request: Inflight<T>) : Ready<T>
}

private fun cleanBounded(raw: String?, max: Int): String? {
    if (raw == null || max <= 0) return null
    val out = StringBuilder(minOf(raw.length, max))
    var pendingSpace = false
    for (ch in raw) {
        val code = ch.code
        val control = code < 0x20 || code == 0x7F || code in 0x80..0x9F || ch == '\u2028' || ch == '\u2029'
        if (control || ch.isWhitespace()) {
            if (out.isNotEmpty()) pendingSpace = true
            continue
        }
        if (pendingSpace) {
            if (out.length + 1 >= max) break
            out.append(' ')
            pendingSpace = false
        }
        if (out.length >= max) break
        out.append(ch)
    }
    var text = out.toString().trim()
    if (text.length > max) text = text.substring(0, max)
    while (text.isNotEmpty() && text.last().isHighSurrogate()) text = text.dropLast(1)
    return text.ifEmpty { null }
}

private fun isPlaceholderArtist(text: String): Boolean {
    if (text.all { !it.isLetterOrDigit() }) return true
    if (text.lowercase() in PLACEHOLDER_ARTISTS) return true
    if (STATS_ROW.containsMatchIn(text)) return true
    return false
}

private fun sanitizeSong(raw: Song): Song? {
    val videoId = cleanBounded(raw.videoId, MAX_ID_CHARS) ?: return null
    val title = cleanBounded(raw.title, MAX_TITLE_CHARS) ?: ""
    val names = ArrayList<String>()
    val ids = ArrayList<String>()
    for (i in raw.artists.indices) {
        if (names.size >= MAX_ARTISTS) break
        val name = cleanBounded(raw.artists[i], MAX_ARTIST_CHARS) ?: continue
        if (isPlaceholderArtist(name)) continue
        names += name
        ids += cleanBounded(raw.artistIds.getOrNull(i), MAX_ID_CHARS).orEmpty()
    }
    val artistIds = if (ids.any { it.isNotEmpty() }) ids else emptyList()
    return Song(
        videoId = videoId,
        title = title,
        artists = names,
        artistIds = artistIds,
        durationMs = raw.durationMs,
        thumb = cleanBounded(raw.thumb, MAX_THUMB_CHARS),
        album = cleanBounded(raw.album, MAX_ALBUM_CHARS),
        albumId = cleanBounded(raw.albumId, MAX_ID_CHARS),
        counterpartId = cleanBounded(raw.counterpartId, MAX_ID_CHARS),
    )
}

private fun sanitizeArtist(raw: TrackArtist): TrackArtist {
    val songs = raw.songs.asSequence()
        .mapNotNull { sanitizeSong(it) }
        .filter { it.videoId.isNotBlank() }
        .take(MAX_ARTIST_SONGS)
        .toList()
    val shelves = ArrayList<Shelf>()
    var tileCount = 0
    for (shelf in raw.shelves) {
        if (tileCount >= MAX_ALBUM_TILES) break
        val tiles = ArrayList<Tile>()
        for (tile in shelf.tiles) {
            if (tileCount >= MAX_ALBUM_TILES) break
            if (tile.kind != Tile.Kind.ALBUM) continue
            val id = cleanBounded(tile.id, MAX_ID_CHARS) ?: continue
            tiles += Tile(
                kind = Tile.Kind.ALBUM,
                id = id,
                title = cleanBounded(tile.title, MAX_TITLE_CHARS) ?: "",
                subtitle = cleanBounded(tile.subtitle, MAX_SUBTITLE_CHARS) ?: "",
                thumb = cleanBounded(tile.thumb, MAX_THUMB_CHARS),
                song = null,
                wide = false,
            )
            tileCount += 1
        }
        if (tiles.isNotEmpty()) {
            shelves += Shelf(
                title = cleanBounded(shelf.title, MAX_TITLE_CHARS) ?: "",
                tiles = tiles,
                compact = false,
                topics = emptyList(),
            )
        }
    }
    return TrackArtist(
        portrait = cleanBounded(raw.portrait, MAX_THUMB_CHARS),
        description = cleanBounded(raw.description, MAX_DESCRIPTION_CHARS),
        name = cleanBounded(raw.name, MAX_ARTIST_CHARS),
        audience = cleanBounded(raw.audience, MAX_AUDIENCE_CHARS),
        songs = songs,
        shelves = shelves,
        allSongsId = null,
    )
}

private fun sameNormalizedName(a: String?, b: String?): Boolean {
    val left = cleanBounded(a, MAX_ARTIST_CHARS)?.lowercase() ?: return false
    val right = cleanBounded(b, MAX_ARTIST_CHARS)?.lowercase() ?: return false
    return left == right
}

/** Primary (first real) artist name when that artist has no channel ID. */
private fun primaryArtistMissingId(song: Song): String? {
    for (i in song.artists.indices) {
        val name = cleanBounded(song.artists[i], MAX_ARTIST_CHARS) ?: continue
        if (isPlaceholderArtist(name)) continue
        val id = cleanBounded(song.artistIds.getOrNull(i), MAX_ID_CHARS)
        return if (id.isNullOrEmpty()) name else null
    }
    return null
}

/**
 * Raw metadata and artist-preview cache with single-flight and bounded resources.
 * Calls are serialized only for short bookkeeping; network lambdas run on an owned IO child scope.
 */
internal class DesktopTrackEnricher(
    scope: CoroutineScope,
    private val generation: () -> Long,
    private val language: () -> String,
    private val lookup: suspend (String) -> Song?,
    private val artist: suspend (String) -> TrackArtist?,
    private val findArtist: suspend (String) -> String?,
    private val nowMs: () -> Long,
) : TrackMetadataEnricher {
    private val lock = Any()
    private val parentJob = SupervisorJob(scope.coroutineContext[Job])
    private val workScope = CoroutineScope(scope.coroutineContext + parentJob + Dispatchers.IO)
    private val permits = Semaphore(MAX_ACTIVE_REQUESTS)

    private var epoch = 0L
    private var lastGeneration: Long? = null
    private var closed = false

    private val songCache = LinkedHashMap<CacheKey, CacheEntry<Song>>(16, 0.75f, true)
    private val artistCache = LinkedHashMap<CacheKey, CacheEntry<TrackArtist>>(16, 0.75f, true)
    private val songInflight = HashMap<CacheKey, Inflight<Song>>()
    private val artistInflight = HashMap<CacheKey, Inflight<TrackArtist>>()

    private fun languageKey(): String = language().trim().lowercase()

    private fun syncLocked(): Session {
        val gen = generation()
        val previous = lastGeneration
        if (previous == null) {
            lastGeneration = gen
        } else if (previous != gen) {
            lastGeneration = gen
            resetLocked()
        }
        return Session(gen, languageKey(), epoch)
    }

    private fun currentSession(): Session? = synchronized(lock) {
        if (closed) null else syncLocked()
    }

    private fun sessionStillCurrent(session: Session): Boolean = synchronized(lock) {
        !closed && session.epoch == epoch && session.generation == generation() && session.language == languageKey()
    }

    private fun resetLocked() {
        epoch += 1
        songCache.clear()
        artistCache.clear()
        val pending = ArrayList<Inflight<*>>(songInflight.size + artistInflight.size)
        pending += songInflight.values
        pending += artistInflight.values
        songInflight.clear()
        artistInflight.clear()
        for (request in pending) cancelLocked(request)
    }

    private fun <T> cancelLocked(request: Inflight<T>) {
        if (request.settled) return
        request.settled = true
        request.job?.cancel()
        request.deferred.complete(Outcome.Cancelled)
    }

    private fun <T> trimLocked(cache: LinkedHashMap<CacheKey, CacheEntry<T>>, maxEntries: Int) {
        while (cache.size > maxEntries) {
            val iterator = cache.entries.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
    }

    private suspend fun <T> request(
        id: String,
        cache: LinkedHashMap<CacheKey, CacheEntry<T>>,
        inflight: HashMap<CacheKey, Inflight<T>>,
        maxEntries: Int,
        fetch: suspend () -> T?,
        sanitize: (T) -> T?,
    ): T? {
        val ready: Ready<T> = synchronized(lock) {
            if (closed) {
                Ready.Hit(null)
            } else {
                val session = syncLocked()
                val key = CacheKey(session.generation, session.language, session.epoch, id)
                val entry = cache[key]
                if (entry != null && entry.expiresAtMs > nowMs()) {
                    Ready.Hit(entry.value)
                } else {
                    if (entry != null) cache.remove(key)
                    val existing = inflight[key]
                    if (existing != null && !existing.settled) {
                        existing.waiters += 1
                        Ready.Pending(existing)
                    } else {
                        val created = Inflight<T>(key, waiters = 1)
                        created.job = workScope.launch(start = CoroutineStart.LAZY) {
                            execute(created, cache, inflight, maxEntries, fetch, sanitize)
                        }
                        inflight[key] = created
                        Ready.Pending(created)
                    }
                }
            }
        }
        return when (ready) {
            is Ready.Hit -> ready.value
            is Ready.Pending -> {
                val waiter = ready.request
                waiter.job?.start()
                try {
                    val outcome = waiter.deferred.await()
                    when (outcome) {
                        is Outcome.Value -> outcome.value
                        else -> null
                    }
                } finally {
                    releaseWaiter(waiter, inflight)
                }
            }
        }
    }

    private suspend fun <T> execute(
        request: Inflight<T>,
        cache: LinkedHashMap<CacheKey, CacheEntry<T>>,
        inflight: HashMap<CacheKey, Inflight<T>>,
        maxEntries: Int,
        fetch: suspend () -> T?,
        sanitize: (T) -> T?,
    ) {
        var outcome: Outcome<T> = Outcome.Cancelled
        try {
            val raw: T? = permits.withPermit {
                withTimeoutOrNull(REQUEST_TIMEOUT_MS) { fetch() }
            }
            currentCoroutineContext().ensureActive()
            val sanitized = if (raw == null) null else sanitize(raw)
            outcome = if (sanitized == null) Outcome.Negative else Outcome.Value(sanitized)
        } catch (e: CancellationException) {
            outcome = Outcome.Cancelled
            throw e
        } catch (_: Exception) {
            outcome = Outcome.Negative
        } finally {
            finish(request, cache, inflight, maxEntries, outcome)
        }
    }

    private fun <T> finish(
        request: Inflight<T>,
        cache: LinkedHashMap<CacheKey, CacheEntry<T>>,
        inflight: HashMap<CacheKey, Inflight<T>>,
        maxEntries: Int,
        outcome: Outcome<T>,
    ) {
        synchronized(lock) {
            if (inflight[request.key] === request) inflight.remove(request.key)
            if (request.settled) return
            request.settled = true
            val key = request.key
            val active = request.job?.isActive == true
            val current = active && !closed && key.epoch == epoch &&
                key.generation == generation() && key.language == languageKey()
            val finalOutcome: Outcome<T> = if (current) outcome else Outcome.Cancelled
            when (finalOutcome) {
                is Outcome.Value -> {
                    cache[key] = CacheEntry(finalOutcome.value, nowMs() + POSITIVE_TTL_MS)
                    trimLocked(cache, maxEntries)
                }
                Outcome.Negative -> {
                    cache[key] = CacheEntry<T>(null, nowMs() + NEGATIVE_TTL_MS)
                    trimLocked(cache, maxEntries)
                }
                Outcome.Cancelled -> Unit
            }
            request.deferred.complete(finalOutcome)
        }
    }

    private fun <T> releaseWaiter(request: Inflight<T>, inflight: HashMap<CacheKey, Inflight<T>>) {
        synchronized(lock) {
            request.waiters -= 1
            if (request.waiters <= 0 && !request.settled) {
                request.settled = true
                if (inflight[request.key] === request) inflight.remove(request.key)
                request.job?.cancel()
                request.deferred.complete(Outcome.Cancelled)
            }
        }
    }

    private suspend fun findArtistId(name: String): String? {
        val query = cleanBounded(name, MAX_ARTIST_CHARS) ?: return null
        return try {
            permits.withPermit {
                withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                    findArtist(query)?.let { cleanBounded(it, MAX_ID_CHARS) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun enrich(song: Song): Song? {
        if (song.videoId.isBlank()) return null
        if (!song.needsRepair()) return null
        val session = currentSession() ?: return null

        val raw = request(
            id = song.videoId,
            cache = songCache,
            inflight = songInflight,
            maxEntries = SONG_CACHE_MAX,
            fetch = {
                val candidate = lookup(song.videoId)
                if (candidate != null && candidate.videoId == song.videoId) candidate else null
            },
            sanitize = { sanitizeSong(it) },
        )
        if (!sessionStillCurrent(session)) return null
        var merged = if (raw != null) song.mergeMissing(raw) else song

        val primaryName = primaryArtistMissingId(merged)
        if (primaryName != null) {
            val foundId = findArtistId(primaryName)
            if (!sessionStillCurrent(session)) return null
            if (foundId != null) {
                val profile = request(
                    id = foundId,
                    cache = artistCache,
                    inflight = artistInflight,
                    maxEntries = ARTIST_CACHE_MAX,
                    fetch = { artist(foundId) },
                    sanitize = { sanitizeArtist(it) },
                )
                if (!sessionStillCurrent(session)) return null
                if (profile != null && sameNormalizedName(profile.name, primaryName)) {
                    val candidate = Song(
                        videoId = merged.videoId,
                        title = "",
                        artists = listOf(primaryName),
                        artistIds = listOf(foundId),
                    )
                    merged = merged.mergeMissing(candidate)
                }
            }
        }
        if (!sessionStillCurrent(session)) return null
        return merged.takeIf { it !== song }
    }

    override suspend fun preview(artistId: String): TrackArtist? {
        val id = cleanBounded(artistId, MAX_ID_CHARS) ?: return null
        return request(
            id = id,
            cache = artistCache,
            inflight = artistInflight,
            maxEntries = ARTIST_CACHE_MAX,
            fetch = { artist(id) },
            sanitize = { sanitizeArtist(it) },
        )
    }

    /** Drops every cached/in-flight song and artist entry (account rotation or an explicit refresh). */
    fun invalidate() {
        synchronized(lock) {
            lastGeneration = generation()
            resetLocked()
        }
    }

    /** Cancels owned work and waits boundedly for cooperative children; idempotent. */
    suspend fun closeAndJoin() {
        synchronized(lock) {
            if (!closed) {
                closed = true
                lastGeneration = generation()
                resetLocked()
            }
        }
        withContext(NonCancellable) {
            parentJob.cancel()
            withTimeoutOrNull(CLOSE_JOIN_TIMEOUT_MS) { parentJob.join() }
        }
    }
}
