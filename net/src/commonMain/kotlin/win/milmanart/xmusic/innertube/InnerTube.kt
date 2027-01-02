package win.milmanart.xmusic.innertube

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Url
import io.ktor.http.URLBuilder
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.concurrent.Volatile
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.platformLocked
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog

/**
 * YouTube Music InnerTube with optional authenticated Premium 256 kbps resolution:
 * - Catalog (search, playlists, radio): WEB_REMIX on music.youtube.com.
 * - Path A (signed-in Premium, when cookies + [jsSolver] are available): authenticated `WEB_REMIX` -> `TVHTML5`
 *   with SAPISIDHASH + `yt_dlp_ejs` V8 sig/n challenge solver -> unlocks itag `774` (Opus 256 kbps).
 * - Path B (signed-out / non-Premium / fallback): `VISIONOS` (+ `visitorData`) or `ANDROID_VR` -> Opus 251 (~160 kbps).
 */
open class InnerTube(
    private val http: HttpClient,
    private val prefs: Prefs? = null,
    private val jsSolver: JsChallengeSolver? = null,
    /** Non-redirecting client for youtubei/v1 calls that carry a Cookie header (prevents cross-host cookie leaks). */
    private val httpNoRedirect: HttpClient = http,
) {
    private data class PlayerBundle(val fetchedMonoMs: Long, val playerUrl: String, val code: String, val sts: String)
    private data class StreamCacheKey(
        val videoId: String,
        val quality: Quality,
        val tier: AudioTier,
        val sessionGeneration: Long = 0L,
        val support: StreamSupport = StreamSupport(),
        val supportRevision: Long = 0L,
    )
    private data class CachedStream(val info: StreamInfo, val expiresAtMs: Long)
    private data class SessionSnapshot(
        val generation: Long,
        val cookie: String?,
        val sapisid: String?,
        val signedIn: Boolean,
        val support: StreamSupport = StreamSupport(),
        val supportRevision: Long = 0L,
    )
    private data class ResponseTiming(
        val valid: Boolean,
        val receivedAtMs: Long,
        val expiresAtMs: Long,
        val availableAtMs: Long,
    )
    private data class ObservedResponse(
        val responseIndex: Int,
        val client: PlayerClient,
        val response: JsonElement,
        val offers: List<AudioOffer>,
        val bundle: PlayerBundle?,
        val timing: ResponseTiming,
    )
    private sealed class OfferOutcome {
        data class Resolved(val info: StreamInfo) : OfferOutcome()
        data class Failed(val error: Exception) : OfferOutcome()
    }
    private data class OfferOutcomeKey(
        val responseIndex: Int,
        val clientName: String,
        val offer: AudioOffer,
    )
    private class ResolutionLedger {
        private val outcomes = mutableMapOf<OfferOutcomeKey, OfferOutcome>()
        fun get(entry: ObservedResponse, offer: AudioOffer): OfferOutcome? =
            outcomes[OfferOutcomeKey(entry.responseIndex, entry.client.name, offer)]
        fun put(entry: ObservedResponse, offer: AudioOffer, outcome: OfferOutcome) {
            outcomes[OfferOutcomeKey(entry.responseIndex, entry.client.name, offer)] = outcome
        }
    }

    /**
     * Solver results are a pure function of the player bundle and challenge values, so memoize them
     * separately from per-offer metadata (raw JSON fields vary between duplicate rows).
     */
    private class ChallengeMemo {
        private data class ChallengeKey(
            val playerKey: String,
            val nChallenges: List<String>,
            val sigChallenges: List<String>,
        )
        private sealed class SolveOutcome {
            data class Solved(val nMap: Map<String, String>, val sigMap: Map<String, String>) : SolveOutcome()
            data class Failed(val error: Exception) : SolveOutcome()
        }

        private val outcomes = mutableMapOf<ChallengeKey, SolveOutcome>()

        suspend fun solve(
            bundle: PlayerBundle,
            solver: JsChallengeSolver,
            nChallenges: List<String>,
            sigChallenges: List<String>,
            budget: BestSolveBudget?,
        ): Pair<Map<String, String>, Map<String, String>> {
            val key = ChallengeKey(bundle.playerUrl, nChallenges, sigChallenges)
            when (val cached = outcomes[key]) {
                is SolveOutcome.Solved -> return cached.nMap to cached.sigMap
                is SolveOutcome.Failed -> throw cached.error
                null -> Unit
            }
            if (budget != null && !budget.tryUse()) throw BestBudgetExceededException()
            val outcome = try {
                val (nMap, sigMap) = solver.solve(
                    playerKey = bundle.playerUrl,
                    getPlayerJs = { bundle.code },
                    nChallenges = nChallenges,
                    sigChallenges = sigChallenges,
                )
                SolveOutcome.Solved(nMap, sigMap)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SolveOutcome.Failed(e)
            }
            outcomes[key] = outcome
            return when (outcome) {
                is SolveOutcome.Solved -> outcome.nMap to outcome.sigMap
                is SolveOutcome.Failed -> throw outcome.error
            }
        }
    }

    private class BestSolveBudget(max: Int) {
        private var remaining = max
        fun tryUse(): Boolean {
            if (remaining <= 0) return false
            remaining -= 1
            return true
        }
    }

    private class BestBudgetExceededException : Exception("best_budget")
    private data class PanelPrimary(
        val renderer: JsonElement,
        val counterpartId: String?,
        val unplayable: Boolean,
    )
    private class StreamFlight(val key: StreamCacheKey) {
        val deferred = CompletableDeferred<StreamInfo>()
        @Volatile var revoked: Boolean = false
        var ownerDone: Boolean = false
        var waiters: Int = 0
    }
    private data class RetainedFallback(val rank: Int, val info: StreamInfo)
    private enum class StopReason { RANK_ZERO, REFRESH, LOGIN }

    /** Serializes credential/premium state changes; never held across HTTP or user callbacks. */
    private val sessionLock = Any()
    @Volatile private var sessionGeneration = 0L
    private var streamSupport = StreamSupport()
    private var supportRevision = 0L

    private val json = Json { ignoreUnknownKeys = true }
    private val visitorMutex = Mutex()
    private val playerMutex = Mutex()
    /** Synchronous locks: every critical section is non-suspending, so [setCookie] can clear state deterministically. */
    private val healthLock = Any()
    private val unauthorizedLock = Any()
    private val streamCacheLock = Any()
    private val streamCache = LinkedHashMap<StreamCacheKey, CachedStream>()
    private val inflightStreams = mutableMapOf<StreamCacheKey, StreamFlight>()
    private val activeFlights = mutableSetOf<StreamFlight>()
    private var healthSessionGeneration = 0L
    private var healthSupportRevision = 0L
    @Volatile private var lastUnauthorizedMonoMs = -1L
    /** Injectables for deterministic tests (TTL/cache, debounce, cooldown). */
    internal var nowMs: () -> Long = { Platform.nowMs() }
    internal var monoMs: () -> Long = { Platform.monoMs() }
    /** Internal test barriers invoked after a state stamp change and before older cache work is retired. */
    internal var beforeSessionCacheRetire: ((Long) -> Unit)? = null
    internal var beforeSupportCacheRetire: ((Long) -> Unit)? = null
    /** Called once (10 s debounce) when an authorized call gets HTTP 401. */
    @Volatile var onUnauthorized: (() -> Unit)? = null
    /**
     * Generation-aware variant used by hosts that publish/clear credentials concurrently. The callback receives the
     * session generation whose request got 401 and must serialize compare-and-clear with login publication.
     */
    @Volatile var onUnauthorizedForGeneration: ((Long) -> Unit)? = null
    private val _premiumState = MutableStateFlow<Boolean?>(null)
    val premiumState: StateFlow<Boolean?> = _premiumState.asStateFlow()
    /** Current catalog/account generation, including guest sessions. */
    val catalogGeneration: Long get() = platformLocked(sessionLock) { sessionGeneration }
    /** Monotonic decoder-support revision; callers use it to reject stale delayed results. Not part of FileIdentity. */
    val streamSupportRevision: Long get() = platformLocked(sessionLock) { supportRevision }
    // visitorData is what makes VISIONOS pass the "not a bot" check; it is reused across sessions (service data only).
    private var visitorData: String? = prefs?.get(KEY_VISITOR)
    private var playerBundle: PlayerBundle? = null
    private val clientFails = mutableMapOf<String, Int>()
    private val clientDemotedUntil = mutableMapOf<String, Long>()
    private var cookie: String? = null
    private var sapisid: String? = null
    private val _signedIn = MutableStateFlow(false)
    val signedIn: StateFlow<Boolean> = _signedIn.asStateFlow()
    private val diagnosticStatuses = setOf("LOGIN_REQUIRED", "UNPLAYABLE", "ERROR", "LIVE_STREAM_OFFLINE", "AGE_CHECK_REQUIRED")
    private val playbackStartedMs = Platform.monoMs()
    private val playbackEvents = MutableStateFlow(emptyList<String>())

    fun playbackDiagnostics(): String = playbackEvents.value.joinToString("\n")

    fun playbackEvent(message: String) {
        val line = "+${Platform.monoMs() - playbackStartedMs} ms  $message"
        playbackEvents.update { (it + line).takeLast(100) }
    }

    private fun playbackFailure(client: String, failure: Exception) {
        val status = (failure as? InnerTubeException)?.playabilityStatus
            ?.takeIf { it in diagnosticStatuses }
            ?: "resolution_failed"
        playbackEvent("$client: $status")
    }

    /** Attaches or clears YouTube Music web cookies for personalized Home/Search/Library and Premium 256 kbps. */
    open fun setCookie(raw: String?) {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() }
        val map = LinkedHashMap<String, String>()
        if (trimmed != null) {
            for (part in trimmed.split(';')) {
                val eq = part.indexOf('=')
                if (eq > 0) map[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
            }
        }
        val sid = listOf("__Secure-3PAPISID", "SAPISID", "__Secure-1PAPISID")
            .firstNotNullOfOrNull { key -> map[key]?.takeIf { it.isNotBlank() } }
        val newSignedIn = sid != null
        val (prevSignedIn, generation) = platformLocked(sessionLock) {
            val previous = _signedIn.value
            cookie = if (sid != null) trimmed else null
            sapisid = sid
            // Every call, including a true -> true replacement, starts a new session generation.
            sessionGeneration += 1
            _signedIn.value = newSignedIn
            _premiumState.value = null
            previous to sessionGeneration
        }
        platformLocked(healthLock) {
            // Health stamps advance monotonically so overlapping setters cannot overwrite a newer stamp.
            if (generation > healthSessionGeneration) {
                clientFails.clear()
                clientDemotedUntil.clear()
                healthSessionGeneration = generation
            }
        }
        beforeSessionCacheRetire?.invoke(generation)
        retireStreamCacheBefore(sessionGeneration = generation)
        platformLocked(unauthorizedLock) {
            lastUnauthorizedMonoMs = -1L
        }
        if (prevSignedIn != newSignedIn) {
            xlog("yt: visitor cleared on auth transition ($prevSignedIn -> $newSignedIn)")
            visitorData = null
            prefs?.put(KEY_VISITOR, null)
            prefs?.put(KEY_VISITOR_TS, null)
        }
    }

    /** One consistent snapshot of the session credentials taken before issuing HTTP. */
    private fun sessionSnapshot(): SessionSnapshot = platformLocked(sessionLock) {
        SessionSnapshot(sessionGeneration, cookie, sapisid, _signedIn.value, streamSupport, supportRevision)
    }

    /**
     * Captures the session snapshot for a bound metadata request. A mismatched expected generation fails
     * before any HTTP is issued, so an old-epoch caller never reuses new credentials or a stale result.
     */
    private fun captureCatalogSession(expectedGeneration: Long?): SessionSnapshot? {
        if (expectedGeneration == null) return null
        val snapshot = sessionSnapshot()
        if (snapshot.generation != expectedGeneration) {
            throw CatalogStaleException(expectedGeneration, snapshot.generation)
        }
        return snapshot
    }

    private fun ensureCatalogGeneration(expectedGeneration: Long?) {
        if (expectedGeneration == null) return
        val actual = catalogGeneration
        if (actual != expectedGeneration) {
            throw CatalogStaleException(expectedGeneration, actual)
        }
    }

    /**
     * Binds one catalog operation to the expected session generation: rejects a stale start before HTTP,
     * rechecks every successful/null result, and translates failures after a rotation to the stale contract.
     * Cancellation always wins and is rethrown first.
     */
    private suspend fun <T> withCatalogGeneration(
        expectedGeneration: Long?,
        block: suspend (SessionSnapshot?) -> T,
    ): T {
        val snapshot = captureCatalogSession(expectedGeneration)
        try {
            val result = block(snapshot)
            ensureCatalogGeneration(expectedGeneration)
            return result
        } catch (e: CancellationException) {
            throw e
        } catch (e: CatalogStaleException) {
            throw e
        } catch (e: Throwable) {
            if (expectedGeneration != null) {
                val actual = catalogGeneration
                if (actual != expectedGeneration) {
                    throw CatalogStaleException(expectedGeneration, actual)
                }
            }
            throw e
        }
    }

    private fun isSessionGenerationCurrent(generation: Long): Boolean = platformLocked(sessionLock) {
        sessionGeneration == generation && _signedIn.value
    }

    private fun isSnapshotCurrent(snapshot: SessionSnapshot): Boolean = platformLocked(sessionLock) {
        sessionGeneration == snapshot.generation &&
            _signedIn.value == snapshot.signedIn &&
            streamSupport == snapshot.support &&
            supportRevision == snapshot.supportRevision
    }

    /**
     * Updates decoder support without touching authentication. A real change gets its own monotonic
     * revision, clears cached/in-flight stream visibility and prevents old fills from entering the new epoch.
     */
    fun setStreamSupport(value: StreamSupport) {
        val (changed, revision) = platformLocked(sessionLock) {
            if (streamSupport == value) {
                false to supportRevision
            } else {
                streamSupport = value
                supportRevision += 1
                true to supportRevision
            }
        }
        if (!changed) return
        platformLocked(healthLock) {
            if (revision > healthSupportRevision) {
                healthSupportRevision = revision
            }
        }
        beforeSupportCacheRetire?.invoke(revision)
        retireStreamCacheBefore(supportRevision = revision)
    }

    /** Publishes a Premium probe/resolve result only for the session that produced it. */
    private fun publishPremium(premium: Boolean, generation: Long, probe: Boolean): Boolean = platformLocked(sessionLock) {
        when {
            sessionGeneration != generation || !_signedIn.value -> false
            premium -> {
                _premiumState.value = true
                true
            }
            probe && _premiumState.value == null -> {
                _premiumState.value = false
                true
            }
            else -> false
        }
    }

    // ---- account / premium ----

    /** Signed-in account header (`account/account_menu`), or null when signed out. */
    open suspend fun accountInfo(): YouTubeAccountInfo? {
        val snapshot = sessionSnapshot()
        if (!snapshot.signedIn || snapshot.cookie == null) return null
        val r = remix("account/account_menu", session = snapshot) {}
        // A late response from a replaced session must not be published as the current account.
        if (!isSessionGenerationCurrent(snapshot.generation)) return null
        val header = r.findFirst("activeAccountHeaderRenderer") ?: return null
        val name = header["accountName"].plainText() ?: return null
        val email = header["email"].plainText()
        val handle = header["channelHandle"].plainText()
        val avatar = header["accountPhoto"].findFirst("thumbnails").list.lastOrNull()?.get("url").str
            ?.takeIf { it.isNotBlank() }
        return YouTubeAccountInfo(name = name, email = email, handle = handle, avatarUrl = avatar)
    }

    private fun JsonElement?.plainText(): String? =
        text()?.takeIf { it.isNotBlank() } ?: str?.takeIf { it.isNotBlank() }

    /**
     * Independent Premium probe: queries the established authenticated clients with one session snapshot and
     * inspects normalized valid offers before capability filtering, solving, ranking or cache lookup.
     * A conclusive fully successful negative probe may publish `false`; partial failures stay unknown.
     * Ordinary stream resolutions only ever raise [premiumState] to `true`, never drop it back to `false`.
     */
    open suspend fun probePremium(probeVideoId: String = "rrTMQweIUzs"): Boolean {
        val snapshot = sessionSnapshot()
        if (!snapshot.signedIn || snapshot.cookie.isNullOrBlank() || snapshot.sapisid.isNullOrBlank() || jsSolver == null) return false
        val authClients = PlayerClient.AUTH
        var conclusiveNegatives = 0
        var inconclusive = false
        var premiumFound = false
        for (client in authClients) {
            if (!client.supportsCookies) {
                inconclusive = true
                continue
            }
            try {
                val (response, _) = playerResponse(client, probeVideoId, visitor = null, session = snapshot)
                if (response["playabilityStatus"]["status"].str != "OK") {
                    inconclusive = true
                    continue
                }
                if (!responseVideoIdMatches(response, probeVideoId)) {
                    inconclusive = true
                    continue
                }
                val receivedAt = nowMs()
                val timing = responseTiming(response, receivedAt)
                if (!timing.valid) {
                    inconclusive = true
                    continue
                }
                val offers = parseAudioOffers(response, probeVideoId)
                val liveOffers = offers.filter { isOfferLiveAt(it, timing, receivedAt) }
                if (liveOffers.any { it.format.premium }) {
                    premiumFound = true
                    break
                }
                if (liveOffers.isEmpty()) {
                    inconclusive = true
                } else {
                    conclusiveNegatives += 1
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                inconclusive = true
            }
        }
        if (premiumFound) {
            if (!isSessionGenerationCurrent(snapshot.generation)) return false
            publishPremium(premium = true, generation = snapshot.generation, probe = true)
            return isSessionGenerationCurrent(snapshot.generation)
        }
        if (inconclusive || conclusiveNegatives != authClients.size) return false
        if (!isSessionGenerationCurrent(snapshot.generation)) return false
        publishPremium(premium = false, generation = snapshot.generation, probe = true)
        return false
    }

    // A getter: the language can change while the app runs (Settings → Язык / Language).
    private val hl get() = Platform.language().let { if (it in SUPPORTED_HL) it else "en" }

    /** Explicit metadata language binds the request body instead of re-reading the live language after a dispatcher hop. */
    private fun requestHl(language: String?): String {
        if (language == null) return hl
        val normalized = language.trim().lowercase()
        return if (normalized in SUPPORTED_HL) normalized else "en"
    }

    private val gl = Platform.region().ifBlank { "US" }

    // ---- catalog ----

    suspend fun search(query: String): SearchResults = withContext(Dispatchers.Default) {
        val songs = async { parseSongs(remix("search", query = query, params = PARAMS_SONGS)) }
        val videos = async { runCatching { parseSongs(remix("search", query = query, params = PARAMS_VIDEOS)) }.getOrDefault(emptyList()) }
        val artists = async { runCatching { parseTiles(remix("search", query = query, params = PARAMS_ARTISTS)) }.getOrDefault(emptyList()) }
        val albums = async { runCatching { parseTiles(remix("search", query = query, params = PARAMS_ALBUMS)) }.getOrDefault(emptyList()) }
        val playlists = async { runCatching { parseTiles(remix("search", query = query, params = PARAMS_PLAYLISTS)) }.getOrDefault(emptyList()) }
        val songList = songs.await()
        val seenIds = songList.map { it.videoId }.toSet()
        val videoList = videos.await().filter { it.videoId !in seenIds }.take(12)
        SearchResults(
            query = query,
            songs = songList,
            albums = albums.await().filter { it.kind == Tile.Kind.ALBUM },
            playlists = playlists.await().filter { it.kind == Tile.Kind.PLAYLIST },
            videos = videoList,
            artists = artists.await().filter { it.kind == Tile.Kind.ARTIST },
        )
    }

    /** The home feed and its original filter chips, for either the signed-in or guest session. */
    open suspend fun home(personalized: Boolean, filter: HomeFilter? = null): HomeFeed = withContext(Dispatchers.Default) {
        val r = remix("browse", authenticated = personalized) {
            put("browseId", "FEmusic_home")
            filter?.let { put("params", it.params) }
        }
        val sections = r["contents"].findFirst("sectionListRenderer")
        val shelves = homeShelves(sections)
        if (shelves.isEmpty()) throw InnerTubeException("YouTube Music home is empty")
        val filters = r.findAll("chipCloudChipRenderer").mapNotNull {
            val endpoint = it.findFirst("browseEndpoint")
            if (endpoint["browseId"].str != "FEmusic_home") return@mapNotNull null
            val params = endpoint["params"].str?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val title = it["text"].text()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            HomeFilter(title, params)
        }.distinctBy { it.params }
        return@withContext HomeFeed(shelves, filters, homeContinuation(sections), r["responseContext"]["visitorData"].str ?: visitorData)
    }

    suspend fun homeMore(feed: HomeFeed, personalized: Boolean): HomeFeed = withContext(Dispatchers.Default) {
        val token = feed.continuation ?: return@withContext feed
        val r = remix("browse", authenticated = personalized, requestVisitor = feed.visitor) {
            put("continuation", token)
        }
        val sections = r["continuationContents"]["sectionListContinuation"]
            ?: r.findFirst("appendContinuationItemsAction")
        val incoming = homeShelves(sections)
        val shelves = (feed.shelves + incoming).distinctBy { shelf -> shelf.title to shelf.tiles.map { it.kind to it.id } }
        val seen = feed.seenContinuations + token
        val next = homeContinuation(sections)?.takeIf { it !in seen }
        return@withContext feed.copy(shelves = shelves, continuation = next, seenContinuations = seen)
    }

    private fun homeShelves(sections: JsonElement?): List<Shelf> {
        val entries = (sections["contents"] ?: sections["items"] ?: sections["continuationItems"]).list
        if (entries.any { it["musicTwoRowItemRenderer"] != null || it["musicResponsiveListItemRenderer"] != null }) {
            return listOfNotNull(parseBrowseShelf(sections ?: return emptyList()))
        }
        return entries.flatMap { item ->
            val wrapper = item["itemSectionRenderer"]
            if (wrapper != null) homeShelves(wrapper)
            else listOfNotNull((item["musicCarouselShelfRenderer"] ?: item["musicImmersiveCarouselShelfRenderer"]
                ?: item["musicShelfRenderer"] ?: item["gridRenderer"])?.let(::parseBrowseShelf))
        }
    }

    private fun homeContinuation(sections: JsonElement?): String? =
        sections["continuations"].list.firstNotNullOfOrNull { it["nextContinuationData"]["continuation"].str }
            ?: (sections["contents"] ?: sections["items"] ?: sections["continuationItems"]).list
                .asReversed().firstNotNullOfOrNull { item ->
                    item["continuationItemRenderer"].findFirst("continuationCommand")["token"].str
                        ?: (item["itemSectionRenderer"] ?: item["gridRenderer"] ?: item["musicShelfRenderer"])?.let(::homeContinuation)
                }

    suspend fun discovery(view: ExploreView, personalized: Boolean): HomeDiscovery = withContext(Dispatchers.Default) {
        var r = remix("browse", authenticated = personalized) { put("browseId", view.browseId) }
        if (personalized && r["contents"] == null) {
            r = remix("browse", authenticated = false) { put("browseId", view.browseId) }
        }
        val shelves = homeShelves(r["contents"].findFirst("sectionListRenderer"))
        val groups = browseShelves(r).mapNotNull { shelf ->
            val topics = shelf.findAll("musicNavigationButtonRenderer").mapNotNull { button ->
                val endpoint = button.findFirst("browseEndpoint")
                if (endpoint["browseId"].str != "FEmusic_moods_and_genres_category") return@mapNotNull null
                val params = endpoint["params"].str ?: return@mapNotNull null
                val title = button["buttonText"].text() ?: return@mapNotNull null
                DiscoveryTopic(title, params)
            }.distinctBy { it.params }
            if (topics.isEmpty()) null else TopicGroup(shelfTitle(shelf), topics)
        }
        if (shelves.isEmpty() && groups.isEmpty()) throw InnerTubeException("YouTube Music Explore is empty")
        return@withContext HomeDiscovery(shelves, groups)
    }

    suspend fun libraryPage(
        category: LibraryCategory,
        order: LibraryOrder,
        token: String? = null,
    ): LibraryPageData = withContext(Dispatchers.Default) {
        val r = remix("browse") {
            put("browseId", category.browseId)
            order.params?.let { put("params", it) }
            token?.let { put("continuation", it) }
        }
        val sections = r["contents"].findFirst("sectionListRenderer")
            ?: (r["continuationContents"] as? JsonObject)?.values?.firstOrNull()
            ?: r.findFirst("appendContinuationItemsAction")
        val tiles = homeShelves(sections).flatMap { it.tiles }.distinctBy { it.kind to it.id }
        val items = when (category) {
            LibraryCategory.PROFILES -> tiles.filter { it.kind == Tile.Kind.PROFILE }
            LibraryCategory.UPLOADS -> tiles.filter { it.song != null }.map { it.copy(kind = Tile.Kind.UPLOAD) }
            else -> tiles
        }
        return@withContext LibraryPageData(items, homeContinuation(sections)?.takeIf { it != token })
    }

    suspend fun topicPlaylists(topic: DiscoveryTopic): List<Shelf> = withContext(Dispatchers.Default) {
        val r = remix("browse", authenticated = false) {
            put("browseId", "FEmusic_moods_and_genres_category")
            put("params", topic.params)
        }
        val seen = mutableSetOf<String>()
        return@withContext browseShelves(r).mapNotNull(::parseBrowseShelf).mapNotNull { shelf ->
            val tiles = shelf.tiles.filter { it.kind == Tile.Kind.PLAYLIST && seen.add(it.id) }
            shelf.copy(tiles = tiles).takeIf { tiles.isNotEmpty() }
        }.ifEmpty { throw InnerTubeException("YouTube Music topic playlists are empty") }
    }

    private fun browseShelves(root: JsonElement): List<JsonElement> =
        root.findAll("musicCarouselShelfRenderer") + root.findAll("musicShelfRenderer") + root.findAll("gridRenderer")

    private fun shelfTitle(shelf: JsonElement): String =
        shelf["header"].findFirst("title").text() ?: shelf["title"].text() ?: ""

    fun parseBrowseShelf(shelf: JsonElement): Shelf? {
        val entries = (shelf["contents"] ?: shelf["items"] ?: shelf["continuationItems"]).list
        val tiles = entries.mapNotNull { item ->
            item["musicTwoRowItemRenderer"]?.let(::parseTwoRow)
                ?: item["musicResponsiveListItemRenderer"]?.let { row ->
                    parseListTile(row) ?: parseListItem(row)?.let {
                        Tile(Tile.Kind.SONG, it.videoId, it.title, it.artistLine, it.thumb, it)
                    }
                }
        }.distinctBy { it.kind to it.id }
        // "Recommended genres" and similar shelves are built from musicNavigationButtonRenderer buttons.
        val topics = entries.mapNotNull { item ->
            val button = item["musicNavigationButtonRenderer"] ?: return@mapNotNull null
            val endpoint = button.findFirst("browseEndpoint")
            if (endpoint["browseId"].str != "FEmusic_moods_and_genres_category") return@mapNotNull null
            val params = endpoint["params"].str?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = button["buttonText"].text()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            DiscoveryTopic(title, params)
        }.distinctBy { it.params }
        val compact = tiles.isNotEmpty() && entries.filter { it["continuationItemRenderer"] == null }
            .all { it["musicResponsiveListItemRenderer"] != null }
        return Shelf(shelfTitle(shelf), tiles, compact, topics)
            .takeIf { it.tiles.isNotEmpty() || it.topics.isNotEmpty() }
    }

    suspend fun collection(browseId: String): Collection = withContext(Dispatchers.Default) {
        val id = if (browseId.startsWith("VL") || browseId.startsWith("MPRE") || browseId.startsWith("FE")) browseId else "VL$browseId"
        val playlistId = id.removePrefix("VL")
        if (playlistId.startsWith("RD")) {
            val panel = mixPanel(playlistId)
            return@withContext Collection(id, false, panel["title"].text().orEmpty(), "", null, panelSongs(panel), mixContinuation(panel))
        }
        val r = remix("browse") { put("browseId", id) }
        val header = r.findFirst("musicResponsiveHeaderRenderer") ?: r.findFirst("musicDetailHeaderRenderer")
        val title = header["title"].text() ?: ""
        val subtitle = listOfNotNull(header["straplineTextOne"].text(), header["subtitle"].text())
            .filter { it.isNotBlank() }.joinToString(" · ")
        val thumb = bestThumb(header.findFirst("thumbnails"))
        val shelf = r.findFirst("musicPlaylistShelfRenderer") ?: r.findFirst("musicShelfRenderer")
        val isAlbum = id.startsWith("MPRE")
        val songs = parseSongs(shelf ?: r).map { s ->
            // Album rows carry neither a cover nor the album name: take them from the header.
            if (isAlbum) s.copy(thumb = s.thumb ?: thumb, album = s.album ?: title, albumId = s.albumId ?: id) else s
        }
        return@withContext Collection(id, isAlbum, title, subtitle, thumb, songs, continuationOf(shelf ?: r))
    }

    suspend fun collectionMore(browseId: String, token: String): Pair<List<Song>, String?> = withContext(Dispatchers.Default) {
        val id = browseId.removePrefix("VL")
        if (id.startsWith("RD")) {
            val panel = mixPanel(id, token)
            return@withContext panelSongs(panel) to mixContinuation(panel)?.takeIf { it != token }
        }
        val r = remix("browse") { put("continuation", token) }
        val items = r.findFirst("continuationItems") ?: r.findFirst("musicPlaylistShelfContinuation") ?: r
        return@withContext parseSongs(items) to continuationOf(items)
    }

    private suspend fun mixPanel(playlistId: String, token: String? = null): JsonElement? {
        val r = remix("next", continuationToken = token) {
            put("playlistId", playlistId)
            put("isAudioOnly", true)
            put("enablePersistentPlaylistPanel", true)
            put("tunerSettingValue", "AUTOMIX_SETTING_NORMAL")
        }
        return r["continuationContents"]["playlistPanelContinuation"] ?: r.findFirst("playlistPanelRenderer")
    }

    private fun panelSongs(panel: JsonElement?): List<Song> =
        parsePanelSongs(panel)

    private fun mixContinuation(panel: JsonElement?): String? =
        panel.findFirst("nextRadioContinuationData")["continuation"].str ?: continuationOf(panel)

    /** Radio / "up next" for a song (what YouTube Music plays after it). */
    suspend fun radio(videoId: String): List<Song> = withContext(Dispatchers.Default) {
        val r = remix("next") {
            put("videoId", videoId)
            put("playlistId", "RDAMVM$videoId")
            put("isAudioOnly", true)
            put("tunerSettingValue", "AUTOMIX_SETTING_NORMAL")
        }
        return@withContext parsePanelSongs(r, excludeVideoId = videoId)
    }

    /** Shared request shape for the persistent audio-only "next" panel used by trackMedia and lookupTrack. */
    private suspend fun nextPanel(
        videoId: String,
        session: SessionSnapshot? = null,
        language: String? = null,
    ): JsonElement = remix("next", session = session, language = language) {
        put("videoId", videoId)
        put("isAudioOnly", true)
        put("enablePersistentPlaylistPanel", true)
        put("tunerSettingValue", "AUTOMIX_SETTING_NORMAL")
    }

    suspend fun trackMedia(videoId: String): TrackMedia = withContext(Dispatchers.Default) {
        val response = nextPanel(videoId)
        val entries = response.findAll("playlistPanelVideoWrapperRenderer")
        val wrapper = entries.firstOrNull {
            it["primaryRenderer"]["playlistPanelVideoRenderer"]["videoId"].str == videoId
        }
        val panel = wrapper["primaryRenderer"]["playlistPanelVideoRenderer"]
            ?: response.findAll("playlistPanelVideoRenderer").firstOrNull { it["videoId"].str == videoId }
        val type = panel["navigationEndpoint"].findFirst("musicVideoType").str
        val counterpart = wrapper["counterpart"].findFirst("playlistPanelVideoRenderer")
        val counterpartType = counterpart["navigationEndpoint"].findFirst("musicVideoType").str
        val clipId = when {
            type in clipTypes -> videoId
            counterpartType == null || counterpartType in clipTypes -> counterpart["videoId"].str
            else -> null
        }
        val year = panel["longBylineText"]["runs"].list.firstNotNullOfOrNull {
            it["text"].str?.trim()?.takeIf { text -> releaseYear.matches(text) }
        }
        val directStatus = panel.findAll("likeButtonRenderer").firstNotNullOfOrNull { it["likeStatus"].str }
        val nextStatus = panel.findAll("toggleMenuServiceItemRenderer").firstNotNullOfOrNull {
            it["defaultServiceEndpoint"]["likeEndpoint"]["status"].str?.takeIf { status ->
                status == "LIKE" || status == "INDIFFERENT"
            }
        }
        val liked = if (directStatus != null) directStatus == "LIKE" else nextStatus == "INDIFFERENT"
        val lyricsId = response.findAll("tabRenderer").firstNotNullOfOrNull { tab ->
            tab["endpoint"]["browseEndpoint"]["browseId"].str?.takeIf { it.startsWith("MPLY") }
        }
        return@withContext TrackMedia(clipId?.takeIf(videoIdPattern::matches), year, liked, lyricsId)
    }

    /**
     * Looks up metadata for one exact catalog video id from the persistent audio-only panel.
     * Only the exact primary renderer (wrapped or plain) is accepted; no dedupe, suggestions or fallback track.
     */
    suspend fun lookupTrack(
        videoId: String,
        expectedGeneration: Long? = null,
        language: String? = null,
    ): Song? = withContext(Dispatchers.Default) {
        withCatalogGeneration(expectedGeneration) { snapshot ->
            if (!videoIdPattern.matches(videoId)) return@withCatalogGeneration null
            val response = nextPanel(videoId, snapshot, language)
            val primary = findPanelPrimary(response, videoId) ?: return@withCatalogGeneration null
            if (primary.unplayable) return@withCatalogGeneration null
            val renderer = primary.renderer
            if (renderer["videoId"].str != videoId) return@withCatalogGeneration null
            val watch = renderer["navigationEndpoint"]["watchEndpoint"]
            if (watch != null && watch !is JsonNull) {
                if (watch !is JsonObject) return@withCatalogGeneration null
                if (watch.containsKey("videoId")) {
                    val navVideoId = watch["videoId"]
                    if (navVideoId !is JsonPrimitive || !navVideoId.isString || navVideoId.content != videoId) {
                        return@withCatalogGeneration null
                    }
                }
            }
            val parsed = parsePanelItem(renderer, primary.counterpartId) ?: return@withCatalogGeneration null
            sanitizeLookupSong(parsed, videoId)
        }
    }

    private fun panelEntries(response: JsonElement): List<JsonElement> {
        val root = response as? JsonObject ?: return emptyList()
        val rootContents = root["contents"]
        if (rootContents is JsonArray) return rootContents
        val continuation = root["continuationContents"]["playlistPanelContinuation"]
        if (continuation != null) return continuation["contents"].list
        val panel = root["playlistPanelRenderer"] ?: root.findFirst("playlistPanelRenderer") ?: return emptyList()
        return panel["contents"].list
    }

    private fun findPanelPrimary(response: JsonElement, videoId: String): PanelPrimary? {
        for (entry in panelEntries(response)) {
            if (entry !is JsonObject) continue
            val wrapper = entry["playlistPanelVideoWrapperRenderer"]
            if (wrapper != null) {
                val primary = wrapper["primaryRenderer"]["playlistPanelVideoRenderer"]
                if (primary != null && primary["videoId"].str == videoId) {
                    val counterpartId = wrapper["counterpart"].findFirst("playlistPanelVideoRenderer")["videoId"].str
                    val unplayable = primary["unplayableText"].isPresent() ||
                        wrapper["unplayableText"].isPresent() ||
                        primary["isPlayable"].isExplicitFalse() ||
                        wrapper["isPlayable"].isExplicitFalse()
                    return PanelPrimary(primary, counterpartId, unplayable)
                }
            }
            val plain = entry["playlistPanelVideoRenderer"]
            if (plain != null && plain["videoId"].str == videoId) {
                val unplayable = plain["unplayableText"].isPresent() || plain["isPlayable"].isExplicitFalse()
                return PanelPrimary(plain, null, unplayable)
            }
        }
        return null
    }

    private fun JsonElement?.isExplicitFalse(): Boolean {
        if (this !is JsonPrimitive) return false
        return !isString && content == "false"
    }

    private data class LookupArtistName(
        val display: String,
        val key: String,
        val clipped: Boolean,
    )

    /**
     * Normalizes display whitespace before any clipping. The whole raw name is scanned, so a long run
     * of spaces between two tokens cannot collapse into a shorter clipped identity.
     */
    private fun normalizeLookupArtistName(raw: String): LookupArtistName? {
        val out = StringBuilder()
        var pendingSpace = false
        var hardClipped = false
        fun appendChar(ch: Char) {
            if (out.length >= MAX_ARTIST_CHARS) {
                hardClipped = true
                return
            }
            out.append(ch)
        }
        for (ch in raw) {
            val code = ch.code
            val control = code < 0x20 || code == 0x7F || code in 0x80..0x9F ||
                ch == '\u2028' || ch == '\u2029'
            if (control || ch.isWhitespace()) {
                if (out.isNotEmpty()) pendingSpace = true
                continue
            }
            if (pendingSpace) {
                appendChar(' ')
                pendingSpace = false
            }
            appendChar(ch)
        }
        if (out.isNotEmpty() && out.last().isHighSurrogate()) out.deleteCharAt(out.length - 1)
        val display = out.toString().trimEnd()
        if (display.isEmpty()) return null
        val key = display.lowercase()
        return LookupArtistName(
            display = display,
            key = key,
            clipped = hardClipped || key.length >= ARTIST_CLIP_KEY_CHARS,
        )
    }

    private fun sanitizeLookupSong(song: Song, requestedId: String): Song? {
        if (song.videoId != requestedId || !videoIdPattern.matches(song.videoId)) return null
        val title = boundText(song.title, MAX_TITLE_CHARS)
        if (title.isEmpty()) return null
        val rawArtists = ArrayList<Pair<LookupArtistName, String>>()
        for (i in song.artists.indices) {
            val name = normalizeLookupArtistName(song.artists[i]) ?: continue
            val rawId = song.artistIds.getOrNull(i)?.trim().orEmpty()
            val validId = if (rawId.isNotEmpty() && rawId.length <= MAX_ARTIST_ID_CHARS) rawId else ""
            rawArtists += name to validId
        }
        // Inspect the complete raw byline before bounding the returned display/primary credits.
        val keyCounts = LinkedHashMap<String, Int>()
        val firstByName = LinkedHashMap<String, Pair<LookupArtistName, String>>()
        for (entry in rawArtists) {
            val name = entry.first
            keyCounts[name.key] = (keyCounts[name.key] ?: 0) + 1
            if (name.key !in firstByName) firstByName[name.key] = entry
        }
        val ambiguousKeys = keyCounts.filterValues { it > 1 }.keys
        val artists = ArrayList<String>()
        val artistIds = ArrayList<String>()
        for (i in rawArtists.indices) {
            if (artists.size >= MAX_ARTISTS) break
            val (name, rawId) = rawArtists[i]
            artists += name.display
            artistIds += if (!name.clipped && name.key !in ambiguousKeys) rawId else ""
        }
        // Preserve bounded full-input conflict and clip evidence beyond the display/primary cap so C's
        // full-byline ambiguity detection can suppress alternate IDs and fallback search.
        val outputKeyCounts = LinkedHashMap<String, Int>()
        for (name in artists) outputKeyCounts[name.lowercase()] = (outputKeyCounts[name.lowercase()] ?: 0) + 1
        fun appendEvidence(name: LookupArtistName) {
            artists += name.display
            artistIds += ""
            outputKeyCounts[name.key] = (outputKeyCounts[name.key] ?: 0) + 1
        }
        var evidenceLeft = MAX_ARTIST_EVIDENCE
        for ((key, count) in keyCounts) {
            if (count <= 1 || key !in firstByName) continue
            val have = outputKeyCounts[key] ?: 0
            val need = (2 - have).coerceAtLeast(0)
            repeat(need) {
                if (evidenceLeft > 0) {
                    appendEvidence(firstByName.getValue(key).first)
                    evidenceLeft--
                }
            }
        }
        for ((key, entry) in firstByName) {
            val name = entry.first
            if (name.display.length < ARTIST_CLIP_KEY_CHARS) continue
            val alreadyRepresented = artists.any { it.length >= ARTIST_CLIP_KEY_CHARS && it.lowercase() == key }
            if (!alreadyRepresented && evidenceLeft > 0) {
                appendEvidence(name)
                evidenceLeft--
            }
        }
        val album = song.album?.let { boundText(it, MAX_ALBUM_CHARS) }?.takeIf { it.isNotEmpty() }
        val albumId = if (album != null) song.albumId?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_ARTIST_ID_CHARS } else null
        val thumb = song.thumb?.trim()?.takeIf { isTrustedArtworkUrl(it) }
        val durationMs = if (song.durationMs in 0L..MAX_DURATION_MS) song.durationMs else 0L
        val counterpartId = song.counterpartId?.takeIf { it != requestedId && videoIdPattern.matches(it) }
        return Song(
            videoId = requestedId,
            title = title,
            artists = artists,
            artistIds = artistIds,
            durationMs = durationMs,
            thumb = thumb,
            album = album,
            albumId = albumId,
            counterpartId = counterpartId,
        )
    }

    private fun boundText(raw: String, maxChars: Int): String {
        val trimmed = raw.trim()
        if (trimmed.length <= maxChars) return trimmed
        var end = maxChars
        if (end > 0 && trimmed[end - 1].isHighSurrogate()) end -= 1
        return trimmed.substring(0, end).trimEnd()
    }

    private fun JsonElement?.isPresent(): Boolean = this != null && this !is JsonNull

    private fun isTrustedArtworkUrl(raw: String): Boolean {
        if (raw.isEmpty() || raw.length > MAX_ARTWORK_URL_CHARS) return false
        if (raw.any { it.code < 0x20 || it.code == 0x7F }) return false
        val url = runCatching { Url(raw) }.getOrNull() ?: return false
        if (!url.protocol.name.equals("https", ignoreCase = true)) return false
        val host = url.host.lowercase()
        return host == "ytimg.com" || host.endsWith(".ytimg.com") ||
            host == "googleusercontent.com" || host.endsWith(".googleusercontent.com") ||
            host == "ggpht.com" || host.endsWith(".ggpht.com")
    }

    suspend fun trackLyrics(lyricsId: String): TrackLyrics? = withContext(Dispatchers.Default) {
        val timed = try {
            parseTrackLyrics(remix("browse", authenticated = false, mobileLyrics = true) {
                put("browseId", lyricsId)
            })
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (timed != null) return@withContext timed
        return@withContext parseTrackLyrics(remix("browse") { put("browseId", lyricsId) })
    }

    suspend fun setTrackLike(videoId: String, liked: Boolean): Unit = withContext(Dispatchers.Default) {
        check(signedIn.value) { tr("Войдите в YouTube Music", "Sign in to YouTube Music") }
        require(videoIdPattern.matches(videoId))
        remix(if (liked) "like/like" else "like/removelike") {
            putJsonObject("target") { put("videoId", videoId) }
        }
    }

    private fun normalizeArtistSearchName(raw: String): String {
        val out = StringBuilder()
        var pendingSpace = false
        for (ch in raw) {
            val code = ch.code
            val control = code < 0x20 || code == 0x7F || code in 0x80..0x9F ||
                ch == '\u2028' || ch == '\u2029'
            if (control || ch.isWhitespace()) {
                if (out.isNotEmpty()) pendingSpace = true
                continue
            }
            if (pendingSpace) {
                out.append(' ')
                pendingSpace = false
            }
            out.append(ch)
            if (out.length >= 512) break
        }
        return out.toString().trim().lowercase()
    }

    suspend fun findTrackArtist(
        name: String,
        expectedGeneration: Long? = null,
        language: String? = null,
    ): String? = withContext(Dispatchers.Default) {
        withCatalogGeneration(expectedGeneration) { snapshot ->
            val response = remix("search", session = snapshot, language = language) {
                put("query", name)
                put("params", PARAMS_ARTISTS)
            }
            val normalized = normalizeArtistSearchName(name)
            if (normalized.isEmpty()) return@withCatalogGeneration null
            // Parse every row before dedupe: an earlier non-exact row with the same ID must not hide
            // an exact-name row, and exact-name matches must be filtered before IDs are collected.
            val ids = response.findAll("musicResponsiveListItemRenderer")
                .mapNotNull(::parseListTile)
                .filter { it.kind == Tile.Kind.ARTIST && normalizeArtistSearchName(it.title) == normalized }
                .map { it.id.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            ids.singleOrNull()
        }
    }

    suspend fun trackArtist(
        artistId: String,
        expectedGeneration: Long? = null,
        language: String? = null,
    ): TrackArtist = withContext(Dispatchers.Default) {
        withCatalogGeneration(expectedGeneration) { snapshot ->
            val response = remix("browse", session = snapshot, language = language) {
                put("browseId", artistId)
            }
            parseArtist(response, artistId)
        }
    }

    fun parseArtist(response: JsonElement, artistId: String): TrackArtist {
        val header = response.findFirst("musicImmersiveHeaderRenderer")
            ?: response.findFirst("musicVisualHeaderRenderer")
            ?: response.findFirst("musicResponsiveHeaderRenderer")
        val name = header["title"].text()?.trim()?.takeIf { it.isNotEmpty() }
        val about = response.findFirst("musicDescriptionShelfRenderer")["description"].text()
            ?.takeIf { it.isNotBlank() } ?: header["description"].text()
        val (songShelf, rows) = response.findAll("musicShelfRenderer").firstNotNullOfOrNull { shelf ->
            parseSongs(shelf).takeIf { it.isNotEmpty() }?.let { shelf to it }
        } ?: (null to emptyList())
        val allSongsId = songShelf["title"].findFirst("browseEndpoint")["browseId"].str
            ?.takeIf { it.startsWith("VL") && it.length > 2 }
        val songs = rows.map { song ->
            if (name != null && song.artists.isEmpty()) {
                song.copy(artists = listOf(name), artistIds = listOf(artistId))
            } else song
        }
        val shelves = response.findAll("musicCarouselShelfRenderer").mapNotNull(::parseBrowseShelf)
            .mapNotNull { shelf ->
                val tiles = shelf.tiles.filter { it.kind != Tile.Kind.SONG }
                shelf.copy(tiles = tiles).takeIf { tiles.isNotEmpty() }
            }
            .distinctBy { shelf -> shelf.tiles.map { it.kind to it.id } }
        val artwork = header["thumbnail"].findFirst("thumbnails")
            ?: header["foregroundThumbnail"].findFirst("thumbnails")
            ?: header.findFirst("thumbnails")
        return TrackArtist(
            portrait = bestThumb(artwork),
            description = about?.trim()?.takeIf { it.isNotEmpty() },
            name = name,
            audience = header["monthlyListenerCount"].text()?.takeIf { it.isNotBlank() }
                ?: header["subscriptionButton"].findFirst("subscriberCountText").text(),
            songs = songs,
            shelves = shelves,
            allSongsId = allSongsId,
        )
    }

    suspend fun trackClip(videoId: String): TrackClip? = withContext(Dispatchers.Default) {
        if (!videoIdPattern.matches(videoId)) return@withContext null
        val visitor = ensureVisitor()
        val session = sessionSnapshot()
        val clients = PlayerClient.ALL + if (session.cookie != null && jsSolver != null) PlayerClient.AUTH.take(1) else emptyList()
        for (client in clients) {
            try {
                val (response, bundle) = playerResponse(client, videoId, visitor, session)
                if (adWaitMs(response) > 0) return@withContext null
                val streaming = response["streamingData"]
                val formats = (streaming["formats"].list + streaming["adaptiveFormats"].list)
                    .filter {
                        // H.264 is decoded by the platform and usually has a seekable MP4 source.
                        val mime = it["mimeType"].str.orEmpty()
                        mime.startsWith("video/mp4") && "avc1" in mime && (it["height"].long ?: 0L) in 1L..480L
                    }
                    .sortedWith(compareByDescending<JsonElement> { it["audioQuality"] != null }
                        .thenByDescending { it["height"].long ?: 0L })
                for (format in formats) {
                    val candidate = resolveFormatUrl(client.name, format, bundle)
                    val url = Url(candidate)
                    if (url.protocol.name == "https" && url.host.endsWith(".googlevideo.com")) {
                        return@withContext TrackClip(candidate, client.userAgent)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Optional media never changes the health or quality selection of the audio stream.
            }
        }
        return@withContext null
    }

    suspend fun trackCaptions(videoId: String, clipId: String?): TrackCaptions? = withContext(Dispatchers.Default) {
        val visitor = ensureVisitor()
        val session = sessionSnapshot()
        var playerAnswered = false
        var lastFailure: Exception? = null
        for (id in listOfNotNull(videoId, clipId).distinct().filter(videoIdPattern::matches)) {
            for (client in PlayerClient.ALL) {
                val response = try {
                    playerResponse(client, id, visitor, session).first
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastFailure = e
                    continue
                }
                playerAnswered = true
                for (track in originalCaptionTracks(response).take(3)) {
                    val base = track["baseUrl"].str ?: continue
                    val cues = try {
                        fetchCaptionCues(base, client.userAgent)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastFailure = e
                        continue
                    }
                    if (cues.isEmpty()) continue
                    val language = track["languageCode"].str ?: continue
                    return@withContext TrackCaptions(cues, language)
                }
            }
        }
        if (!playerAnswered) lastFailure?.let { throw it }
        return@withContext null
    }

    private suspend fun fetchCaptionCues(base: String, userAgent: String): List<CaptionCue> {
        val url = URLBuilder(base)
        if (url.protocol.name != "https" || url.host !in captionHosts) return emptyList()
        url.parameters.remove("fmt")
        url.parameters.append("fmt", "json3")
        url.parameters.remove("tlang")
        val result = http.get(url.buildString()) { header("User-Agent", userAgent) }
        if (!result.status.isSuccess()) return emptyList()
        return parseCaptionCues(json.parseToJsonElement(result.bodyAsText()))
    }

    private val captionHosts = setOf("www.youtube.com", "youtube.com", "music.youtube.com")
    private val clipTypes = setOf("MUSIC_VIDEO_TYPE_OMV", "MUSIC_VIDEO_TYPE_UGC")
    private val videoIdPattern = Regex("[A-Za-z0-9_-]{11}")
    private val releaseYear = Regex("(19|20)[0-9]{2}")

    // ---- streams ----

    private fun retireStreamCacheBefore(sessionGeneration: Long? = null, supportRevision: Long? = null) {
        fun older(key: StreamCacheKey): Boolean =
            (sessionGeneration != null && key.sessionGeneration < sessionGeneration) ||
                (supportRevision != null && key.supportRevision < supportRevision)
        platformLocked(streamCacheLock) {
            val cached = streamCache.entries.iterator()
            while (cached.hasNext()) {
                if (older(cached.next().key)) cached.remove()
            }
            val inflight = inflightStreams.entries.iterator()
            while (inflight.hasNext()) {
                val entry = inflight.next()
                if (older(entry.key)) {
                    entry.value.revoked = true
                    inflight.remove()
                }
            }
            for (flight in activeFlights) {
                if (older(flight.key)) flight.revoked = true
            }
        }
    }

    private fun matchesInvalidationScope(key: StreamCacheKey, session: SessionSnapshot, videoId: String): Boolean =
        key.videoId == videoId &&
            key.sessionGeneration == session.generation &&
            key.support == session.support &&
            key.supportRevision == session.supportRevision

    /**
     * Drops cached streams for one exact representation in the current session/support scope and prevents
     * an already in-flight resolution from reinserting or returning a refused representation afterwards.
     */
    suspend fun invalidateStream(identity: FileIdentity) {
        val session = sessionSnapshot()
        platformLocked(streamCacheLock) {
            val cached = streamCache.entries.iterator()
            while (cached.hasNext()) {
                val entry = cached.next()
                val key = entry.key
                if (matchesInvalidationScope(key, session, identity.videoId) &&
                    entry.value.info.identity == identity
                ) {
                    cached.remove()
                }
            }
            val inflight = inflightStreams.entries.iterator()
            while (inflight.hasNext()) {
                val entry = inflight.next()
                if (matchesInvalidationScope(entry.key, session, identity.videoId)) {
                    entry.value.revoked = true
                    inflight.remove()
                }
            }
            // Completed-but-undelivered flights stay reachable until every joined waiter has consumed them.
            for (flight in activeFlights) {
                if (matchesInvalidationScope(flight.key, session, identity.videoId)) {
                    flight.revoked = true
                }
            }
        }
    }

    private fun validCachedLocked(key: StreamCacheKey, now: Long): StreamInfo? {
        val it = streamCache.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (now >= entry.value.expiresAtMs) it.remove()
        }
        val hit = streamCache.remove(key) ?: return null
        if (now >= hit.expiresAtMs) return null
        streamCache[key] = hit // most recently used goes to the tail
        return hit.info
    }

    private fun putCachedLocked(key: StreamCacheKey, info: StreamInfo, now: Long, signedIn: Boolean) {
        val ttl = if (signedIn && key.tier == AudioTier.HIGH && !isPremiumItag(info.itag)) {
            SIGNED_IN_FALLBACK_TTL_MS
        } else {
            STREAM_CACHE_TTL_MS
        }
        val ttlExpiry = checkedAddMs(now, ttl) ?: Long.MAX_VALUE
        val marginExpiry = if (info.expiresAtMs <= Long.MIN_VALUE + CACHE_EXPIRY_MARGIN_MS) {
            Long.MIN_VALUE
        } else {
            info.expiresAtMs - CACHE_EXPIRY_MARGIN_MS
        }
        val expiresAtMs = minOf(ttlExpiry, marginExpiry)
        streamCache.remove(key)
        if (expiresAtMs <= now) return
        streamCache[key] = CachedStream(info, expiresAtMs)
        while (streamCache.size > STREAM_CACHE_MAX) {
            val oldest = streamCache.entries.iterator().next()
            streamCache.remove(oldest.key)
        }
    }

    private fun releaseWaiter(flight: StreamFlight) {
        platformLocked(streamCacheLock) {
            if (flight.waiters > 0) flight.waiters -= 1
            if (flight.ownerDone && flight.waiters == 0) activeFlights.remove(flight)
        }
    }

    /** Records revocation and releases the waiter under the cache lock only; session checks happen outside. */
    private fun consumeWaiter(flight: StreamFlight): Boolean = platformLocked(streamCacheLock) {
        if (flight.waiters > 0) flight.waiters -= 1
        if (flight.ownerDone && flight.waiters == 0) activeFlights.remove(flight)
        flight.revoked
    }

    private fun finishOwnerLocked(owner: StreamFlight) {
        if (inflightStreams[owner.key] === owner) inflightStreams.remove(owner.key)
        owner.ownerDone = true
        if (owner.waiters == 0) activeFlights.remove(owner)
    }

    /**
     * Resolves a stream in support-aware tier order. [skip] excludes refused client names; [exclude] and
     * [sameFileAs] use uncached resolution. Concurrent identical callers share one in-flight request;
     * successful results are LRU-cached for 20 min (30 s for a signed-in HIGH fallback that is not Premium 774/141).
     */
    suspend fun stream(
        videoId: String,
        quality: Quality,
        tier: AudioTier,
        skip: Set<String> = emptySet(),
        sameFileAs: StreamInfo? = null,
        exclude: Set<FileIdentity> = emptySet(),
        bypassCache: Boolean = false,
        authorize: (() -> Boolean)? = null,
    ): StreamInfo {
        // Calls with an authorization predicate resolve independently of shared/cached flights, so withdrawal
        // stops only that caller and never revokes independent users' shared resolution work.
        val cacheable = authorize == null && skip.isEmpty() && sameFileAs == null && exclude.isEmpty() && !bypassCache
        if (!cacheable) {
            return try {
                resolveStream(videoId, quality, tier, skip, sameFileAs, exclude, sessionSnapshot(), null, authorize)
            } catch (e: StreamAuthorizationRevoked) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw sanitizeResolutionException(e)
            }
        }
        var attempts = 0
        var staleRetries = 0
        while (true) {
            val session = sessionSnapshot()
            val key = StreamCacheKey(
                videoId = videoId,
                quality = quality,
                tier = tier,
                sessionGeneration = session.generation,
                support = session.support,
                supportRevision = session.supportRevision,
            )
            var cached: StreamInfo? = null
            var flight: StreamFlight? = null
            var created: StreamFlight? = null
            platformLocked(streamCacheLock) {
                val hit = validCachedLocked(key, nowMs())
                if (hit != null) {
                    cached = hit
                } else {
                    val existing = inflightStreams[key]
                    if (existing != null && !existing.revoked) {
                        existing.waiters += 1
                        flight = existing
                    } else {
                        val fresh = StreamFlight(key)
                        inflightStreams[key] = fresh
                        activeFlights += fresh
                        created = fresh
                        flight = fresh
                    }
                }
            }
            cached?.let { return it }
            val current: StreamFlight = flight ?: error("stream cache state lost")
            if (created == null) {
                val info: StreamInfo
                try {
                    info = current.deferred.await()
                } catch (e: CancellationException) {
                    releaseWaiter(current)
                    // Own cancellation propagates immediately and never starts a retry.
                    if (!currentCoroutineContext().isActive) throw e
                    // The owner was cancelled (for example a hover warm-up). An active foreground caller re-checks
                    // the live session and retries once with the current generation key.
                    attempts += 1
                    if (attempts > 1) throw e
                    continue
                } catch (t: Throwable) {
                    val revoked = consumeWaiter(current)
                    val stale = revoked || !isSnapshotCurrent(session)
                    if (stale) {
                        staleRetries += 1
                        if (staleRetries > MAX_STALE_RETRIES) throw StreamStaleException()
                        continue
                    }
                    throw sanitizeResolutionThrowable(t)
                }
                // Never hand a delayed result from an old epoch, revoked flight or already-expired URL to a newer caller.
                val revoked = consumeWaiter(current)
                val stale = revoked || !isSnapshotCurrent(session) || !isInfoLiveNow(info, nowMs())
                if (stale) {
                    staleRetries += 1
                    if (staleRetries > MAX_STALE_RETRIES) throw StreamStaleException()
                    continue
                }
                return info
            }
            val owner: StreamFlight = created
            return try {
                val info = resolveStream(videoId, quality, tier, skip, sameFileAs, emptySet(), session, owner)
                val snapshotCurrent = isSnapshotCurrent(session)
                withContext(NonCancellable) {
                    platformLocked(streamCacheLock) {
                        // Never cache a result resolved with a session/support state that was replaced or revoked.
                        if (snapshotCurrent && !owner.revoked) {
                            putCachedLocked(key, info, nowMs(), session.signedIn)
                        }
                        finishOwnerLocked(owner)
                    }
                    // Complete outcomes outside the cache lock so unconfined callers cannot resume inline under it.
                    owner.deferred.complete(info)
                }
                info
            } catch (t: Throwable) {
                val exposed = sanitizeResolutionThrowable(t)
                withContext(NonCancellable) {
                    platformLocked(streamCacheLock) {
                        finishOwnerLocked(owner)
                    }
                    // Waiters validate revocation/session staleness and retry; cancelled waiters just stop.
                    owner.deferred.completeExceptionally(exposed)
                }
                throw exposed
            }
        }
    }

    /** Pre-resolves a stream on hover; failures are silent and never surface to the user. */
    suspend fun warm(videoId: String, quality: Quality, tier: AudioTier) {
        try {
            stream(videoId, quality, tier)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Hover warm-up is best effort.
        }
    }

    private suspend fun resolveStream(
        videoId: String,
        quality: Quality,
        tier: AudioTier,
        skip: Set<String>,
        sameFileAs: StreamInfo?,
        exclude: Set<FileIdentity>,
        session: SessionSnapshot,
        flight: StreamFlight?,
        authorize: (() -> Boolean)? = null,
    ): StreamInfo = withContext(Dispatchers.Default) {
        fun ensureAuthorized() {
            if (authorize != null && !authorize()) throw StreamAuthorizationRevoked()
        }
        ensureAuthorized()
        var last: Exception? = null
        var terminalRefusal: InnerTubeException? = null
        val fallbacks = mutableListOf<RetainedFallback>()
        var selected: StreamInfo? = null
        val observed = mutableListOf<ObservedResponse>()
        val ledger = ResolutionLedger()
        val memo = ChallengeMemo()
        val bestBudget = BestSolveBudget(MAX_BEST_SOLVES)
        var responseIndex = 0
        val support = session.support
        val baseOrder = tier.audioOrder(quality, support)
        val webmGroup = baseOrder.filter { it in WEBM_ITAG_SET }
        val aacGroup = baseOrder.filter { it !in WEBM_ITAG_SET }
        val aacEnabled = support.aacLc || support.heAac
        val failedWebm = exclude
            .filter {
                it.videoId == videoId &&
                    it.codec.equals("opus", ignoreCase = true) &&
                    it.container.equals("webm", ignoreCase = true)
            }
            .distinct()
        // Fixed B/D recovery seam: after two distinct failed WebM identities, try the ordered AAC group once first.
        val recovery = aacEnabled && failedWebm.size >= 2
        val order = if (recovery) aacGroup + webmGroup else baseOrder

        val hasCredentials = session.signedIn &&
            !session.cookie.isNullOrBlank() &&
            !session.sapisid.isNullOrBlank()
        val auth = when {
            !hasCredentials -> "no_session"
            quality == Quality.LOW && sameFileAs == null -> "low_quality_mode"
            jsSolver == null -> "resolver_unavailable"
            else -> "available"
        }
        playbackEvent("resolve quality=$quality tier=$tier auth=$auth refresh=${sameFileAs != null}")
        val authenticated = if (auth == "available") PlayerClient.AUTH else emptyList()
        val allClients = authenticated + PlayerClient.ALL
        val candidates = allClients.filter { it.name !in skip }
        val unhealthy = platformLocked(healthLock) {
            pruneHealthLocked()
            clientDemotedUntil.keys.toSet()
        }
        // If every candidate is cooling down, still try them rather than leave the user without sound.
        val tryAll = candidates.isNotEmpty() && candidates.all { it.name in unhealthy }

        var clientIndex = 0
        var stopReason: StopReason? = null

        fun registerPlaybackResolution(info: StreamInfo) {
            if (sameFileAs != null || info.itag == order.firstOrNull()) {
                selected = info
            } else {
                val rank = order.indexOf(info.itag)
                if (rank >= 0) fallbacks += RetainedFallback(rank, info)
            }
        }

        suspend fun attemptOffer(entry: ObservedResponse, offer: AudioOffer): OfferOutcome {
            ensureAuthorized()
            ledger.get(entry, offer)?.let { return it }
            val timing = entry.timing
            if (!timing.valid) {
                val failed = OfferOutcome.Failed(
                    InnerTubeException("${entry.client.name}: invalid stream deadline", unplayable = true),
                )
                ledger.put(entry, offer, failed)
                return failed
            }
            val checkedAt = nowMs()
            val expiresAt = offerExpiresAtMs(offer, timing)
            if (expiresAt == null || expiresAt <= maxOf(checkedAt, timing.availableAtMs)) {
                val failed = OfferOutcome.Failed(
                    InnerTubeException("${entry.client.name}: expired stream", unplayable = true),
                )
                ledger.put(entry, offer, failed)
                return failed
            }
            return try {
                val resolvedUrl = resolveFormatUrl(entry.client.name, offer, entry.bundle, memo, null)
                if (!isTrustedStreamUrl(resolvedUrl)) {
                    throw InnerTubeException("${entry.client.name}: untrusted stream host")
                }
                val finalExpiresAt = finalUrlExpiresAt(resolvedUrl, expiresAt)
                    ?: throw InnerTubeException("${entry.client.name}: invalid stream deadline", unplayable = true)
                val checked = nowMs()
                if (finalExpiresAt <= maxOf(checked, timing.availableAtMs)) {
                    throw InnerTubeException("${entry.client.name}: expired stream", unplayable = true)
                }
                val info = buildStreamInfo(
                    videoId = videoId,
                    client = entry.client,
                    offer = offer,
                    response = entry.response,
                    resolvedUrl = resolvedUrl,
                    timing = timing,
                    expiresAtMs = finalExpiresAt,
                )
                val resolved = OfferOutcome.Resolved(info)
                ensureAuthorized()
                ledger.put(entry, offer, resolved)
                resolved
            } catch (e: StreamAuthorizationRevoked) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val failed = OfferOutcome.Failed(e)
                ledger.put(entry, offer, failed)
                failed
            }
        }

        val visitorRefreshedClients = mutableSetOf<String>()
        var visitorRefreshBudget = 2

        suspend fun fetchClient(client: PlayerClient) {
            ensureAuthorized()
            val usesAuth = client in authenticated &&
                client.supportsCookies &&
                !session.cookie.isNullOrBlank() &&
                !session.sapisid.isNullOrBlank()
            try {
                val visitor = if (usesAuth) null else ensureVisitor(authorize)
                ensureAuthorized()
                val (response, bundle) = playerResponse(client, videoId, visitor, session, authorize)
                ensureAuthorized()
                val receivedAt = nowMs()
                val timing = responseTiming(response, receivedAt)
                val offers = if (timing.valid) parseAudioOffers(response, videoId) else emptyList()
                val responseOk = response["playabilityStatus"]["status"].str == "OK"
                if (!responseVideoIdMatches(response, videoId)) {
                    playbackEvent("${client.name}: response video mismatch")
                    last = InnerTubeException("${client.name}: response mismatch", unplayable = true)
                    return
                }
                val entry = ObservedResponse(responseIndex++, client, response, offers, bundle, timing)
                observed += entry
                // Positive-only Premium evidence from an authenticated response is read before filtering or solving.
                if (usesAuth && responseOk && timing.valid &&
                    offers.any { it.format.premium && isOfferLiveAt(it, timing, receivedAt) }
                ) {
                    publishPremium(premium = true, generation = session.generation, probe = false)
                }
                val ranked = when {
                    sameFileAs != null -> offers.filter {
                        it.identity == sameFileAs.identity &&
                            it.identity !in exclude &&
                            isSupportedOffer(it.format, support)
                    }
                    else -> offers.filter { it.format.itag in order && it.identity !in exclude }
                        .sortedBy { order.indexOf(it.format.itag) }
                }
                if (ranked.isEmpty()) {
                    if (offers.isNotEmpty()) {
                        // Policy exclusion, excluded identities and refresh identity mismatches are neutral for health.
                        playbackEvent("${client.name}: no eligible format")
                        last = InnerTubeException("${client.name}: no matching audio format", unplayable = true)
                    } else {
                        val e = InnerTubeException("${client.name}: no playable audio", unplayable = true)
                        playbackFailure(client.name, e)
                        if (sameFileAs == null && countsForHealth(e)) recordClientFail(client.name, session, flight)
                        last = e
                        xlog("yt: ${client.name} failed (${failureStatus(e)})")
                    }
                    return
                }
                var resolved: StreamInfo? = null
                var candidateError: Exception? = null
                for (offer in ranked) {
                    when (val outcome = attemptOffer(entry, offer)) {
                        is OfferOutcome.Resolved -> {
                            if (isInfoLiveNow(outcome.info, nowMs())) {
                                resolved = outcome.info
                                break
                            }
                            candidateError = InnerTubeException("${client.name}: expired stream", unplayable = true)
                        }
                        is OfferOutcome.Failed -> candidateError = outcome.error
                    }
                }
                if (resolved != null) {
                    recordClientOk(client.name, session, flight)
                    playbackEvent("${client.name}: ready itag=${resolved.itag}")
                    registerPlaybackResolution(resolved)
                    if (sameFileAs != null) {
                        stopReason = StopReason.REFRESH
                    } else if (resolved.itag == order.firstOrNull()) {
                        stopReason = StopReason.RANK_ZERO
                    }
                } else {
                    val e = candidateError ?: InnerTubeException("${client.name}: no playable audio", unplayable = true)
                    playbackFailure(client.name, e)
                    if (sameFileAs == null && countsForHealth(e)) recordClientFail(client.name, session, flight)
                    last = e
                    xlog("yt: ${client.name} failed (${failureStatus(e)})")
                }
            } catch (e: StreamAuthorizationRevoked) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                playbackFailure(client.name, e)
                if (e is InnerTubeException && e.loginRequired) {
                    terminalRefusal = e
                    last = e
                    // A bot check from one client (often a missing/stale visitorData or an expired signed-in
                    // session) must not abort the anonymous fallback chain: a playable fallback already found
                    // is kept; otherwise refresh the visitor once, retry this anonymous client, and let the loop
                    // try the remaining clients. Only an exhausted chain surfaces the typed LOGIN_REQUIRED refusal.
                    val liveFallback = pickLiveFallback(selected, fallbacks)
                    if (liveFallback != null) {
                        selected = liveFallback
                        stopReason = StopReason.LOGIN
                        return
                    }
                    if (!usesAuth && client.name !in visitorRefreshedClients && visitorRefreshBudget > 0) {
                        visitorRefreshedClients += client.name
                        visitorRefreshBudget -= 1
                        val refreshed = try {
                            refreshVisitor(authorize)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (rev: StreamAuthorizationRevoked) {
                            throw rev
                        } catch (_: Exception) {
                            null
                        }
                        if (!refreshed.isNullOrBlank()) {
                            playbackEvent("${client.name}: visitor refreshed, retrying")
                            fetchClient(client)
                            return
                        }
                    }
                    return
                }
                // A track-specific playability refusal (geo/age/unplayable) says nothing about the client;
                // transport and empty-format failures demote it on the third consecutive failure.
                if (sameFileAs == null && countsForHealth(e)) recordClientFail(client.name, session, flight)
                last = e
                xlog("yt: ${client.name} failed (${failureStatus(e)})")
            }
        }

        suspend fun fetchClients() {
            while (stopReason == null && clientIndex < allClients.size) {
                ensureAuthorized()
                val client = allClients[clientIndex++]
                if (client.name in skip) {
                    playbackEvent("${client.name}: skipped (previous_url_refused)")
                    continue
                }
                if (!tryAll && client.name in unhealthy) {
                    playbackEvent("${client.name}: skipped (cooldown)")
                    continue
                }
                fetchClient(client)
            }
        }

        suspend fun resumePlayback(): Boolean {
            var progressed = false
            val pending = mutableListOf<Pair<Int, Pair<ObservedResponse, AudioOffer>>>()
            for (entry in observed) {
                if (!entry.timing.valid) continue
                for (offer in entry.offers) {
                    val eligible = if (sameFileAs != null) {
                        offer.identity == sameFileAs.identity &&
                            offer.identity !in exclude &&
                            isSupportedOffer(offer.format, support)
                    } else {
                        offer.format.itag in order && offer.identity !in exclude
                    }
                    if (!eligible) continue
                    if (ledger.get(entry, offer) is OfferOutcome.Failed) continue
                    val rank = order.indexOf(offer.format.itag).let { if (it < 0) Int.MAX_VALUE else it }
                    pending += rank to (entry to offer)
                }
            }
            pending.sortBy { it.first }
            for ((_, pair) in pending) {
                ensureAuthorized()
                val (entry, offer) = pair
                when (val prior = ledger.get(entry, offer)) {
                    is OfferOutcome.Resolved -> {
                        if (isInfoLiveNow(prior.info, nowMs())) {
                            registerPlaybackResolution(prior.info)
                            playbackEvent("${entry.client.name}: resumed itag=${prior.info.itag}")
                            return true
                        }
                        continue
                    }
                    is OfferOutcome.Failed -> continue
                    null -> Unit
                }
                progressed = true
                val outcome = attemptOffer(entry, offer)
                if (outcome is OfferOutcome.Resolved && isInfoLiveNow(outcome.info, nowMs())) {
                    registerPlaybackResolution(outcome.info)
                    playbackEvent("${entry.client.name}: resumed itag=${outcome.info.itag}")
                    recordClientOk(entry.client.name, session, flight)
                    return true
                }
            }
            val canResumeClients = when (stopReason) {
                StopReason.LOGIN, StopReason.REFRESH -> false
                StopReason.RANK_ZERO, null -> clientIndex < allClients.size
            }
            if (canResumeClients) {
                val beforeObserved = observed.size
                val beforeFallbacks = fallbacks.size
                val beforeSelected = selected
                stopReason = null
                fetchClients()
                if (observed.size != beforeObserved ||
                    fallbacks.size != beforeFallbacks ||
                    selected !== beforeSelected
                ) {
                    progressed = true
                }
                if (pickLiveFallback(selected, fallbacks) != null) return true
            }
            return progressed
        }

        fetchClients()

        suspend fun finalizeStream(): StreamInfo {
            var chosen = pickLiveFallback(selected, fallbacks)
            while (true) {
                ensureAuthorized()
                if (chosen == null) {
                    val progressed = resumePlayback()
                    chosen = pickLiveFallback(selected, fallbacks)
                    if (chosen == null) {
                        if (progressed) continue
                        throw terminalRefusal ?: last ?: InnerTubeException("no playable stream", unplayable = true)
                    }
                }
                val bestFormat = computeBest(observed, chosen, support, exclude, videoId, ledger, memo, bestBudget)
                // Check the actual winner after the last best-solving suspension.
                if (isInfoLiveNow(chosen, nowMs())) {
                    ensureAuthorized()
                    val finalInfo = chosen.copy(best = bestFormat)
                    if (selected == null) playbackEvent("selected fallback itag=${finalInfo.itag}")
                    return finalInfo
                }
                chosen = pickLiveFallback(selected, fallbacks)
                if (chosen == null) {
                    if (!resumePlayback()) {
                        throw terminalRefusal ?: last ?: InnerTubeException("no playable stream", unplayable = true)
                    }
                    chosen = pickLiveFallback(selected, fallbacks)
                }
            }
        }
        finalizeStream()
    }

    private fun pickLiveFallback(selected: StreamInfo?, fallbacks: List<RetainedFallback>): StreamInfo? {
        val now = nowMs()
        selected?.let { if (isInfoLiveNow(it, now)) return it }
        for (candidate in fallbacks.sortedBy { it.rank }) {
            if (isInfoLiveNow(candidate.info, now)) return candidate.info
        }
        return null
    }

    private fun isInfoLiveNow(info: StreamInfo, now: Long): Boolean =
        info.expiresAtMs > maxOf(now, info.availableAtMs)

    private fun countsForHealth(e: Exception): Boolean =
        e !is InnerTubeException || e.playabilityStatus == null

    private fun pruneHealthLocked() {
        val now = monoMs()
        val it = clientDemotedUntil.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (now >= entry.value) {
                clientFails.remove(entry.key)
                it.remove()
            }
        }
    }

    private fun isClientHealthy(name: String): Boolean = platformLocked(healthLock) {
        pruneHealthLocked()
        name !in clientDemotedUntil
    }

    private fun recordClientOk(name: String, session: SessionSnapshot, flight: StreamFlight?) = platformLocked(healthLock) {
        if (flight?.revoked == true) return@platformLocked
        if (healthSessionGeneration == session.generation && healthSupportRevision == session.supportRevision) {
            clientFails.remove(name)
            clientDemotedUntil.remove(name)
        }
    }

    private fun recordClientFail(name: String, session: SessionSnapshot, flight: StreamFlight?) = platformLocked(healthLock) {
        if (flight?.revoked == true) return@platformLocked
        if (healthSessionGeneration == session.generation && healthSupportRevision == session.supportRevision) {
            pruneHealthLocked()
            val n = (clientFails[name] ?: 0) + 1
            clientFails[name] = n
            if (n >= DEMOTE_THRESHOLD) {
                clientDemotedUntil[name] = monoMs() + DEMOTE_COOLDOWN_MS
                xlog("yt: client $name demoted for 30 min after $n failures")
            }
        }
    }

    private fun failureStatus(e: Exception): String = safeFailureCode(e)

    private fun safeFailureCode(e: Exception): String =
        (e as? InnerTubeException)?.playabilityStatus?.takeIf { it in diagnosticStatuses } ?: "resolution_failed"

    private fun sanitizeResolutionException(e: Exception): Exception {
        if (e is CancellationException || e is StreamStaleException || e is StreamAuthorizationRevoked) return e
        val status = (e as? InnerTubeException)?.playabilityStatus?.takeIf { it in diagnosticStatuses }
        val code = status ?: "resolution_failed"
        val unplayable = status == "LOGIN_REQUIRED" || (e as? InnerTubeException)?.unplayable == true
        return InnerTubeException(
            message = code,
            unplayable = unplayable,
            playabilityStatus = status,
        )
    }

    private fun sanitizeResolutionThrowable(t: Throwable): Throwable = when (t) {
        is CancellationException, is StreamStaleException, is StreamAuthorizationRevoked, is Error -> t
        is Exception -> sanitizeResolutionException(t)
        else -> InnerTubeException("resolution_failed", unplayable = true)
    }

    private suspend fun getPlayerBundle(ua: String, authorize: (() -> Boolean)? = null): PlayerBundle {
        fun ensureAuthorized() {
            if (authorize != null && !authorize()) throw StreamAuthorizationRevoked()
        }
        ensureAuthorized()
        val cached = playerBundle
        if (cached != null && Platform.monoMs() - cached.fetchedMonoMs < PLAYER_TTL_MS) {
            return cached
        }
        return playerMutex.withLock {
            ensureAuthorized()
            val cur = playerBundle
            if (cur != null && Platform.monoMs() - cur.fetchedMonoMs < PLAYER_TTL_MS) {
                return@withLock cur
            }
            ensureAuthorized()
            val iframeResp = httpNoRedirect.get("https://www.youtube.com/iframe_api") {
                header("User-Agent", ua)
            }
            if (!iframeResp.status.isSuccess()) {
                throw InnerTubeException("iframe_api HTTP ${iframeResp.status.value}")
            }
            val pid = PLAYER_ID_RE.find(iframeResp.bodyAsText())?.groupValues?.getOrNull(1)
                ?: throw InnerTubeException("player id missing in iframe_api")
            var playerUrl = ""
            var code: String? = null
            for (variant in PLAYER_VARIANTS) {
                ensureAuthorized()
                val u = "https://www.youtube.com/s/player/$pid/$variant"
                try {
                    val jsResp = httpNoRedirect.get(u) { header("User-Agent", ua) }
                    if (!jsResp.status.isSuccess()) error("HTTP ${jsResp.status.value}")
                    playerUrl = u
                    code = jsResp.bodyAsText()
                    break
                } catch (e: StreamAuthorizationRevoked) {
                    throw e
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // Try the next player variant; raw errors never escape the resolver boundary.
                }
            }
            val jsCode = code ?: throw InnerTubeException("player_bundle_unavailable")
            val sts = STS_RE.find(jsCode)?.groupValues?.getOrNull(1).orEmpty()
            PlayerBundle(Platform.monoMs(), playerUrl, jsCode, sts).also { playerBundle = it }
        }
    }

    private suspend fun playerResponse(
        c: PlayerClient,
        videoId: String,
        visitor: String?,
        session: SessionSnapshot,
        authorize: (() -> Boolean)? = null,
    ): Pair<JsonElement, PlayerBundle?> {
        fun ensureAuthorized() {
            if (authorize != null && !authorize()) throw StreamAuthorizationRevoked()
            if (session.signedIn && !isSessionGenerationCurrent(session.generation)) {
                throw StreamAuthorizationRevoked()
            }
        }
        ensureAuthorized()
        val ck = if (c.supportsCookies) session.cookie?.takeIf { it.isNotBlank() } else null
        val sid = if (c.supportsCookies) session.sapisid?.takeIf { it.isNotBlank() } else null
        val useAuth = ck != null && sid != null
        val origin = "https://${c.host}"
        val bundle = if (c.requiresJs) getPlayerBundle(c.userAgent, authorize) else null
        ensureAuthorized()

        val body = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    for ((k, v) in c.fields) put(k, v.toLongOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(v))
                    put("hl", hl)
                    put("gl", gl)
                    if (!useAuth && visitor != null) put("visitorData", visitor)
                }
            }
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            putJsonObject("playbackContext") {
                putJsonObject("contentPlaybackContext") {
                    put("html5Preference", "HTML5_PREF_WANTS")
                    bundle?.sts?.toLongOrNull()?.let { put("signatureTimestamp", it) }
                }
            }
        }
        ensureAuthorized()
        // Revalidate the captured authenticated generation immediately before the wire send (also after JS fetch).
        if (useAuth && !isSessionGenerationCurrent(session.generation)) throw StreamAuthorizationRevoked()
        xlog(
            "yt: ${c.name} request visitor=${visitor?.length ?: -1} bodyVisitor=${!useAuth && visitor != null} " +
                "auth=$useAuth",
        )
        val resp = httpNoRedirect.post("$origin/youtubei/v1/player?prettyPrint=false") {
            contentType(ContentType.Application.Json)
            header("User-Agent", c.userAgent)
            header("X-YouTube-Client-Name", c.id.toString())
            header("X-YouTube-Client-Version", c.version)
            header("Origin", origin)
            header("Referer", "$origin/")
            if (useAuth) {
                val ts = (Platform.nowMs() / 1000L).toString()
                val hash = sha1Hex("$ts $sid $origin")
                header("Cookie", ck)
                header("Authorization", "SAPISIDHASH ${ts}_$hash")
                header("X-Origin", origin)
                header("X-Goog-AuthUser", "0")
            } else if (visitor != null) {
                header("X-Goog-Visitor-Id", visitor)
            }
            setBody(body.toString())
        }
        if (resp.status.value == 401) {
            if (useAuth) notifyUnauthorizedOnce(session.generation)
            throw InnerTubeException("${c.name}: HTTP 401")
        }
        if (!resp.status.isSuccess()) throw InnerTubeException("${c.name}: HTTP ${resp.status.value}")
        val r = try {
            json.parseToJsonElement(resp.bodyAsText())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw InnerTubeException("invalid_response")
        }
        val status = r["playabilityStatus"]["status"].str
        xlog("yt: ${c.name} response http=${resp.status.value} status=${status ?: "-"} visitorSent=${visitor != null}")
        if (status != "OK" && status != "CONTENT_CHECK_REQUIRED") {
            val safeStatus = status?.let { raw ->
                if (raw in diagnosticStatuses) raw else "UNPLAYABLE"
            }
            throw InnerTubeException(safeStatus ?: "resolution_failed", unplayable = true, playabilityStatus = safeStatus)
        }
        return r to bundle
    }

    private sealed class StringField {
        object Absent : StringField()
        data class Value(val value: String) : StringField()
        object Invalid : StringField()
    }

    private fun readStringField(obj: JsonObject, key: String): StringField {
        if (!obj.containsKey(key)) return StringField.Absent
        return when (val value = obj[key]) {
            null -> StringField.Absent
            is JsonNull -> StringField.Absent
            is JsonPrimitive -> if (value.isString) StringField.Value(value.content) else StringField.Invalid
            else -> StringField.Invalid
        }
    }

    private fun parseCipherParamsStrict(cipher: String): Map<String, String>? {
        val out = LinkedHashMap<String, String>()
        for (part in cipher.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val key = urlDecode(if (eq < 0) part else part.substring(0, eq))
            if (key.isEmpty()) return null
            val value = if (eq < 0) "" else urlDecode(part.substring(eq + 1))
            if (key in CIPHER_CONTROL_FIELDS && out.containsKey(key)) return null
            out[key] = value
        }
        return out
    }

    private fun normalizeStreamSource(element: JsonElement): AudioOfferSource? {
        val obj = element as? JsonObject ?: return null
        val directUrl = when (val direct = readStringField(obj, "url")) {
            StringField.Invalid -> return null
            StringField.Absent -> null
            is StringField.Value -> direct.value.trim().takeIf { it.isNotEmpty() }
        }
        if (directUrl != null) {
            if (!isTrustedStreamUrl(directUrl)) return null
            if (!parseUrlDeadline(directUrl).valid) return null
            if (queryParamValues(directUrl, "n").size > 1) return null
            return AudioOfferSource.Direct(directUrl)
        }
        val signatureField = readStringField(obj, "signatureCipher")
        val cipherField = readStringField(obj, "cipher")
        if (signatureField is StringField.Invalid || cipherField is StringField.Invalid) return null
        val cipherText = when {
            signatureField is StringField.Value && signatureField.value.isNotBlank() -> signatureField.value
            cipherField is StringField.Value && cipherField.value.isNotBlank() -> cipherField.value
            else -> return null
        }
        val parsed = parseCipherParamsStrict(cipherText) ?: return null
        val embeddedUrl = parsed["url"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (!isTrustedStreamUrl(embeddedUrl)) return null
        if (!parseUrlDeadline(embeddedUrl).valid) return null
        val nValues = queryParamValues(embeddedUrl, "n")
        if (nValues.size > 1) return null
        val signature = if (parsed.containsKey("s")) {
            val s = parsed["s"] ?: return null
            if (s.isBlank()) return null
            s
        } else {
            null
        }
        val sp = if (parsed.containsKey("sp")) {
            val value = parsed["sp"] ?: return null
            if (value.isBlank()) return null
            value.trim()
        } else {
            "signature"
        }
        if (sp == "n" || sp == "expire" || sp in CIPHER_CONTROL_FIELDS) return null
        return AudioOfferSource.Cipher(embeddedUrl, sp, signature)
    }

    private data class UrlDeadlineRead(val valid: Boolean, val expiresAtMs: Long?)

    private fun parseUrlDeadline(url: String): UrlDeadlineRead {
        val values = queryParamValues(url, "expire")
        if (values.isEmpty()) return UrlDeadlineRead(true, null)
        if (values.size != 1) return UrlDeadlineRead(false, null)
        val raw = values.single()
        val seconds = raw.trim().toLongOrNull()
        if (raw.isBlank() || seconds == null || seconds <= 0L) return UrlDeadlineRead(false, null)
        if (seconds > Long.MAX_VALUE / 1000L) return UrlDeadlineRead(false, null)
        return UrlDeadlineRead(true, seconds * 1000L)
    }

    private fun finalUrlExpiresAt(resolvedUrl: String, baseExpiresAtMs: Long): Long? {
        val finalDeadline = parseUrlDeadline(resolvedUrl)
        if (!finalDeadline.valid) return null
        return finalDeadline.expiresAtMs?.let { minOf(baseExpiresAtMs, it) } ?: baseExpiresAtMs
    }

    private fun hasProtectionSignal(element: JsonObject): Boolean {
        for (key in DRM_KEYS) {
            val value = element[key] ?: continue
            if (value is JsonNull) continue
            when (key) {
                "encrypted" -> {
                    if (value is JsonPrimitive && !value.isString && value.content == "false") continue
                    return true
                }
                "drmFamilies" -> {
                    if (value is JsonArray && value.isEmpty()) continue
                    return true
                }
                else -> return true
            }
        }
        return false
    }

    private fun parseAudioOffers(response: JsonElement, videoId: String): List<AudioOffer> =
        response["streamingData"]["adaptiveFormats"].list.mapNotNull { parseAudioOffer(it, videoId) }

    private fun parseAudioOffer(element: JsonElement, videoId: String): AudioOffer? {
        if (element !is JsonObject) return null
        if (hasProtectionSignal(element)) return null
        val mime = element["mimeType"].str?.trim() ?: return null
        val parts = mime.split(';')
        val mimeType = parts[0].trim().lowercase()
        if (mimeType != "audio/webm" && mimeType != "audio/mp4") return null
        var codecToken: String? = null
        for (part in parts.drop(1)) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            val eq = trimmed.indexOf('=')
            if (eq <= 0) return null
            val key = trimmed.substring(0, eq).trim().lowercase()
            if (key != "codecs") return null
            if (codecToken != null) return null
            var value = trimmed.substring(eq + 1).trim()
            if (value.length >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length - 1).trim()
            } else if (value.contains("\"")) {
                return null
            }
            if (value.isEmpty() || value.contains(',') || value.any { it.isWhitespace() }) return null
            codecToken = value.lowercase()
        }
        val itagLong = element["itag"].long ?: return null
        if (itagLong <= 0 || itagLong > Int.MAX_VALUE) return null
        val itag = itagLong.toInt()
        val codec: String
        val container: String
        val profile: String
        if (mimeType == "audio/webm") {
            if (itag !in WEBM_ITAG_SET) return null
            if (codecToken != null && codecToken != "opus") return null
            codec = "opus"
            container = "webm"
            profile = ""
        } else {
            val token = codecToken ?: return null
            when (token) {
                "mp4a.40.2" -> {
                    if (itag != 140 && itag != 141) return null
                    profile = "lc"
                }
                "mp4a.40.5" -> {
                    if (itag != 139) return null
                    profile = "he"
                }
                else -> return null
            }
            codec = "aac"
            container = "mp4"
        }
        val channelsEl = element["audioChannels"]
        if (channelsEl != null && channelsEl !is JsonNull) {
            val channels = channelsEl.long ?: return null
            if (channels !in 1L..2L) return null
        }
        val lengthEl = element["contentLength"]
        if (lengthEl == null || lengthEl is JsonNull) return null
        val contentLength = lengthEl.long ?: return null
        if (contentLength <= 0L || contentLength > MAX_CONTENT_LENGTH) return null
        val indexRangeEl = element["indexRange"]
        val indexEnd: Long = if (indexRangeEl == null || indexRangeEl is JsonNull) {
            0L
        } else {
            if (indexRangeEl !is JsonObject) return null
            val end = indexRangeEl["end"].long ?: return null
            if (end < 0L || end == Long.MAX_VALUE) return null
            val startEl = indexRangeEl["start"]
            if (startEl != null && startEl !is JsonNull) {
                val start = startEl.long ?: return null
                if (start < 0L || start > end) return null
            }
            val exclusive = end + 1L
            if (exclusive > contentLength) return null
            exclusive
        }
        val averageEl = element["averageBitrate"]
        val average: Long? = if (averageEl == null || averageEl is JsonNull) {
            null
        } else {
            val value = averageEl.long ?: return null
            if (value < 0L || value > MAX_BITRATE) return null
            value
        }
        val bitrateEl = element["bitrate"]
        val bitrate: Long? = if (bitrateEl == null || bitrateEl is JsonNull) {
            null
        } else {
            val value = bitrateEl.long ?: return null
            if (value < 0L || value > MAX_BITRATE) return null
            value
        }
        val rawBitrate = when {
            average != null && average > 0L -> average
            bitrate != null && bitrate > 0L -> bitrate
            else -> 0L
        }
        val kbps = ((rawBitrate + 500L) / 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val sampleRateEl = element["audioSampleRate"]
        val sampleRateHz: Int = if (sampleRateEl == null || sampleRateEl is JsonNull) {
            0
        } else {
            val value = sampleRateEl.long ?: return null
            if (value < 0L || value > MAX_SAMPLE_RATE_HZ) return null
            value.toInt()
        }
        if (codec == "aac" && sampleRateHz > 0) {
            val inEnvelope = when (profile) {
                "lc" -> sampleRateHz == 44_100 || sampleRateHz == 48_000
                "he" -> sampleRateHz in 8_000..48_000
                else -> false
            }
            if (!inEnvelope) return null
        }
        val lastModifiedEl = element["lastModified"]
        val lastModified: String? = if (lastModifiedEl == null || lastModifiedEl is JsonNull) {
            null
        } else {
            if (lastModifiedEl !is JsonPrimitive) return null
            val text = if (lastModifiedEl.isString) {
                lastModifiedEl.content
            } else {
                lastModifiedEl.content.takeIf { it.toLongOrNull() != null } ?: return null
            }
            text.trim().takeIf { it.isNotEmpty() } ?: return null
        }
        val durationEl = element["approxDurationMs"]
        if (durationEl != null && durationEl !is JsonNull) {
            val duration = durationEl.long ?: return null
            if (duration < 0L || duration > MAX_DURATION_MS) return null
        }
        val source = normalizeStreamSource(element) ?: return null
        val urlDeadline = parseUrlDeadline(source.url)
        if (!urlDeadline.valid) return null
        val format = AudioFormat(
            codec = codec,
            container = container,
            itag = itag,
            kbps = kbps,
            sampleRateHz = sampleRateHz,
            profile = profile,
        )
        val identity = FileIdentity(
            videoId = videoId,
            itag = itag,
            codec = codec,
            container = container,
            profile = profile,
            contentLength = contentLength,
            indexEnd = indexEnd,
            lastModified = lastModified,
        )
        return AudioOffer(format, identity, element, source, urlDeadline.expiresAtMs)
    }

    private fun isSupportedOffer(format: AudioFormat, support: StreamSupport): Boolean = when {
        format.isWebmOpus() -> true
        format.codec == "aac" && format.container == "mp4" -> when (format.profile) {
            "lc" -> support.aacLc
            "he" -> support.heAac
            else -> false
        }
        else -> false
    }

    private fun checkedAddMs(base: Long, delta: Long): Long? {
        if (delta < 0L || base > Long.MAX_VALUE - delta) return null
        return base + delta
    }

    private fun checkedAddSeconds(base: Long, seconds: Long): Long? {
        if (seconds < 0L) return null
        if (seconds > Long.MAX_VALUE / 1000L) return null
        return checkedAddMs(base, seconds * 1000L)
    }

    private fun responseTiming(response: JsonElement, receivedAt: Long): ResponseTiming {
        val expiresEl = response["streamingData"]["expiresInSeconds"]
        val seconds: Long = if (expiresEl == null || expiresEl is JsonNull) {
            DEFAULT_RESPONSE_EXPIRES_SECONDS
        } else {
            val value = expiresEl.long
            if (value == null || value < 0L) return ResponseTiming(false, receivedAt, 0L, 0L)
            value
        }
        val expiresAt = checkedAddSeconds(receivedAt, seconds)
            ?: return ResponseTiming(false, receivedAt, 0L, 0L)
        val availableAt = checkedAddMs(receivedAt, adWaitMs(response))
            ?: return ResponseTiming(false, receivedAt, 0L, 0L)
        return ResponseTiming(true, receivedAt, expiresAt, availableAt)
    }

    private fun responseVideoIdMatches(response: JsonElement, expected: String): Boolean {
        val root = response as? JsonObject ?: return true
        if (!root.containsKey("videoDetails")) return true
        val details = root["videoDetails"]
        if (details is JsonNull) return true
        if (details !is JsonObject) return false
        if (!details.containsKey("videoId")) return true
        val raw = details["videoId"]
        return raw is JsonPrimitive && raw.isString && raw.content.isNotBlank() && raw.content == expected
    }

    private fun offerExpiresAtMs(offer: AudioOffer, timing: ResponseTiming): Long? {
        if (!timing.valid) return null
        return offer.urlExpiresAtMs?.let { minOf(it, timing.expiresAtMs) } ?: timing.expiresAtMs
    }

    private fun isOfferLiveAt(offer: AudioOffer, timing: ResponseTiming, now: Long): Boolean {
        val expiresAt = offerExpiresAtMs(offer, timing) ?: return false
        return expiresAt > maxOf(now, timing.availableAtMs)
    }

    private fun responseDurationMs(response: JsonElement): Long {
        val seconds = response["videoDetails"]["lengthSeconds"].long ?: return 0L
        if (seconds < 0L || seconds > MAX_DURATION_MS / 1000L) return 0L
        return seconds * 1000L
    }

    private fun buildStreamInfo(
        videoId: String,
        client: PlayerClient,
        offer: AudioOffer,
        response: JsonElement,
        resolvedUrl: String,
        timing: ResponseTiming,
        expiresAtMs: Long,
    ): StreamInfo {
        val durationMs = offer.raw["approxDurationMs"].long ?: responseDurationMs(response)
        return StreamInfo(
            videoId = videoId,
            itag = offer.format.itag,
            url = resolvedUrl,
            contentLength = offer.identity.contentLength,
            kbps = offer.format.kbps,
            durationMs = durationMs,
            indexEnd = offer.identity.indexEnd,
            client = client.name,
            userAgent = client.userAgent,
            availableAtMs = timing.availableAtMs,
            expiresAtMs = expiresAtMs,
            loudnessDb = (offer.raw["loudnessDb"] as? JsonPrimitive)?.content?.toDoubleOrNull(),
            codec = offer.format.codec,
            container = offer.format.container,
            sampleRateHz = offer.format.sampleRateHz,
            profile = offer.format.profile,
            best = null,
            lastModified = offer.identity.lastModified,
        )
    }

    private fun rawBitrate(raw: JsonElement): Long {
        val average = raw["averageBitrate"].long
        if (average != null && average > 0L) return average
        val bitrate = raw["bitrate"].long
        if (bitrate != null && bitrate > 0L) return bitrate
        return 0L
    }

    private suspend fun computeBest(
        observed: List<ObservedResponse>,
        selected: StreamInfo,
        support: StreamSupport,
        exclude: Set<FileIdentity>,
        videoId: String,
        ledger: ResolutionLedger,
        memo: ChallengeMemo,
        budget: BestSolveBudget,
    ): AudioFormat {
        data class BestCandidate(
            val entry: ObservedResponse,
            val offer: AudioOffer,
            val bitrate: Long,
            val isOpus: Boolean,
        )
        val candidates = mutableListOf<BestCandidate>()
        for (entry in observed) {
            if (!entry.timing.valid) continue
            for (offer in entry.offers) {
                if (offer.identity.videoId != videoId) continue
                if (offer.identity in exclude) continue
                if (!isSupportedOffer(offer.format, support)) continue
                candidates += BestCandidate(
                    entry = entry,
                    offer = offer,
                    bitrate = rawBitrate(offer.raw),
                    isOpus = offer.format.isWebmOpus(),
                )
            }
        }
        candidates.sortWith(
            compareByDescending<BestCandidate> { it.bitrate }
                .thenByDescending { it.isOpus },
        )
        for (candidate in candidates) {
            when (val prior = ledger.get(candidate.entry, candidate.offer)) {
                is OfferOutcome.Resolved -> {
                    if (isInfoLiveNow(prior.info, nowMs())) return prior.info.format
                    continue
                }
                is OfferOutcome.Failed -> continue
                null -> Unit
            }
            val checkedAt = nowMs()
            val sourceExpiresAt = offerExpiresAtMs(candidate.offer, candidate.entry.timing)
                ?: continue
            if (sourceExpiresAt <= maxOf(checkedAt, candidate.entry.timing.availableAtMs)) {
                ledger.put(
                    candidate.entry,
                    candidate.offer,
                    OfferOutcome.Failed(InnerTubeException("${candidate.entry.client.name}: expired stream", unplayable = true)),
                )
                continue
            }
            try {
                val url = resolveFormatUrl(
                    candidate.entry.client.name,
                    candidate.offer,
                    candidate.entry.bundle,
                    memo,
                    budget,
                )
                if (!isTrustedStreamUrl(url)) {
                    throw InnerTubeException("${candidate.entry.client.name}: untrusted stream host")
                }
                val expiresAt = finalUrlExpiresAt(url, sourceExpiresAt)
                    ?: throw InnerTubeException("${candidate.entry.client.name}: invalid stream deadline", unplayable = true)
                val checked = nowMs()
                if (expiresAt <= maxOf(checked, candidate.entry.timing.availableAtMs)) {
                    throw InnerTubeException("${candidate.entry.client.name}: expired stream", unplayable = true)
                }
                val info = buildStreamInfo(
                    videoId = videoId,
                    client = candidate.entry.client,
                    offer = candidate.offer,
                    response = candidate.entry.response,
                    resolvedUrl = url,
                    timing = candidate.entry.timing,
                    expiresAtMs = expiresAt,
                )
                ledger.put(candidate.entry, candidate.offer, OfferOutcome.Resolved(info))
                return info.format
            } catch (e: CancellationException) {
                throw e
            } catch (_: BestBudgetExceededException) {
                // The resolution-wide best solve budget is exhausted; leave this offer untried.
            } catch (e: Exception) {
                ledger.put(candidate.entry, candidate.offer, OfferOutcome.Failed(e))
                // A prospective winner with an unusable URL is not a usable best candidate.
            }
        }
        return selected.format
    }

    private suspend fun resolveFormatUrl(
        clientName: String,
        offer: AudioOffer,
        bundle: PlayerBundle?,
        memo: ChallengeMemo? = null,
        budget: BestSolveBudget? = null,
    ): String = resolveSourceUrl(clientName, offer.source, bundle, memo, budget)

    private suspend fun resolveFormatUrl(clientName: String, format: JsonElement, bundle: PlayerBundle?): String {
        val source = normalizeStreamSource(format)
            ?: throw InnerTubeException("$clientName: missing or malformed stream URL", unplayable = true)
        return resolveSourceUrl(clientName, source, bundle, null, null)
    }

    private suspend fun solveChallenges(
        solver: JsChallengeSolver,
        bundle: PlayerBundle,
        nChallenges: List<String>,
        sigChallenges: List<String>,
        memo: ChallengeMemo?,
        budget: BestSolveBudget?,
    ): Pair<Map<String, String>, Map<String, String>> {
        if (memo != null) return memo.solve(bundle, solver, nChallenges, sigChallenges, budget)
        if (budget != null && !budget.tryUse()) throw BestBudgetExceededException()
        return solver.solve(
            playerKey = bundle.playerUrl,
            getPlayerJs = { bundle.code },
            nChallenges = nChallenges,
            sigChallenges = sigChallenges,
        )
    }

    private suspend fun resolveSourceUrl(
        clientName: String,
        source: AudioOfferSource,
        bundle: PlayerBundle?,
        memo: ChallengeMemo?,
        budget: BestSolveBudget?,
    ): String {
        val baseUrl = source.url
        val cipher = source as? AudioOfferSource.Cipher
        val sigParam = cipher?.signature
        val sp = cipher?.sp ?: "signature"
        val nParam = queryParam(baseUrl, "n")
        if (sigParam == null && nParam == null) return baseUrl
        if (sigParam == null) {
            val challenge = nParam ?: return baseUrl
            val solver = jsSolver ?: return baseUrl
            val pb = bundle ?: throw InnerTubeException("$clientName: challenge present without player bundle", unplayable = true)
            val (nMap, _) = solveChallenges(solver, pb, listOf(challenge), emptyList(), memo, budget)
            val solvedN = nMap[challenge]?.takeIf { value -> value.isNotBlank() } ?: return baseUrl
            return replaceQueryParams(baseUrl, mapOf("n" to solvedN))
        }
        if (sp == "n" || sp == "expire" || sp in CIPHER_CONTROL_FIELDS) {
            throw InnerTubeException("$clientName: conflicting signature target", unplayable = true)
        }
        val solver = jsSolver ?: throw InnerTubeException("$clientName: signature solver unavailable", unplayable = true)
        val pb = bundle ?: throw InnerTubeException("$clientName: challenge present without player bundle", unplayable = true)
        val (nMap, sigMap) = solveChallenges(
            solver,
            pb,
            listOfNotNull(nParam),
            listOfNotNull(sigParam),
            memo,
            budget,
        )
        val solvedSig = sigMap[sigParam]?.takeIf { value -> value.isNotBlank() }
            ?: throw InnerTubeException("$clientName: sig solve failed", unplayable = true)
        val updates = LinkedHashMap<String, String>()
        updates[sp] = solvedSig
        if (nParam != null) {
            nMap[nParam]?.takeIf { value -> value.isNotBlank() }?.let { updates["n"] = it }
        }
        return replaceQueryParams(baseUrl, updates)
    }

    /**
     * YouTube's server-side ad slot before the content (same rule as yt-dlp's _get_available_at_timestamp):
     * the stream is only served after it. xMusic waits it out instead of cutting it.
     */
    private fun adWaitMs(r: JsonElement): Long {
        var seconds = 0.0
        val renderers = mutableListOf<JsonElement>()
        for (p in r["adPlacements"].list) {
            val placement = p["adPlacementRenderer"]
            val config = placement["config"]
            // Only an opening ad slot starting at offset 0 delays the content stream (same rule as resolver.py).
            if (config["adPlacementConfig"]["kind"].str != "AD_PLACEMENT_KIND_START") continue
            if (config["adTimeOffset"]["offsetStartMilliseconds"].long != 0L) continue
            renderers += placement["renderer"].findAll("instreamVideoAdRenderer")
        }
        for (s in r["adSlots"].list) {
            if (s["adSlotRenderer"]["adSlotMetadata"]["triggerEvent"].str == "SLOT_TRIGGER_EVENT_BEFORE_CONTENT")
                renderers += s["adSlotRenderer"]["fulfillmentContent"].findAll("instreamVideoAdRenderer")
        }
        for (ad in renderers) {
            val skip = ad["skipOffsetMilliseconds"].long
            val len = ad["playerVars"].str?.let { pv ->
                pv.split('&').firstOrNull { it.startsWith("length_seconds=") }?.substringAfter('=')?.toDoubleOrNull()
            }
            seconds += when {
                skip != null -> skip / 1000.0
                len != null -> len
                else -> 0.0
            }
        }
        return minOf((seconds * 1000).toLong(), MAX_AD_WAIT_MS).coerceAtLeast(0L)
    }

    // ---- transport ----

    private fun freshStoredVisitor(now: Long): String? {
        val stored = prefs?.get(KEY_VISITOR)?.takeIf { it.isNotBlank() } ?: return null
        val ts = prefs?.get(KEY_VISITOR_TS)?.toLongOrNull() ?: 0L
        if (ts > 0L && now - ts > VISITOR_TTL_MS) return null
        return stored
    }

    private suspend fun ensureVisitor(authorize: (() -> Boolean)? = null): String? {
        fun ensureAuthorized() {
            if (authorize != null && !authorize()) throw StreamAuthorizationRevoked()
        }
        ensureAuthorized()
        val now0 = nowMs()
        val cur = visitorData ?: freshStoredVisitor(now0)?.also { visitorData = it }
        val prefCur = prefs?.get(KEY_VISITOR)
        val ts = prefs?.get(KEY_VISITOR_TS)?.toLongOrNull() ?: 0L
        val age = if (ts > 0L) now0 - ts else -1L
        xlog("yt: visitor state mem=${cur?.length ?: -1} pref=${prefCur?.length ?: -1} ageMs=$age")
        if (cur != null && (ts <= 0L || now0 - ts <= VISITOR_TTL_MS)) {
            if (ts <= 0L) prefs?.put(KEY_VISITOR_TS, now0.toString())
            return cur
        }
        visitorMutex.withLock {
            ensureAuthorized()
            val now = nowMs()
            val lockedCur = visitorData ?: freshStoredVisitor(now)?.also { visitorData = it }
            val storedTs = prefs?.get(KEY_VISITOR_TS)?.toLongOrNull() ?: 0L
            if (lockedCur != null && (storedTs <= 0L || now - storedTs <= VISITOR_TTL_MS)) {
                if (storedTs <= 0L) prefs?.put(KEY_VISITOR_TS, now.toString())
                return@withLock
            }
            if (lockedCur != null) xlog("yt: visitor expired, refreshing")
            visitorData = null
            prefs?.put(KEY_VISITOR, null)
            prefs?.put(KEY_VISITOR_TS, null)
            visitorData = bootstrapVisitor(authorize)
        }
        ensureAuthorized()
        return visitorData
    }

    /** Forces a fresh anonymous visitorData after a LOGIN_REQUIRED refusal; serialized by [visitorMutex]. */
    private suspend fun refreshVisitor(authorize: (() -> Boolean)? = null): String? {
        fun ensureAuthorized() {
            if (authorize != null && !authorize()) throw StreamAuthorizationRevoked()
        }
        var previous: String? = null
        var next: String? = null
        visitorMutex.withLock {
            ensureAuthorized()
            previous = visitorData ?: prefs?.get(KEY_VISITOR)
            visitorData = null
            prefs?.put(KEY_VISITOR, null)
            prefs?.put(KEY_VISITOR_TS, null)
            next = bootstrapVisitor(authorize, exclude = previous)
            visitorData = next
            if (next != null) {
                prefs?.put(KEY_VISITOR, next)
                prefs?.put(KEY_VISITOR_TS, nowMs().toString())
            }
        }
        ensureAuthorized()
        return next?.takeIf { it != previous }
    }

    /**
     * Bootstraps a guest visitorData (required by VISIONOS/ANDROID_VR to pass YouTube's "not a bot" check).
     * Tries the lightweight suggestions endpoint first, then the dedicated visitor_id endpoint; if the first
     * endpoint only returns the same refused value ([exclude]) the next endpoint is still tried. Cancellation
     * still propagates. Returns the new visitorData or null when every bootstrap failed.
     */
    private suspend fun bootstrapVisitor(
        authorize: (() -> Boolean)? = null,
        exclude: String? = null,
    ): String? {
        var candidate: String? = null
        suspend fun attempt(endpoint: String, fill: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) {
            if (candidate != null && candidate != exclude) return
            if (authorize != null && !authorize()) throw StreamAuthorizationRevoked()
            visitorData = null
            try {
                val r = remix(endpoint, authorize = authorize, fill = fill)
                val fresh = visitorData ?: r["responseContext"]["visitorData"].str
                if (fresh != null && fresh.isNotBlank()) {
                    candidate = fresh
                    xlog(
                        "yt: visitor bootstrap $endpoint ok len=${fresh.length} " +
                            "sameAsExcluded=${fresh == exclude}",
                    )
                } else {
                    xlog("yt: visitor bootstrap $endpoint empty")
                }
            } catch (e: StreamAuthorizationRevoked) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                xlog("yt: visitor bootstrap $endpoint failed ${e::class.simpleName} ${e.message?.take(80)}")
            }
        }
        attempt("music/get_search_suggestions") { put("input", "a") }
        attempt("visitor_id") {}
        visitorData = candidate ?: freshStoredVisitor(nowMs())
        if (visitorData != null) {
            prefs?.put(KEY_VISITOR, visitorData)
            prefs?.put(KEY_VISITOR_TS, nowMs().toString())
        }
        return visitorData
    }

    private fun isTrustedStreamUrl(rawUrl: String): Boolean {
        val u = runCatching { Url(rawUrl) }.getOrNull() ?: return false
        if (!u.protocol.name.equals("https", ignoreCase = true)) return false
        val h = u.host.lowercase()
        return h == "googlevideo.com" || h.endsWith(".googlevideo.com") ||
            h == "youtube.com" || h.endsWith(".youtube.com")
    }

    private suspend fun remix(endpoint: String, query: String? = null, params: String? = null): JsonElement =
        remix(endpoint) {
            if (query != null) put("query", query)
            if (params != null) put("params", params)
        }

    private suspend fun remix(
        endpoint: String,
        authenticated: Boolean = true,
        requestVisitor: String? = visitorData,
        mobileLyrics: Boolean = false,
        continuationToken: String? = null,
        session: SessionSnapshot? = null,
        language: String? = null,
        authorize: (() -> Boolean)? = null,
        fill: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ): JsonElement {
        val snapshot = session ?: sessionSnapshot()
        val body = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", if (mobileLyrics) "ANDROID_MUSIC" else "WEB_REMIX")
                    put("clientVersion", if (mobileLyrics) "7.21.50" else REMIX_VERSION)
                    put("hl", requestHl(language))
                    put("gl", gl)
                    requestVisitor?.let { put("visitorData", it) }
                }
            }
            fill()
        }
        val ck = snapshot.cookie?.takeIf { it.isNotBlank() }
        val sid = snapshot.sapisid?.takeIf { it.isNotBlank() }
        val authorizedCall = authenticated && ck != null && sid != null
        if (authorize != null && !authorize()) throw StreamAuthorizationRevoked()
        if (authorizedCall) {
            val actual = catalogGeneration
            if (!isSessionGenerationCurrent(snapshot.generation)) {
                throw CatalogStaleException(snapshot.generation, actual)
            }
        }
        val resp = httpNoRedirect.post("https://music.youtube.com/youtubei/v1/$endpoint?prettyPrint=false") {
            if (continuationToken != null) {
                parameter("ctoken", continuationToken)
                parameter("continuation", continuationToken)
            }
            contentType(ContentType.Application.Json)
            header("User-Agent", DESKTOP_UA)
            header("Origin", "https://music.youtube.com")
            header("Referer", "https://music.youtube.com/")
            if (!mobileLyrics) {
                header("X-YouTube-Client-Name", "67")
                header("X-YouTube-Client-Version", REMIX_VERSION)
            }
            if (authorizedCall) {
                val ts = (Platform.nowMs() / 1000L).toString()
                val hash = sha1Hex("$ts $sid https://music.youtube.com")
                header("Cookie", ck)
                header("Authorization", "SAPISIDHASH ${ts}_$hash")
                header("X-Goog-AuthUser", "0")
                header("X-Origin", "https://music.youtube.com")
            } else {
                header("Cookie", SIGNED_OUT_SOCS)
            }
            requestVisitor?.let { header("X-Goog-Visitor-Id", it) }
            setBody(body.toString())
        }
        if (resp.status.value == 401) {
            if (authorizedCall) notifyUnauthorizedOnce(snapshot.generation)
            throw InnerTubeException("$endpoint: HTTP 401")
        }
        if (!resp.status.isSuccess()) throw InnerTubeException("$endpoint: HTTP ${resp.status.value}")
        val r = json.parseToJsonElement(resp.bodyAsText())
        if (visitorData == null) r["responseContext"]["visitorData"].str?.let {
            xlog("yt: visitor saved from $endpoint len=${it.length}")
            visitorData = it
            prefs?.put(KEY_VISITOR, it)
            prefs?.put(KEY_VISITOR_TS, nowMs().toString())
        }
        return r
    }

    private fun notifyUnauthorizedOnce(generation: Long) {
        val invoke = platformLocked(unauthorizedLock) {
            // A late 401 from a replaced session must be ignored before consuming the new generation's debounce.
            if (!isSessionGenerationCurrent(generation)) {
                false
            } else {
                val now = monoMs()
                if (lastUnauthorizedMonoMs >= 0L && now - lastUnauthorizedMonoMs < UNAUTHORIZED_DEBOUNCE_MS) {
                    false
                } else {
                    lastUnauthorizedMonoMs = now
                    true
                }
            }
        }
        if (invoke && isSessionGenerationCurrent(generation)) {
            val generationHandler = onUnauthorizedForGeneration
            if (generationHandler != null) {
                generationHandler(generation)
            } else {
                onUnauthorized?.invoke()
            }
        }
    }

    // ---- parsing ----

    private fun parseSongs(root: JsonElement?): List<Song> =
        root.findAll("musicResponsiveListItemRenderer").mapNotNull { parseListItem(it) }.distinctBy { it.videoId }

    private fun parseListItem(it: JsonElement): Song? {
        val videoId = it["playlistItemData"]["videoId"].str
            ?: it["navigationEndpoint"]["watchEndpoint"]["videoId"].str
            ?: it["overlay"].findFirst("watchEndpoint")?.get("videoId").str
            ?: return null
        val cols = it["flexColumns"].list.map { c -> c["musicResponsiveListItemFlexColumnRenderer"]["text"] }
        val title = cols.getOrNull(0).text() ?: return null
        val artists = mutableListOf<String>()
        val artistIds = mutableListOf<String>()
        var album: String? = null
        var albumId: String? = null
        var durationMs = 0L
        for (col in cols.drop(1)) {
            for (run in col["runs"].list) {
                val t = run["text"].str ?: continue
                val be = run["navigationEndpoint"]["browseEndpoint"]
                val id = be["browseId"].str
                val page = be.findFirst("pageType").str
                when {
                    page == "MUSIC_PAGE_TYPE_ALBUM" || id?.startsWith("MPRE") == true -> {
                        album = album ?: t
                        albumId = albumId ?: id
                    }
                    id?.startsWith("UC") == true || page == "MUSIC_PAGE_TYPE_ARTIST" || page == "MUSIC_PAGE_TYPE_USER_CHANNEL" -> {
                        artists += t
                        artistIds += id ?: ""
                    }
                    DURATION.matches(t.trim()) -> durationMs = parseDuration(t.trim())
                }
            }
        }
        // Fixed column (playlists) holds the duration.
        it["fixedColumns"].list.firstNotNullOfOrNull { f -> f["musicResponsiveListItemFixedColumnRenderer"]["text"].text() }
            ?.trim()?.takeIf { d -> DURATION.matches(d) }?.let { d -> durationMs = parseDuration(d) }
        if (artists.isEmpty()) {
            // Plain-text byline ("Artist • Album • 3:45") without links.
            cols.getOrNull(1).text()?.split(" • ")?.firstOrNull()?.takeIf { s -> s.isNotBlank() }?.let { a -> artists += a }
        }
        return Song(videoId, title, artists, artistIds, durationMs, bestThumb(it["thumbnail"].findFirst("thumbnails")), album, albumId)
    }

    private fun kindOf(browseId: String?, pageType: String?): Tile.Kind? = when {
        pageType == "MUSIC_PAGE_TYPE_ALBUM" || browseId?.startsWith("MPRE") == true -> Tile.Kind.ALBUM
        pageType == "MUSIC_PAGE_TYPE_PLAYLIST" || browseId?.startsWith("VL") == true -> Tile.Kind.PLAYLIST
        pageType == "MUSIC_PAGE_TYPE_USER_CHANNEL" -> Tile.Kind.PROFILE
        pageType == "MUSIC_PAGE_TYPE_PODCAST_SHOW_DETAIL_PAGE" || browseId?.startsWith("MPSP") == true -> Tile.Kind.PODCAST
        pageType == "MUSIC_PAGE_TYPE_ARTIST" || browseId?.startsWith("UC") == true -> Tile.Kind.ARTIST
        else -> null
    }

    /** Album / playlist / artist rows of a search result. */
    private fun parseTiles(root: JsonElement): List<Tile> =
        root.findAll("musicResponsiveListItemRenderer").mapNotNull(::parseListTile).distinctBy { it.id }

    private fun parseListTile(it: JsonElement): Tile? {
        val cols = it["flexColumns"].list.map { c -> c["musicResponsiveListItemFlexColumnRenderer"]["text"] }
        val be = it["navigationEndpoint"]["browseEndpoint"]
            ?: cols.getOrNull(0).findFirst("browseEndpoint")
        val id = be["browseId"].str ?: return null
        val kind = kindOf(id, be.findFirst("pageType").str) ?: return null
        return Tile(kind, id, cols.getOrNull(0).text() ?: return null, cols.getOrNull(1).text() ?: "",
            bestThumb(it["thumbnail"].findFirst("thumbnails")))
    }

    /** A home-shelf card. */
    private fun parseTwoRow(it: JsonElement): Tile? {
        val title = it["title"].text() ?: return null
        val subtitle = it["subtitle"].text() ?: ""
        val thumbs = it["thumbnailRenderer"].findFirst("thumbnails")
        val thumb = bestThumb(thumbs)
        val nav = it["navigationEndpoint"] ?: it["title"].findFirst("navigationEndpoint")
        val watch = nav["watchEndpoint"] ?: nav["watchPlaylistEndpoint"]
        val playlistTarget = nav["watchPlaylistEndpoint"]["playlistId"].str
            ?: watch["playlistId"].str?.takeIf { watch["videoId"].str == null }
        playlistTarget?.let { playlist ->
            return Tile(Tile.Kind.PLAYLIST, "VL" + playlist.removePrefix("VL"), title, subtitle, thumb)
        }
        watch["videoId"].str?.let { vid ->
            val artistRuns = it["subtitle"]["runs"].list.filter { run ->
                run.findFirst("browseEndpoint")["browseId"].str?.startsWith("UC") == true
            }
            val names = artistRuns.mapNotNull { it["text"].str }.ifEmpty {
                listOf(subtitle.split(" • ").dropWhile { it in setOf("Song", "Video", "Трек", "Видео") }.firstOrNull().orEmpty())
            }
            val ids = artistRuns.map { it.findFirst("browseEndpoint")["browseId"].str.orEmpty() }
            val size = thumbs.list.lastOrNull()
            val wide = (size["width"].long ?: 0) > (size["height"].long ?: 0) * 1.3
            return Tile(Tile.Kind.SONG, vid, title, subtitle, thumb,
                Song(vid, title, names, thumb = thumb, artistIds = ids), wide = wide)
        }
        val be = nav["browseEndpoint"]
        val id = be["browseId"].str ?: return null
        val kind = kindOf(id, be.findFirst("pageType").str) ?: return null
        return Tile(kind, id, title, subtitle, thumb)
    }

    private fun continuationOf(root: JsonElement?): String? =
        root.findFirst("continuationCommand")?.get("token").str
            ?: root.findFirst("nextContinuationData")?.get("continuation").str

    companion object {
        private const val REMIX_VERSION = "1.20260707.12.00"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
        private const val PARAMS_SONGS = "EgWKAQIIAWoMEA4QChADEAQQCRAF"
        private const val PARAMS_VIDEOS = "EgWKAQIQAWoMEA4QChADEAQQCRAF"
        private const val PARAMS_PLAYLISTS = "Eg-KAQwIABAAGAAgACgBMABqChAEEAMQCRAFEAo="
        private const val PARAMS_ARTISTS = "EgWKAQIgAWoMEA4QChADEAQQCRAF"
        private const val PARAMS_ALBUMS = "EgWKAQIYAWoMEA4QChADEAQQCRAF"
        private const val KEY_VISITOR = "yt.visitorData"
        private const val KEY_VISITOR_TS = "yt.visitorData.ts"
        private const val VISITOR_TTL_MS = 6L * 60L * 60L * 1000L
        private const val SIGNED_OUT_SOCS = "SOCS=CAESHAgBEhJnd3NfMjAyNDAxMDEtMF9SQzIaAmVuIAEaBgiA_LyaBg"
        private const val PLAYER_TTL_MS = 6L * 3600L * 1000L
        private const val DEMOTE_THRESHOLD = 3
        private const val DEMOTE_COOLDOWN_MS = 30L * 60L * 1000L
        private const val UNAUTHORIZED_DEBOUNCE_MS = 10_000L
        private const val MAX_AD_WAIT_MS = 30_000L
        private const val STREAM_CACHE_MAX = 40
        private const val STREAM_CACHE_TTL_MS = 20L * 60L * 1000L
        private const val SIGNED_IN_FALLBACK_TTL_MS = 30_000L
        private const val CACHE_EXPIRY_MARGIN_MS = 60_000L
        private const val MAX_CONTENT_LENGTH = 8L * 1024L * 1024L * 1024L
        private const val MAX_BITRATE = 1_000_000_000L
        private const val MAX_SAMPLE_RATE_HZ = 384_000L
        private const val MAX_DURATION_MS = 24L * 60L * 60L * 1000L
        private const val MAX_BEST_SOLVES = 2
        private const val MAX_STALE_RETRIES = 2
        private const val DEFAULT_RESPONSE_EXPIRES_SECONDS = 21600L
        private val CIPHER_CONTROL_FIELDS = setOf("url", "s", "sp")
        private const val MAX_TITLE_CHARS = 512
        private const val MAX_ARTIST_CHARS = 256
        private const val MAX_ARTISTS = 16
        private const val MAX_ARTIST_EVIDENCE = 32
        private const val ARTIST_CLIP_KEY_CHARS = 200
        private const val MAX_ALBUM_CHARS = 512
        private const val MAX_ARTIST_ID_CHARS = 128
        private const val MAX_ARTWORK_URL_CHARS = 2048
        private val WEBM_ITAG_SET = setOf(774, 251, 250, 249)
        private val DRM_KEYS = listOf(
            "drm",
            "drmParams",
            "drmFamilies",
            "licenseInfos",
            "licenseInfo",
            "contentProtection",
            "encrypted",
        )
        /** High-bitrate Opus itags that only a Premium-eligible authenticated session returns. */
        val PREMIUM_ITAGS: Set<Int> = setOf(774, 141)
        fun isPremiumItag(itag: Int): Boolean = itag == 774 || itag == 141
        private val PLAYER_ID_RE = Regex("""www\.youtube\.com\\?/s\\?/player\\?/([A-Za-z0-9_-]+)\\?/""")
        private val STS_RE = Regex("""signatureTimestamp\s*:\s*(\d+)""")
        private val PLAYER_VARIANTS = listOf("tv-player-ias.vflset/tv-player-ias.js", "player_ias.vflset/en_US/base.js")
        /** The fixed economy setting stays within the standard and lower Opus formats. */
        private val ECONOMY_ITAGS = listOf(250, 249, 251)
        private val SUPPORTED_HL = setOf("ru", "en", "uk", "pl", "de", "fr", "es", "it", "pt", "tr", "ja", "ko", "zh")
        private val DURATION = Regex("""^\d{1,2}(:\d{2}){1,2}$""")

        fun parsePanelSongs(root: JsonElement?, excludeVideoId: String? = null): List<Song> {
            val contents = root["contents"].list.ifEmpty {
                root.findFirst("playlistPanelRenderer")["contents"].list
            }
            val parsed = contents.mapNotNull { entry ->
                val wrapper = entry["playlistPanelVideoWrapperRenderer"]
                val renderer = wrapper["primaryRenderer"]["playlistPanelVideoRenderer"]
                    ?: entry["playlistPanelVideoRenderer"]
                    ?: return@mapNotNull null
                if (renderer["unplayableText"] != null) return@mapNotNull null
                val counterpartId = wrapper["counterpart"].findFirst("playlistPanelVideoRenderer")["videoId"].str
                parsePanelItem(renderer, counterpartId)
            }
            return parsed.dedupeSongs(excludeIds = setOfNotNull(excludeVideoId))
        }

        private fun parsePanelItem(it: JsonElement, counterpartId: String? = null): Song? {
            val videoId = it["videoId"].str ?: return null
            val title = it["title"].text() ?: return null
            val artists = mutableListOf<String>()
            val artistIds = mutableListOf<String>()
            var album: String? = null
            var albumId: String? = null
            for (run in it["longBylineText"]["runs"].list) {
                val t = run["text"].str ?: continue
                val be = run["navigationEndpoint"]["browseEndpoint"]
                when (be.findFirst("pageType").str) {
                    "MUSIC_PAGE_TYPE_ARTIST", "MUSIC_PAGE_TYPE_USER_CHANNEL" -> {
                        artists += t
                        artistIds += be["browseId"].str ?: ""
                    }
                    "MUSIC_PAGE_TYPE_ALBUM" -> {
                        album = t
                        albumId = be["browseId"].str
                    }
                }
            }
            if (artists.isEmpty()) it["shortBylineText"].text()?.let { a ->
                artists += a
                artistIds += ""
            }
            val dur = it["lengthText"].text()?.trim()?.takeIf { d -> DURATION.matches(d) }?.let { d -> parseDuration(d) } ?: 0
            return Song(
                videoId, title, artists, artistIds, dur,
                bestThumb(it["thumbnail"].findFirst("thumbnails")), album, albumId, counterpartId,
            )
        }

        fun parseCipherParams(cipher: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for (part in cipher.split('&')) {
                if (part.isEmpty()) continue
                val eq = part.indexOf('=')
                if (eq < 0) out[urlDecode(part)] = ""
                else out[urlDecode(part.substring(0, eq))] = urlDecode(part.substring(eq + 1))
            }
            return out
        }

        fun queryParam(url: String, key: String): String? = queryParamValues(url, key).firstOrNull()

        fun queryParamValues(url: String, key: String): List<String> {
            val qIdx = url.indexOf('?')
            if (qIdx < 0) return emptyList()
            val endIdx = url.indexOf('#', qIdx + 1).let { if (it < 0) url.length else it }
            val query = url.substring(qIdx + 1, endIdx)
            val out = mutableListOf<String>()
            for (part in query.split('&')) {
                if (part.isEmpty()) continue
                val eq = part.indexOf('=')
                val k = if (eq < 0) urlDecode(part) else urlDecode(part.substring(0, eq))
                if (k == key) out += if (eq < 0) "" else urlDecode(part.substring(eq + 1))
            }
            return out
        }

        fun replaceQueryParams(url: String, updates: Map<String, String>): String {
            val fragIdx = url.indexOf('#')
            val baseWithQuery = if (fragIdx < 0) url else url.substring(0, fragIdx)
            val frag = if (fragIdx < 0) "" else url.substring(fragIdx)
            val qIdx = baseWithQuery.indexOf('?')
            val path = if (qIdx < 0) baseWithQuery else baseWithQuery.substring(0, qIdx)
            val query = if (qIdx < 0) "" else baseWithQuery.substring(qIdx + 1)

            val pairs = LinkedHashMap<String, String>()
            if (query.isNotEmpty()) {
                for (part in query.split('&')) {
                    if (part.isEmpty()) continue
                    val eq = part.indexOf('=')
                    val k = if (eq < 0) urlDecode(part) else urlDecode(part.substring(0, eq))
                    val v = if (eq < 0) "" else urlDecode(part.substring(eq + 1))
                    pairs[k] = v
                }
            }
            for ((k, v) in updates) pairs[k] = v
            val encoded = pairs.entries.joinToString("&") { (k, v) -> "${urlEncode(k)}=${urlEncode(v)}" }
            return "$path?$encoded$frag"
        }

        fun urlDecode(s: String): String {
            val bytes = ByteArray(s.length)
            var out = 0
            var i = 0
            while (i < s.length) {
                val ch = s[i]
                when {
                    ch == '+' -> {
                        bytes[out++] = ' '.code.toByte()
                        i++
                    }
                    ch == '%' && i + 2 < s.length -> {
                        val hi = hexDigit(s[i + 1])
                        val lo = hexDigit(s[i + 2])
                        if (hi >= 0 && lo >= 0) {
                            bytes[out++] = ((hi shl 4) or lo).toByte()
                            i += 3
                        } else {
                            bytes[out++] = ch.code.toByte()
                            i++
                        }
                    }
                    else -> {
                        if (ch.code < 0x80) {
                            bytes[out++] = ch.code.toByte()
                        } else {
                            val utf = ch.toString().encodeToByteArray()
                            val combined = if (out + utf.size <= bytes.size) bytes else bytes.copyOf(out + utf.size)
                            utf.copyInto(combined, out)
                            out += utf.size
                            if (combined !== bytes) {
                                return combined.decodeToString(0, out) + urlDecode(s.substring(i + 1))
                            }
                        }
                        i++
                    }
                }
            }
            return bytes.decodeToString(0, out)
        }

        fun urlEncode(s: String): String {
            val bytes = s.encodeToByteArray()
            val hex = "0123456789ABCDEF"
            val sb = StringBuilder(bytes.size)
            for (b in bytes) {
                val c = b.toInt() and 0xFF
                val unreserved = (c in 'a'.code..'z'.code) ||
                    (c in 'A'.code..'Z'.code) ||
                    (c in '0'.code..'9'.code) ||
                    c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
                if (unreserved) {
                    sb.append(c.toChar())
                } else {
                    sb.append('%')
                    sb.append(hex[(c ushr 4) and 0xF])
                    sb.append(hex[c and 0xF])
                }
            }
            return sb.toString()
        }

        private fun hexDigit(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

        fun parseDuration(s: String): Long =
            s.split(':').fold(0L) { acc, p -> acc * 60 + (p.toLongOrNull() ?: 0) } * 1000

        /** Largest thumbnail, upscaled for googleusercontent URLs (=w60-h60 → =w544-h544). */
        fun bestThumb(thumbs: JsonElement?): String? {
            val url = thumbs.list.maxByOrNull { (it["width"].long ?: 0) }?.get("url").str ?: return null
            return url.replace(Regex("""=w\d+-h\d+"""), "=w544-h544")
        }

        /** Pure-Kotlin SHA-1 (RFC 3174) for YouTube Music SAPISIDHASH headers across all KMP targets. */
        fun sha1Hex(s: String): String {
            val msg = s.encodeToByteArray()
            val bitLen = msg.size.toLong() * 8L
            val padLen = ((56 - (msg.size + 1) % 64) + 64) % 64
            val padded = ByteArray(msg.size + 1 + padLen + 8)
            msg.copyInto(padded)
            padded[msg.size] = 0x80.toByte()
            for (i in 0 until 8) {
                padded[padded.size - 8 + i] = ((bitLen ushr (56 - i * 8)) and 0xFFL).toByte()
            }
            var h0 = 0x67452301
            var h1 = -0x10325477 // 0xEFCDAB89
            var h2 = -0x67452302 // 0x98BADCFE
            var h3 = 0x10325476
            var h4 = -0x3c2d1e10 // 0xC3D2E1F0
            val w = IntArray(80)
            var off = 0
            while (off < padded.size) {
                for (i in 0 until 16) {
                    val b = off + i * 4
                    w[i] = ((padded[b].toInt() and 0xFF) shl 24) or
                        ((padded[b + 1].toInt() and 0xFF) shl 16) or
                        ((padded[b + 2].toInt() and 0xFF) shl 8) or
                        (padded[b + 3].toInt() and 0xFF)
                }
                for (i in 16 until 80) {
                    val v = w[i - 3] xor w[i - 8] xor w[i - 14] xor w[i - 16]
                    w[i] = (v shl 1) or (v ushr 31)
                }
                var a = h0
                var b = h1
                var c = h2
                var d = h3
                var e = h4
                for (i in 0 until 80) {
                    val (f, k) = when (i) {
                        in 0..19 -> ((b and c) or (b.inv() and d)) to 0x5A827999
                        in 20..39 -> (b xor c xor d) to 0x6ED9EBA1
                        in 40..59 -> ((b and c) or (b and d) or (c and d)) to -0x70E44324 // 0x8F1BBCDC
                        else -> (b xor c xor d) to -0x359D3E2A // 0xCA62C1D6
                    }
                    val temp = ((a shl 5) or (a ushr 27)) + f + e + k + w[i]
                    e = d
                    d = c
                    c = (b shl 30) or (b ushr 2)
                    b = a
                    a = temp
                }
                h0 += a; h1 += b; h2 += c; h3 += d; h4 += e
                off += 64
            }
            val hex = CharArray(40)
            val digits = "0123456789abcdef"
            val hs = intArrayOf(h0, h1, h2, h3, h4)
            for (i in 0 until 5) {
                for (j in 0 until 8) {
                    hex[i * 8 + j] = digits[(hs[i] ushr (28 - j * 4)) and 0xF]
                }
            }
            return hex.concatToString()
        }
    }
}

/** Player clients, in order of preference. Kept as data so a broken client can be replaced without code changes. */
data class PlayerClient(
    val name: String,
    val id: Int,
    val version: String,
    val userAgent: String,
    val fields: Map<String, String>,
    val host: String = "www.youtube.com",
    val supportsCookies: Boolean = false,
    val requiresJs: Boolean = false,
) {
    companion object {
        val WEB_REMIX = PlayerClient(
            "WEB_REMIX", 67, "1.20260707.12.00",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36",
            mapOf("clientName" to "WEB_REMIX", "clientVersion" to "1.20260707.12.00"),
            host = "music.youtube.com",
            supportsCookies = true,
            requiresJs = true,
        )
        val TVHTML5 = PlayerClient(
            "TVHTML5", 7, "7.20260707.07.00",
            "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/25.lts.30.1034943-gold (unlike Gecko), Unknown_TV_Unknown_0/Unknown (Unknown, Unknown)",
            mapOf("clientName" to "TVHTML5", "clientVersion" to "7.20260707.07.00"),
            host = "www.youtube.com",
            supportsCookies = true,
            requiresJs = true,
        )
        val VISIONOS = PlayerClient(
            "VISIONOS", 101, "1.02",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
            mapOf("clientName" to "VISIONOS", "clientVersion" to "1.02", "deviceMake" to "Apple",
                "deviceModel" to "RealityDevice17,1", "osName" to "visionOS", "osVersion" to "26.5.23O471"),
        )
        val ANDROID_VR = PlayerClient(
            "ANDROID_VR", 28, "1.65.10",
            "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            mapOf("clientName" to "ANDROID_VR", "clientVersion" to "1.65.10", "deviceMake" to "Oculus",
                "deviceModel" to "Quest 3", "androidSdkVersion" to "32", "osName" to "Android", "osVersion" to "12L"),
        )
        val AUTH = listOf(WEB_REMIX, TVHTML5)
        val ALL = listOf(VISIONOS, ANDROID_VR)
    }
}

fun originalCaptionTracks(response: JsonElement): List<JsonElement> {
    val renderer = response["captions"]["playerCaptionsTracklistRenderer"]
    val tracks = renderer["captionTracks"].list
    val original = response["videoDetails"]["defaultAudioLanguage"].str
        ?: response["microformat"]["playerMicroformatRenderer"]["defaultAudioLanguage"].str
        ?: tracks.filter { it.isAutomaticCaption() }
            .mapNotNull { it["languageCode"].str }
            .distinct().singleOrNull().takeIf { renderer["audioTracks"].list.size <= 1 }
        ?: return emptyList()
    return tracks.filter {
        !it.isAutomaticCaption() &&
            it["languageCode"].str?.substringBefore('-').equals(original.substringBefore('-'), ignoreCase = true)
    }.sortedBy { it["languageCode"].str != original }
}

private fun JsonElement.isAutomaticCaption(): Boolean =
    this["kind"].str == "asr" || this["vssId"].str?.startsWith("a.") == true

fun parseTrackLyrics(response: JsonElement): TrackLyrics? {
    val timed = response.findFirst("timedLyricsModel")["lyricsData"]
    val rows = timed["timedLyricsData"].list.filter { !it["lyricLine"].str.isNullOrBlank() }
    if (rows.isNotEmpty()) {
        val text = rows.joinToString("\n") { it["lyricLine"].str.orEmpty() }
        val cues = rows.mapNotNull { line ->
            val range = line["cueRange"]
            val start = range["startTimeMilliseconds"].long ?: return@mapNotNull null
            val end = range["endTimeMilliseconds"].long ?: return@mapNotNull null
            if (start < 0 || end <= start) return@mapNotNull null
            CaptionCue(start, end, line["lyricLine"].str.orEmpty())
        }
        val source = timed["sourceMessage"].str ?: timed["sourceMessage"].text()
        return TrackLyrics(text, source, if (cues.size == rows.size) cues.sortedBy { it.startMs } else emptyList())
    }
    val shelf = response.findFirst("musicDescriptionShelfRenderer")
    val text = shelf["description"].text()?.takeIf { it.isNotBlank() } ?: return null
    return TrackLyrics(text.trim(), shelf["footer"].text())
}

fun parseCaptionCues(data: JsonElement): List<CaptionCue> =
    data["events"].list.mapNotNull { event ->
        val start = event["tStartMs"].long?.takeIf { it >= 0 } ?: return@mapNotNull null
        val duration = event["dDurationMs"].long?.takeIf { it > 0 } ?: return@mapNotNull null
        val text = event["segs"].list.joinToString("") { it["utf8"].str.orEmpty() }.trim()
        if (text.isBlank()) null else CaptionCue(start, start + duration, text)
    }.sortedBy { it.startMs }
