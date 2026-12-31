package win.milmanart.xmusic.innertube

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class InnerTubeHealthAdWarmTest {
    private class FakeSolver : JsChallengeSolver {
        override suspend fun solve(
            playerKey: String,
            getPlayerJs: suspend () -> String,
            nChallenges: List<String>,
            sigChallenges: List<String>,
        ): Pair<Map<String, String>, Map<String, String>> =
            emptyMap<String, String>() to emptyMap()
    }

    private fun jsonHeaders() = headersOf(HttpHeaders.ContentType, "application/json")

    private fun playerJson(itag: Int = 251, adPlacements: String = ""): String {
        val ads = if (adPlacements.isBlank()) "" else ", \"adPlacements\": $adPlacements"
        return """
            {
              "playabilityStatus": {"status": "OK"},
              "streamingData": {
                "expiresInSeconds": "21600",
                "adaptiveFormats": [
                  {
                    "itag": $itag,
                    "mimeType": "audio/webm; codecs=\"opus\"",
                    "url": "https://rr1.googlevideo.com/videoplayback?itag=$itag&dur=1",
                    "contentLength": "1000",
                    "averageBitrate": 160000,
                    "approxDurationMs": "60000"
                  }
                ]
              },
              "videoDetails": {"lengthSeconds": "60"}$ads
            }
        """.trimIndent()
    }

    private fun clientId(request: io.ktor.client.request.HttpRequestData): String? =
        request.headers["X-YouTube-Client-Name"]

    private suspend fun io.ktor.client.engine.mock.MockRequestHandleScope.visitorResponse() =
        respond(
            content = """{"responseContext":{"visitorData":"VDtest"}}""",
            status = HttpStatusCode.OK,
            headers = jsonHeaders(),
        )

    @Test
    fun guestClientDemotedAfterThreeConsecutiveFailures() = runBlocking {
        var visionosRequests = 0
        var androidVrRequests = 0
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("/music/get_search_suggestions") -> visitorResponse()
                path.endsWith("/player") && clientId(request) == "101" -> {
                    visionosRequests++
                    respond(content = "", status = HttpStatusCode.InternalServerError)
                }
                path.endsWith("/player") && clientId(request) == "28" -> {
                    androidVrRequests++
                    respond(content = playerJson(251), status = HttpStatusCode.OK, headers = jsonHeaders())
                }
                else -> respond(content = "{}", status = HttpStatusCode.OK, headers = jsonHeaders())
            }
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http)
            var mono = 10_000L
            yt.monoMs = { mono }

            for (i in 0 until 3) {
                val info = yt.stream("vidDemote0$i", Quality.AUTO, AudioTier.NORMAL)
                assertEquals(251, info.itag)
            }
            assertEquals(3, visionosRequests)
            assertEquals(3, androidVrRequests)

            // VISIONOS is cooling down, ANDROID_VR is healthy: only the healthy guest client is tried.
            val info = yt.stream("vidDemote03", Quality.AUTO, AudioTier.NORMAL)
            assertEquals("ANDROID_VR", info.client)
            assertEquals(3, visionosRequests)
            assertEquals(4, androidVrRequests)
            assertTrue(yt.playbackDiagnostics().contains("VISIONOS: skipped (cooldown)"))

            // After the 30-minute cooldown expires the client is tried again.
            mono += 30L * 60L * 1000L + 1L
            yt.stream("vidDemote04", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(4, visionosRequests)
        } finally {
            http.close()
        }

        // When every candidate is in cooldown, they are still tried as a last resort so sound keeps working.
        var allFailRequests = 0
        val allFailEngine = MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("/music/get_search_suggestions") -> visitorResponse()
                path.endsWith("/player") -> {
                    allFailRequests++
                    respond(content = "", status = HttpStatusCode.InternalServerError)
                }
                else -> respond(content = "{}", status = HttpStatusCode.OK, headers = jsonHeaders())
            }
        }
        val failHttp = HttpClient(allFailEngine)
        try {
            val yt = InnerTube(failHttp)
            for (i in 0 until 3) {
                assertTrue(runCatching { yt.stream("vidAllFail$i", Quality.AUTO, AudioTier.NORMAL) }.isFailure)
            }
            // 3 calls x 2 clients = 6 attempts; both clients are now in cooldown.
            assertEquals(6, allFailRequests)
            assertTrue(runCatching { yt.stream("vidAllFail9", Quality.AUTO, AudioTier.NORMAL) }.isFailure)
            assertEquals(8, allFailRequests, "all-cooling-down candidates must still be tried as fallback")
        } finally {
            failHttp.close()
        }
    }

    @Test
    fun adWaitMsRecognizesOffsetStartZeroAndCapsAt30Seconds() = runBlocking {
        val fakeNow = 1_700_000_000_000L

        suspend fun adWaitFor(adPlacements: String): Long {
            val engine = MockEngine { request ->
                val path = request.url.encodedPath
                when {
                    path.endsWith("/music/get_search_suggestions") -> visitorResponse()
                    path.endsWith("/player") -> respond(
                        content = playerJson(251, adPlacements),
                        status = HttpStatusCode.OK,
                        headers = jsonHeaders(),
                    )
                    else -> respond(content = "{}", status = HttpStatusCode.OK, headers = jsonHeaders())
                }
            }
            val http = HttpClient(engine)
            try {
                val yt = InnerTube(http)
                yt.nowMs = { fakeNow }
                val info = yt.stream("vidAd${adPlacements.hashCode()}", Quality.AUTO, AudioTier.NORMAL)
                return info.availableAtMs - fakeNow
            } finally {
                http.close()
            }
        }

        fun placement(offset: String, ad: String) = """
            [{
              "adPlacementRenderer": {
                "config": {
                  "adPlacementConfig": {"kind": "AD_PLACEMENT_KIND_START"},
                  "adTimeOffset": {"offsetStartMilliseconds": "$offset", "offsetEndMilliseconds": "60000"}
                },
                "renderer": {"instreamVideoAdRenderer": $ad}
              }
            }]
        """.trimIndent()

        assertEquals(
            5_000L,
            adWaitFor(placement("0", """{"skipOffsetMilliseconds": 5000, "playerVars": "length_seconds=30"}""")),
        )
        assertEquals(
            12_000L,
            adWaitFor(placement("0", """{"playerVars": "ad_flags=1&length_seconds=12"}""")),
        )
        assertEquals(
            0L,
            adWaitFor(placement("2500", """{"skipOffsetMilliseconds": 5000, "playerVars": "length_seconds=30"}""")),
        )
        assertEquals(
            30_000L,
            adWaitFor(
                """
                [
                  {"adPlacementRenderer": {"config": {"adPlacementConfig": {"kind": "AD_PLACEMENT_KIND_START"}, "adTimeOffset": {"offsetStartMilliseconds": 0}}, "renderer": {"instreamVideoAdRenderer": {"playerVars": "length_seconds=60"}}}},
                  {"adPlacementRenderer": {"config": {"adPlacementConfig": {"kind": "AD_PLACEMENT_KIND_START"}, "adTimeOffset": {"offsetStartMilliseconds": 0}}, "renderer": {"instreamVideoAdRenderer": {"playerVars": "length_seconds=60"}}}},
                  {"adPlacementRenderer": {"config": {"adPlacementConfig": {"kind": "AD_PLACEMENT_KIND_START"}, "adTimeOffset": {"offsetStartMilliseconds": 0}}, "renderer": {"instreamVideoAdRenderer": {"playerVars": "length_seconds=60"}}}}
                ]
                """.trimIndent(),
            ),
            "ad wait must be capped at 30 seconds",
        )
    }

    @Test
    fun streamCacheDeduplicatesConcurrentInflightAndHonorsShortSignedInFallbackTtl() = runBlocking {
        // 1) Concurrent identical requests share one resolution.
        var dedupPlayerRequests = 0
        val dedupEngine = MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path == "/iframe_api" -> respond("www.youtube.com/s/player/abc123DEF45/tv-player-ias.vflset/tv-player-ias.js", HttpStatusCode.OK)
                path.startsWith("/s/player/") -> respond("signatureTimestamp: 20000;", HttpStatusCode.OK)
                path.endsWith("/music/get_search_suggestions") -> visitorResponse()
                path.endsWith("/player") -> {
                    dedupPlayerRequests++
                    delay(150)
                    respond(content = playerJson(774), status = HttpStatusCode.OK, headers = jsonHeaders())
                }
                else -> respond("{}", HttpStatusCode.OK, headers = jsonHeaders())
            }
        }
        val dedupHttp = HttpClient(dedupEngine)
        try {
            val yt = InnerTube(dedupHttp, null, FakeSolver())
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val first = async { yt.stream("vidDedup001", Quality.HIGH, AudioTier.HIGH) }
            val second = async { yt.stream("vidDedup001", Quality.HIGH, AudioTier.HIGH) }
            val warm = async { yt.warm("vidDedup001", Quality.HIGH, AudioTier.HIGH) }
            warm.await()
            assertEquals(774, first.await().itag)
            assertEquals(774, second.await().itag)
            assertEquals(1, dedupPlayerRequests, "concurrent identical streams must share one in-flight request")
        } finally {
            dedupHttp.close()
        }

        // 2) Signed-in HIGH fallback (itag 251, not 774/141) uses the 30-second TTL.
        var fallbackPlayerRequests = 0
        val fallbackEngine = MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path == "/iframe_api" -> respond("www.youtube.com/s/player/abc123DEF45/tv-player-ias.vflset/tv-player-ias.js", HttpStatusCode.OK)
                path.startsWith("/s/player/") -> respond("signatureTimestamp: 20000;", HttpStatusCode.OK)
                path.endsWith("/music/get_search_suggestions") -> visitorResponse()
                path.endsWith("/player") -> {
                    fallbackPlayerRequests++
                    respond(content = playerJson(251), status = HttpStatusCode.OK, headers = jsonHeaders())
                }
                else -> respond("{}", HttpStatusCode.OK, headers = jsonHeaders())
            }
        }
        val fallbackHttp = HttpClient(fallbackEngine)
        try {
            val yt = InnerTube(fallbackHttp, null, FakeSolver())
            var now = 2_000_000L
            yt.nowMs = { now }
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")

            val first = yt.stream("vidFallback1", Quality.HIGH, AudioTier.HIGH)
            assertEquals(251, first.itag)
            val requestsAfterFirst = fallbackPlayerRequests
            assertTrue(requestsAfterFirst > 0)

            // Cached within the short TTL window.
            assertEquals(first, yt.stream("vidFallback1", Quality.HIGH, AudioTier.HIGH))
            assertEquals(requestsAfterFirst, fallbackPlayerRequests)

            now += 29_999L
            assertEquals(first, yt.stream("vidFallback1", Quality.HIGH, AudioTier.HIGH))
            assertEquals(requestsAfterFirst, fallbackPlayerRequests)

            // At 30 s the fallback entry expires and Premium can be retried.
            now += 1L
            val refreshed = yt.stream("vidFallback1", Quality.HIGH, AudioTier.HIGH)
            assertEquals(251, refreshed.itag)
            assertTrue(fallbackPlayerRequests > requestsAfterFirst, "signed-in HIGH fallback must expire after 30 s")
        } finally {
            fallbackHttp.close()
        }
    }

    @Test
    fun setCookieClearsStreamCache() = runBlocking {
        var playerRequests = 0
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("/music/get_search_suggestions") -> visitorResponse()
                path.endsWith("/player") -> {
                    playerRequests++
                    respond(content = playerJson(251), status = HttpStatusCode.OK, headers = jsonHeaders())
                }
                else -> respond("{}", HttpStatusCode.OK, headers = jsonHeaders())
            }
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http)
            yt.nowMs = { 3_000_000L }
            val first = yt.stream("vidCookie001", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(251, first.itag)
            assertEquals(1, playerRequests)

            // Cached while cookies are unchanged.
            assertEquals(first, yt.stream("vidCookie001", Quality.AUTO, AudioTier.NORMAL))
            assertEquals(1, playerRequests)

            yt.setCookie(null)
            assertEquals(first, yt.stream("vidCookie001", Quality.AUTO, AudioTier.NORMAL))
            assertEquals(2, playerRequests, "setCookie must clear the stream cache")

            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            yt.stream("vidCookie001", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(3, playerRequests, "any setCookie call must clear the stream cache")
        } finally {
            http.close()
        }
    }

    @Test
    fun concurrentSetCookieAndResolveDoNotCorruptHealthOrCache() = runBlocking {
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("/music/get_search_suggestions") -> visitorResponse()
                path.endsWith("/player") && clientId(request) == "101" -> respond(
                    content = "",
                    status = HttpStatusCode.InternalServerError,
                )
                path.endsWith("/player") -> respond(
                    content = playerJson(251),
                    status = HttpStatusCode.OK,
                    headers = jsonHeaders(),
                )
                else -> respond(content = "{}", status = HttpStatusCode.OK, headers = jsonHeaders())
            }
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http)
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val errors = mutableListOf<Throwable>()
            val errorsLock = Mutex()
            val streams = (0 until 5).map { worker ->
                launch(Dispatchers.Default) {
                    repeat(5) { i ->
                        val videoId = ("vidC$worker$i").padEnd(11, 'x')
                        try {
                            yt.stream(videoId, Quality.AUTO, AudioTier.NORMAL)
                        } catch (t: Throwable) {
                            errorsLock.withLock { errors += t }
                        }
                    }
                }
            }
            val cookies = launch(Dispatchers.Default) {
                repeat(150) { i ->
                    yt.setCookie(if (i % 2 == 0) null else "SAPISID=s$i; __Secure-3PAPISID=p$i")
                }
            }
            withTimeout(20_000) {
                streams.forEach { it.join() }
                cookies.join()
            }
            // A concurrent cookie replacement may cancel in-flight stream resolution with
            // StreamAuthorizationRevoked; anything else indicates corrupted health/cache state.
            val unexpected = errors.filterNot { it is StreamAuthorizationRevoked }
            assertTrue(
                unexpected.isEmpty(),
                "concurrent cookie replacement corrupted health/cache maps or failed streams: ${unexpected.map { it::class.simpleName to it.message }}",
            )
            // Allow replacement activity to settle, then require a successful resolution rather than only
            // permitting StreamAuthorizationRevoked failures.
            yt.setCookie("SAPISID=settled; __Secure-3PAPISID=settled-psid")
            val resolved = withTimeout(10_000) {
                yt.stream("vidSettled01", Quality.AUTO, AudioTier.NORMAL)
            }
            assertEquals(251, resolved.itag, "stream resolution must succeed after cookie replacement settles")
        } finally {
            http.close()
        }
    }
}
