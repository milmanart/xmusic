package win.milmanart.xmusic.innertube

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class InnerTubeVisitorFallbackTest {
    private class MemoryPrefs(initial: Map<String, String> = emptyMap()) : Prefs {
        val values = initial.toMutableMap()
        override fun get(key: String): String? = values[key]
        override fun put(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }
    }

    private class FakeSolver : JsChallengeSolver {
        override suspend fun solve(
            playerKey: String,
            getPlayerJs: suspend () -> String,
            nChallenges: List<String>,
            sigChallenges: List<String>,
        ): Pair<Map<String, String>, Map<String, String>> = emptyMap<String, String>() to emptyMap()
    }

    private data class PlayerCall(val client: String?, val visitorBody: String?, val visitorHeader: String?)

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
    private val sentinel = "SENTINEL_PRIVATE_REASON"

    private fun okPlayerJson(): String = """
        {
          "playabilityStatus": {"status": "OK"},
          "streamingData": {
            "expiresInSeconds": "21600",
            "adaptiveFormats": [{
              "itag": 251,
              "mimeType": "audio/webm; codecs=\"opus\"",
              "url": "https://rr1.googlevideo.com/videoplayback?itag=251&dur=60",
              "contentLength": "1000",
              "averageBitrate": 160000,
              "approxDurationMs": "60000"
            }]
          },
          "videoDetails": {"lengthSeconds": "60"}
        }
    """.trimIndent()

    private fun loginRequiredJson(): String =
        """{"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"$sentinel"},"videoDetails":{"lengthSeconds":"60"}}"""

    private fun bodyVisitor(body: String): String? = runCatching {
        val client = Json.parseToJsonElement(body).jsonObject["context"]!!.jsonObject["client"]!!.jsonObject
        (client["visitorData"] as? JsonPrimitive)?.contentOrNull
    }.getOrNull()

    private fun visitorJson(value: String): String = """{"responseContext":{"visitorData":"$value"}}"""

    private fun engine(
        calls: MutableList<PlayerCall> = mutableListOf(),
        visitorRequests: MutableList<String> = mutableListOf(),
        suggestions: () -> String? = { visitorJson("VDfresh") },
        visitorId: () -> String? = { visitorJson("VDid") },
        player: (client: String, visitorBody: String?, visitorHeader: String?) -> String?,
    ): MockEngine = MockEngine { request ->
        val path = request.url.encodedPath
        val body = (request.body as? TextContent)?.text.orEmpty()
        when {
            path.endsWith("/music/get_search_suggestions") -> {
                visitorRequests += path
                val content = suggestions()
                if (content != null) respond(content, HttpStatusCode.OK, jsonHeaders)
                else respond("", HttpStatusCode.InternalServerError)
            }
            path.endsWith("/visitor_id") -> {
                visitorRequests += path
                val content = visitorId()
                if (content != null) respond(content, HttpStatusCode.OK, jsonHeaders)
                else respond("", HttpStatusCode.InternalServerError)
            }
            path == "/iframe_api" -> respond(
                "www.youtube.com/s/player/abc123DEF45/tv-player-ias.vflset/tv-player-ias.js",
                HttpStatusCode.OK,
            )
            path.startsWith("/s/player/") -> respond("signatureTimestamp: 20000;", HttpStatusCode.OK)
            path.endsWith("/player") -> {
                val client = request.headers["X-YouTube-Client-Name"].orEmpty()
                val visitorHeader = request.headers["X-Goog-Visitor-Id"]
                val visitorBody = bodyVisitor(body)
                calls += PlayerCall(client, visitorBody, visitorHeader)
                val content = player(client, visitorBody, visitorHeader)
                if (content != null) respond(content, HttpStatusCode.OK, jsonHeaders)
                else respond("", HttpStatusCode.InternalServerError)
            }
            else -> respond("{}", HttpStatusCode.OK, jsonHeaders)
        }
    }

    @Test
    fun latePrefsVisitorIsAdoptedWithoutBootstrap() = runBlocking {
        val prefs = MemoryPrefs()
        val calls = mutableListOf<PlayerCall>()
        val visitorRequests = mutableListOf<String>()
        val http = HttpClient(
            engine(calls, visitorRequests, player = { client, body, header ->
                if (client == "101" && (body == "VDprestored" || header == "VDprestored")) okPlayerJson() else loginRequiredJson()
            }),
        )
        try {
            val yt = InnerTube(http, prefs)
            // A visitor persisted after construction (or by another component) must still be used.
            prefs.values["yt.visitorData"] = "VDprestored"
            prefs.values["yt.visitorData.ts"] = yt.nowMs().toString()
            val info = yt.stream("vidVisitorLate", Quality.AUTO, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertEquals("VISIONOS", info.client)
            assertTrue(visitorRequests.isEmpty(), "a valid stored visitor must not trigger bootstrap")
            assertEquals("VDprestored", calls.first().visitorBody)
            assertEquals("VDprestored", calls.first().visitorHeader)
        } finally {
            http.close()
        }
    }

    @Test
    fun staleVisitorLoginRequiredRefreshesAndRetries() = runBlocking {
        val fixedNow = 1_700_000_000_000L
        val prefs = MemoryPrefs(
            mapOf("yt.visitorData" to "VDstale", "yt.visitorData.ts" to fixedNow.toString()),
        )
        val calls = mutableListOf<PlayerCall>()
        val visitorRequests = mutableListOf<String>()
        val http = HttpClient(
            engine(
                calls, visitorRequests,
                suggestions = { visitorJson("VDfresh") },
                player = { client, body, header ->
                    if (client == "101" && body == "VDfresh" && header == "VDfresh") okPlayerJson()
                    else loginRequiredJson()
                },
            ),
        )
        try {
            val yt = InnerTube(http, prefs)
            yt.nowMs = { fixedNow }
            val info = yt.stream("vidVisitorStale1", Quality.AUTO, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertEquals("VISIONOS", info.client)
            val visionos = calls.filter { it.client == "101" }
            assertEquals(2, visionos.size, "VISIONOS must be retried once with a refreshed visitor")
            assertEquals("VDstale", visionos[0].visitorBody)
            assertEquals("VDfresh", visionos[1].visitorBody)
            assertEquals("VDfresh", visionos[1].visitorHeader)
            assertEquals("VDfresh", prefs.values["yt.visitorData"])
            assertTrue(visitorRequests.any { it.endsWith("/music/get_search_suggestions") })
        } finally {
            http.close()
        }
    }

    @Test
    fun visitorBootstrapFallsBackToVisitorIdEndpoint() = runBlocking {
        val prefs = MemoryPrefs()
        val calls = mutableListOf<PlayerCall>()
        val visitorRequests = mutableListOf<String>()
        val http = HttpClient(
            engine(
                calls, visitorRequests,
                suggestions = { null },
                visitorId = { visitorJson("VDid") },
                player = { client, body, _ ->
                    if (client == "101" && body == "VDid") okPlayerJson() else loginRequiredJson()
                },
            ),
        )
        try {
            val yt = InnerTube(http, prefs)
            val info = yt.stream("vidVisitorId1", Quality.AUTO, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertTrue(visitorRequests.any { it.endsWith("/music/get_search_suggestions") })
            assertTrue(visitorRequests.any { it.endsWith("/visitor_id") })
            assertEquals("VDid", calls.first().visitorBody)
        } finally {
            http.close()
        }
    }


    @Test
    fun refreshSkipsUnchangedSuggestionVisitorAndUsesVisitorId() = runBlocking {
        val fixedNow = 1_700_000_000_000L
        val prefs = MemoryPrefs(
            mapOf("yt.visitorData" to "VDstale", "yt.visitorData.ts" to fixedNow.toString()),
        )
        val calls = mutableListOf<PlayerCall>()
        val visitorRequests = mutableListOf<String>()
        val http = HttpClient(
            engine(
                calls, visitorRequests,
                suggestions = { visitorJson("VDstale") },
                visitorId = { visitorJson("VDfresh") },
                player = { client, body, header ->
                    if (client == "101" && body == "VDfresh" && header == "VDfresh") okPlayerJson()
                    else loginRequiredJson()
                },
            ),
        )
        try {
            val yt = InnerTube(http, prefs)
            yt.nowMs = { fixedNow }
            val info = yt.stream("vidVisitorSame1", Quality.AUTO, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertTrue(visitorRequests.any { it.endsWith("/music/get_search_suggestions") })
            assertTrue(visitorRequests.any { it.endsWith("/visitor_id") })
            assertEquals("VDfresh", prefs.values["yt.visitorData"])
        } finally {
            http.close()
        }
    }

    @Test
    fun loginRequiredOnVisionosStillTriesAndroidVr() = runBlocking {
        val prefs = MemoryPrefs()
        val calls = mutableListOf<PlayerCall>()
        val http = HttpClient(
            engine(
                calls, mutableListOf(),
                suggestions = { visitorJson("VDfresh") },
                player = { client, body, header ->
                    when {
                        client == "28" && body != null && header != null -> okPlayerJson()
                        else -> loginRequiredJson()
                    }
                },
            ),
        )
        try {
            val yt = InnerTube(http, prefs)
            val info = yt.stream("vidLoginVr01", Quality.AUTO, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertEquals("ANDROID_VR", info.client)
            val clients = calls.map { it.client }
            assertTrue("101" in clients, "VISIONOS must be attempted first")
            assertTrue("28" in clients, "ANDROID_VR must still be tried after VISIONOS LOGIN_REQUIRED")
        } finally {
            http.close()
        }
    }

    @Test
    fun allAnonymousClientsLoginRequiredKeepsTypedRefusal() = runBlocking {
        val prefs = MemoryPrefs()
        val calls = mutableListOf<PlayerCall>()
        val http = HttpClient(
            engine(
                calls, mutableListOf(),
                suggestions = { visitorJson("VDfresh") },
                player = { _, _, _ -> loginRequiredJson() },
            ),
        )
        try {
            val yt = InnerTube(http, prefs)
            val failure = runCatching { yt.stream("vidLoginAll1", Quality.AUTO, AudioTier.HIGH) }.exceptionOrNull()
            assertIs<InnerTubeException>(failure)
            assertTrue(failure.loginRequired)
            assertEquals("LOGIN_REQUIRED", failure.message)
            assertEquals("LOGIN_REQUIRED", failure.playabilityStatus)
            assertFalse(failure.toString().contains(sentinel), "raw playability reason must never leak")
            assertEquals(setOf("101", "28"), calls.map { it.client }.toSet())
            assertTrue(calls.count { it.client == "101" } >= 2, "visitor refresh retries the refused client once")
        } finally {
            http.close()
        }
    }

    @Test
    fun loginRequiredFromAuthenticatedClientStillTriesGuestClient() = runBlocking {
        val prefs = MemoryPrefs()
        val calls = mutableListOf<PlayerCall>()
        val http = HttpClient(
            engine(
                calls, mutableListOf(),
                suggestions = { visitorJson("VDfresh") },
                player = { client, body, header ->
                    when {
                        client == "101" && body == "VDfresh" && header == "VDfresh" -> okPlayerJson()
                        else -> loginRequiredJson()
                    }
                },
            ),
        )
        try {
            val yt = InnerTube(http, prefs, FakeSolver())
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val info = yt.stream("vidLoginAuth1", Quality.HIGH, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertEquals("VISIONOS", info.client)
            assertTrue(calls.any { it.client == "67" }, "authenticated WEB_REMIX must be tried first")
            assertTrue(calls.any { it.client == "101" }, "guest VISIONOS must remain available after auth refusal")
        } finally {
            http.close()
        }
    }
}
