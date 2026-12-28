package win.milmanart.xmusic.desktop

import java.util.LinkedHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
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
private const val MAX_ADMISSION_WAITERS = 16
private const val CLOSE_JOIN_TIMEOUT_MS = 2_000L

/** Independent daemon dispatch for potentially blocking cancellation handlers. */
private val SIGNAL_EXECUTOR: ExecutorService = Executors.newCachedThreadPool { runnable ->
    Thread(runnable, "xmusic-enricher-signal").apply { isDaemon = true }
}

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

private class SlotWaiter {
    val deferred = CompletableDeferred<Unit>()
    var granted: Boolean = false
}

private sealed interface Ready<out T> {
    data class Hit<T>(val value: T?, val key: RequestKey) : Ready<T>
    data class Pending<T>(val request: Inflight<T>) : Ready<T>
    data class WaitSlot(val waiter: SlotWaiter) : Ready<Nothing>
    data object Done : Ready<Nothing>
}

/** Lock-detached work. Waiters are completed directly; cancellations dispatch independently off-thread. */
private class Signals {
    val requests = ArrayList<Inflight<*>>()
    val waiters = ArrayList<CompletableDeferred<Unit>>()

    fun fire() {
        val pendingWaiters = waiters.toList()
        waiters.clear()
        val pendingRequests = requests.toList()
        requests.clear()
        for (waiter in pendingWaiters) waiter.complete(Unit)
        for (request in pendingRequests) request.deferred.complete(Outcome.Cancelled)
        for (request in pendingRequests) {
            SIGNAL_EXECUTOR.execute {
                try {
                    request.job?.cancel()
                } catch (_: Throwable) {
                    // A blocking or failing cancellation handler must not stall other signals.
                }
            }
        }
    }
}

/** Catalog song plus ambiguity/clipping evidence from the entire raw artist input (before the display cap). */
private data class CatalogSong(
    val song: Song,
    val ambiguousArtistKeys: Set<String>,
    val clippedDisplayKeys: Set<String>,
)

/** Sanitized artist profile plus full raw-name comparison evidence carried through cache and fallback. */
private data class CatalogArtist(
    val artist: TrackArtist,
    val nameKey: String?,
    val nameEvidenceValid: Boolean,
)

private class PrimaryArtistSlot(
    val index: Int,
    val name: String,
    val key: String,
    val evidenceValid: Boolean,
)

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

private fun ambiguousArtistKeys(rawNames: List<String>): Set<String> {
    val counts = HashMap<String, Int>()
    for (rawName in rawNames) {
        if (isPlaceholderArtistName(rawName)) continue
        val key = normalizeCatalogMatchKey(rawName) ?: continue
        counts[key] = (counts[key] ?: 0) + 1
    }
    val out = HashSet<String>()
    for ((key, count) in counts) if (count > 1) out += key
    return out
}

private fun clippedDisplayArtistKeys(rawNames: List<String>): Set<String> {
    val out = HashSet<String>()
    for (rawName in rawNames) {
        if (isPlaceholderArtistName(rawName)) continue
        val fullKey = normalizeCatalogMatchKey(rawName) ?: continue
        if (fullKey.length < MAX_ARTIST_CHARS) continue
        val displayKey = normalizeCatalogMatchKey(cleanBounded(rawName, MAX_ARTIST_CHARS)) ?: continue
        if (displayKey != fullKey) out += displayKey
    }
    return out
}

private fun sanitizeSong(
    raw: Song,
    ambiguousKeys: Set<String> = ambiguousArtistKeys(raw.artists),
): Song? {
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
        val key = normalizeCatalogMatchKey(rawName) ?: continue
        val clipped = key.length >= MAX_ARTIST_CHARS
        names += name
        ids += if (alignedIds && !clipped && key !in ambiguousKeys) {
            validCatalogId(raw.artistIds[i], MAX_ID_CHARS).orEmpty()
        } else {
            ""
        }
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

private fun sanitizeCatalogSong(raw: Song): CatalogSong? {
    val ambiguous = ambiguousArtistKeys(raw.artists)
    val clippedDisplays = clippedDisplayArtistKeys(raw.artists)
    val song = sanitizeSong(raw, ambiguous) ?: return null
    return CatalogSong(song, ambiguous, clippedDisplays)
}

private fun sanitizeCatalogArtist(raw: TrackArtist): CatalogArtist {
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
    val profileNameAllowed = raw.name != null && !isPlaceholderArtistName(raw.name)
    val name = if (profileNameAllowed) cleanBounded(raw.name, MAX_ARTIST_CHARS) else null
    val nameKey = if (profileNameAllowed) normalizeCatalogMatchKey(raw.name) else null
    val nameEvidenceValid = name != null && nameKey != null && nameKey.length < MAX_ARTIST_CHARS
    val artist = TrackArtist(
        portrait = cleanCatalogArtworkUrl(raw.portrait, MAX_THUMB_CHARS),
        description = cleanBounded(raw.description, MAX_DESCRIPTION_CHARS),
        name = name,
        audience = cleanBounded(raw.audience, MAX_AUDIENCE_CHARS),
        songs = songs,
        shelves = shelves,
        allSongsId = null,
    )
    return CatalogArtist(artist, nameKey, nameEvidenceValid)
}

/** Primary (first real) artist slot when that artist has no channel ID. */
private fun primaryArtistMissingId(song: Song): PrimaryArtistSlot? {
    if (song.artistIds.isNotEmpty() && song.artistIds.size != song.artists.size) return null
    for (i in song.artists.indices) {
        val rawName = song.artists[i]
        val name = cleanBounded(rawName, MAX_ARTIST_CHARS) ?: continue
        if (isPlaceholderArtistName(rawName)) continue
        val id = if (song.artistIds.isNotEmpty()) validCatalogId(song.artistIds[i], MAX_ID_CHARS) else null
        if (id != null) return null
        val key = normalizeCatalogMatchKey(rawName) ?: return null
        return PrimaryArtistSlot(
            index = i,
            name = name,
            key = key,
            evidenceValid = key.length < MAX_ARTIST_CHARS,
        )
    }
    return null
}

/** True when [song] repeats the same normalized artist key, making a single-name fallback ambiguous. */
private fun artistKeyAmbiguous(key: String, song: Song): Boolean {
    var matches = 0
    for (rawName in song.artists) {
        if (isPlaceholderArtistName(rawName)) continue
        if (normalizeCatalogMatchKey(rawName) == key) matches += 1
    }
    return matches > 1
}

private fun isCatalogStaleFailure(error: Exception): Boolean =
    error::class.simpleName == "CatalogStaleException" || error.message == "catalog_stale"

/**
 * Raw metadata and artist-preview cache with single-flight and bounded resources.
 * Calls are serialized only for short bookkeeping; network lambdas run on an owned IO child scope.
 *
 * The trailing bound callbacks are optional and additive. When F wires them, each receives the
 * captured request session's `(id, generation, language)` from the original admission, so B can
 * validate the expected catalog generation against its request snapshot and bind the explicit
 * language without reading live credentials/language after a dispatcher hop. Existing 7-argument
 * constructors remain source-compatible.
 */
internal class DesktopTrackEnricher(
    scope: CoroutineScope,
    private val generation: () -> Long,
    private val language: () -> String,
    private val lookup: suspend (String) -> Song?,
    private val artist: suspend (String) -> TrackArtist?,
    private val findArtist: suspend (String) -> String?,
    private val nowMs: () -> Long,
    private val boundLookup: (suspend (videoId: String, generation: Long, language: String) -> Song?)? = null,
    private val boundArtist: (suspend (artistId: String, generation: Long, language: String) -> TrackArtist?)? = null,
    private val boundFindArtist: (suspend (name: String, generation: Long, language: String) -> String?)? = null,
) : TrackMetadataEnricher {
    private val lock = Any()
    private val parentJob = SupervisorJob(scope.coroutineContext[Job])
    private val workScope = CoroutineScope(scope.coroutineContext + parentJob + Dispatchers.IO)
    private val permits = Semaphore(MAX_ACTIVE_REQUESTS)
    private val closeStarted = AtomicBoolean(false)

    private var epoch = 0L
    private var lastGeneration: Long? = null
    private var lastLanguage: String? = null
    private var languageRevision = 0L
    @Volatile
    private var closed = false

    private val songCache = LinkedHashMap<CacheKey, CacheEntry<CatalogSong>>(16, 0.75f, true)
    private val artistCache = LinkedHashMap<CacheKey, CacheEntry<CatalogArtist>>(16, 0.75f, true)
    private val songInflight = HashMap<RequestKey, Inflight<CatalogSong>>()
    private val artistInflight = HashMap<RequestKey, Inflight<CatalogArtist>>()
    private val searchInflight = HashMap<RequestKey, Inflight<String>>()
    private val slotWaiters = ArrayDeque<SlotWaiter>()
    private var pendingGrants = 0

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

    /** Wakes all queued waiters (session reset/rotation/close); they re-enter and observe the new state. */
    private fun drainSlotWaitersLocked(signals: Signals) {
        while (slotWaiters.isNotEmpty()) {
            val waiter = slotWaiters.removeFirst()
            if (!waiter.granted) {
                waiter.granted = true
                pendingGrants += 1
                signals.waiters += waiter.deferred
            }
        }
    }

    /** Grants wakeups only for free owner capacity, bounding wakeups per completion. */
    private fun wakeSlotWaitersLocked(signals: Signals) {
        var capacity = MAX_INFLIGHT_OWNERS - inflightCountLocked() - pendingGrants
        while (capacity > 0 && slotWaiters.isNotEmpty()) {
            val waiter = slotWaiters.removeFirst()
            if (waiter.granted) continue
            waiter.granted = true
            pendingGrants += 1
            signals.waiters += waiter.deferred
            capacity -= 1
        }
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

    private fun releaseSlotWaiter(waiter: SlotWaiter) {
        val signals = Signals()
        synchronized(lock) {
            slotWaiters.remove(waiter)
            if (waiter.granted) {
                waiter.granted = false
                if (pendingGrants > 0) pendingGrants -= 1
            }
            wakeSlotWaitersLocked(signals)
        }
        signals.fire()
    }

    private suspend fun <R, T> request(
        id: String,
        cache: LinkedHashMap<CacheKey, CacheEntry<T>>?,
        inflight: HashMap<RequestKey, Inflight<T>>,
        maxEntries: Int,
        expectedSession: Session,
        fetch: suspend (Session) -> R?,
        sanitize: (R) -> T?,
    ): T? {
        var pendingGrant: SlotWaiter? = null
        while (true) {
            try {
                currentCoroutineContext().ensureActive()
            } catch (e: CancellationException) {
                pendingGrant?.let { releaseSlotWaiter(it); pendingGrant = null }
                throw e
            }
            val signals = Signals()
            val ready: Ready<T> = synchronized(lock) {
                pendingGrant?.let { grant ->
                    if (grant.granted) {
                        grant.granted = false
                        if (pendingGrants > 0) pendingGrants -= 1
                    }
                    pendingGrant = null
                }
                val decision: Ready<T> = if (closed || !parentJob.isActive) {
                    Ready.Done
                } else {
                    val session = syncLocked(signals)
                    if (session != expectedSession) {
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
                                if (slotWaiters.size + pendingGrants >= MAX_ADMISSION_WAITERS) {
                                    Ready.Done
                                } else {
                                    val waiter = SlotWaiter()
                                    slotWaiters.addLast(waiter)
                                    Ready.WaitSlot(waiter)
                                }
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
                wakeSlotWaitersLocked(signals)
                decision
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
                    val waiter = ready.waiter
                    try {
                        waiter.deferred.await()
                    } catch (e: CancellationException) {
                        releaseSlotWaiter(waiter)
                        throw e
                    }
                    pendingGrant = waiter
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

    private suspend fun <R, T> execute(
        request: Inflight<T>,
        cache: LinkedHashMap<CacheKey, CacheEntry<T>>?,
        inflight: HashMap<RequestKey, Inflight<T>>,
        maxEntries: Int,
        fetch: suspend (Session) -> R?,
        sanitize: (R) -> T?,
    ) {
        var outcome: Outcome<T> = Outcome.Cancelled
        try {
            val raw: R? = permits.withPermit {
                val signals = Signals()
                val current = synchronized(lock) {
                    val live = syncLocked(signals)
                    !closed && parentJob.isActive && !request.settled &&
                        request.job?.isActive == true && live == request.session
                }
                signals.fire()
                if (!current) throw CancellationException("stale session")
                currentCoroutineContext().ensureActive()
                withTimeoutOrNull(REQUEST_TIMEOUT_MS) { fetch(request.session) }
            }
            currentCoroutineContext().ensureActive()
            val sanitized = if (raw == null) null else sanitize(raw)
            outcome = if (sanitized == null) Outcome.Negative else Outcome.Value(sanitized)
        } catch (e: CancellationException) {
            outcome = Outcome.Cancelled
            throw e
        } catch (e: Exception) {
            outcome = if (isCatalogStaleFailure(e)) Outcome.Cancelled else Outcome.Negative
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
            wakeSlotWaitersLocked(signals)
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
            wakeSlotWaitersLocked(signals)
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
                wakeSlotWaitersLocked(signals)
                detached = true
            }
        }
        if (detached) signals.fire()
    }

    private suspend fun findArtistId(name: String, session: Session): String? {
        val query = cleanBounded(name, MAX_ARTIST_CHARS) ?: return null
        val key = normalizeCatalogMatchKey(name) ?: return null
        val bound = boundFindArtist
        return request<String, String>(
            id = key,
            cache = null,
            inflight = searchInflight,
            maxEntries = 0,
            expectedSession = session,
            fetch = { captured ->
                if (bound != null) bound(query, captured.generation, captured.language) else findArtist(query)
            },
            sanitize = { validCatalogId(it, MAX_ID_CHARS) },
        )
    }

    override suspend fun enrich(song: Song): Song? {
        currentCoroutineContext().ensureActive()
        val videoId = validCatalogId(song.videoId, MAX_ID_CHARS) ?: return null
        if (!song.needsRepair()) return null
        val session = currentSession() ?: return null
        val boundLookupFn = boundLookup
        val raw = request<Song, CatalogSong>(
            id = videoId,
            cache = songCache,
            inflight = songInflight,
            maxEntries = SONG_CACHE_MAX,
            expectedSession = session,
            fetch = { captured ->
                val candidate = if (boundLookupFn != null) {
                    boundLookupFn(videoId, captured.generation, captured.language)
                } else {
                    lookup(videoId)
                }
                if (candidate != null && candidate.videoId.trim() == videoId) candidate else null
            },
            sanitize = { sanitizeCatalogSong(it) },
        )
        if (!sessionStillCurrent(session)) return null
        val rawSong = raw?.song
        var merged = if (rawSong != null) song.mergeMissing(rawSong) else song

        val primary = primaryArtistMissingId(merged)
        if (primary != null) {
            val rawAmbiguous = raw?.ambiguousArtistKeys?.contains(primary.key) == true ||
                raw?.clippedDisplayKeys?.contains(primary.key) == true
            val ambiguous = rawAmbiguous || artistKeyAmbiguous(primary.key, merged)
            if (!ambiguous && primary.evidenceValid) {
                if (!sessionStillCurrent(session)) return null
                val foundId = findArtistId(primary.name, session)
                if (!sessionStillCurrent(session)) return null
                if (foundId != null) {
                    val boundArtistFn = boundArtist
                    val profile = request<TrackArtist, CatalogArtist>(
                        id = foundId,
                        cache = artistCache,
                        inflight = artistInflight,
                        maxEntries = ARTIST_CACHE_MAX,
                        expectedSession = session,
                        fetch = { captured ->
                            if (boundArtistFn != null) {
                                boundArtistFn(foundId, captured.generation, captured.language)
                            } else {
                                artist(foundId)
                            }
                        },
                        sanitize = { sanitizeCatalogArtist(it) },
                    )
                    if (!sessionStillCurrent(session)) return null
                    if (
                        profile != null && profile.nameEvidenceValid &&
                        profile.nameKey != null && profile.nameKey == primary.key
                    ) {
                        // Common merge cleanup also sanitizes the original row (title/credits) on fallback changes.
                        merged = merged.mergeMissing(
                            Song(
                                videoId = merged.videoId,
                                title = "",
                                artists = listOf(primary.name),
                                artistIds = listOf(foundId),
                            ),
                        )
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
        val session = currentSession() ?: return null
        val bound = boundArtist
        return request<TrackArtist, CatalogArtist>(
            id = id,
            cache = artistCache,
            inflight = artistInflight,
            maxEntries = ARTIST_CACHE_MAX,
            expectedSession = session,
            fetch = { captured ->
                if (bound != null) bound(id, captured.generation, captured.language) else artist(id)
            },
            sanitize = { sanitizeCatalogArtist(it) },
        )?.artist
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
        if (!closeStarted.compareAndSet(false, true)) return
        val deadlineNs = System.nanoTime() + CLOSE_JOIN_TIMEOUT_MS * 1_000_000L
        closed = true
        val signals = Signals()
        val done = CompletableDeferred<Unit>()
        val worker = Thread({
            try {
                synchronized(lock) {
                    resetLocked(signals)
                }
                signals.fire()
                SIGNAL_EXECUTOR.execute {
                    try {
                        parentJob.cancel()
                    } catch (_: Throwable) {
                        // Isolated from the closing deadline.
                    }
                }
                runBlocking { parentJob.join() }
            } catch (_: Throwable) {
                // Closing stays bounded even if a handler blocks or fails.
            } finally {
                done.complete(Unit)
            }
        }, "xmusic-enricher-close")
        worker.isDaemon = true
        worker.start()
        val remainingMs = (deadlineNs - System.nanoTime()) / 1_000_000L
        if (remainingMs > 0) {
            withTimeoutOrNull(remainingMs) { done.await() }
        }
    }
}
