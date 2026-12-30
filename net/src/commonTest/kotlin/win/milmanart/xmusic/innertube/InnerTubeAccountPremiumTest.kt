package win.milmanart.xmusic.innertube

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InnerTubeAccountPremiumTest {
    private class FakeSolver : JsChallengeSolver {
        var calls = 0
        override suspend fun solve(
            playerKey: String,
            getPlayerJs: suspend () -> String,
            nChallenges: List<String>,
            sigChallenges: List<String>,
        ): Pair<Map<String, String>, Map<String, String>> {
            calls++
            return emptyMap<String, String>() to emptyMap()
        }
    }

    private fun jsonHeaders() = headersOf(HttpHeaders.ContentType, "application/json")

    private fun playerJson(itag: Int): String {
        val bitrate = if (itag == 774) 256_000 else 160_000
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
                    "averageBitrate": $bitrate,
                    "approxDurationMs": "60000"
                  }
                ]
              },
              "videoDetails": {"lengthSeconds": "60"}
            }
        """.trimIndent()
    }

    private fun premiumEngine(itag: () -> Int): MockEngine = MockEngine { request ->
        val path = request.url.encodedPath
        when {
            path == "/iframe_api" -> respond(
                content = "www.youtube.com/s/player/abc123DEF45/tv-player-ias.vflset/tv-player-ias.js",
                status = HttpStatusCode.OK,
            )
            path.startsWith("/s/player/") -> respond(
                content = "signatureTimestamp: 20000;",
                status = HttpStatusCode.OK,
            )
            path.endsWith("/music/get_search_suggestions") -> respond(
                content = """{"responseContext":{"visitorData":"VDtest"}}""",
                status = HttpStatusCode.OK,
                headers = jsonHeaders(),
            )
            path.endsWith("/player") -> respond(
                content = playerJson(itag()),
                status = HttpStatusCode.OK,
                headers = jsonHeaders(),
            )
            else -> respond(content = "{}", status = HttpStatusCode.OK, headers = jsonHeaders())
        }
    }

    @Test
    fun accountInfoParsesActiveHeaderRenderer() = runBlocking {
        var requests = 0
        val body = """
            {
              "header": {
                "activeAccountHeaderRenderer": {
                  "accountName": {"runs": [{"text": "Test Musician"}]},
                  "email": {"runs": [{"text": "test@example.com"}]},
                  "channelHandle": {"runs": [{"text": "@testmusician"}]},
                  "accountPhoto": {
                    "thumbnails": [
                      {"url": "https://yt3.googleusercontent.com/small=s88", "width": 88, "height": 88},
                      {"url": "https://yt3.googleusercontent.com/large=s176", "width": 176, "height": 176}
                    ]
                  }
                }
              }
            }
        """.trimIndent()
        val engine = MockEngine { request ->
            requests++
            assertEquals("/youtubei/v1/account/account_menu", request.url.encodedPath)
            respond(content = body, status = HttpStatusCode.OK, headers = jsonHeaders())
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http)
            assertNull(yt.accountInfo())
            assertEquals(0, requests, "accountInfo must not hit the network while signed out")

            yt.setCookie("SAPISID=sapisid-value; __Secure-3PAPISID=papisid-value")
            val info = yt.accountInfo()
            assertEquals(
                YouTubeAccountInfo(
                    name = "Test Musician",
                    email = "test@example.com",
                    handle = "@testmusician",
                    avatarUrl = "https://yt3.googleusercontent.com/large=s176",
                ),
                info,
            )
            assertEquals(1, requests)
        } finally {
            http.close()
        }
    }

    @Test
    fun remixHttp401TriggersOnUnauthorizedOnceWithDebounce() = runBlocking {
        // MockEngine/callback invocations can run concurrently on different threads; Channel events are
        // thread-safe and are drained only on the test thread (no lost non-atomic increments).
        val requestEvents = Channel<Unit>(Channel.UNLIMITED)
        val callbackEvents = Channel<Unit>(Channel.UNLIMITED)
        fun drain(channel: Channel<Unit>): Int {
            var count = 0
            while (channel.tryReceive().isSuccess) ++count
            return count
        }
        val engine = MockEngine {
            requestEvents.trySend(Unit)
            respond(content = "", status = HttpStatusCode.Unauthorized)
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http)
            var mono = 1_000L
            yt.monoMs = { mono }
            yt.onUnauthorized = { callbackEvents.trySend(Unit) }

            var requests = 0
            var callbacks = 0
            // Signed-out 401 never fires the signed-in session expiry hook.
            assertTrue(runCatching { yt.collection("VLPLtest") }.isFailure)
            requests += drain(requestEvents)
            callbacks += drain(callbackEvents)
            assertEquals(0, callbacks)

            yt.setCookie("SAPISID=sapisid-value; __Secure-3PAPISID=papisid-value")
            val results = (1..5).map { async { runCatching { yt.accountInfo() } } }.awaitAll()
            assertTrue(results.all { it.isFailure })
            requests += drain(requestEvents)
            callbacks += drain(callbackEvents)
            assertEquals(6, requests)
            assertEquals(1, callbacks, "parallel 401s must be debounced to one callback")

            mono += 9_999L
            assertTrue(runCatching { yt.accountInfo() }.isFailure)
            requests += drain(requestEvents)
            callbacks += drain(callbackEvents)
            assertEquals(1, callbacks)

            mono += 1L
            assertTrue(runCatching { yt.accountInfo() }.isFailure)
            requests += drain(requestEvents)
            callbacks += drain(callbackEvents)
            assertEquals(2, callbacks)
        } finally {
            requestEvents.close()
            callbackEvents.close()
            http.close()
        }
    }

    @Test
    fun probePremiumReturnsTrueForItag774AndFalseFor251() = runBlocking {
        val solver = FakeSolver()
        var currentItag = 774
        val http774 = HttpClient(premiumEngine { currentItag })
        try {
            val yt = InnerTube(http774, null, solver)
            assertFalse(yt.probePremium(), "signed-out probe must be false")
            assertNull(yt.premiumState.value)

            yt.setCookie("SAPISID=sapisid-value; __Secure-3PAPISID=papisid-value")
            assertTrue(yt.probePremium())
            assertEquals(true, yt.premiumState.value)
            assertTrue(InnerTube.isPremiumItag(774))
            assertTrue(InnerTube.isPremiumItag(141))
            assertFalse(InnerTube.isPremiumItag(251))

            // An ordinary 251 stream after a successful Premium probe must never drop premiumState to false.
            currentItag = 251
            val info = yt.stream("dQw4w9WgXcQ", Quality.HIGH, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertEquals(true, yt.premiumState.value)
        } finally {
            http774.close()
        }

        val http251 = HttpClient(premiumEngine { 251 })
        try {
            val yt = InnerTube(http251, null, solver)
            yt.setCookie("SAPISID=sapisid-value; __Secure-3PAPISID=papisid-value")
            assertFalse(yt.probePremium())
            assertEquals(false, yt.premiumState.value)
        } finally {
            http251.close()
        }
    }
}
