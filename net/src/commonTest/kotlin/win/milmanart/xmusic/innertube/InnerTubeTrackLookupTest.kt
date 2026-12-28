package win.milmanart.xmusic.innertube

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import win.milmanart.xmusic.Lang

class InnerTubeTrackLookupTest {
    private fun jsonHeaders() = headersOf(HttpHeaders.ContentType, "application/json")

    private data class RecordedRequest(val method: String, val path: String, val body: String)

    private fun renderer(
        videoId: String? = "vidLookup01",
        title: String? = "Exact Song",
        artistName: String? = "Artist One",
        artistId: String? = "UCone",
        albumName: String? = "Album One",
        albumId: String? = "MPREone",
        length: String? = "3:45",
        thumb: String? = "https://lh3.googleusercontent.com/art=w60-h60",
        unplayable: Boolean = false,
        playable: Boolean? = null,
        navVideoId: String? = videoId,
    ): String {
        val fields = mutableListOf<String>()
        if (videoId != null) fields += "\"videoId\": \"$videoId\""
        if (title != null) fields += "\"title\": {\"runs\": [{\"text\": \"$title\"}]}"
        val runs = mutableListOf<String>()
        if (artistName != null) {
            val idPart = if (artistId != null) "\"browseId\": \"$artistId\", " else ""
            runs += "{\"text\": \"$artistName\", \"navigationEndpoint\": {\"browseEndpoint\": {${idPart}\"browseEndpointContextSupportedConfigs\": {\"browseEndpointContextMusicConfig\": {\"pageType\": \"MUSIC_PAGE_TYPE_ARTIST\"}}}}}"
        }
        if (albumName != null) {
            val idPart = if (albumId != null) "\"browseId\": \"$albumId\", " else ""
            runs += "{\"text\": \"$albumName\", \"navigationEndpoint\": {\"browseEndpoint\": {${idPart}\"browseEndpointContextSupportedConfigs\": {\"browseEndpointContextMusicConfig\": {\"pageType\": \"MUSIC_PAGE_TYPE_ALBUM\"}}}}}"
        }
        fields += "\"longBylineText\": {\"runs\": [${runs.joinToString(", ")}]}"
        if (length != null) fields += "\"lengthText\": {\"simpleText\": \"$length\"}"
        if (thumb != null) fields += "\"thumbnail\": {\"thumbnails\": [{\"url\": \"$thumb\", \"width\": 60, \"height\": 60}]}"
        if (unplayable) fields += "\"unplayableText\": {\"runs\": [{\"text\": \"Unavailable\"}]}"
        if (playable != null) fields += "\"isPlayable\": $playable"
        if (navVideoId != null) fields += "\"navigationEndpoint\": {\"watchEndpoint\": {\"videoId\": \"$navVideoId\"}}"
        return "{${fields.joinToString(", ")}}"
    }

    private fun wrapped(primary: String, counterpartId: String? = null): String {
        val counterpart = if (counterpartId != null) {
            """, "counterpart": [{"counterpartRenderer": {"playlistPanelVideoRenderer": {"videoId": "$counterpartId", "title": {"runs": [{"text": "Exact Song"}]}, "longBylineText": {"runs": []}}}}]"""
        } else {
            ""
        }
        return """{"playlistPanelVideoWrapperRenderer": {"primaryRenderer": {"playlistPanelVideoRenderer": $primary}$counterpart}}"""
    }

    private fun plain(renderer: String): String = """{"playlistPanelVideoRenderer": $renderer}"""

    private fun panelJson(vararg entries: String): String =
        """{"contents": [${entries.joinToString(", ")}]}"""

    private fun playlistJson(vararg entries: String): String =
        """{"playlistPanelRenderer": {"contents": [${entries.joinToString(", ")}]}}"""

    private fun nextEngine(response: String, requests: MutableList<RecordedRequest>? = null): MockEngine =
        MockEngine { request ->
            val path = request.url.encodedPath
            val body = (request.body as? TextContent)?.text.orEmpty()
            requests?.add(RecordedRequest(request.method.value, path, body))
            if (request.method.value != "POST" || path != "/youtubei/v1/next") {
                throw AssertionError("unexpected request: ${request.method.value} $path")
            }
            respond(response, HttpStatusCode.OK, jsonHeaders())
        }

    private fun catalogEngine(
        responses: Map<String, String>,
        requests: MutableList<RecordedRequest>? = null,
        onRequest: suspend (RecordedRequest) -> Unit = {},
    ): MockEngine = MockEngine { request ->
        val path = request.url.encodedPath
        val body = (request.body as? TextContent)?.text.orEmpty()
        val recorded = RecordedRequest(request.method.value, path, body)
        requests?.add(recorded)
        if (request.method.value != "POST") throw AssertionError("unexpected method: ${request.method.value}")
        onRequest(recorded)
        val content = responses[path] ?: throw AssertionError("unexpected request: ${request.method.value} $path")
        respond(content, HttpStatusCode.OK, jsonHeaders())
    }

    private fun bodyHl(body: String): String? {
        val client = Json.parseToJsonElement(body).jsonObject["context"]?.jsonObject?.get("client")?.jsonObject
        return (client?.get("hl") as? JsonPrimitive)?.content
    }

    private fun artistSearchRow(id: String, name: String): String =
        """{"musicResponsiveListItemRenderer":{"navigationEndpoint":{"browseEndpoint":{"browseId":"$id","browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"MUSIC_PAGE_TYPE_ARTIST"}}}},"flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"$name"}]}}},{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[]}}}]}}"""

    private fun searchResponse(vararg rows: String): String = """{"contents":[${rows.joinToString(",")}]}"""

    private val artistBrowseResponse =
        """{"header":{"musicResponsiveHeaderRenderer":{"title":{"runs":[{"text":"Artist"}]}}},"contents":[]}"""

    private fun bylinePanelJson(
        artists: List<Pair<String, String?>>,
        videoId: String = "vidLookup01",
        title: String = "Exact Song",
    ): String {
        val runs = artists.map { (name, id) ->
            val idPart = if (id != null) "\"browseId\": \"$id\", " else ""
            """{"text": "${name.replace("\\", "\\\\").replace("\"", "\\\"")}", "navigationEndpoint": {"browseEndpoint": {${idPart}"browseEndpointContextSupportedConfigs": {"browseEndpointContextMusicConfig": {"pageType": "MUSIC_PAGE_TYPE_ARTIST"}}}}}"""
        }
        val renderer = """{"videoId": "$videoId", "title": {"runs": [{"text": "$title"}]}, "longBylineText": {"runs": [${runs.joinToString(",")}]}}"""
        return panelJson(plain(renderer))
    }

    private fun assertLookupRequest(request: RecordedRequest, videoId: String) {
        assertEquals("POST", request.method)
        assertEquals("/youtubei/v1/next", request.path)
        val body = Json.parseToJsonElement(request.body).jsonObject
        assertEquals(videoId, (body["videoId"] as? JsonPrimitive)?.content)
        assertEquals(true, (body["isAudioOnly"] as? JsonPrimitive)?.boolean)
        assertEquals(true, (body["enablePersistentPlaylistPanel"] as? JsonPrimitive)?.boolean)
        assertEquals("AUTOMIX_SETTING_NORMAL", (body["tunerSettingValue"] as? JsonPrimitive)?.content)
    }

    @Test
    fun wrappedPrimarySelectionReturnsCounterpartAndAlignedFields() = runBlocking {
        val requests = mutableListOf<RecordedRequest>()
        val response = panelJson(
            wrapped(
                renderer(
                    videoId = "vidLookup01",
                    title = "Exact Song",
                    artistName = "Artist One",
                    artistId = "UCone",
                    albumName = "Album One",
                    albumId = "MPREone",
                    length = "3:45",
                    thumb = "https://lh3.googleusercontent.com/art=w60-h60",
                ),
                counterpartId = "vidCounter1",
            ),
        )
        val http = HttpClient(nextEngine(response, requests))
        try {
            val yt = InnerTube(http)
            val song = yt.lookupTrack("vidLookup01")
            assertNotNull(song)
            assertEquals("vidLookup01", song.videoId)
            assertEquals("Exact Song", song.title)
            assertEquals(listOf("Artist One"), song.artists)
            assertEquals(listOf("UCone"), song.artistIds)
            assertEquals(225_000L, song.durationMs)
            assertEquals("Album One", song.album)
            assertEquals("MPREone", song.albumId)
            assertEquals("vidCounter1", song.counterpartId)
            assertEquals("https://lh3.googleusercontent.com/art=w544-h544", song.thumb)
            assertEquals(1, requests.size)
            assertLookupRequest(requests.single(), "vidLookup01")
        } finally {
            http.close()
        }
    }

    @Test
    fun plainPrimarySelectionWorksUnderPlaylistPanelRenderer() = runBlocking {
        val requests = mutableListOf<RecordedRequest>()
        val response = playlistJson(
            plain(
                renderer(
                    videoId = "vidPlain001",
                    title = "Plain Song",
                    artistName = "Plain Artist",
                    artistId = "UCplain",
                    albumName = null,
                    albumId = null,
                    length = "4:05",
                    thumb = "https://i.ytimg.com/vi/plain/hqdefault.jpg",
                ),
            ),
        )
        val http = HttpClient(nextEngine(response, requests))
        try {
            val yt = InnerTube(http)
            val song = yt.lookupTrack("vidPlain001")
            assertNotNull(song)
            assertEquals("Plain Song", song.title)
            assertEquals(listOf("Plain Artist"), song.artists)
            assertEquals(listOf("UCplain"), song.artistIds)
            assertEquals(245_000L, song.durationMs)
            assertNull(song.album)
            assertNull(song.albumId)
            assertNull(song.counterpartId)
            assertEquals("https://i.ytimg.com/vi/plain/hqdefault.jpg", song.thumb)
            assertEquals(1, requests.size)
            assertLookupRequest(requests.single(), "vidPlain001")
        } finally {
            http.close()
        }
    }

    @Test
    fun duplicateTitleAndArtistPicksExactVideoIdBeforeDedupeAndNoFallbackToAnotherTrack() = runBlocking {
        val requests = mutableListOf<RecordedRequest>()
        val response = panelJson(
            wrapped(
                renderer(
                    videoId = "vidOther001",
                    title = "Exact Song",
                    artistName = "Shared Artist",
                    artistId = "UCwrong",
                    albumName = "Wrong Album",
                    albumId = "MPREwrong",
                ),
            ),
            plain(
                renderer(
                    videoId = "vidLookup01",
                    title = "Exact Song",
                    artistName = "Shared Artist",
                    artistId = "UCtarget",
                    albumName = "Target Album",
                    albumId = "MPREtarget",
                ),
            ),
        )
        val http = HttpClient(nextEngine(response, requests))
        try {
            val yt = InnerTube(http)
            val exact = yt.lookupTrack("vidLookup01")
            assertNotNull(exact)
            assertEquals("vidLookup01", exact.videoId)
            assertEquals("Exact Song", exact.title)
            assertEquals(listOf("Shared Artist"), exact.artists)
            assertEquals(listOf("UCtarget"), exact.artistIds)
            assertEquals("Target Album", exact.album)
            assertEquals("MPREtarget", exact.albumId)
            assertEquals(1, requests.size)
            assertLookupRequest(requests.single(), "vidLookup01")

            assertNull(yt.lookupTrack("vidAbsent01"), "an absent valid 11-character id must never fall back to another track")
            assertEquals(2, requests.size, "the absent id lookup must still issue its own panel request")
            assertLookupRequest(requests[0], "vidLookup01")
            assertLookupRequest(requests[1], "vidAbsent01")
        } finally {
            http.close()
        }
    }

    @Test
    fun counterpartOnlyOrAbsentRendererIdIsNotAcceptedAsPrimary() = runBlocking {
        val counterpartOnly = panelJson(
            wrapped(
                renderer(videoId = "vidOther001", title = "Exact Song"),
                counterpartId = "vidLookup01",
            ),
        )
        val httpCounterpart = HttpClient(nextEngine(counterpartOnly))
        try {
            val song = InnerTube(httpCounterpart).lookupTrack("vidLookup01")
            assertNull(song, "a counterpart renderer is not the primary renderer")
        } finally {
            httpCounterpart.close()
        }

        val absentId = panelJson(plain(renderer(videoId = null, title = "Exact Song")))
        val httpAbsent = HttpClient(nextEngine(absentId))
        try {
            assertNull(InnerTube(httpAbsent).lookupTrack("vidLookup01"))
        } finally {
            httpAbsent.close()
        }
    }

    @Test
    fun sameIdDecoyOutsidePanelAndNestedEntriesAreIgnored() = runBlocking {
        val decoy = plain(
            renderer(
                videoId = "vidLookup01",
                title = "Decoy Song",
                artistName = "Decoy Artist",
                artistId = "UCdecoy",
                albumName = "Decoy Album",
                albumId = "MPREdecoy",
            ),
        )
        val target = plain(
            renderer(
                videoId = "vidLookup01",
                title = "Panel Song",
                artistName = "Panel Artist",
                artistId = "UCpanel",
                albumName = "Panel Album",
                albumId = "MPREpanel",
            ),
        )
        val nestedDecoy = """{"musicResponsiveListItemRenderer": ${plain(
            renderer(
                videoId = "vidLookup01",
                title = "Nested Decoy",
                artistName = "Nested Artist",
                albumName = "Nested Album",
            ),
        )}}"""
        val response = """{"decoy": $decoy, "contents": [$nestedDecoy, $target]}"""
        val http = HttpClient(nextEngine(response))
        try {
            val song = InnerTube(http).lookupTrack("vidLookup01")
            assertNotNull(song)
            assertEquals("Panel Song", song.title)
            assertEquals("Panel Album", song.album)
            assertEquals("MPREpanel", song.albumId)
            assertEquals("UCpanel", song.artistIds.single())
        } finally {
            http.close()
        }

        val playlistResponse = """{"decoy": $decoy, "playlistPanelRenderer": {"contents": [$target]}}"""
        val httpPlaylist = HttpClient(nextEngine(playlistResponse))
        try {
            val song = InnerTube(httpPlaylist).lookupTrack("vidLookup01")
            assertNotNull(song)
            assertEquals("Panel Song", song.title)
        } finally {
            httpPlaylist.close()
        }
    }

    @Test
    fun explicitIsPlayableFalseRefusesRowEvenWithoutUnplayableText() = runBlocking {
        val disabled = plain(
            renderer(
                videoId = "vidLookup01",
                title = "Disabled Song",
                playable = false,
            ),
        )
        val enabled = plain(
            renderer(
                videoId = "vidLookup01",
                title = "Enabled Song",
            ),
        )
        val http = HttpClient(nextEngine(panelJson(disabled, enabled)))
        try {
            assertNull(InnerTube(http).lookupTrack("vidLookup01"), "an explicit isPlayable=false row is refused")
        } finally {
            http.close()
        }

        val disabledWrapped = panelJson(
            wrapped(
                renderer(videoId = "vidLookup01", title = "Disabled Wrapped", playable = false),
            ),
        )
        val httpWrapped = HttpClient(nextEngine(disabledWrapped))
        try {
            assertNull(InnerTube(httpWrapped).lookupTrack("vidLookup01"))
        } finally {
            httpWrapped.close()
        }
    }

    @Test
    fun conflictingOrMalformedNavigationIdIsRejected() = runBlocking {
        val conflicting = panelJson(
            plain(renderer(videoId = "vidLookup01", title = "Exact Song", navVideoId = "vidOther001")),
        )
        val httpConflict = HttpClient(nextEngine(conflicting))
        try {
            assertNull(InnerTube(httpConflict).lookupTrack("vidLookup01"))
        } finally {
            httpConflict.close()
        }

        val numericNav = panelJson(
            plain(
                """{"videoId": "vidLookup01", "title": {"runs": [{"text": "Exact Song"}]}, "longBylineText": {"runs": []}, "navigationEndpoint": {"watchEndpoint": {"videoId": 12345}}}""",
            ),
        )
        val httpNumeric = HttpClient(nextEngine(numericNav))
        try {
            assertNull(InnerTube(httpNumeric).lookupTrack("vidLookup01"))
        } finally {
            httpNumeric.close()
        }
    }

    @Test
    fun invalidIdsUnplayableAndUntrustedArtworkAreRejected() = runBlocking {
        val requests = mutableListOf<RecordedRequest>()
        val response = panelJson(plain(renderer(videoId = "vidLookup01", unplayable = true)))
        val http = HttpClient(nextEngine(response, requests))
        try {
            val yt = InnerTube(http)
            assertNull(yt.lookupTrack("bad"), "invalid ids are rejected before any request")
            assertNull(yt.lookupTrack("also-bad"), "invalid ids are rejected before any request")
            assertNull(yt.lookupTrack("vidAbsent011"), "12-character ids are rejected before any request")
            assertTrue(requests.isEmpty(), "invalid lookup ids must not issue HTTP")

            assertNull(yt.lookupTrack("vidLookup01"), "unplayable primary entries are rejected")
            assertEquals(1, requests.size)
            assertLookupRequest(requests.single(), "vidLookup01")
        } finally {
            http.close()
        }

        val untrustedThumb = panelJson(
            plain(renderer(videoId = "vidLookup01", thumb = "https://evil.example/art.jpg")),
        )
        val httpUntrusted = HttpClient(nextEngine(untrustedThumb))
        try {
            val song = InnerTube(httpUntrusted).lookupTrack("vidLookup01")
            assertNotNull(song)
            assertNull(song.thumb, "untrusted artwork hosts are dropped")
            assertEquals("Exact Song", song.title)
            assertEquals("Album One", song.album)
        } finally {
            httpUntrusted.close()
        }

        val insecureThumb = panelJson(
            plain(renderer(videoId = "vidLookup01", thumb = "http://lh3.googleusercontent.com/art.jpg")),
        )
        val httpInsecure = HttpClient(nextEngine(insecureThumb))
        try {
            assertNull(InnerTube(httpInsecure).lookupTrack("vidLookup01")?.thumb)
        } finally {
            httpInsecure.close()
        }
    }

    @Test
    fun shortBylineOnlyGetsAnAlignedEmptyArtistId() = runBlocking {
        val raw = """{"videoId": "vidLookup01", "title": {"runs": [{"text": "Short Song"}]},
            "shortBylineText": {"runs": [{"text": "Short Artist"}]},
            "lengthText": {"simpleText": "3:00"}}"""
        val http = HttpClient(nextEngine(panelJson(plain(raw))))
        try {
            val song = InnerTube(http).lookupTrack("vidLookup01")
            assertNotNull(song)
            assertEquals(listOf("Short Artist"), song.artists)
            assertEquals(listOf(""), song.artistIds)
            assertEquals(song.artists.size, song.artistIds.size)
            assertEquals(180_000L, song.durationMs)
        } finally {
            http.close()
        }
    }

    @Test
    fun artistNameAndIdPositionsStayAlignedAndOverlongIdsBecomeEmptyPlaceholders() = runBlocking {
        val longTitle = "x".repeat(700)
        val longId = "UC" + "x".repeat(130)
        val aligned = """{"videoId": "vidLookup01", "title": {"runs": [{"text": "$longTitle"}]}, "longBylineText": {"runs": [
            {"text": "Artist One", "navigationEndpoint": {"browseEndpoint": {"browseId": "UCone", "browseEndpointContextSupportedConfigs": {"browseEndpointContextMusicConfig": {"pageType": "MUSIC_PAGE_TYPE_ARTIST"}}}}},
            {"text": "Artist Two", "navigationEndpoint": {"browseEndpoint": {"browseId": "$longId", "browseEndpointContextSupportedConfigs": {"browseEndpointContextMusicConfig": {"pageType": "MUSIC_PAGE_TYPE_ARTIST"}}}}},
            {"text": "Artist Three", "navigationEndpoint": {"browseEndpoint": {"browseEndpointContextSupportedConfigs": {"browseEndpointContextMusicConfig": {"pageType": "MUSIC_PAGE_TYPE_ARTIST"}}}}}
        ]}, "lengthText": {"simpleText": "4:05"}, "thumbnail": {"thumbnails": [{"url": "https://i.ytimg.com/vi/x/hqdefault=w60-h60.jpg", "width": 60, "height": 60}]}}"""
        val http = HttpClient(nextEngine(panelJson(plain(aligned))))
        try {
            val song = InnerTube(http).lookupTrack("vidLookup01")
            assertNotNull(song)
            assertEquals(listOf("Artist One", "Artist Two", "Artist Three"), song.artists)
            assertEquals(listOf("UCone", "", ""), song.artistIds)
            assertEquals(song.artists.size, song.artistIds.size)
            assertFalse(song.artistIds.any { it.length > 128 }, "overlong ids must not be truncated into another identifier")
            assertEquals(245_000L, song.durationMs)
            assertTrue(song.title.length <= 512, "returned title must be bounded")
            assertEquals("https://i.ytimg.com/vi/x/hqdefault=w544-h544.jpg", song.thumb)
        } finally {
            http.close()
        }
    }

    @Test
    fun findTrackArtistReturnsNullForMultipleDistinctExactNormalizedIds() = runBlocking {
        suspend fun runSearch(vararg rows: String): String? {
            val requests = mutableListOf<RecordedRequest>()
            val http = HttpClient(
                catalogEngine(mapOf("/youtubei/v1/search" to searchResponse(*rows)), requests),
            )
            try {
                val result = InnerTube(http).findTrackArtist("Alex")
                assertEquals(1, requests.size)
                assertEquals("/youtubei/v1/search", requests.single().path)
                return result
            } finally {
                http.close()
            }
        }

        assertNull(
            runSearch(artistSearchRow("UCone", "Alex"), artistSearchRow("UCtwo", "  alex  ")),
            "multiple distinct exact normalized-name artist ids are ambiguous",
        )
        assertEquals(
            "UCone",
            runSearch(artistSearchRow("UCone", "Alex"), artistSearchRow("UCone", "ALEX")),
            "one distinct id repeated is unambiguous",
        )
        assertEquals(
            "UCtwo",
            runSearch(artistSearchRow("UCother", "Alex Band"), artistSearchRow("UCtwo", "  alex ")),
            "non-exact titles do not participate in ambiguity",
        )
        assertNull(runSearch(artistSearchRow("UCother", "Alex Band")))
        assertNull(runSearch())
        assertNull(
            runSearch(
                artistSearchRow("UC1", "Other"),
                artistSearchRow("UC1", "Alex"),
                artistSearchRow("UC2", "Alex"),
            ),
            "shared row dedupe must not hide UC1's exact row before name filtering",
        )
        assertNull(
            runSearch(
                artistSearchRow("UC2", "Alex"),
                artistSearchRow("UC1", "Alex"),
                artistSearchRow("UC1", "Other"),
            ),
            "ambiguous exact matches must stay null in reverse order too",
        )
    }

    @Test
    fun catalogMetadataBindsExpectedGenerationAndExplicitLanguage() = runBlocking {
        val previousLang = Lang.current
        val requests = mutableListOf<RecordedRequest>()
        val panelResponse = panelJson(
            plain(renderer(videoId = "vidLookup01", title = "Exact Song")),
        )
        val searchBody = searchResponse(artistSearchRow("UCone", "Alex"))
        val engine = catalogEngine(
            mapOf(
                "/youtubei/v1/next" to panelResponse,
                "/youtubei/v1/browse" to artistBrowseResponse,
                "/youtubei/v1/search" to searchBody,
            ),
            requests,
        )
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http)
            Lang.set("en")
            val expected = yt.catalogGeneration
            val song = yt.lookupTrack("vidLookup01", expectedGeneration = expected, language = "ru")
            assertNotNull(song)
            assertEquals("/youtubei/v1/next", requests.last().path)
            assertEquals("ru", bodyHl(requests.last().body), "explicit RU must bind body hl despite live EN")

            Lang.set("ru")
            val artist = yt.trackArtist("UCone", expectedGeneration = expected, language = "en")
            assertEquals("Artist", artist.name)
            assertEquals("/youtubei/v1/browse", requests.last().path)
            assertEquals("en", bodyHl(requests.last().body), "trackArtist must send explicit language")

            assertEquals("UCone", yt.findTrackArtist("Alex", expectedGeneration = expected, language = "ru"))
            assertEquals("/youtubei/v1/search", requests.last().path)
            assertEquals("ru", bodyHl(requests.last().body), "findTrackArtist must send explicit language")

            // Mixed-case padded language and unsupported language normalize consistently.
            assertNotNull(yt.lookupTrack("vidLookup01", expectedGeneration = expected, language = "  RU  "))
            assertEquals("ru", bodyHl(requests.last().body))
            assertNotNull(yt.lookupTrack("vidLookup01", expectedGeneration = expected, language = "  En  "))
            assertEquals("en", bodyHl(requests.last().body))
            assertNotNull(yt.lookupTrack("vidLookup01", expectedGeneration = expected, language = "xx-ZZ"))
            assertEquals("en", bodyHl(requests.last().body), "unsupported explicit language falls back to en")
            assertEquals("UCone", yt.findTrackArtist(" Alex ", expectedGeneration = expected, language = "  rU "))
            assertEquals("ru", bodyHl(requests.last().body))

            // Same-value and absent parameters preserve normal behavior.
            Lang.set("en")
            assertNotNull(yt.lookupTrack("vidLookup01"))
            assertEquals("en", bodyHl(requests.last().body), "absent language uses the live language")
            assertNotNull(yt.lookupTrack("vidLookup01", expectedGeneration = yt.catalogGeneration))
            assertEquals("en", bodyHl(requests.last().body), "absent language with current generation uses live hl")
            val boundArtist = yt.trackArtist("UCone", expectedGeneration = yt.catalogGeneration, language = "en")
            assertEquals("Artist", boundArtist.name)
            assertEquals("en", bodyHl(requests.last().body))

            Lang.set("ru")
            assertNotNull(yt.lookupTrack("vidLookup01"))
            assertEquals("ru", bodyHl(requests.last().body), "absent language tracks the live language change")
            assertNotNull(yt.lookupTrack("vidLookup01", expectedGeneration = yt.catalogGeneration, language = "en"))
            assertEquals("en", bodyHl(requests.last().body), "explicit language stays bound while live language is RU")
        } finally {
            Lang.set(previousLang)
            http.close()
        }
    }

    @Test
    fun catalogMetadataRejectsStaleExpectedGenerationBeforeHttp() = runBlocking {
        val requests = mutableListOf<RecordedRequest>()
        val panelResponse = panelJson(
            plain(renderer(videoId = "vidLookup01", title = "Exact Song")),
        )
        val engine = catalogEngine(
            mapOf(
                "/youtubei/v1/next" to panelResponse,
                "/youtubei/v1/browse" to artistBrowseResponse,
                "/youtubei/v1/search" to searchResponse(artistSearchRow("UCone", "Alex")),
            ),
            requests,
        )
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http)
            val staleGeneration = yt.catalogGeneration
            yt.setCookie(null)
            assertEquals(staleGeneration + 1L, yt.catalogGeneration)

            val lookupError = assertFailsWith<CatalogStaleException> {
                yt.lookupTrack("vidLookup01", expectedGeneration = staleGeneration, language = "en")
            }
            assertEquals(staleGeneration, lookupError.expectedGeneration)
            assertEquals(staleGeneration + 1L, lookupError.actualGeneration)
            assertFailsWith<CatalogStaleException> {
                yt.trackArtist("UCone", expectedGeneration = staleGeneration, language = "en")
            }
            assertFailsWith<CatalogStaleException> {
                yt.findTrackArtist("Alex", expectedGeneration = staleGeneration, language = "en")
            }
            assertTrue(requests.isEmpty(), "stale expected generation must fail before any HTTP")

            // Current generation and absent expectedGeneration work normally.
            assertNotNull(yt.lookupTrack("vidLookup01", expectedGeneration = yt.catalogGeneration, language = "en"))
            assertNotNull(yt.lookupTrack("vidLookup01"))
            assertEquals(2, requests.size)
        } finally {
            http.close()
        }
    }

    @Test
    fun catalogMetadataRejectsRotationDuringHttpForAllThreeMethods() = runBlocking {
        val panelResponse = panelJson(
            plain(renderer(videoId = "vidLookup01", title = "Exact Song")),
        )
        // Hold the HTTP response, rotate the session, then assert stale failure.
        suspend fun verify(path: String, response: String, call: suspend (InnerTube, Long) -> Any?) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val requests = mutableListOf<RecordedRequest>()
            val engine = catalogEngine(mapOf(path to response), requests) {
                started.complete(Unit)
                release.await()
            }
            val http = HttpClient(engine)
            try {
                val yt = InnerTube(http)
                val expected = yt.catalogGeneration
                val deferred = async {
                    runCatching { call(yt, expected) }
                }
                withTimeout(2_000) { started.await() }
                assertEquals(1, requests.size)
                yt.setCookie(null)
                release.complete(Unit)
                val outcome = withTimeout(2_000) { deferred.await() }
                assertTrue(outcome.isFailure)
                assertIs<CatalogStaleException>(outcome.exceptionOrNull())
                assertEquals(1, requests.size, "no second HTTP request may be sent after rotation")
            } finally {
                http.close()
            }
        }
        verify("/youtubei/v1/next", panelResponse) { yt, gen ->
            yt.lookupTrack("vidLookup01", expectedGeneration = gen, language = "en")
        }
        verify("/youtubei/v1/browse", artistBrowseResponse) { yt, gen ->
            yt.trackArtist("UCone", expectedGeneration = gen, language = "en")
        }
        verify("/youtubei/v1/search", searchResponse(artistSearchRow("UCone", "Alex"))) { yt, gen ->
            yt.findTrackArtist("Alex", expectedGeneration = gen, language = "en")
        }
    }

    @Test
    fun catalogMetadataRejectsHeldHttpAndParseFailuresAfterRotationForAllMethods() = runBlocking {
        val sentinel = "SENTINEL_ROTATED_FAILURE_https://rr1.googlevideo.com/videoplayback?lsig=SECRET"
        suspend fun verifyFailure(
            path: String,
            http500: Boolean,
            call: suspend (InnerTube, Long) -> Any?,
        ) = coroutineScope {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val requests = mutableListOf<RecordedRequest>()
            val engine = MockEngine { request ->
                val requestPath = request.url.encodedPath
                val body = (request.body as? TextContent)?.text.orEmpty()
                requests.add(RecordedRequest(request.method.value, requestPath, body))
                if (requestPath != path) throw AssertionError("unexpected path $requestPath")
                started.complete(Unit)
                release.await()
                if (http500) {
                    respond("", HttpStatusCode.InternalServerError)
                } else {
                    respond("{truncated $sentinel", HttpStatusCode.OK, jsonHeaders())
                }
            }
            val http = HttpClient(engine)
            try {
                val yt = InnerTube(http)
                val expected = yt.catalogGeneration
                val deferred = async { runCatching { call(yt, expected) } }
                withTimeout(2_000) { started.await() }
                assertEquals(1, requests.size)
                yt.setCookie(null)
                assertEquals(expected + 1L, yt.catalogGeneration)
                release.complete(Unit)
                val outcome = withTimeout(2_000) { deferred.await() }
                assertTrue(outcome.isFailure)
                val error = outcome.exceptionOrNull()
                assertIs<CatalogStaleException>(error)
                assertEquals(expected, error.expectedGeneration)
                assertEquals(expected + 1L, error.actualGeneration)
                assertEquals("catalog_stale", error.message)
                assertEquals(1, requests.size, "stale failure must not issue another request")
            } finally {
                http.close()
            }
        }
        for (http500 in listOf(true, false)) {
            verifyFailure("/youtubei/v1/next", http500) { yt, gen ->
                yt.lookupTrack("vidLookup01", expectedGeneration = gen, language = "en")
            }
            verifyFailure("/youtubei/v1/browse", http500) { yt, gen ->
                yt.trackArtist("UCone", expectedGeneration = gen, language = "en")
            }
            verifyFailure("/youtubei/v1/search", http500) { yt, gen ->
                yt.findTrackArtist("Alex", expectedGeneration = gen, language = "en")
            }
        }
    }

    @Test
    fun catalogMetadataRechecksStaleGenerationOnNullResults() = runBlocking {
        suspend fun verifyNull(path: String, response: String, call: suspend (InnerTube, Long) -> Any?) =
            coroutineScope {
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val engine = catalogEngine(mapOf(path to response), mutableListOf()) {
                    started.complete(Unit)
                    release.await()
                }
                val http = HttpClient(engine)
                try {
                    val yt = InnerTube(http)
                    val expected = yt.catalogGeneration
                    val deferred = async { runCatching { call(yt, expected) } }
                    withTimeout(2_000) { started.await() }
                    yt.setCookie(null)
                    release.complete(Unit)
                    val outcome = withTimeout(2_000) { deferred.await() }
                    assertTrue(outcome.isFailure)
                    val error = outcome.exceptionOrNull()
                    assertIs<CatalogStaleException>(error)
                    assertEquals(expected, error.expectedGeneration)
                    assertEquals(expected + 1L, error.actualGeneration)
                } finally {
                    http.close()
                }
            }
        verifyNull("/youtubei/v1/next", "{}") { yt, gen ->
            yt.lookupTrack("vidLookup01", expectedGeneration = gen, language = "en")
        }
        verifyNull("/youtubei/v1/search", "{}") { yt, gen ->
            yt.findTrackArtist("Alex", expectedGeneration = gen, language = "en")
        }
    }

    @Test
    fun lookupTrackPreservesFullBylineAmbiguityAndClipSafety() = runBlocking {
        val filler = (1..15).map { i -> "Filler $i" to "UCfill$i" }

        suspend fun lookup(artists: List<Pair<String, String?>>): Pair<Song?, Int> {
            val requests = mutableListOf<RecordedRequest>()
            val http = HttpClient(nextEngine(bylinePanelJson(artists), requests))
            try {
                val yt = InnerTube(http)
                val song = yt.lookupTrack("vidLookup01")
                return song to requests.size
            } finally {
                http.close()
            }
        }

        suspend fun verifyConflict(firstId: String?, secondId: String?) {
            val artists = listOf("Alex" to firstId) + filler + ("Alex" to secondId)
            val requests = mutableListOf<RecordedRequest>()
            val http = HttpClient(nextEngine(bylinePanelJson(artists), requests))
            try {
                val yt = InnerTube(http)
                val first = yt.lookupTrack("vidLookup01")
                assertNotNull(first)
                val alexIndices = first.artists.indices.filter { first.artists[it].equals("Alex", ignoreCase = true) }
                assertEquals(2, alexIndices.size, "conflict at credit 17 must not be lost before C ambiguity detection")
                assertEquals(first.artists.size, first.artistIds.size)
                assertTrue(alexIndices.all { first.artistIds[it].isEmpty() }, "ambiguous Alex must not carry any ID")
                assertFalse(first.artistIds.contains("UCx"))
                assertFalse(first.artistIds.contains("UCy"))
                // Repeat lookup keeps identical conflict information and issues its own request.
                val repeat = yt.lookupTrack("vidLookup01")
                assertEquals(first, repeat)
                assertEquals(2, requests.size)
                // C neutral-patch expectation: merging into a row with a blank Alex ID cannot install X or Y.
                val own = Song(
                    videoId = "vidLookup01",
                    title = "Exact Song",
                    artists = listOf("Alex"),
                    artistIds = listOf(""),
                    durationMs = 225_000L,
                )
                val merged = own.mergeMissing(first)
                assertTrue(merged.artistIds.isEmpty() || merged.artistIds.all { it.isBlank() })
                assertFalse(merged.artistIds.contains("UCx"))
                assertFalse(merged.artistIds.contains("UCy"))
            } finally {
                http.close()
            }
        }

        verifyConflict("UCx", "UCy")
        verifyConflict(null, "UCy")

        val spacedName = "Alex" + " ".repeat(252) + "Y"
        val spaced = lookup(listOf(spacedName to "UCy")).first
        assertNotNull(spaced)
        assertEquals(listOf("Alex Y"), spaced.artists, "whitespace normalization must precede clipping")
        assertEquals(listOf("UCy"), spaced.artistIds)

        val longName = "A".repeat(300)
        val clipped = lookup(listOf(longName to "UCy")).first
        assertNotNull(clipped)
        assertEquals(1, clipped.artists.size)
        assertTrue(clipped.artists.single().length in 200..256, "long name is clipped only after normalization")
        assertEquals(listOf(""), clipped.artistIds, "clipped identities must not keep an ID")
    }
}
