package win.milmanart.xmusic.innertube

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import win.milmanart.xmusic.Platform

/**
 * YouTube Music InnerTube without sign-in.
 * - Catalog (search, playlists, radio): WEB_REMIX on music.youtube.com.
 * - Streams: a player client whose Opus URLs need no signature cipher and no PO token (measured 30.11.2026:
 *   VISIONOS works for every track, ANDROID_VR as a fallback; IOS/ANDROID return signatureCipher).
 */
class InnerTube(private val http: HttpClient, private val prefs: Prefs? = null) {
    private val json = Json { ignoreUnknownKeys = true }
    private val visitorMutex = Mutex()
    // visitorData is what makes VISIONOS pass the "not a bot" check; it is reused across sessions (service data only).
    private var visitorData: String? = prefs?.get(KEY_VISITOR)

    private val hl = Platform.language().let { if (it in SUPPORTED_HL) it else "en" }
    private val gl = Platform.region().ifBlank { "US" }

    // ---- catalog ----

    suspend fun search(query: String): SearchResults = coroutineScope {
        val songs = async { parseSongs(remix("search", query = query, params = PARAMS_SONGS)) }
        val albums = async { runCatching { parseTiles(remix("search", query = query, params = PARAMS_ALBUMS)) }.getOrDefault(emptyList()) }
        val playlists = async { runCatching { parseTiles(remix("search", query = query, params = PARAMS_PLAYLISTS)) }.getOrDefault(emptyList()) }
        SearchResults(query, songs.await(), albums.await().filter { it.kind == Tile.Kind.ALBUM },
            playlists.await().filter { it.kind == Tile.Kind.PLAYLIST })
    }

    /** YouTube Music's home shelves (signed out: the general ones). */
    suspend fun home(): List<Shelf> {
        val r = remix("browse") { put("browseId", "FEmusic_home") }
        return r.findAll("musicCarouselShelfRenderer").mapNotNull { shelf ->
            val title = shelf["header"].findFirst("title").text() ?: return@mapNotNull null
            val tiles = shelf["contents"].list.mapNotNull { item ->
                item["musicTwoRowItemRenderer"]?.let { parseTwoRow(it) }
                    ?: item["musicResponsiveListItemRenderer"]?.let { li ->
                        parseListItem(li)?.let { s -> Tile(Tile.Kind.SONG, s.videoId, s.title, s.artistLine, s.thumb, s) }
                    }
            }
            if (tiles.isEmpty()) null else Shelf(title, tiles)
        }
    }

    suspend fun collection(browseId: String): Collection {
        val id = if (browseId.startsWith("VL") || browseId.startsWith("MPRE") || browseId.startsWith("FE")) browseId else "VL$browseId"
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
            if (isAlbum) s.copy(thumb = s.thumb ?: thumb, album = s.album ?: title) else s
        }
        return Collection(id, isAlbum, title, subtitle, thumb, songs, continuationOf(shelf ?: r))
    }

    suspend fun collectionMore(token: String): Pair<List<Song>, String?> {
        val r = remix("browse") { put("continuation", token) }
        val items = r.findFirst("continuationItems") ?: r.findFirst("musicPlaylistShelfContinuation") ?: r
        return parseSongs(items) to continuationOf(items)
    }

    /** Radio / "up next" for a song (what YouTube Music plays after it). */
    suspend fun radio(videoId: String): List<Song> {
        val r = remix("next") {
            put("videoId", videoId)
            put("playlistId", "RDAMVM$videoId")
            put("isAudioOnly", true)
            put("tunerSettingValue", "AUTOMIX_SETTING_NORMAL")
        }
        return r.findAll("playlistPanelVideoRenderer").mapNotNull { parsePanelItem(it) }
    }

    // ---- streams ----

    /** Resolves the best Opus stream; [skip] = clients whose URLs googlevideo already refused for this track. */
    suspend fun stream(videoId: String, skip: Set<String> = emptySet(), quality: Quality = Quality.AUTO): StreamInfo {
        val visitor = ensureVisitor()
        var last: InnerTubeException? = null
        for (client in PlayerClient.ALL) {
            if (client.name in skip) continue
            try {
                return player(client, videoId, visitor, quality)
            } catch (e: InnerTubeException) {
                last = e
            }
        }
        throw last ?: InnerTubeException("no playable stream", unplayable = true)
    }

    private suspend fun player(c: PlayerClient, videoId: String, visitor: String?, quality: Quality): StreamInfo {
        val body = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    for ((k, v) in c.fields) put(k, v.toLongOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(v))
                    put("hl", hl)
                    put("gl", gl)
                    if (visitor != null) put("visitorData", visitor)
                }
            }
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            putJsonObject("playbackContext") {
                putJsonObject("contentPlaybackContext") { put("html5Preference", "HTML5_PREF_WANTS") }
            }
        }
        val resp = http.post("https://www.youtube.com/youtubei/v1/player?prettyPrint=false") {
            contentType(ContentType.Application.Json)
            header("User-Agent", c.userAgent)
            header("X-YouTube-Client-Name", c.id.toString())
            header("X-YouTube-Client-Version", c.version)
            header("Origin", "https://www.youtube.com")
            if (visitor != null) header("X-Goog-Visitor-Id", visitor)
            setBody(body.toString())
        }
        if (!resp.status.isSuccess()) throw InnerTubeException("${c.name}: HTTP ${resp.status.value}")
        val r = json.parseToJsonElement(resp.bodyAsText())
        val status = r["playabilityStatus"]["status"].str
        if (status != "OK") {
            val reason = r["playabilityStatus"]["reason"].str ?: ""
            throw InnerTubeException("${c.name}: $status $reason".trim(), unplayable = true)
        }
        val sd = r["streamingData"]
        val formats = sd["adaptiveFormats"].list
        val opus = formats.filter { it["mimeType"].str?.startsWith("audio/webm") == true && it["url"].str != null }
        val order = if (quality == Quality.LOW) LOW_ITAGS else OPUS_ITAGS
        val best = order.firstNotNullOfOrNull { itag -> opus.firstOrNull { it["itag"].long?.toInt() == itag } }
            ?: throw InnerTubeException("${c.name}: no cipher-free Opus format", unplayable = true)
        val now = Platform.nowMs()
        val expires = sd["expiresInSeconds"].long ?: 21600
        return StreamInfo(
            videoId = videoId,
            itag = best["itag"].long!!.toInt(),
            url = best["url"].str!!,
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
    }

    /**
     * YouTube's server-side ad slot before the content (same rule as yt-dlp's _get_available_at_timestamp):
     * the stream is only served after it. xMusic waits it out instead of cutting it.
     */
    private fun adWaitMs(r: JsonElement): Long {
        var seconds = 0.0
        val renderers = mutableListOf<JsonElement>()
        for (p in r["adPlacements"].list) {
            if (p["adPlacementRenderer"]["config"]["adPlacementConfig"]["kind"].str == "AD_PLACEMENT_KIND_START")
                renderers += p["adPlacementRenderer"]["renderer"].findAll("instreamVideoAdRenderer")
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
        return (seconds * 1000).toLong()
    }

    // ---- transport ----

    private suspend fun ensureVisitor(): String? {
        visitorData?.let { return it }
        visitorMutex.withLock {
            if (visitorData == null) runCatching { remix("music/get_search_suggestions") { put("input", "a") } }
        }
        return visitorData
    }

    private suspend fun remix(endpoint: String, query: String? = null, params: String? = null): JsonElement =
        remix(endpoint) {
            if (query != null) put("query", query)
            if (params != null) put("params", params)
        }

    private suspend fun remix(endpoint: String, fill: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonElement {
        val body = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "WEB_REMIX")
                    put("clientVersion", REMIX_VERSION)
                    put("hl", hl)
                    put("gl", gl)
                    visitorData?.let { put("visitorData", it) }
                }
            }
            fill()
        }
        val resp = http.post("https://music.youtube.com/youtubei/v1/$endpoint?prettyPrint=false") {
            contentType(ContentType.Application.Json)
            header("User-Agent", DESKTOP_UA)
            header("Origin", "https://music.youtube.com")
            header("Referer", "https://music.youtube.com/")
            header("X-YouTube-Client-Name", "67")
            header("X-YouTube-Client-Version", REMIX_VERSION)
            visitorData?.let { header("X-Goog-Visitor-Id", it) }
            setBody(body.toString())
        }
        if (!resp.status.isSuccess()) throw InnerTubeException("$endpoint: HTTP ${resp.status.value}")
        val r = json.parseToJsonElement(resp.bodyAsText())
        if (visitorData == null) r["responseContext"]["visitorData"].str?.let {
            visitorData = it
            prefs?.put(KEY_VISITOR, it)
        }
        return r
    }

    // ---- parsing ----

    private fun parseSongs(root: JsonElement?): List<Song> =
        root.findAll("musicResponsiveListItemRenderer").mapNotNull { parseListItem(it) }.distinctBy { it.videoId }

    private fun parseListItem(it: JsonElement): Song? {
        val videoId = it["playlistItemData"]["videoId"].str
            ?: it["overlay"].findFirst("watchEndpoint")?.get("videoId").str
            ?: return null
        val cols = it["flexColumns"].list.map { c -> c["musicResponsiveListItemFlexColumnRenderer"]["text"] }
        val title = cols.getOrNull(0).text() ?: return null
        val artists = mutableListOf<String>()
        val artistIds = mutableListOf<String>()
        var album: String? = null
        var durationMs = 0L
        for (col in cols.drop(1)) {
            for (run in col["runs"].list) {
                val t = run["text"].str ?: continue
                val be = run["navigationEndpoint"]["browseEndpoint"]
                val id = be["browseId"].str
                val page = be.findFirst("pageType").str
                when {
                    page == "MUSIC_PAGE_TYPE_ALBUM" || id?.startsWith("MPRE") == true -> album = album ?: t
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
        return Song(videoId, title, artists, artistIds, durationMs, bestThumb(it["thumbnail"].findFirst("thumbnails")), album)
    }

    private fun parsePanelItem(it: JsonElement): Song? {
        val videoId = it["videoId"].str ?: return null
        val title = it["title"].text() ?: return null
        val artists = mutableListOf<String>()
        val artistIds = mutableListOf<String>()
        var album: String? = null
        for (run in it["longBylineText"]["runs"].list) {
            val t = run["text"].str ?: continue
            val be = run["navigationEndpoint"]["browseEndpoint"]
            when (be.findFirst("pageType").str) {
                "MUSIC_PAGE_TYPE_ARTIST", "MUSIC_PAGE_TYPE_USER_CHANNEL" -> {
                    artists += t
                    artistIds += be["browseId"].str ?: ""
                }
                "MUSIC_PAGE_TYPE_ALBUM" -> album = t
            }
        }
        if (artists.isEmpty()) it["shortBylineText"].text()?.let { a -> artists += a }
        val dur = it["lengthText"].text()?.trim()?.takeIf { d -> DURATION.matches(d) }?.let { d -> parseDuration(d) } ?: 0
        return Song(videoId, title, artists, artistIds, dur, bestThumb(it["thumbnail"].findFirst("thumbnails")), album)
    }

    private fun kindOf(browseId: String?, pageType: String?): Tile.Kind? = when {
        pageType == "MUSIC_PAGE_TYPE_ALBUM" || browseId?.startsWith("MPRE") == true -> Tile.Kind.ALBUM
        pageType == "MUSIC_PAGE_TYPE_PLAYLIST" || browseId?.startsWith("VL") == true -> Tile.Kind.PLAYLIST
        pageType == "MUSIC_PAGE_TYPE_ARTIST" || browseId?.startsWith("UC") == true -> Tile.Kind.ARTIST
        else -> null
    }

    /** Album / playlist / artist rows of a search result. */
    private fun parseTiles(root: JsonElement): List<Tile> =
        root.findAll("musicResponsiveListItemRenderer").mapNotNull { it ->
            val be = it["navigationEndpoint"]["browseEndpoint"]
            val id = be["browseId"].str ?: return@mapNotNull null
            val kind = kindOf(id, be.findFirst("pageType").str) ?: return@mapNotNull null
            val cols = it["flexColumns"].list.map { c -> c["musicResponsiveListItemFlexColumnRenderer"]["text"] }
            Tile(kind, id, cols.getOrNull(0).text() ?: return@mapNotNull null, cols.getOrNull(1).text() ?: "",
                bestThumb(it["thumbnail"].findFirst("thumbnails")))
        }.distinctBy { it.id }

    /** A home-shelf card. */
    private fun parseTwoRow(it: JsonElement): Tile? {
        val title = it["title"].text() ?: return null
        val subtitle = it["subtitle"].text() ?: ""
        val thumb = bestThumb(it["thumbnailRenderer"].findFirst("thumbnails"))
        val nav = it["navigationEndpoint"]
        nav["watchEndpoint"]["videoId"].str?.let { vid ->
            val parts = subtitle.split(" • ")
            val artist = if (parts.size > 1) parts[1] else parts[0]
            return Tile(Tile.Kind.SONG, vid, title, subtitle, thumb, Song(vid, title, listOf(artist), thumb = thumb))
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
        private const val PARAMS_PLAYLISTS = "Eg-KAQwIABAAGAAgACgBMABqChAEEAMQCRAFEAo="
        private const val PARAMS_ALBUMS = "EgWKAQIYAWoMEA4QChADEAQQCRAF"
        private const val KEY_VISITOR = "yt.visitorData"
        /** Opus in WebM only (Connect v1): 774 = Premium 256 (never cipher-free signed-out), 251 ~160, 250 ~70, 249 ~50. */
        private val OPUS_ITAGS = listOf(774, 251, 250, 249)
        /** «Экономия» (§3): 250 → 249, then 251 if nothing smaller exists. */
        private val LOW_ITAGS = listOf(250, 249, 251)
        private val SUPPORTED_HL = setOf("ru", "en", "uk", "pl", "de", "fr", "es", "it", "pt", "tr", "ja", "ko", "zh")
        private val DURATION = Regex("""^\d{1,2}(:\d{2}){1,2}$""")

        internal fun parseDuration(s: String): Long =
            s.split(':').fold(0L) { acc, p -> acc * 60 + (p.toLongOrNull() ?: 0) } * 1000

        /** Largest thumbnail, upscaled for googleusercontent URLs (=w60-h60 → =w544-h544). */
        internal fun bestThumb(thumbs: JsonElement?): String? {
            val url = thumbs.list.maxByOrNull { (it["width"].long ?: 0) }?.get("url").str ?: return null
            return url.replace(Regex("""=w\d+-h\d+"""), "=w544-h544")
        }
    }
}

/** Player clients, in order of preference. Kept as data so a broken client can be replaced without code changes. */
data class PlayerClient(val name: String, val id: Int, val version: String, val userAgent: String, val fields: Map<String, String>) {
    companion object {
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
        val ALL = listOf(VISIONOS, ANDROID_VR)
    }
}
