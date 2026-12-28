package win.milmanart.xmusic.desktop

import java.util.LinkedHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import win.milmanart.xmusic.innertube.Shelf
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.innertube.TrackArtist
import win.milmanart.xmusic.innertube.TrackMetadataEnricher
import win.milmanart.xmusic.innertube.cleanCatalogArtworkUrl
import win.milmanart.xmusic.innertube.isPlaceholderArtistName
import win.milmanart.xmusic.innertube.mergeMissing
import win.milmanart.xmusic.innertube.needsRepair
import win.milmanart.xmusic.innertube.normalizeCatalogMatchKey
import win.milmanart.xmusic.innertube.validCatalogId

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
private const val MAX_INFLIGHT_OWNERS = 16
private const val CLOSE_JOIN_TIMEOUT_MS = 2_000L

private data class Session(
    val generation: Long,
    val language: String,
    val epoch: Long,
    val languageRevision: Long,
)

private data class CacheKey(
    val generation: Long,
    val language: String,
    val epoch: Long,
    val id: String,
)

private data class RequestKey(val session: Session, val id: String)

private sealed interface Outcome<out T> {
    data class Value<T>(val value: T) : Outcome<T>
    data object Negative : Outcome<Nothing>
    data object Cancelled : Outcome<Nothing>
}

private class CacheEntry<T>(val value: T?, val expiresAtMs: Long)

private class Inflight<T>(
    val requestKey: RequestKey,
    val cacheKey: CacheKey,
    val session: Session,
    val deferred: CompletableDeferred<Outcome<T>> = CompletableDeferred(),
    var waiters: Int = 0,
    var job: Job? = null,
    var settled: Boolean = false,
)

private sealed interface Ready<out T> {
    data class Hit<T>(val value: T?, val key: RequestKey) : Ready<T>
    data class Pending<T>(val request: Inflight<T>) : Ready<T>
    data class WaitSlot(val waiter: CompletableDeferred<Unit>) : Ready<Nothing>
    data object Done : Ready<Nothing>
}

/** Lock-detached work to signal only after the monitor is released. */
private class Signals {
    val requests = ArrayList<Inflight<*>>()
    val waiters = ArrayList<CompletableDeferred<Unit>>()

    fun fire() {
        val pendingWaiters = waiters.toList()
        waiters.clear()
        val pendingRequests = requests.toList()
        requests.clear()
        for (waiter in pendingWaiters) waiter.complete(Unit)
        for (request in pendingRequests) {
            request.deferred.complete(Outcome.Cancelled)
            request.job?.cancel()
        }
    }
}

private class PrimaryArtistSlot(val index: Int, val name: String)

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

private fun sanitizeSong(raw: Song): Song? {
    val videoId = validCatalogId(raw.videoId, MAX_ID_CHARS) ?: return null
    val title = cleanBounded(raw.title, MAX_TITLE_CHARS) ?: ""
    val alignedIds = raw.artistIds.isNotEmpty() && raw.artistIds.size == raw.artists.size
    val names = ArrayList<String>()
    val ids = ArrayList<String>()
    for (i in raw.artists.indices) {
        if (names.size >= MAX_ARTISTS) break
        val rawName = raw.artists[i]
        val name = cleanBounded(rawName, MAX_ARTIST_CHARS) ?: continue
        if (isPlaceholderArtistName(rawName)) continue
        // Names at/over the display limit may be clipped; never use them as exact identity evidence.
        val clipped = (normalizeCatalogMatchKey(rawName)?.length ?: 0) >= MAX_ARTIST_CHARS
        names += name
        ids += if (alignedIds && !clipped) validCatalogId(raw.artistIds[i], MAX_ID_CHARS).orEmpty() else ""
    }
    val artistIds = if (ids.any { it.isNotEmpty() }) ids else emptyList()
    val album = cleanBounded(raw.album, MAX_ALBUM_CHARS)
    val albumClipped = (normalizeCatalogMatchKey(raw.album)?.length ?: 0) >= MAX_ALBUM_CHARS
    return Song(
        videoId = videoId,
        title = title,
        artists = names,
        artistIds = artistIds,
        durationMs = raw.durationMs,
        thumb = cleanCatalogArtworkUrl(raw.thumb, MAX_THUMB_CHARS),
        album = album,
        albumId = if (albumClipped) null else validCatalogId(raw.albumId, MAX_ID_CHARS),
        counterpartId = validCatalogId(raw.counterpartId, MAX_ID_CHARS),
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
            val id = validCatalogId(tile.id, MAX_ID_CHARS) ?: continue
            tiles += Tile(
                kind = Tile.Kind.ALBUM,
                id = id,
                title = cleanBounded(tile.title, MAX_TITLE_CHARS) ?: "",
                subtitle = cleanBounded(tile.subtitle, MAX_SUBTITLE_CHARS) ?: "",
                thumb = cleanCatalogArtworkUrl(tile.thumb, MAX_THUMB_CHARS),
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
        portrait = cleanCatalogArtworkUrl(raw.portrait, MAX_THUMB_CHARS),
        description = cleanBounded(raw.description, MAX_DESCRIPTION_CHARS),
        name = cleanBounded(raw.name, MAX_ARTIST_CHARS),
        audience = cleanBounded(raw.audience, MAX_AUDIENCE_CHARS),
        songs = songs,
        shelves = shelves,
        allSongsId = null,
    )
}

private fun sameNormalizedName(a: String?, b: String?): Boolean {
    val left = cleanBounded(a, MAX_ARTIST_CHARS) ?: return false
    val right = cleanBounded(b, MAX_ARTIST_CHARS) ?: return false
    // A value at the display limit may have been clipped; such values are ineligible as identity proof.
    if (left.length >= MAX_ARTIST_CHARS || right.length >= MAX_ARTIST_CHARS) return false
    val leftKey = normalizeCatalogMatchKey(a) ?: return false
    val rightKey = normalizeCatalogMatchKey(b) ?: return false
    return leftKey == rightKey
}

/** Primary (first real) artist slot when that artist has no channel ID. */
private fun primaryArtistMissingId(song: Song): PrimaryArtistSlot? {
    if (song.artistIds.isNotEmpty() && song.artistIds.size != song.artists.size) return null
    for (i in song.artists.indices) {
        val rawName = song.artists[i]
        val name = cleanBounded(rawName, MAX_ARTIST_CHARS) ?: continue
        if (isPlaceholderArtistName(rawName)) continue
        val id = if (song.artistIds.isNotEmpty()) validCatalogId(song.artistIds[i], MAX_ID_CHARS) else null
        return if (id == null) PrimaryArtistSlot(i, name) else null
    }
    return null
}

/** True when [song] repeats the same normalized artist name, making a single-name fallback ambiguous. */
private fun artistNameAmbiguous(name: String, song: Song?): Boolean {
    if (song == null) return false
    val key = normalizeCatalogMatchKey(name) ?: return true
    var matches = 0
    for (rawName in song.artists) {
        if (isPlaceholderArtistName(rawName)) continue
        if (normalizeCatalogMatchKey(rawName) == key) matches += 1
    }
    return matches > 1
}

private fun fillPrimaryArtistId(song: Song, slot: PrimaryArtistSlot, id: String): Song {
    if (slot.index !in song.artists.indices) return song
    val ids = when {
        song.artistIds.isEmpty() -> MutableList(song.artists.size) { "" }
        song.artistIds.size == song.artists.size -> song.artistIds.toMutableList()
        else -> return song
    }
    if (validCatalogId(ids[slot.index], MAX_ID_CHARS) != null) return song
    ids[slot.index] = id
    return song.copy(artistIds = ids)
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
    private var lastLanguage: String? = null
    private var languageRevision = 0L
    private var closed = false

    private val songCache = LinkedHashMap<CacheKey, CacheEntry<Song>>(16, 0.75f, true)
    private val artistCache = LinkedHashMap<CacheKey, CacheEntry<TrackArtist>>(16, 0.75f, true)
    private val songInflight = HashMap<RequestKey, Inflight<Song>>()
    private val artistInflight = HashMap<RequestKey, Inflight<TrackArtist>>()
    private val searchInflight = HashMap<RequestKey, Inflight<String>>()
    private val slotWaiters = ArrayDeque<CompletableDeferred<Unit>>()

    private fun languageKey(): String = language().trim().lowercase()

    private fun syncLocked(signals: Signals): Session {
        val gen = generation()
        val lang = languageKey()
        val previousGen = lastGeneration
        if (previousGen == null) {
            lastGeneration = gen
            lastLanguage = lang
        } else {
            if (previousGen != gen) {
                lastGeneration = gen
                resetLocked(signals)
            }
            val previousLanguage = lastLanguage
            if (previousLanguage != lang) {
                lastLanguage = lang
                languageRevision += 1
                // Completed per-language cache entries stay valid; only stale in-flight work is retired.
                detachAllInflightLocked(signals)
            }
        }
        return Session(gen, lang, epoch, languageRevision)
    }

    private fun currentSession(): Session? {
        val signals = Signals()
        val session = synchronized(lock) {
            if (closed || !parentJob.isActive) null else syncLocked(signals)
        }
        signals.fire()
        return session
    }

    private fun sessionStillCurrent(session: Session): Boolean {
        val signals = Signals()
        val current = synchronized(lock) {
            val live = syncLocked(signals)
            !closed && parentJob.isActive && live == session
        }
        signals.fire()
        return current
    }

    private fun deliverable(key: RequestKey): Boolean {
        val signals = Signals()
        val current = synchronized(lock) {
            val live = syncLocked(signals)
            !closed && parentJob.isActive && live == key.session
        }
        signals.fire()
        return current
    }

    private fun inflightCountLocked(): Int =
        songInflight.size + artistInflight.size + searchInflight.size

    private fun <T> detachMapLocked(map: HashMap<RequestKey, Inflight<T>>, signals: Signals) {
        if (map.isEmpty()) return
        for (request in map.values) {
            if (!request.settled) {
                request.settled = true
                signals.requests += request
            }
        }
        map.clear()
    }

    private fun drainSlotWaitersLocked(signals: Signals) {
        while (slotWaiters.isNotEmpty()) signals.waiters += slotWaiters.removeFirst()
    }

    private fun detachAllInflightLocked(signals: Signals) {
        detachMapLocked(songInflight, signals)
        detachMapLocked(artistInflight, signals)
        detachMapLocked(searchInflight, signals)
        drainSlotWaitersLocked(signals)
    }

    private fun resetLocked(signals: Signals) {
        epoch += 1
        songCache.clear()
        artistCache.clear()
        detachAllInflightLocked(signals)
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
        cache: LinkedHashMap<CacheKey, CacheEntry<T>>?,
        inflight: HashMap<RequestKey, Inflight<T>>,
        maxEntries: Int,
        expectedSession: Session? = null,
        fetch: suspend () -> T?,
        sanitize: (T) -> T?,
    ): T? {
        while (true) {
            currentCoroutineContext().ensureActive()
            val signals = Signals()
            val ready: Ready<T> = synchronized(lock) {
                if (closed || !parentJob.isActive) {
                    Ready.Done
                } else {
                    val session = syncLocked(signals)
                    if (expectedSession != null && session != expectedSession) {
                        Ready.Done
                    } else {
                        val cacheKey = CacheKey(session.generation, session.language, session.epoch, id)
                        val entry = cache?.get(cacheKey)
                        if (entry != null && entry.expiresAtMs > nowMs()) {
                            Ready.Hit(entry.value, RequestKey(session, id))
                        } else {
                            if (entry != null) cache.remove(cacheKey)
                            val requestKey = RequestKey(session, id)
                            val existing = inflight[requestKey]
                            if (existing != null && !existing.settled) {
                                existing.waiters += 1
                                Ready.Pending(existing)
                            } else if (inflightCountLocked() >= MAX_INFLIGHT_OWNERS) {
                                val waiter = CompletableDeferred<Unit>()
                                slotWaiters.addLast(waiter)
                                Ready.WaitSlot(waiter)
                            } else {
                                val created = Inflight<T>(
                                    requestKey = requestKey,
                                    cacheKey = cacheKey,
                                    session = session,
                                    waiters = 1,
                                )
                                val job = workScope.launch(start = CoroutineStart.LAZY) {
                                    execute(created, cache, inflight, maxEntries, fetch, sanitize)
                                }
                                created.job = job
                                inflight[requestKey] = created
                                job.invokeOnCompletion { handleJobCompletion(created, inflight) }
                                Ready.Pending(created)
                            }
                        }
                    }
                }
            }
            signals.fire()
            when (ready) {
                Ready.Done -> return null
                is Ready.Hit -> {
                    if (!deliverable(ready.key)) return null
                    currentCoroutineContext().ensureActive()
                    return ready.value
                }
                is Ready.WaitSlot -> {
                    try {
                        ready.waiter.await()
                    } finally {
                        synchronized(lock) { slotWaiters.remove(ready.waiter) }
                    }
                    continue
                }
                is Ready.Pending -> {
                    val waiter = ready.request
                    waiter.job?.start()
                    val outcome = try {
                        waiter.deferred.await()
                    } finally {
                        releaseWaiter(waiter, inflight)
                    }
                    return when (outcome) {
                        is Outcome.Value -> {
                            currentCoroutineContext().ensureActive()
                            if (!deliverable(waiter.requestKey)) return null
                            currentCoroutineContext().ensureActive()
                            outcome.value
                        }
                        else -> null
                    }
                }
            }
        }
    }

    private suspend fun <T> execute(
        request: Inflight<T>,
        cache: LinkedHashMap<CacheKey, CacheEntry<T>>?,
        inflight: HashMap<RequestKey, Inflight<T>>,
        maxEntries: Int,
        fetch: suspend () -> T?,
        sanitize: (T) -> T?,
    ) {
        var outcome: Outcome<T> = Outcome.Cancelled
        try {
            val raw: T? = permits.withPermit {
                val signals = Signals()
                val current = synchronized(lock) {
                    val live = syncLocked(signals)
                    !closed && parentJob.isActive && !request.settled &&
                        request.job?.isActive == true && live == request.session
                }
                signals.fire()
                if (!current) throw CancellationException("stale session")
                currentCoroutineContext().ensureActive()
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
        cache: LinkedHashMap<CacheKey, CacheEntry<T>>?,
        inflight: HashMap<RequestKey, Inflight<T>>,
        maxEntries: Int,
        outcome: Outcome<T>,
    ) {
        val signals = Signals()
        var finalOutcome: Outcome<T> = Outcome.Cancelled
        synchronized(lock) {
            if (inflight[request.requestKey] === request) inflight.remove(request.requestKey)
            if (request.settled) return
            request.settled = true
            val live = syncLocked(signals)
            val current = !closed && parentJob.isActive && live == request.session &&
                request.job?.isActive == true
            finalOutcome = if (current) outcome else Outcome.Cancelled
            if (cache != null) {
                val outcomeToCache = finalOutcome
                when (outcomeToCache) {
                    is Outcome.Value -> {
                        cache[request.cacheKey] = CacheEntry(outcomeToCache.value, nowMs() + POSITIVE_TTL_MS)
                        trimLocked(cache, maxEntries)
                    }
                    Outcome.Negative -> {
                        cache[request.cacheKey] = CacheEntry<T>(null, nowMs() + NEGATIVE_TTL_MS)
                        trimLocked(cache, maxEntries)
                    }
                    Outcome.Cancelled -> Unit
                }
            }
            drainSlotWaitersLocked(signals)
        }
        signals.fire()
        request.deferred.complete(finalOutcome)
    }

    private fun <T> handleJobCompletion(
        request: Inflight<T>,
        inflight: HashMap<RequestKey, Inflight<T>>,
    ) {
        val signals = Signals()
        synchronized(lock) {
            if (request.settled) return
            request.settled = true
            if (inflight[request.requestKey] === request) inflight.remove(request.requestKey)
            signals.requests += request
            drainSlotWaitersLocked(signals)
        }
        // A lazy child can complete synchronously on creation/cancel while the caller still holds the monitor.
        if (Thread.holdsLock(lock)) {
            val worker = Thread({ signals.fire() }, "xmusic-enricher-signal")
            worker.isDaemon = true
            worker.start()
        } else {
            signals.fire()
        }
    }

    private fun <T> releaseWaiter(request: Inflight<T>, inflight: HashMap<RequestKey, Inflight<T>>) {
        val signals = Signals()
        var detached = false
        synchronized(lock) {
            if (request.waiters > 0) request.waiters -= 1
            if (request.waiters <= 0 && !request.settled) {
                request.settled = true
                if (inflight[request.requestKey] === request) inflight.remove(request.requestKey)
                signals.requests += request
                drainSlotWaitersLocked(signals)
                detached = true
            }
        }
        if (detached) signals.fire()
    }

    private suspend fun findArtistId(name: String, session: Session): String? {
        val query = cleanBounded(name, MAX_ARTIST_CHARS) ?: return null
        val key = normalizeCatalogMatchKey(name) ?: return null
        return request(
            id = key,
            cache = null,
            inflight = searchInflight,
            maxEntries = 0,
            expectedSession = session,
            fetch = { findArtist(query) },
            sanitize = { validCatalogId(it, MAX_ID_CHARS) },
        )
    }

    override suspend fun enrich(song: Song): Song? {
        currentCoroutineContext().ensureActive()
        val videoId = validCatalogId(song.videoId, MAX_ID_CHARS) ?: return null
        if (!song.needsRepair()) return null
        val session = currentSession() ?: return null

        val raw = request(
            id = videoId,
            cache = songCache,
            inflight = songInflight,
            maxEntries = SONG_CACHE_MAX,
            expectedSession = session,
            fetch = {
                val candidate = lookup(videoId)
                if (candidate != null && candidate.videoId.trim() == videoId) candidate else null
            },
            sanitize = { sanitizeSong(it) },
        )
        if (!sessionStillCurrent(session)) return null
        var merged = if (raw != null) song.mergeMissing(raw) else song

        val primary = primaryArtistMissingId(merged)
        if (primary != null) {
            val ambiguous = artistNameAmbiguous(primary.name, merged) || artistNameAmbiguous(primary.name, raw)
            val eligible = primary.name.length < MAX_ARTIST_CHARS
            if (!ambiguous && eligible) {
                if (!sessionStillCurrent(session)) return null
                val foundId = findArtistId(primary.name, session)
                if (!sessionStillCurrent(session)) return null
                if (foundId != null) {
                    val profile = request(
                        id = foundId,
                        cache = artistCache,
                        inflight = artistInflight,
                        maxEntries = ARTIST_CACHE_MAX,
                        expectedSession = session,
                        fetch = { artist(foundId) },
                        sanitize = { sanitizeArtist(it) },
                    )
                    if (!sessionStillCurrent(session)) return null
                    if (profile != null && sameNormalizedName(profile.name, primary.name)) {
                        merged = fillPrimaryArtistId(merged, primary, foundId)
                    }
                }
            }
        }
        if (!sessionStillCurrent(session)) return null
        currentCoroutineContext().ensureActive()
        return merged.takeIf { it !== song }
    }

    override suspend fun preview(artistId: String): TrackArtist? {
        currentCoroutineContext().ensureActive()
        val id = validCatalogId(artistId, MAX_ID_CHARS) ?: return null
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
        val signals = Signals()
        synchronized(lock) {
            val gen = generation()
            val lang = languageKey()
            lastGeneration = gen
            if (lastLanguage == null) {
                lastLanguage = lang
            } else if (lastLanguage != lang) {
                lastLanguage = lang
                languageRevision += 1
            }
            resetLocked(signals)
        }
        signals.fire()
    }

    /** Cancels owned work and waits boundedly for cooperative children; idempotent. */
    suspend fun closeAndJoin() {
        val signals = Signals()
        val alreadyClosed = synchronized(lock) {
            if (closed) {
                true
            } else {
                closed = true
                lastGeneration = generation()
                resetLocked(signals)
                false
            }
        }
        if (alreadyClosed) return
        val done = CompletableDeferred<Unit>()
        val worker = Thread({
            try {
                signals.fire()
                parentJob.cancel()
                runBlocking { parentJob.join() }
            } catch (_: Throwable) {
                // Closing stays bounded even if a handler blocks or fails.
            } finally {
                done.complete(Unit)
            }
        }, "xmusic-enricher-close")
        worker.isDaemon = true
        worker.start()
        withTimeoutOrNull(CLOSE_JOIN_TIMEOUT_MS) { done.await() }
    }
}
