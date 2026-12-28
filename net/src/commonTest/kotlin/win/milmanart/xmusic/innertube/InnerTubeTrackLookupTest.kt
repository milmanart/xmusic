package win.milmanart.xmusic.innertube

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InnerTubeTrackLookupTest {
    private fun jsonHeaders() = headersOf(HttpHeaders.ContentType, "application/json")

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

    private fun nextEngine(response: String, requests: MutableList<String>? = null): MockEngine =
        MockEngine { request ->
            val path = request.url.encodedPath
            if (path == "/youtubei/v1/next") {
                requests?.add("${request.method.value} $path")
                respond(response, HttpStatusCode.OK, jsonHeaders())
            } else {
                respond("{}", HttpStatusCode.OK, jsonHeaders())
            }
        }

    @Test
    fun wrappedPrimarySelectionReturnsCounterpartAndAlignedFields() = runBlocking {
        val requests = mutableListOf<String>()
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
            assertEquals(listOf("POST /youtubei/v1/next"), requests)
        } finally {
            http.close()
        }
    }

    @Test
    fun plainPrimarySelectionWorksUnderPlaylistPanelRenderer() = runBlocking {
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
        val http = HttpClient(nextEngine(response))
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
        } finally {
            http.close()
        }
    }

    @Test
    fun duplicateTitlePicksExactVideoIdBeforeDedupeAndNoFallbackToAnotherTrack() = runBlocking {
        val response = panelJson(
            wrapped(
                renderer(
                    videoId = "vidOther001",
                    title = "Exact Song",
                    artistName = "Wrong Artist",
                    artistId = "UCwrong",
                    albumName = "Wrong Album",
                    albumId = "MPREwrong",
                ),
            ),
            plain(
                renderer(
                    videoId = "vidLookup01",
                    title = "Exact Song",
                    artistName = "Target Artist",
                    artistId = "UCtarget",
                    albumName = "Target Album",
                    albumId = "MPREtarget",
                ),
            ),
        )
        val http = HttpClient(nextEngine(response))
        try {
            val yt = InnerTube(http)
            val exact = yt.lookupTrack("vidLookup01")
            assertNotNull(exact)
            assertEquals("Target Artist", exact.artists.single())
            assertEquals(listOf("UCtarget"), exact.artistIds)
            assertEquals("Target Album", exact.album)
            assertEquals("MPREtarget", exact.albumId)

            assertNull(yt.lookupTrack("vidMissing01"), "an absent id must never fall back to another track with the same title")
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
    fun invalidIdsUnplayableAndUntrustedArtworkAreRejected() = runBlocking {
        val requests = mutableListOf<String>()
        val response = panelJson(plain(renderer(videoId = "vidLookup01", unplayable = true)))
        val http = HttpClient(nextEngine(response, requests))
        try {
            val yt = InnerTube(http)
            assertNull(yt.lookupTrack("bad"), "invalid ids are rejected before any request")
            assertNull(yt.lookupTrack("also-bad"), "invalid ids are rejected before any request")
            assertTrue(requests.isEmpty(), "invalid lookup ids must not issue HTTP")

            assertNull(yt.lookupTrack("vidLookup01"), "unplayable primary entries are rejected")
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
    fun artistNameAndIdPositionsStayAlignedAndTextIsBounded() = runBlocking {
        val longTitle = "x".repeat(700)
        val aligned = """{"videoId": "vidLookup01", "title": {"runs": [{"text": "$longTitle"}]}, "longBylineText": {"runs": [
            {"text": "Artist One", "navigationEndpoint": {"browseEndpoint": {"browseId": "UCone", "browseEndpointContextSupportedConfigs": {"browseEndpointContextMusicConfig": {"pageType": "MUSIC_PAGE_TYPE_ARTIST"}}}}},
            {"text": "Artist Two", "navigationEndpoint": {"browseEndpoint": {"browseEndpointContextSupportedConfigs": {"browseEndpointContextMusicConfig": {"pageType": "MUSIC_PAGE_TYPE_ARTIST"}}}}}
        ]}, "lengthText": {"simpleText": "4:05"}, "thumbnail": {"thumbnails": [{"url": "https://i.ytimg.com/vi/x/hqdefault=w60-h60.jpg", "width": 60, "height": 60}]}}"""
        val http = HttpClient(nextEngine(panelJson(plain(aligned))))
        try {
            val song = InnerTube(http).lookupTrack("vidLookup01")
            assertNotNull(song)
            assertEquals(listOf("Artist One", "Artist Two"), song.artists)
            assertEquals(listOf("UCone", ""), song.artistIds)
            assertEquals(song.artists.size, song.artistIds.size)
            assertEquals(245_000L, song.durationMs)
            assertTrue(song.title.length <= 512, "returned title must be bounded")
            assertEquals("https://i.ytimg.com/vi/x/hqdefault=w544-h544.jpg", song.thumb)
        } finally {
            http.close()
        }
    }
}
