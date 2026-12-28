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
import kotlinx.serialization.json.JsonElement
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
) {
    private data class PlayerBundle(val fetchedMonoMs: Long, val playerUrl: String, val code: String, val sts: String)
    private data class StreamCacheKey(
        val videoId: String,
        val quality: Quality,
        val tier: AudioTier,
        val sessionGeneration: Long = 0L,
    )
    private data class CachedStream(val info: StreamInfo, val expiresAtMs: Long, val epoch: Long)
    private data class SessionSnapshot(
        val generation: Long,
        val cookie: String?,
        val sapisid: String?,
        val signedIn: Boolean,
    )

    /** Serializes credential/premium state changes; never held across HTTP or user callbacks. */
    private val sessionLock = Any()
    @Volatile private var sessionGeneration = 0L

    private val json = Json { ignoreUnknownKeys = true }
    private val visitorMutex = Mutex()
    private val playerMutex = Mutex()
    /** Synchronous locks: every critical section is non-suspending, so [setCookie] can clear state deterministically. */
    private val healthLock = Any()
    private val unauthorizedLock = Any()
    private val streamCacheLock = Any()
    private val streamCache = LinkedHashMap<StreamCacheKey, CachedStream>()
    private val inflightStreams = mutableMapOf<StreamCacheKey, CompletableDeferred<StreamInfo>>()
    @Volatile private var streamCacheEpoch = 0L
    @Volatile private var lastUnauthorizedMonoMs = -1L
    /** Injectables for deterministic tests (TTL/cache, debounce, cooldown). */
    internal var nowMs: () -> Long = { Platform.nowMs() }
    internal var monoMs: () -> Long = { Platform.monoMs() }
    /** Called once (10 s debounce) when an authorized call gets HTTP 401. */
    @Volatile var onUnauthorized: (() -> Unit)? = null
    private val _premiumState = MutableStateFlow<Boolean?>(null)
    val premiumState: StateFlow<Boolean?> = _premiumState.asStateFlow()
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
        val sid = map["__Secure-3PAPISID"] ?: map["SAPISID"] ?: map["__Secure-1PAPISID"]
        val newSignedIn = sid != null
        val prevSignedIn = platformLocked(sessionLock) {
            val previous = _signedIn.value
            cookie = if (sid != null) trimmed else null
            sapisid = sid
            // Every call, including a true -> true replacement, starts a new session generation.
            sessionGeneration += 1
            _signedIn.value = newSignedIn
            _premiumState.value = null
            previous
        }
        platformLocked(healthLock) {
            clientFails.clear()
            clientDemotedUntil.clear()
        }
        clearStreamCache()
        platformLocked(unauthorizedLock) {
            lastUnauthorizedMonoMs = -1L
        }
        if (prevSignedIn != newSignedIn) {
            visitorData = null
            prefs?.put(KEY_VISITOR, null)
            prefs?.put(KEY_VISITOR_TS, null)
        }
    }

    /** One consistent snapshot of the session credentials taken before issuing HTTP. */
    private fun sessionSnapshot(): SessionSnapshot = platformLocked(sessionLock) {
        SessionSnapshot(sessionGeneration, cookie, sapisid, _signedIn.value)
    }

    private fun isSessionGenerationCurrent(generation: Long): Boolean = platformLocked(sessionLock) {
        sessionGeneration == generation && _signedIn.value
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
     * Independent Premium probe: resolves a probe track and checks for 256 kbps / high-bitrate Opus (`774` / `141`).
     * Ordinary stream resolutions only ever raise [premiumState] to `true`, never drop it back to `false`.
     */
    open suspend fun probePremium(probeVideoId: String = "rrTMQweIUzs"): Boolean {
        val snapshot = sessionSnapshot()
        if (!snapshot.signedIn || jsSolver == null) return false
        val premium = try {
            val info = stream(probeVideoId, Quality.HIGH, AudioTier.HIGH)
            isPremiumItag(info.itag)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        if (!isSessionGenerationCurrent(snapshot.generation)) return false
        if (premium) {
            publishPremium(premium = true, generation = snapshot.generation, probe = true)
            return isSessionGenerationCurrent(snapshot.generation)
        }
        publishPremium(premium = false, generation = snapshot.generation, probe = true)
        return false
    }

    // A getter: the language can change while the app runs (Settings → Язык / Language).
    private val hl get() = Platform.language().let { if (it in SUPPORTED_HL) it else "en" }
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
    suspend fun home(personalized: Boolean, filter: HomeFilter? = null): HomeFeed = withContext(Dispatchers.Default) {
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

    suspend fun trackMedia(videoId: String): TrackMedia = withContext(Dispatchers.Default) {
        val response = remix("next") {
            put("videoId", videoId)
            put("isAudioOnly", true)
            put("enablePersistentPlaylistPanel", true)
            put("tunerSettingValue", "AUTOMIX_SETTING_NORMAL")
        }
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

    suspend fun findTrackArtist(name: String): String? = withContext(Dispatchers.Default) {
        val response = remix("search", query = name, params = PARAMS_ARTISTS)
        return@withContext parseTiles(response).firstOrNull {
            it.kind == Tile.Kind.ARTIST && it.title.equals(name, ignoreCase = true)
        }?.id
    }

    suspend fun trackArtist(artistId: String): TrackArtist = withContext(Dispatchers.Default) {
        val response = remix("browse") { put("browseId", artistId) }
        parseArtist(response, artistId)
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

    private fun clearStreamCache() {
        // All cache/in-flight critical sections are non-suspending; clearing under the synchronous lock is
        // deterministic and generation-scoped keys still protect any owner that was already resolving.
        platformLocked(streamCacheLock) {
            streamCacheEpoch += 1
            streamCache.clear()
            inflightStreams.clear()
        }
    }

    private fun validCachedLocked(key: StreamCacheKey, now: Long): StreamInfo? {
        val epoch = streamCacheEpoch
        val it = streamCache.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.value.epoch != epoch || now >= entry.value.expiresAtMs) it.remove()
        }
        val hit = streamCache.remove(key) ?: return null
        if (hit.epoch != epoch || now >= hit.expiresAtMs) return null
        streamCache[key] = hit // most recently used goes to the tail
        return hit.info
    }

    private fun putCachedLocked(key: StreamCacheKey, info: StreamInfo, now: Long, signedIn: Boolean) {
        val ttl = if (signedIn && key.tier == AudioTier.HIGH && !isPremiumItag(info.itag)) {
            SIGNED_IN_FALLBACK_TTL_MS
        } else {
            STREAM_CACHE_TTL_MS
        }
        val expiresAtMs = minOf(now + ttl, info.expiresAtMs - CACHE_EXPIRY_MARGIN_MS)
        streamCache.remove(key)
        if (expiresAtMs <= now) return
        streamCache[key] = CachedStream(info, expiresAtMs, streamCacheEpoch)
        while (streamCache.size > STREAM_CACHE_MAX) {
            val oldest = streamCache.entries.iterator().next()
            streamCache.remove(oldest.key)
        }
    }

    /**
     * Resolves Opus in tier order. [skip] excludes URLs the CDN already refused for this track.
     * Concurrent identical callers share one in-flight request; successful results are LRU-cached for 20 min
     * (30 s for a signed-in HIGH fallback that is not Premium 774/141, so Premium can be retried promptly).
     */
    suspend fun stream(
        videoId: String,
        quality: Quality,
        tier: AudioTier,
        skip: Set<String> = emptySet(),
        sameFileAs: StreamInfo? = null,
    ): StreamInfo {
        val cacheable = skip.isEmpty() && sameFileAs == null
        if (!cacheable) return resolveStream(videoId, quality, tier, skip, sameFileAs, sessionSnapshot())
        var attempts = 0
        while (true) {
            val session = sessionSnapshot()
            val key = StreamCacheKey(videoId, quality, tier, session.generation)
            var cached: StreamInfo? = null
            var waitFor: CompletableDeferred<StreamInfo>? = null
            var created: CompletableDeferred<StreamInfo>? = null
            var startEpoch = -1L
            platformLocked(streamCacheLock) {
                val epochNow = streamCacheEpoch
                val hit = validCachedLocked(key, nowMs())
                if (hit != null) {
                    cached = hit
                } else {
                    val existing = inflightStreams[key]
                    if (existing != null) {
                        waitFor = existing
                    } else {
                        val fresh = CompletableDeferred<StreamInfo>()
                        inflightStreams[key] = fresh
                        created = fresh
                        waitFor = fresh
                        startEpoch = epochNow
                    }
                }
            }
            cached?.let { return it }
            val deferred = waitFor ?: error("stream cache state lost")
            if (created == null) {
                try {
                    return deferred.await()
                } catch (e: CancellationException) {
                    // Own cancellation propagates immediately and never starts a retry.
                    if (!currentCoroutineContext().isActive) throw e
                    // The owner was cancelled (for example a hover warm-up). An active foreground caller re-checks
                    // the live session and retries once with the current generation key.
                    attempts += 1
                    if (attempts > 1) throw e
                    continue
                }
            }
            val owner = created ?: error("stream owner lost")
            return try {
                val info = resolveStream(videoId, quality, tier, skip, sameFileAs, session)
                withContext(NonCancellable) {
                    platformLocked(streamCacheLock) {
                        // Never cache a result resolved with a session that was replaced while it was in flight.
                        if (startEpoch == streamCacheEpoch) putCachedLocked(key, info, nowMs(), session.signedIn)
                        if (inflightStreams[key] === owner) inflightStreams.remove(key)
                    }
                    owner.complete(info)
                }
                info
            } catch (t: Throwable) {
                withContext(NonCancellable) {
                    platformLocked(streamCacheLock) {
                        if (inflightStreams[key] === owner) inflightStreams.remove(key)
                    }
                    // Waiters that are still active retry with the current key; cancelled waiters just stop.
                    owner.completeExceptionally(t)
                }
                throw t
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
        session: SessionSnapshot,
    ): StreamInfo = withContext(Dispatchers.Default) {
        var last: Exception? = null
        var fallback: StreamInfo? = null
        val order = if (quality == Quality.LOW && sameFileAs == null) ECONOMY_ITAGS else tier.itags
        val auth = when {
            !session.signedIn -> "no_session"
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
        for (client in allClients) {
            if (client.name in skip) {
                playbackEvent("${client.name}: skipped (previous_url_refused)")
                continue
            }
            if (!tryAll && client.name in unhealthy) {
                playbackEvent("${client.name}: skipped (cooldown)")
                continue
            }
            val usesAuth = client in authenticated
            try {
                val visitor = if (usesAuth) null else ensureVisitor()
                val s = player(client, videoId, visitor, order, sameFileAs, session)
                recordClientOk(client.name)
                playbackEvent("${client.name}: ready itag=${s.itag}")
                if (sameFileAs != null || s.itag == order.first()) return@withContext s
                val previous = fallback
                if (previous == null || order.indexOf(s.itag) < order.indexOf(previous.itag)) fallback = s
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                playbackFailure(client.name, e)
                if (e is InnerTubeException && e.loginRequired) return@withContext fallback ?: throw e
                // A track-specific playability refusal (geo/age/unplayable) says nothing about the client;
                // transport and empty-format failures demote it on the third consecutive failure.
                if (sameFileAs == null && countsForHealth(e)) recordClientFail(client.name)
                last = e
                xlog("yt: ${client.name} failed (${e.message})")
            }
        }
        return@withContext fallback?.also { playbackEvent("selected fallback itag=${it.itag}") }
            ?: throw last ?: InnerTubeException("no playable stream", unplayable = true)
    }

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

    private fun recordClientOk(name: String) = platformLocked(healthLock) {
        clientFails.remove(name)
        clientDemotedUntil.remove(name)
    }

    private fun recordClientFail(name: String) = platformLocked(healthLock) {
        pruneHealthLocked()
        val n = (clientFails[name] ?: 0) + 1
        clientFails[name] = n
        if (n >= DEMOTE_THRESHOLD) {
            clientDemotedUntil[name] = monoMs() + DEMOTE_COOLDOWN_MS
            xlog("yt: client $name demoted for 30 min after $n failures")
        }
    }

    private suspend fun getPlayerBundle(ua: String): PlayerBundle {
        val cached = playerBundle
        if (cached != null && Platform.monoMs() - cached.fetchedMonoMs < PLAYER_TTL_MS) {
            return cached
        }
        return playerMutex.withLock {
            val cur = playerBundle
            if (cur != null && Platform.monoMs() - cur.fetchedMonoMs < PLAYER_TTL_MS) {
                return@withLock cur
            }
            val iframeResp = http.get("https://www.youtube.com/iframe_api") {
                header("User-Agent", ua)
            }
            if (!iframeResp.status.isSuccess()) {
                throw InnerTubeException("iframe_api HTTP ${iframeResp.status.value}")
            }
            val pid = PLAYER_ID_RE.find(iframeResp.bodyAsText())?.groupValues?.getOrNull(1)
                ?: throw InnerTubeException("player id missing in iframe_api")
            var playerUrl = ""
            var code: String? = null
            var lastErr: Throwable? = null
            for (variant in PLAYER_VARIANTS) {
                val u = "https://www.youtube.com/s/player/$pid/$variant"
                try {
                    val jsResp = http.get(u) { header("User-Agent", ua) }
                    if (!jsResp.status.isSuccess()) error("HTTP ${jsResp.status.value}")
                    playerUrl = u
                    code = jsResp.bodyAsText()
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    lastErr = t
                }
            }
            val jsCode = code ?: throw InnerTubeException("player JS fetch failed: ${lastErr?.message}")
            val sts = STS_RE.find(jsCode)?.groupValues?.getOrNull(1).orEmpty()
            PlayerBundle(Platform.monoMs(), playerUrl, jsCode, sts).also { playerBundle = it }
        }
    }

    private suspend fun playerResponse(
        c: PlayerClient,
        videoId: String,
        visitor: String?,
        session: SessionSnapshot,
    ): Pair<JsonElement, PlayerBundle?> {
        val ck = if (c.supportsCookies) session.cookie else null
        val sid = if (c.supportsCookies) session.sapisid else null
        val useAuth = ck != null && sid != null
        val origin = "https://${c.host}"
        val bundle = if (c.requiresJs) getPlayerBundle(c.userAgent) else null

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
        val resp = http.post("$origin/youtubei/v1/player?prettyPrint=false") {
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
        if (!resp.status.isSuccess()) throw InnerTubeException("${c.name}: HTTP ${resp.status.value}")
        val r = json.parseToJsonElement(resp.bodyAsText())
        val status = r["playabilityStatus"]["status"].str
        if (status != "OK" && status != "CONTENT_CHECK_REQUIRED") {
            val reason = r["playabilityStatus"]["reason"].str ?: ""
            throw InnerTubeException("${c.name}: $status $reason".trim(), unplayable = true, playabilityStatus = status)
        }
        return r to bundle
    }

    private suspend fun player(
        c: PlayerClient,
        videoId: String,
        visitor: String?,
        order: List<Int>,
        sameFileAs: StreamInfo?,
        session: SessionSnapshot,
    ): StreamInfo {
        val (r, bundle) = playerResponse(c, videoId, visitor, session)
        val sd = r["streamingData"]
        val formats = sd["adaptiveFormats"].list
        val opus = formats.filter {
            it["mimeType"].str?.startsWith("audio/webm") == true &&
                (it["url"].str != null || it["signatureCipher"].str != null || it["cipher"].str != null)
        }
        val best = if (sameFileAs == null) {
            order.firstNotNullOfOrNull { itag -> opus.firstOrNull { it["itag"].long?.toInt() == itag } }
        } else {
            opus.firstOrNull {
                it["itag"].long?.toInt() == sameFileAs.itag &&
                    it["contentLength"].long == sameFileAs.contentLength &&
                    (it["indexRange"]["end"].long?.plus(1) ?: 0L) == sameFileAs.indexEnd
            }
        } ?: throw InnerTubeException("${c.name}: no matching Opus format", unplayable = true)

        val resolvedUrl = resolveFormatUrl(c.name, best, bundle)
        if (!isTrustedStreamUrl(resolvedUrl)) {
            throw InnerTubeException("${c.name}: untrusted stream host")
        }
        val now = nowMs()
        val expires = sd["expiresInSeconds"].long ?: 21600
        val info = StreamInfo(
            videoId = videoId,
            itag = best["itag"].long!!.toInt(),
            url = resolvedUrl,
            contentLength = best["contentLength"].long ?: throw InnerTubeException("${c.name}: no contentLength"),
            kbps = (((best["averageBitrate"].long ?: best["bitrate"].long ?: 0) + 500) / 1000).toInt(),
            durationMs = best["approxDurationMs"].long ?: ((r["videoDetails"]["lengthSeconds"].long ?: 0) * 1000),
            indexEnd = best["indexRange"]["end"].long?.plus(1) ?: 0,
            client = c.name,
            userAgent = c.userAgent,
            availableAtMs = now + adWaitMs(r),
            expiresAtMs = now + expires * 1000,
            loudnessDb = (best["loudnessDb"] as? JsonPrimitive)?.content?.toDoubleOrNull(),
        )
        if (isPremiumItag(info.itag)) {
            publishPremium(premium = true, generation = session.generation, probe = false)
        }
        return info
    }

    private suspend fun resolveFormatUrl(clientName: String, format: JsonElement, bundle: PlayerBundle?): String {
        val rawUrl = format["url"].str
        var baseUrl: String
        var sp = "signature"
        var sigParam: String? = null
        if (rawUrl != null) {
            baseUrl = rawUrl
        } else {
            val cipher = format["signatureCipher"].str ?: format["cipher"].str
                ?: throw InnerTubeException("$clientName: missing stream URL", unplayable = true)
            val parsed = parseCipherParams(cipher)
            baseUrl = parsed["url"] ?: throw InnerTubeException("$clientName: missing cipher url", unplayable = true)
            sp = parsed["sp"]?.ifBlank { null } ?: "signature"
            sigParam = parsed["s"]?.ifBlank { null }
        }

        val nParam = queryParam(baseUrl, "n")
        if (sigParam == null && nParam == null) return baseUrl
        val solver = jsSolver ?: return baseUrl
        val pb = bundle ?: throw InnerTubeException("$clientName: challenge present without player bundle")

        val (nMap, sigMap) = solver.solve(
            playerKey = pb.playerUrl,
            getPlayerJs = { pb.code },
            nChallenges = listOfNotNull(nParam),
            sigChallenges = listOfNotNull(sigParam),
        )
        val updates = LinkedHashMap<String, String>()
        if (sigParam != null) {
            val solved = sigMap[sigParam] ?: throw InnerTubeException("$clientName: sig solve failed")
            updates[sp] = solved
        }
        if (nParam != null) {
            nMap[nParam]?.let { updates["n"] = it }
        }
        return if (updates.isEmpty()) baseUrl else replaceQueryParams(baseUrl, updates)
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

    private suspend fun ensureVisitor(): String? {
        val cur = visitorData
        val ts = prefs?.get(KEY_VISITOR_TS)?.toLongOrNull() ?: 0L
        if (cur != null && (ts <= 0L || Platform.nowMs() - ts <= VISITOR_TTL_MS)) {
            if (ts <= 0L) prefs?.put(KEY_VISITOR_TS, Platform.nowMs().toString())
            return cur
        }
        visitorMutex.withLock {
            val now = Platform.nowMs()
            val storedTs = prefs?.get(KEY_VISITOR_TS)?.toLongOrNull() ?: 0L
            if (visitorData != null && storedTs > 0L && now - storedTs > VISITOR_TTL_MS) {
                visitorData = null
                prefs?.put(KEY_VISITOR, null)
                prefs?.put(KEY_VISITOR_TS, null)
            }
            if (visitorData == null) runCatching { remix("music/get_search_suggestions") { put("input", "a") } }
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
        fill: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ): JsonElement {
        val snapshot = session ?: sessionSnapshot()
        val body = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", if (mobileLyrics) "ANDROID_MUSIC" else "WEB_REMIX")
                    put("clientVersion", if (mobileLyrics) "7.21.50" else REMIX_VERSION)
                    put("hl", hl)
                    put("gl", gl)
                    requestVisitor?.let { put("visitorData", it) }
                }
            }
            fill()
        }
        val ck = snapshot.cookie
        val sid = snapshot.sapisid
        val authorizedCall = authenticated && ck != null && sid != null
        val resp = http.post("https://music.youtube.com/youtubei/v1/$endpoint?prettyPrint=false") {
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
        if (invoke && isSessionGenerationCurrent(generation)) onUnauthorized?.invoke()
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
            if (artists.isEmpty()) it["shortBylineText"].text()?.let { a -> artists += a }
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

        fun queryParam(url: String, key: String): String? {
            val qIdx = url.indexOf('?')
            if (qIdx < 0) return null
            val endIdx = url.indexOf('#', qIdx + 1).let { if (it < 0) url.length else it }
            val query = url.substring(qIdx + 1, endIdx)
            for (part in query.split('&')) {
                val eq = part.indexOf('=')
                val k = if (eq < 0) urlDecode(part) else urlDecode(part.substring(0, eq))
                if (k == key) return if (eq < 0) "" else urlDecode(part.substring(eq + 1))
            }
            return null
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
