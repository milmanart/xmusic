package win.milmanart.xmusic.innertube

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InnerTubeAacPolicyTest {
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

    private class ConfigurableSolver(
        val onSolve: suspend () -> Unit = {},
        val answer: (List<String>, List<String>) -> Pair<Map<String, String>, Map<String, String>> =
            { _, _ -> emptyMap<String, String>() to emptyMap() },
    ) : JsChallengeSolver {
        var calls = 0
        override suspend fun solve(
            playerKey: String,
            getPlayerJs: suspend () -> String,
            nChallenges: List<String>,
            sigChallenges: List<String>,
        ): Pair<Map<String, String>, Map<String, String>> {
            calls++
            onSolve()
            return answer(nChallenges, sigChallenges)
        }
    }

    private data class RecordedCall(
        val method: String,
        val path: String,
        val client: String?,
        val body: String,
    )

    /** Queue-based dispatcher for deterministic waiter/caller join checks without sleeps. */
    private class ManualDispatcher : CoroutineDispatcher() {
        private val tasks = Channel<Runnable>(Channel.UNLIMITED)
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.trySend(block)
        }
        suspend fun runOne() {
            val block = withTimeout(2_000) { tasks.receive() }
            block.run()
        }
        suspend fun pumpUntil(job: Job) {
            withTimeout(5_000) {
                while (!job.isCompleted) {
                    val block = tasks.receive()
                    block.run()
                }
            }
        }
        fun close() { tasks.close() }
    }

    private fun jsonHeaders() = headersOf(HttpHeaders.ContentType, "application/json")

    private fun requestVideoId(body: String): String =
        runCatching {
            val obj = Json.parseToJsonElement(body).jsonObject
            (obj["videoId"] as? JsonPrimitive)?.content.orEmpty()
        }.getOrDefault("")

    private fun recordedEngine(
        calls: MutableList<RecordedCall>? = null,
        player: suspend (client: String, videoId: String, requestIndex: Int) -> String?,
    ): MockEngine {
        val recordLock = Mutex()
        val countLock = Mutex()
        var playerCount = 0
        return MockEngine { request ->
            val path = request.url.encodedPath
            val body = (request.body as? TextContent)?.text.orEmpty()
            val client = request.headers["X-YouTube-Client-Name"]
            recordLock.withLock {
                calls?.add(RecordedCall(request.method.value, path, client, body))
            }
            when {
                path == "/iframe_api" -> respond(
                    "www.youtube.com/s/player/abc123DEF45/tv-player-ias.vflset/tv-player-ias.js",
                    HttpStatusCode.OK,
                )
                path.startsWith("/s/player/") -> respond("signatureTimestamp: 20000;", HttpStatusCode.OK)
                path.endsWith("/music/get_search_suggestions") -> respond(
                    """{"responseContext":{"visitorData":"VDtest"}}""",
                    HttpStatusCode.OK,
                    jsonHeaders(),
                )
                path.endsWith("/player") -> {
                    val index = countLock.withLock {
                        playerCount += 1
                        playerCount
                    }
                    val content = player(client.orEmpty(), requestVideoId(body), index)
                    if (content != null) respond(content, HttpStatusCode.OK, jsonHeaders())
                    else respond("", HttpStatusCode.InternalServerError)
                }
                else -> respond("{}", HttpStatusCode.OK, jsonHeaders())
            }
        }
    }

    private fun responseWith(
        formats: List<String>,
        expires: String? = "21600",
        adPlacements: String = "",
        videoDetails: String = """{"lengthSeconds": "60"}""",
    ): String {
        val exp = if (expires != null) "\"expiresInSeconds\": \"$expires\"," else ""
        val ads = if (adPlacements.isNotBlank()) ",\"adPlacements\":$adPlacements" else ""
        return """{"playabilityStatus":{"status":"OK"},"streamingData":{$exp"adaptiveFormats":[${formats.joinToString(",")}]},"videoDetails":$videoDetails$ads}"""
    }

    private fun cipherOfferJson(
        itag: Int,
        mime: String,
        cipher: String,
        bitrate: Int = 160_000,
        length: Long = 1000,
        extra: String = "",
    ): String {
        val mimeEsc = mime.replace("\"", "\\\"")
        return """{"itag": $itag, "mimeType": "$mimeEsc", "signatureCipher": "$cipher", "contentLength": "$length", "averageBitrate": $bitrate, "approxDurationMs": "60000"$extra}"""
    }

    private fun cipherFor(signature: String?, url: String, sp: String = "sig"): String =
        "sp=$sp&s=${signature.orEmpty()}&url=${InnerTube.urlEncode(url)}"

    private val sentinel = "SENTINEL_SIGNED_URL_https://rr1.googlevideo.com/videoplayback?lsig=SECRET&expire=9999999999"

    private fun adPlacement(skipMs: Long): String = """
        [{
          "adPlacementRenderer": {
            "config": {
              "adPlacementConfig": {"kind": "AD_PLACEMENT_KIND_START"},
              "adTimeOffset": {"offsetStartMilliseconds": "0", "offsetEndMilliseconds": "60000"}
            },
            "renderer": {"instreamVideoAdRenderer": {"skipOffsetMilliseconds": $skipMs}}
          }
        }]
    """.trimIndent()

    private fun audioJson(
        itag: Int,
        mime: String,
        bitrate: Int = 160_000,
        length: Long = 1000,
        sampleRate: Int? = null,
        channels: Int? = null,
        durationMs: String? = "60000",
        lastModified: String? = null,
        url: String = "https://rr1.googlevideo.com/videoplayback?itag=$itag&dur=1",
        extra: String = "",
    ): String {
        val sr = sampleRate?.let { ", \"audioSampleRate\": \"$it\"" } ?: ""
        val ch = channels?.let { ", \"audioChannels\": $it" } ?: ""
        val dur = durationMs?.let { ", \"approxDurationMs\": \"$it\"" } ?: ""
        val lm = lastModified?.let { ", \"lastModified\": \"$it\"" } ?: ""
        return """{"itag": $itag, "mimeType": "$mime", "url": "$url", "contentLength": "$length", "averageBitrate": $bitrate$sr$ch$dur$lm$extra}"""
    }

    private fun opusJson(
        itag: Int,
        bitrate: Int = 160_000,
        lastModified: String? = null,
        length: Long = 1000,
        url: String = "https://rr1.googlevideo.com/videoplayback?itag=$itag&dur=1",
    ) = audioJson(itag, "audio/webm; codecs=\\\"opus\\\"", bitrate, length, lastModified = lastModified, url = url)

    private fun aacJson(itag: Int, bitrate: Int = 128_000, lastModified: String? = null, length: Long = 1000) =
        audioJson(
            itag,
            if (itag == 139) "audio/mp4; codecs=\\\"mp4a.40.5\\\"" else "audio/mp4; codecs=\\\"mp4a.40.2\\\"",
            bitrate,
            length,
            sampleRate = 44_100,
            channels = 2,
            lastModified = lastModified,
        )

    private fun playerJson(vararg formats: String): String = """
        {
          "playabilityStatus": {"status": "OK"},
          "streamingData": {
            "expiresInSeconds": "21600",
            "adaptiveFormats": [${formats.joinToString(",")}]
          },
          "videoDetails": {"lengthSeconds": "60"}
        }
    """.trimIndent()

    private fun guestEngine(
        visionos: () -> String?,
        androidVr: () -> String?,
    ): MockEngine = MockEngine { request ->
        when {
            request.url.encodedPath.endsWith("/music/get_search_suggestions") -> respond(
                """{"responseContext":{"visitorData":"VDtest"}}""",
                HttpStatusCode.OK,
                jsonHeaders(),
            )
            request.url.encodedPath.endsWith("/player") -> {
                val client = request.headers["X-YouTube-Client-Name"]
                val body = when (client) {
                    "101" -> visionos()
                    "28" -> androidVr()
                    else -> null
                }
                if (body != null) respond(body, HttpStatusCode.OK, jsonHeaders())
                else respond("", HttpStatusCode.InternalServerError)
            }
            else -> respond("{}", HttpStatusCode.OK, jsonHeaders())
        }
    }

    @Test
    fun audioOrderMatchesSpecColumnsAndGatesAacProfiles() {
        val none = StreamSupport()
        val lc = StreamSupport(aacLc = true)
        val he = StreamSupport(heAac = true)
        val both = StreamSupport(aacLc = true, heAac = true)

        assertEquals(listOf(774, 251, 250, 249), AudioTier.HIGH.audioOrder(Quality.AUTO, none))
        assertEquals(listOf(774, 251, 250, 249, 141, 140), AudioTier.HIGH.audioOrder(Quality.AUTO, lc))
        assertEquals(listOf(774, 251, 250, 249, 141, 140, 139), AudioTier.HIGH.audioOrder(Quality.AUTO, both))
        assertEquals(listOf(774, 251, 250, 249, 141, 140, 139), AudioTier.NORMAL.audioOrder(Quality.HIGH, both))
        assertEquals(listOf(774, 251, 250, 249, 139), AudioTier.HIGH.audioOrder(Quality.HIGH, he))

        assertEquals(listOf(251, 250, 249, 774), AudioTier.NORMAL.audioOrder(Quality.AUTO, none))
        assertEquals(listOf(251, 250, 249, 774, 140, 141), AudioTier.NORMAL.audioOrder(Quality.AUTO, lc))
        assertEquals(listOf(251, 250, 249, 774, 140, 139, 141), AudioTier.NORMAL.audioOrder(Quality.AUTO, both))

        assertEquals(listOf(250, 249, 251, 774), AudioTier.LOW.audioOrder(Quality.AUTO, none))
        assertEquals(listOf(250, 249, 251, 774, 140, 141), AudioTier.LOW.audioOrder(Quality.AUTO, lc))
        assertEquals(listOf(250, 249, 251, 774, 139, 140, 141), AudioTier.LOW.audioOrder(Quality.AUTO, both))

        assertEquals(listOf(250, 249, 251), AudioTier.HIGH.audioOrder(Quality.LOW, none))
        assertEquals(listOf(250, 249, 251, 140), AudioTier.LOW.audioOrder(Quality.LOW, lc))
        assertEquals(listOf(250, 249, 251, 139, 140), AudioTier.HIGH.audioOrder(Quality.LOW, both))
        // Existing mobile tier itags remain untouched.
        assertEquals(listOf(774, 251, 250, 249), AudioTier.HIGH.itags)
        assertEquals(listOf(250, 249, 251, 774), AudioTier.LOW.itags)
    }

    @Test
    fun laterValidOpusOutranksEarlierAacAndBestReportsHighestUsableFormat() = runBlocking {
        val engine = guestEngine(
            visionos = { playerJson(aacJson(141, bitrate = 256_000)) },
            androidVr = { playerJson(opusJson(251, bitrate = 160_000)) },
        )
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http)
            yt.setStreamSupport(StreamSupport(aacLc = true))
            val info = yt.stream("vidAacOrder1", Quality.AUTO, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertEquals("ANDROID_VR", info.client)
            assertEquals(AudioFormat("opus", "webm", 251, 160, 0, ""), info.format)
            assertEquals("Opus 160", info.label)
            assertEquals(72, info.mbHour)
            assertFalse(info.premium)
            assertEquals(AudioFormat("aac", "mp4", 141, 256, 44_100, "lc"), info.best)
            assertNull(yt.premiumState.value, "guest offers must never publish Premium evidence")
        } finally {
            http.close()
        }
    }

    @Test
    fun sameResponsePrefersHigherRankedOpusOverAac() = runBlocking {
        val engine = guestEngine(
            visionos = {
                playerJson(
                    opusJson(251, bitrate = 160_000),
                    aacJson(141, bitrate = 256_000),
                )
            },
            androidVr = { playerJson(opusJson(251, bitrate = 160_000)) },
        )
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http)
            yt.setStreamSupport(StreamSupport(aacLc = true))
            val info = yt.stream("vidSameResp1", Quality.AUTO, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertEquals(141, info.best?.itag)
        } finally {
            http.close()
        }
    }

    @Test
    fun aacOnlySelectionRespectsSupportAndMp4Profile() = runBlocking {
        val only140 = playerJson(aacJson(140, bitrate = 128_000))
        val httpLc = HttpClient(guestEngine({ only140 }, { only140 }))
        try {
            val yt = InnerTube(httpLc)
            yt.setStreamSupport(StreamSupport(aacLc = true))
            val info = yt.stream("vidOnly14001", Quality.AUTO, AudioTier.HIGH)
            assertEquals(140, info.itag)
            assertEquals(AudioFormat("aac", "mp4", 140, 128, 44_100, "lc"), info.format)
            assertEquals("AAC 128", info.label)
            assertEquals(58, info.mbHour)
            assertEquals(info.format, info.best)
        } finally {
            httpLc.close()
        }

        val httpNoMf = HttpClient(guestEngine({ only140 }, { only140 }))
        try {
            val yt = InnerTube(httpNoMf)
            val failed = runCatching { yt.stream("vidOnly14002", Quality.AUTO, AudioTier.HIGH) }.isFailure
            assertTrue(failed, "AAC must not be selected while MF support is disabled")
        } finally {
            httpNoMf.close()
        }
    }

    @Test
    fun missingMfFallsBackToWebmAndMimeMismatchIsRejected() = runBlocking {
        val engine = guestEngine(
            visionos = {
                playerJson(
                    aacJson(140, bitrate = 128_000),
                    opusJson(251, bitrate = 160_000),
                )
            },
            androidVr = { playerJson(opusJson(251, bitrate = 160_000)) },
        )
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http)
            val info = yt.stream("vidNoMf00001", Quality.AUTO, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertEquals(251, info.best?.itag)
        } finally {
            http.close()
        }

        val mismatch = playerJson(
            audioJson(251, "audio/mp4; codecs=\\\"mp4a.40.2\\\"", bitrate = 160_000),
            audioJson(141, "audio/mp4", bitrate = 256_000),
            audioJson(251, "audio/webm; codecs=\\\"opus\\\"", bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&valid=1"),
        )
        val httpMismatch = HttpClient(guestEngine({ mismatch }, { mismatch }))
        try {
            val yt = InnerTube(httpMismatch)
            yt.setStreamSupport(StreamSupport(aacLc = true, heAac = true))
            val info = yt.stream("vidMime00001", Quality.AUTO, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertTrue(info.url.contains("valid=1"), "the valid WebM offer must win over mismatched MIME entries")
        } finally {
            httpMismatch.close()
        }

        val bareMp4 = playerJson(audioJson(141, "audio/mp4", bitrate = 256_000))
        val httpBare = HttpClient(guestEngine({ bareMp4 }, { bareMp4 }))
        try {
            val yt = InnerTube(httpBare)
            yt.setStreamSupport(StreamSupport(aacLc = true))
            assertTrue(
                runCatching { yt.stream("vidBareMp400", Quality.AUTO, AudioTier.HIGH) }.isFailure,
                "audio/mp4 without an LC/HE codec token is not a valid AAC offer",
            )
        } finally {
            httpBare.close()
        }
    }

    @Test
    fun heAac139IsGatedUntilProven() = runBlocking {
        val only139 = playerJson(aacJson(139, bitrate = 48_000))
        val http = HttpClient(guestEngine({ only139 }, { only139 }))
        try {
            val yt = InnerTube(http)
            yt.setStreamSupport(StreamSupport(aacLc = true, heAac = false))
            assertTrue(
                runCatching { yt.stream("vidHe1390001", Quality.AUTO, AudioTier.HIGH) }.isFailure,
                "139 must stay gated while HE-AAC is unproven",
            )

            yt.setStreamSupport(StreamSupport(aacLc = false, heAac = true))
            val info = yt.stream("vidHe1390002", Quality.AUTO, AudioTier.HIGH)
            assertEquals(139, info.itag)
            assertEquals(AudioFormat("aac", "mp4", 139, 48, 44_100, "he"), info.format)
            assertEquals("AAC 48", info.label)
            assertEquals(22, info.mbHour)
        } finally {
            http.close()
        }
    }

    @Test
    fun explicitLowStaysInEconomyFormatsWhileAutoLowCanUse774() = runBlocking {
        val engine = guestEngine(
            visionos = { playerJson(opusJson(251, bitrate = 160_000), aacJson(141, bitrate = 256_000)) },
            androidVr = { playerJson(opusJson(251, bitrate = 160_000)) },
        )
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http)
            yt.setStreamSupport(StreamSupport(aacLc = true))
            val low = yt.stream("vidExplicit1", Quality.LOW, AudioTier.LOW)
            assertEquals(251, low.itag, "explicit LOW may use 251 but never 141")
        } finally {
            http.close()
        }

        val only141 = playerJson(aacJson(141, bitrate = 256_000))
        val httpOnly141 = HttpClient(guestEngine({ only141 }, { only141 }))
        try {
            val yt = InnerTube(httpOnly141)
            yt.setStreamSupport(StreamSupport(aacLc = true))
            assertTrue(
                runCatching { yt.stream("vidExplicit2", Quality.LOW, AudioTier.LOW) }.isFailure,
                "explicit LOW excludes premium 141",
            )
        } finally {
            httpOnly141.close()
        }

        val only774 = playerJson(opusJson(774, bitrate = 256_000))
        val httpOnly774 = HttpClient(guestEngine({ only774 }, { only774 }))
        try {
            val yt = InnerTube(httpOnly774)
            assertTrue(runCatching { yt.stream("vidExplicit3", Quality.LOW, AudioTier.LOW) }.isFailure)
            val autoLow = yt.stream("vidAutoLow001", Quality.AUTO, AudioTier.LOW)
            assertEquals(774, autoLow.itag, "AUTO at LOW keeps 774 as its last WebM fallback")
        } finally {
            httpOnly774.close()
        }
    }

    @Test
    fun refusedTopCandidateTriesNextOfferInTheSameResponse() = runBlocking {
        val solver = FakeSolver()
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path == "/iframe_api" -> respond(
                    "www.youtube.com/s/player/abc123DEF45/tv-player-ias.vflset/tv-player-ias.js",
                    HttpStatusCode.OK,
                )
                path.startsWith("/s/player/") -> respond("signatureTimestamp: 20000;", HttpStatusCode.OK)
                path.endsWith("/music/get_search_suggestions") -> respond(
                    """{"responseContext":{"visitorData":"VDtest"}}""",
                    HttpStatusCode.OK,
                    jsonHeaders(),
                )
                path.endsWith("/player") && request.headers["X-YouTube-Client-Name"] == "67" -> {
                    val top = """{"itag": 774, "mimeType": "audio/webm; codecs=\"opus\"", "signatureCipher": "sp=sig&s=BAD&url=https%3A%2F%2Frr1.googlevideo.com%2Fvideoplayback%3Fitag%3D774%26n%3Dabc", "contentLength": "1000", "averageBitrate": 256000, "approxDurationMs": "60000"}"""
                    respond(
                        playerJson(top, opusJson(251, bitrate = 160_000)),
                        HttpStatusCode.OK,
                        jsonHeaders(),
                    )
                }
                path.endsWith("/player") -> respond("", HttpStatusCode.InternalServerError)
                else -> respond("{}", HttpStatusCode.OK, jsonHeaders())
            }
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http, null, solver)
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val info = yt.stream("vidBadSig001", Quality.HIGH, AudioTier.HIGH)
            assertEquals(251, info.itag, "bad signature on 774 must fall through to the next ranked offer")
            assertTrue(solver.calls >= 1)
        } finally {
            http.close()
        }

        val untrusted = playerJson(
            audioJson(251, "audio/webm; codecs=\\\"opus\\\"", url = "https://evil.example/videoplayback?itag=251"),
            opusJson(251, bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&trusted=1"),
        )
        // Both entries use itag 251; the untrusted URL must be rejected and the trusted one chosen.
        val httpTrusted = HttpClient(guestEngine({ untrusted }, { untrusted }))
        try {
            val yt = InnerTube(httpTrusted)
            val info = yt.stream("vidUntrust01", Quality.AUTO, AudioTier.NORMAL)
            assertTrue(info.url.contains("trusted=1"))
        } finally {
            httpTrusted.close()
        }
    }

    @Test
    fun strictOfferValidationSkipsDrmMalformedAndVideoEntries() = runBlocking {
        val invalid = listOf(
            """{"itag": 251, "mimeType": "video/mp4; codecs=\"avc1.42E01E\"", "url": "https://rr1.googlevideo.com/v/1", "contentLength": "1000", "averageBitrate": 160000, "approxDurationMs": "60000"}""",
            """{"itag": 251, "mimeType": "audio/webm; codecs=\"opus\"", "url": "https://rr1.googlevideo.com/v/2", "contentLength": "1000", "averageBitrate": 160000, "drmParams": {"keySystem": "x"}, "approxDurationMs": "60000"}""",
            """{"itag": 251, "mimeType": "audio/webm; codecs=\"opus\"", "url": "https://rr1.googlevideo.com/v/3", "contentLength": "0", "averageBitrate": 160000, "approxDurationMs": "60000"}""",
            """{"itag": 250, "mimeType": "audio/webm; codecs=\"opus\"", "url": "https://rr1.googlevideo.com/v/4", "contentLength": "1000", "averageBitrate": 70000, "audioChannels": 3, "approxDurationMs": "60000"}""",
            """{"itag": 249, "mimeType": "audio/webm; codecs=\"opus\"", "url": "https://rr1.googlevideo.com/v/5", "contentLength": "1000", "averageBitrate": 50000, "indexRange": {"start": "0", "end": "9999"}, "approxDurationMs": "60000"}""",
            """{"itag": 251, "mimeType": "audio/webm; codecs=\"opus\"", "url": "https://rr1.googlevideo.com/v/6", "contentLength": "1000", "bitrate": 160000, "approxDurationMs": "-1"}""",
        )
        val response = playerJson(*invalid.toTypedArray(), opusJson(251, bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&ok=1"))
        val http = HttpClient(guestEngine({ response }, { response }))
        try {
            val yt = InnerTube(http)
            val info = yt.stream("vidStrict001", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(251, info.itag)
            assertTrue(info.url.contains("ok=1"))
        } finally {
            http.close()
        }

        val bitrateFallback = playerJson(
            """{"itag": 250, "mimeType": "audio/webm; codecs=\"opus\"", "url": "https://rr1.googlevideo.com/videoplayback?itag=250", "contentLength": "1000", "bitrate": 112000, "approxDurationMs": "60000"}""",
        )
        val httpBitrate = HttpClient(guestEngine({ bitrateFallback }, { bitrateFallback }))
        try {
            val yt = InnerTube(httpBitrate)
            val info = yt.stream("vidBitrate01", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(250, info.itag)
            assertEquals(112, info.kbps)
        } finally {
            httpBitrate.close()
        }
    }

    @Test
    fun sameLengthDifferentIdentityRefreshIsRejectedIncludingMarkerPresence() = runBlocking {
        var body = playerJson(opusJson(251, bitrate = 160_000, lastModified = "100"))
        val engine = guestEngine({ body }, { body })
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http)
            val first = yt.stream("vidIdentity1", Quality.AUTO, AudioTier.NORMAL)
            assertEquals("100", first.lastModified)
            assertEquals(1000, first.identity.contentLength)

            body = playerJson(opusJson(251, bitrate = 160_000, lastModified = "200"))
            val mismatch = runCatching {
                yt.stream("vidIdentity1", Quality.AUTO, AudioTier.NORMAL, sameFileAs = first)
            }
            assertTrue(mismatch.isFailure, "same length but a different version marker must not match the refresh identity")

            body = playerJson(opusJson(251, bitrate = 160_000, lastModified = null))
            val missingMarker = runCatching {
                yt.stream("vidIdentity1", Quality.AUTO, AudioTier.NORMAL, sameFileAs = first)
            }
            assertTrue(missingMarker.isFailure, "absence of a version marker is a different identity")

            body = playerJson(opusJson(251, bitrate = 160_000, lastModified = "   "))
            val blankMarker = runCatching {
                yt.stream("vidIdentity1", Quality.AUTO, AudioTier.NORMAL, sameFileAs = first)
            }
            assertTrue(blankMarker.isFailure, "a blank supplied version marker is malformed, not absent")

            body = playerJson(opusJson(251, bitrate = 160_000, lastModified = "100"))
            val refreshed = yt.stream("vidIdentity1", Quality.AUTO, AudioTier.NORMAL, sameFileAs = first)
            assertEquals(first.identity, refreshed.identity)
        } finally {
            http.close()
        }
    }

    @Test
    fun contradictoryOfferMetadataRejectsBadOffersAloneAndAheadOfFallback() = runBlocking {
        val fallback250 = opusJson(
            250,
            bitrate = 80_000,
            url = "https://rr1.googlevideo.com/videoplayback?itag=250&fallback=1",
        )
        val fallback140 = audioJson(
            140,
            "audio/mp4; codecs=\\\"mp4a.40.2\\\"",
            bitrate = 128_000,
            sampleRate = 44_100,
            channels = 2,
            url = "https://rr1.googlevideo.com/videoplayback?itag=140&fallback=1",
        )
        data class BadOffer(val label: String, val offer: String, val fallback: String, val fallbackItag: Int)
        val badOffers = listOf(
            BadOffer(
                "reversed-range",
                audioJson(
                    251,
                    "audio/webm; codecs=\\\"opus\\\"",
                    bitrate = 160_000,
                    url = "https://rr1.googlevideo.com/videoplayback?itag=251&bad=range",
                    extra = ", \"indexRange\": {\"start\": \"500\", \"end\": \"99\"}",
                ),
                fallback250,
                250,
            ),
            BadOffer(
                "aac-lc-96khz",
                audioJson(
                    141,
                    "audio/mp4; codecs=\\\"mp4a.40.2\\\"",
                    bitrate = 256_000,
                    sampleRate = 96_000,
                    channels = 2,
                    url = "https://rr1.googlevideo.com/videoplayback?itag=141&bad=sr",
                ),
                fallback140,
                140,
            ),
            BadOffer(
                "blank-version",
                opusJson(
                    251,
                    bitrate = 160_000,
                    lastModified = "",
                    url = "https://rr1.googlevideo.com/videoplayback?itag=251&bad=version",
                ),
                fallback250,
                250,
            ),
            BadOffer(
                "drm-families-nonempty",
                audioJson(
                    251,
                    "audio/webm; codecs=\\\"opus\\\"",
                    bitrate = 160_000,
                    url = "https://rr1.googlevideo.com/videoplayback?itag=251&bad=drm",
                    extra = ", \"drmFamilies\": [\"com.widevine.alpha\"]",
                ),
                fallback250,
                250,
            ),
            BadOffer(
                "drm-families-malformed",
                audioJson(
                    251,
                    "audio/webm; codecs=\\\"opus\\\"",
                    bitrate = 160_000,
                    url = "https://rr1.googlevideo.com/videoplayback?itag=251&bad=drm2",
                    extra = ", \"drmFamilies\": \"widevine\"",
                ),
                fallback250,
                250,
            ),
            BadOffer(
                "encrypted-string-false",
                audioJson(
                    251,
                    "audio/webm; codecs=\\\"opus\\\"",
                    bitrate = 160_000,
                    url = "https://rr1.googlevideo.com/videoplayback?itag=251&bad=enc",
                    extra = ", \"encrypted\": \"false\"",
                ),
                fallback250,
                250,
            ),
            BadOffer(
                "encrypted-true",
                audioJson(
                    251,
                    "audio/webm; codecs=\\\"opus\\\"",
                    bitrate = 160_000,
                    url = "https://rr1.googlevideo.com/videoplayback?itag=251&bad=enc2",
                    extra = ", \"encrypted\": true",
                ),
                fallback250,
                250,
            ),
        )
        for (bad in badOffers) {
            val alone = responseWith(formats = listOf(bad.offer))
            val httpAlone = HttpClient(guestEngine({ alone }, { alone }))
            try {
                val yt = InnerTube(httpAlone)
                yt.nowMs = { 1_700_000_000_000L }
                yt.setStreamSupport(StreamSupport(aacLc = true))
                assertTrue(
                    runCatching { yt.stream("vidBadMeta01", Quality.HIGH, AudioTier.HIGH) }.isFailure,
                    "${bad.label} alone must not resolve",
                )
            } finally {
                httpAlone.close()
            }

            val withFallback = responseWith(formats = listOf(bad.offer, bad.fallback))
            val httpFallback = HttpClient(guestEngine({ withFallback }, { null }))
            try {
                val yt = InnerTube(httpFallback)
                yt.nowMs = { 1_700_000_000_000L }
                yt.setStreamSupport(StreamSupport(aacLc = true))
                val info = yt.stream("vidBadMeta02", Quality.HIGH, AudioTier.HIGH)
                assertEquals(bad.fallbackItag, info.itag, "${bad.label} must fall through to the usable fallback")
            } finally {
                httpFallback.close()
            }
        }

        // Boolean encrypted=false and an empty drmFamilies list are not protection signals.
        val encryptedFalse = responseWith(
            formats = listOf(
                audioJson(
                    251,
                    "audio/webm; codecs=\\\"opus\\\"",
                    bitrate = 160_000,
                    url = "https://rr1.googlevideo.com/videoplayback?itag=251&encrypted=false",
                    extra = ", \"encrypted\": false, \"drmFamilies\": []",
                ),
            ),
        )
        val httpEncryptedFalse = HttpClient(guestEngine({ encryptedFalse }, { null }))
        try {
            val yt = InnerTube(httpEncryptedFalse)
            yt.nowMs = { 1_700_000_000_000L }
            val info = yt.stream("vidBadMeta03", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(251, info.itag, "encrypted=false must not reject the offer by presence")
        } finally {
            httpEncryptedFalse.close()
        }
    }

    @Test
    fun malformedReturnedVideoIdIsSharedBetweenResolutionAndEvidence() = runBlocking {
        for (badId in listOf("12345", """{"id":"vidIdCheck01"}""")) {
            val malformedAuthResponse = """{"playabilityStatus":{"status":"OK"},"streamingData":{"expiresInSeconds":"21600","adaptiveFormats":[${aacJson(141, bitrate = 256_000)}]},"videoDetails":{"lengthSeconds":"60","videoId":$badId}}"""
            val guestResponse = playerJson(opusJson(251, bitrate = 160_000))
            val engine = recordedEngine { client, _, _ ->
                when (client) {
                    "67", "7" -> malformedAuthResponse
                    "101", "28" -> guestResponse
                    else -> null
                }
            }
            val http = HttpClient(engine)
            try {
                val yt = InnerTube(http, null, FakeSolver())
                yt.nowMs = { 1_700_000_000_000L }
                yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
                val info = yt.stream("vidIdCheck01", Quality.HIGH, AudioTier.HIGH)
                assertEquals("VISIONOS", info.client)
                assertEquals(251, info.itag)
                assertNull(yt.premiumState.value, "malformed numeric/object video id must not prove Premium")
            } finally {
                http.close()
            }
        }
    }

    @Test
    fun recoverySeamReordersToAacOnlyAfterTwoDistinctFailedWebmIdentities() = runBlocking {
        val response = playerJson(
            opusJson(251, bitrate = 160_000, lastModified = "new"),
            aacJson(140, bitrate = 128_000, lastModified = "aac1"),
        )
        val http = HttpClient(guestEngine({ response }, { response }))
        try {
            val yt = InnerTube(http)
            yt.setStreamSupport(StreamSupport(aacLc = true))
            val normal = yt.stream("vidRecovery1", Quality.AUTO, AudioTier.HIGH)
            assertEquals(251, normal.itag, "initial ranking never prefers AAC over WebM")

            val failed1 = FileIdentity("vidRecovery1", 251, "opus", "webm", "", 999, 0, "old1")
            val oneExcluded = yt.stream("vidRecovery1", Quality.AUTO, AudioTier.HIGH, exclude = setOf(failed1))
            assertEquals(251, oneExcluded.itag, "the first exclusion keeps normal ranking")

            val failed2 = FileIdentity("vidRecovery1", 251, "opus", "webm", "", 998, 0, "old2")
            assertNotEquals(failed1, failed2)
            val recovered = yt.stream(
                "vidRecovery1",
                Quality.AUTO,
                AudioTier.HIGH,
                exclude = setOf(failed1, failed2),
            )
            assertEquals(140, recovered.itag, "two distinct failed WebM identities try the ordered AAC group first")
        } finally {
            http.close()
        }

        val httpNoAac = HttpClient(guestEngine({ response }, { response }))
        try {
            val yt = InnerTube(httpNoAac)
            val failed1 = FileIdentity("vidRecovery2", 251, "opus", "webm", "", 999, 0, "old1")
            val failed2 = FileIdentity("vidRecovery2", 251, "opus", "webm", "", 998, 0, "old2")
            val result = yt.stream(
                "vidRecovery2",
                Quality.AUTO,
                AudioTier.HIGH,
                exclude = setOf(failed1, failed2),
            )
            assertEquals(251, result.itag, "AAC stays out when MF support is disabled")
        } finally {
            httpNoAac.close()
        }
    }

    @Test
    fun supportInvalidationCacheAndInvalidateStreamIdentityMatching() = runBlocking {
        var requests = 0
        val engine = guestEngine(
            visionos = {
                requests++
                playerJson(opusJson(251, bitrate = 160_000, lastModified = "v1"))
            },
            androidVr = { playerJson(opusJson(251, bitrate = 160_000, lastModified = "v1")) },
        )
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http)
            val first = yt.stream("vidSupport001", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(1, requests)
            assertEquals(first, yt.stream("vidSupport001", Quality.AUTO, AudioTier.NORMAL))
            assertEquals(1, requests)

            // A same-length identity with another version marker does not invalidate the cached stream.
            val otherMarker = first.identity.copy(lastModified = "different")
            yt.invalidateStream(otherMarker)
            assertEquals(first, yt.stream("vidSupport001", Quality.AUTO, AudioTier.NORMAL))
            assertEquals(1, requests)

            yt.invalidateStream(first.identity)
            val afterInvalidate = yt.stream("vidSupport001", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(first.identity, afterInvalidate.identity)
            assertEquals(2, requests)

            // Support true -> false -> true invalidates cached visibility each time; repeating the same value does not.
            yt.setStreamSupport(StreamSupport(aacLc = true))
            yt.stream("vidSupport001", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(3, requests)
            yt.setStreamSupport(StreamSupport(aacLc = true))
            yt.stream("vidSupport001", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(3, requests, "setting identical support must keep the cache")

            yt.setStreamSupport(StreamSupport(aacLc = false))
            yt.stream("vidSupport001", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(4, requests, "true -> false invalidates the cache")

            yt.setStreamSupport(StreamSupport(aacLc = true))
            yt.stream("vidSupport001", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(5, requests, "false -> true invalidates the cache")
        } finally {
            http.close()
        }
    }

    @Test
    fun policyExclusionAndIdentityMismatchAreNeutralForClientHealth() = runBlocking {
        var visionosPolicy = 0
        val policyEngine = guestEngine(
            visionos = {
                visionosPolicy++
                playerJson(aacJson(140, bitrate = 128_000))
            },
            androidVr = { playerJson(opusJson(251, bitrate = 160_000)) },
        )
        val httpPolicy = HttpClient(policyEngine)
        try {
            val yt = InnerTube(httpPolicy)
            repeat(4) { i ->
                val info = yt.stream("vidHealth0$i", Quality.AUTO, AudioTier.NORMAL)
                assertEquals("ANDROID_VR", info.client)
            }
            assertEquals(4, visionosPolicy, "policy-excluded responses must not demote the client after three calls")
        } finally {
            httpPolicy.close()
        }

        var visionosRequests = 0
        val mismatchBody = playerJson(opusJson(251, bitrate = 160_000, lastModified = "other"))
        val matchBody = playerJson(opusJson(251, bitrate = 160_000, lastModified = "mine"))
        val mismatchEngine = guestEngine(
            visionos = {
                visionosRequests++
                if (visionosRequests == 1) matchBody else mismatchBody
            },
            androidVr = { matchBody },
        )
        val httpMismatch = HttpClient(mismatchEngine)
        try {
            val yt = InnerTube(httpMismatch)
            val first = yt.stream("vidHealth010", Quality.AUTO, AudioTier.NORMAL)
            assertEquals("mine", first.lastModified)
            repeat(4) {
                val refreshed = yt.stream(
                    "vidHealth010",
                    Quality.AUTO,
                    AudioTier.NORMAL,
                    sameFileAs = first,
                )
                assertEquals(first.identity, refreshed.identity)
            }
            assertEquals(5, visionosRequests, "identity mismatches must not demote the client")
        } finally {
            httpMismatch.close()
        }
    }

    @Test
    fun urlAndResponseDeadlinesRejectExpiredOffersWithCheckedArithmetic() = runBlocking {
        val now = 1_700_000_000_000L
        val pastSecond = now / 1000 - 5
        val live251 = opusJson(251, bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&live=1")
        val live250 = opusJson(250, bitrate = 80_000, url = "https://rr1.googlevideo.com/videoplayback?itag=250&live=1")

        // A past URL expire on the higher-ranked 251 must fall through to a live 250 in the same response.
        val expired251 = opusJson(
            251,
            bitrate = 160_000,
            url = "https://rr1.googlevideo.com/videoplayback?itag=251&expire=$pastSecond",
        )
        val http = HttpClient(guestEngine({ playerJson(expired251, live250) }, { null }))
        try {
            val yt = InnerTube(http)
            yt.nowMs = { now }
            val info = yt.stream("vidExpire01", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(250, info.itag)
            assertTrue(info.url.contains("live=1"))
            assertEquals(250, info.best?.itag)
        } finally {
            http.close()
        }

        // URL expire equal to now is rejected at the boundary.
        val equal251 = opusJson(
            251,
            bitrate = 160_000,
            url = "https://rr1.googlevideo.com/videoplayback?itag=251&expire=${now / 1000}",
        )
        val httpEqual = HttpClient(guestEngine({ playerJson(equal251, live250) }, { null }))
        try {
            val yt = InnerTube(httpEqual)
            yt.nowMs = { now }
            assertEquals(250, yt.stream("vidExpire02", Quality.AUTO, AudioTier.NORMAL).itag)
        } finally {
            httpEqual.close()
        }

        // Malformed URL expire values reject the offer instead of synthesizing a later deadline.
        for (bad in listOf("abc", "", "-1", "99999999999999999999")) {
            val bad251 = opusJson(
                251,
                bitrate = 160_000,
                url = "https://rr1.googlevideo.com/videoplayback?itag=251&expire=$bad",
            )
            val httpBad = HttpClient(guestEngine({ playerJson(bad251, live250) }, { null }))
            try {
                val yt = InnerTube(httpBad)
                yt.nowMs = { now }
                val info = yt.stream("vidExpire03", Quality.AUTO, AudioTier.NORMAL)
                assertEquals(250, info.itag, "malformed expire '$bad' must reject 251")
            } finally {
                httpBad.close()
            }
        }

        // ExpiresInSeconds zero/malformed/overflow rejects the response's offers and keeps trying later clients.
        for (badExpires in listOf("0", "abc", "-5", "99999999999999999999")) {
            var visionosRequests = 0
            var androidRequests = 0
            val engine = guestEngine(
                visionos = {
                    visionosRequests++
                    responseWith(expires = badExpires, formats = listOf(live251))
                },
                androidVr = {
                    androidRequests++
                    responseWith(
                        expires = "21600",
                        formats = listOf(
                            opusJson(251, bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&android=1"),
                        ),
                    )
                },
            )
            val httpBadExpiry = HttpClient(engine)
            try {
                val yt = InnerTube(httpBadExpiry)
                yt.nowMs = { now }
                val info = yt.stream("vidExpire04", Quality.AUTO, AudioTier.NORMAL)
                assertEquals("ANDROID_VR", info.client, "malformed response expiry '$badExpires' must not stop the loop")
                assertEquals(1, visionosRequests)
                assertEquals(1, androidRequests)
            } finally {
                httpBadExpiry.close()
            }
        }

        // The earlier of URL and response expiry wins.
        val shortResponse = responseWith(expires = "100", formats = listOf(live251))
        val httpShortResp = HttpClient(guestEngine({ shortResponse }, { null }))
        try {
            val yt = InnerTube(httpShortResp)
            yt.nowMs = { now }
            val info = yt.stream("vidExpire05", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(now + 100_000L, info.expiresAtMs, "response relative expiry is measured from response time")
        } finally {
            httpShortResp.close()
        }
        val urlExpired = opusJson(
            251,
            bitrate = 160_000,
            url = "https://rr1.googlevideo.com/videoplayback?itag=251&expire=${now / 1000 + 120}",
        )
        val longResponse = responseWith(expires = "21600", formats = listOf(urlExpired))
        val httpUrlFirst = HttpClient(guestEngine({ longResponse }, { null }))
        try {
            val yt = InnerTube(httpUrlFirst)
            yt.nowMs = { now }
            val info = yt.stream("vidExpire06", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(now + 120_000L, info.expiresAtMs, "URL expire earlier than response expiry wins")
        } finally {
            httpUrlFirst.close()
        }

        // The response time is captured before solving; a slow solver must not extend the deadline.
        var advancingNow = now
        val solver = ConfigurableSolver(
            onSolve = { advancingNow += 5_000L },
            answer = { _, sigs ->
                val map = sigs.associateWith { "SOLVED_RT" }
                emptyMap<String, String>() to map
            },
        )
        val cipherUrl = "https://rr1.googlevideo.com/videoplayback?itag=774&rt=1"
        val cipherResponse = responseWith(
            expires = "100",
            formats = listOf(cipherOfferJson(774, "audio/webm; codecs=\"opus\"", cipherFor("CHAL_RT", cipherUrl), bitrate = 256_000)),
        )
        val httpSlowSolve = HttpClient(
            recordedEngine { _, _, _ -> cipherResponse },
        )
        try {
            val yt = InnerTube(httpSlowSolve, null, solver)
            yt.nowMs = { advancingNow }
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val info = yt.stream("vidExpire07", Quality.HIGH, AudioTier.HIGH)
            assertEquals(774, info.itag)
            assertEquals(now + 100_000L, info.expiresAtMs, "relative expiry must be based on response receipt, not solve time")
            assertTrue(solver.calls >= 1)
        } finally {
            httpSlowSolve.close()
        }
    }

    @Test
    fun adAvailabilityAndInitiallyLiveFallbackExpiryAreRechecked() = runBlocking {
        val now = 1_700_000_000_000L
        val live251 = opusJson(251, bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&live=1")

        // Expiry at ad availability is rejected; a later client provides the fallback.
        val expiresAtAd = responseWith(expires = "5", adPlacements = adPlacement(5_000L), formats = listOf(live251))
        val androidLive = responseWith(
            expires = "21600",
            formats = listOf(opusJson(251, bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&android=1")),
        )
        val httpAd = HttpClient(guestEngine({ expiresAtAd }, { androidLive }))
        try {
            val yt = InnerTube(httpAd)
            yt.nowMs = { now }
            val info = yt.stream("vidAdExp001", Quality.AUTO, AudioTier.NORMAL)
            assertEquals("ANDROID_VR", info.client)
        } finally {
            httpAd.close()
        }

        // One second after the ad wait is live and keeps the winning response's availability/expiry.
        val afterAd = responseWith(expires = "6", adPlacements = adPlacement(5_000L), formats = listOf(live251))
        val httpAfterAd = HttpClient(guestEngine({ afterAd }, { null }))
        try {
            val yt = InnerTube(httpAfterAd)
            yt.nowMs = { now }
            val info = yt.stream("vidAdExp002", Quality.AUTO, AudioTier.NORMAL)
            assertEquals("VISIONOS", info.client)
            assertEquals(now + 5_000L, info.availableAtMs)
            assertEquals(now + 6_000L, info.expiresAtMs)
        } finally {
            httpAfterAd.close()
        }

        // An initially live 251 fallback expires while the later client is resolving; a live 250 wins instead.
        var currentNow = now
        val earlier251 = opusJson(
            251,
            bitrate = 160_000,
            url = "https://rr1.googlevideo.com/videoplayback?itag=251&expire=${now / 1000 + 10}",
        )
        val later250 = opusJson(250, bitrate = 80_000, url = "https://rr1.googlevideo.com/videoplayback?itag=250&later=1")
        val engine = recordedEngine { client, _, _ ->
            when (client) {
                "101" -> playerJson(earlier251)
                "28" -> {
                    currentNow = now + 20_000L
                    playerJson(later250)
                }
                else -> null
            }
        }
        val httpFallback = HttpClient(engine)
        try {
            val yt = InnerTube(httpFallback)
            yt.nowMs = { currentNow }
            val info = yt.stream("vidFallExp01", Quality.AUTO, AudioTier.HIGH)
            assertEquals(250, info.itag, "expired retained fallback must not be returned")
            assertTrue(info.url.contains("later=1"))
        } finally {
            httpFallback.close()
        }

        // If no live fallback remains after the clock advances, resolution fails instead of returning the expired URL.
        var failingNow = now
        val failingEngine = recordedEngine { client, _, _ ->
            when (client) {
                "101" -> playerJson(earlier251)
                "28" -> {
                    failingNow = now + 20_000L
                    null
                }
                else -> null
            }
        }
        val httpFallbackFail = HttpClient(failingEngine)
        try {
            val yt = InnerTube(httpFallbackFail)
            yt.nowMs = { failingNow }
            assertTrue(runCatching { yt.stream("vidFallExp02", Quality.AUTO, AudioTier.HIGH) }.isFailure)
        } finally {
            httpFallbackFail.close()
        }
    }

    @Test
    fun signatureCipherRequiresNonblankSolvedSignatureAndNormalizesBlankSourceFields() = runBlocking {
        // Missing solver: a guest cipher containing s must never return the bare embedded URL; direct 250 wins.
        val cipherUrl = "https://rr1.googlevideo.com/videoplayback?itag=251&sigreq=1"
        val cipher251 = cipherOfferJson(
            251,
            "audio/webm; codecs=\"opus\"",
            cipherFor("CHAL_G", cipherUrl),
            bitrate = 160_000,
        )
        val direct250 = opusJson(250, bitrate = 80_000, url = "https://rr1.googlevideo.com/videoplayback?itag=250&direct=1")
        val httpNoSolver = HttpClient(guestEngine({ playerJson(cipher251, direct250) }, { null }))
        try {
            val yt = InnerTube(httpNoSolver)
            val info = yt.stream("vidSigReq001", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(250, info.itag, "unsolved cipher must fall through to the direct offer")
            assertTrue(info.url.contains("direct=1"))
            assertFalse(info.url.contains("sigreq=1"))
        } finally {
            httpNoSolver.close()
        }

        val httpOnlyCipher = HttpClient(guestEngine({ playerJson(cipher251) }, { null }))
        try {
            val outcome = runCatching { InnerTube(httpOnlyCipher).stream("vidSigReq002", Quality.AUTO, AudioTier.NORMAL) }
            assertTrue(outcome.isFailure)
            val text = outcome.exceptionOrNull()?.message.orEmpty()
            assertFalse(text.contains("sigreq=1"))
            assertFalse(text.contains("CHAL_G"))
        } finally {
            httpOnlyCipher.close()
        }

        // Blank solver result fails the required signature and falls through to a direct offer.
        val blankSolver = ConfigurableSolver(
            answer = { _, sigs -> emptyMap<String, String>() to sigs.associateWith { "   " } },
        )
        val blankUrl = "https://rr1.googlevideo.com/videoplayback?itag=251&blank=1"
        val blankResponse = responseWith(
            formats = listOf(
                cipherOfferJson(251, "audio/webm; codecs=\"opus\"", cipherFor("CHAL_BLANK", blankUrl), bitrate = 160_000),
                direct250,
            ),
        )
        val httpBlank = HttpClient(recordedEngine { client, _, _ -> if (client == "67") blankResponse else null })
        try {
            val yt = InnerTube(httpBlank, null, blankSolver)
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val info = yt.stream("vidSigReq003", Quality.HIGH, AudioTier.HIGH)
            assertEquals(250, info.itag)
            assertTrue(info.url.contains("direct=1"))
            assertEquals(1, blankSolver.calls)
        } finally {
            httpBlank.close()
        }

        // A nonblank solved signature resolves the cipher.
        val validSolver = ConfigurableSolver(
            answer = { _, sigs -> emptyMap<String, String>() to sigs.associateWith { "SOLVED_V" } },
        )
        val validUrl = "https://rr1.googlevideo.com/videoplayback?itag=774&valid=1"
        val validResponse = responseWith(
            formats = listOf(cipherOfferJson(774, "audio/webm; codecs=\"opus\"", cipherFor("CHAL_V", validUrl), bitrate = 256_000)),
        )
        val httpValid = HttpClient(recordedEngine { client, _, _ -> if (client == "67") validResponse else null })
        try {
            val yt = InnerTube(httpValid, null, validSolver)
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val info = yt.stream("vidSigReq004", Quality.HIGH, AudioTier.HIGH)
            assertEquals(774, info.itag)
            assertTrue(info.url.contains("SOLVED_V"))
            assertEquals(1, validSolver.calls)
        } finally {
            httpValid.close()
        }

        // Blank direct URL with a valid cipher uses the cipher consistently in parsing and solving.
        val blankDirectUrl = "https://rr1.googlevideo.com/videoplayback?itag=774&blankdirect=1"
        val blankDirectOffer = """{"itag":774,"mimeType":"audio/webm; codecs=\"opus\"","url":"   ","signatureCipher":"${cipherFor("CHAL_BD", blankDirectUrl)}","contentLength":"1000","averageBitrate":256000,"approxDurationMs":"60000"}"""
        val solverBlankDirect = ConfigurableSolver(
            answer = { _, sigs -> emptyMap<String, String>() to sigs.associateWith { "SOLVED_BD" } },
        )
        val httpBlankDirect = HttpClient(
            recordedEngine { client, _, _ -> if (client == "67") responseWith(formats = listOf(blankDirectOffer)) else null },
        )
        try {
            val yt = InnerTube(httpBlankDirect, null, solverBlankDirect)
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val info = yt.stream("vidSigReq005", Quality.HIGH, AudioTier.HIGH)
            assertEquals(774, info.itag)
            assertTrue(info.url.contains("SOLVED_BD"))
        } finally {
            httpBlankDirect.close()
        }

        // Blank signatureCipher with a valid cipher field falls back to the cipher in both paths.
        val cipherFieldUrl = "https://rr1.googlevideo.com/videoplayback?itag=774&cipherfield=1"
        val blankSigOffer = """{"itag":774,"mimeType":"audio/webm; codecs=\"opus\"","signatureCipher":"   ","cipher":"${cipherFor("CHAL_CF", cipherFieldUrl)}","contentLength":"1000","averageBitrate":256000,"approxDurationMs":"60000"}"""
        val solverBlankSig = ConfigurableSolver(
            answer = { _, sigs -> emptyMap<String, String>() to sigs.associateWith { "SOLVED_CF" } },
        )
        val httpBlankSig = HttpClient(
            recordedEngine { client, _, _ -> if (client == "67") responseWith(formats = listOf(blankSigOffer)) else null },
        )
        try {
            val yt = InnerTube(httpBlankSig, null, solverBlankSig)
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val info = yt.stream("vidSigReq006", Quality.HIGH, AudioTier.HIGH)
            assertEquals(774, info.itag)
            assertTrue(info.url.contains("SOLVED_CF"))
        } finally {
            httpBlankSig.close()
        }

        // Authenticated offer evidence from a structurally valid cipher does not depend on solving it.
        val evidenceUrl = "https://rr1.googlevideo.com/videoplayback?itag=141&evidence=1"
        val evidenceResponse = responseWith(
            formats = listOf(
                opusJson(251, bitrate = 256_000),
                cipherOfferJson(
                    141,
                    "audio/mp4; codecs=\"mp4a.40.2\"",
                    cipherFor("CHAL_EV", evidenceUrl),
                    bitrate = 256_000,
                    extra = ", \"audioSampleRate\": \"44100\", \"audioChannels\": 2",
                ),
            ),
        )
        val neverSolves = ConfigurableSolver()
        val httpEvidence = HttpClient(recordedEngine { _, _, _ -> evidenceResponse })
        try {
            val yt = InnerTube(httpEvidence, null, neverSolves)
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            yt.setStreamSupport(StreamSupport(aacLc = true))
            val info = yt.stream("vidSigReq007", Quality.HIGH, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertEquals(true, yt.premiumState.value, "valid cipher offer evidence must survive without solving")
            assertEquals(0, neverSolves.calls)
        } finally {
            httpEvidence.close()
        }
    }

    @Test
    fun heldAacOwnerCompletesAfterRevokeWhileRevisionChangesAndReplacementOwnsCache() = runBlocking {
        val oldStarted = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        val replacementStarted = CompletableDeferred<Unit>()
        val releaseReplacement = CompletableDeferred<Unit>()
        var visionosCount = 0
        var androidCount = 0
        val oldOffer = audioJson(
            140,
            "audio/mp4; codecs=\\\"mp4a.40.2\\\"",
            bitrate = 128_000,
            sampleRate = 44_100,
            channels = 2,
            url = "https://rr1.googlevideo.com/videoplayback?itag=140&old=1",
        )
        val newOffer = opusJson(
            774,
            bitrate = 256_000,
            url = "https://rr1.googlevideo.com/videoplayback?itag=774&new=1",
        )
        val engine = recordedEngine { client, _, _ ->
            when (client) {
                "101" -> {
                    visionosCount++
                    when (visionosCount) {
                        1 -> {
                            oldStarted.complete(Unit)
                            releaseOld.await()
                            playerJson(oldOffer)
                        }
                        2 -> {
                            replacementStarted.complete(Unit)
                            releaseReplacement.await()
                            playerJson(newOffer)
                        }
                        else -> playerJson(newOffer)
                    }
                }
                "28" -> {
                    androidCount++
                    null
                }
                else -> null
            }
        }
        val http = HttpClient(engine)
        val manual = ManualDispatcher()
        try {
            val yt = InnerTube(http)
            assertEquals(0L, yt.streamSupportRevision)
            yt.setStreamSupport(StreamSupport(aacLc = true))
            assertEquals(1L, yt.streamSupportRevision)
            val old = async { yt.stream("vidSupportRv1", Quality.HIGH, AudioTier.HIGH) }
            withTimeout(2_000) { oldStarted.await() }

            // A same-value setter leaves the revision untouched; revoking advances it monotonically.
            yt.setStreamSupport(StreamSupport(aacLc = true))
            assertEquals(1L, yt.streamSupportRevision)
            yt.setStreamSupport(StreamSupport(aacLc = false))
            assertEquals(2L, yt.streamSupportRevision)
            yt.setStreamSupport(StreamSupport(aacLc = false))
            assertEquals(2L, yt.streamSupportRevision)
            assertEquals(0L, yt.catalogGeneration)

            val replacement = async { yt.stream("vidSupportRv1", Quality.HIGH, AudioTier.HIGH) }
            withTimeout(2_000) { replacementStarted.await() }
            releaseOld.complete(Unit)
            val oldInfo = withTimeout(2_000) { old.await() }
            assertEquals(140, oldInfo.itag, "old owner keeps its completion contract after revocation")
            assertTrue(oldInfo.url.contains("old=1"))

            val third = async(manual) { yt.stream("vidSupportRv1", Quality.HIGH, AudioTier.HIGH) }
            manual.runOne()
            assertFalse(third.isCompleted, "third caller must wait on the replacement")
            assertEquals(2, visionosCount, "third caller must join the replacement instead of requesting again")
            releaseReplacement.complete(Unit)
            val replacementInfo = withTimeout(2_000) { replacement.await() }
            manual.pumpUntil(third)
            val thirdInfo = withTimeout(2_000) { third.await() }
            assertEquals(774, replacementInfo.itag)
            assertTrue(replacementInfo.url.contains("new=1"))
            assertEquals(replacementInfo, thirdInfo)
            assertNotEquals(oldInfo.identity, replacementInfo.identity)

            val cached = yt.stream("vidSupportRv1", Quality.HIGH, AudioTier.HIGH)
            assertEquals(replacementInfo, cached)
            assertEquals(2, visionosCount, "only the replacement's distinct URL is cached")
            assertEquals(1, androidCount)
        } finally {
            manual.close()
            http.close()
        }
    }

    @Test
    fun invalidateDuringResolveFencesOldOwnerAndKeepsReplacementFlight() = runBlocking {
        val oldStarted = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        val replacementStarted = CompletableDeferred<Unit>()
        val releaseReplacement = CompletableDeferred<Unit>()
        var visionosCount = 0
        val oldUrl = "https://rr1.googlevideo.com/videoplayback?itag=251&old=1"
        val newUrl = "https://rr1.googlevideo.com/videoplayback?itag=251&new=1"
        val engine = recordedEngine { client, _, _ ->
            if (client != "101") return@recordedEngine null
            visionosCount++
            when (visionosCount) {
                1 -> {
                    oldStarted.complete(Unit)
                    releaseOld.await()
                    playerJson(opusJson(251, bitrate = 160_000, url = oldUrl))
                }
                2 -> {
                    replacementStarted.complete(Unit)
                    releaseReplacement.await()
                    playerJson(opusJson(251, bitrate = 160_000, url = newUrl))
                }
                else -> playerJson(opusJson(251, bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&extra=1"))
            }
        }
        val http = HttpClient(engine)
        val manual = ManualDispatcher()
        try {
            val yt = InnerTube(http)
            yt.nowMs = { 1_700_000_000_000L }
            val old = async { yt.stream("vidHoldInv01", Quality.AUTO, AudioTier.NORMAL) }
            withTimeout(2_000) { oldStarted.await() }
            yt.invalidateStream(FileIdentity("vidHoldInv01", 251, "opus", "webm", "", 1000, 0, null))

            val replacement = async { yt.stream("vidHoldInv01", Quality.AUTO, AudioTier.NORMAL) }
            withTimeout(2_000) { replacementStarted.await() }
            releaseOld.complete(Unit)
            val oldInfo = withTimeout(2_000) { old.await() }
            assertTrue(oldInfo.url.contains("old=1"), "old owner still completes with its own result")

            val third = async(manual) { yt.stream("vidHoldInv01", Quality.AUTO, AudioTier.NORMAL) }
            manual.runOne()
            assertFalse(third.isCompleted, "third caller must wait on the replacement")
            assertEquals(2, visionosCount, "third caller joins the in-flight replacement")
            releaseReplacement.complete(Unit)
            val replacementInfo = withTimeout(2_000) { replacement.await() }
            manual.pumpUntil(third)
            val thirdInfo = withTimeout(2_000) { third.await() }
            assertTrue(replacementInfo.url.contains("new=1"))
            assertEquals(replacementInfo, thirdInfo)

            val cached = yt.stream("vidHoldInv01", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(replacementInfo, cached)
            assertEquals(2, visionosCount, "invalidated old completion cannot fill or replace the cache")
        } finally {
            manual.close()
            http.close()
        }
    }

    @Test
    fun resolverBoundarySanitizesPlayabilityReasonsMalformedResponsesAndTransportErrors() = runBlocking {
        val reasonBody = """{"playabilityStatus":{"status":"UNPLAYABLE","reason":"$sentinel"},"videoDetails":{"lengthSeconds":"60"}}"""
        val httpReason = HttpClient(guestEngine({ reasonBody }, { reasonBody }))
        try {
            val yt = InnerTube(httpReason)
            val outcome = runCatching { yt.stream("vidH4Error01", Quality.AUTO, AudioTier.NORMAL) }
            assertTrue(outcome.isFailure)
            val e = outcome.exceptionOrNull()
            assertIs<InnerTubeException>(e)
            assertEquals("UNPLAYABLE", e.message)
            assertTrue(e.message.orEmpty().length <= 64)
            assertNull(e.cause)
            assertFalse(e.toString().contains(sentinel))
            assertFalse(e.toString().contains("rr1.googlevideo"))
            assertFalse(yt.playbackDiagnostics().contains(sentinel))
            val consumerText = e.message ?: e.toString()
            assertFalse(consumerText.contains(sentinel))
            assertFalse(consumerText.contains("https://"))
        } finally {
            httpReason.close()
        }

        val loginBody = """{"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"$sentinel"},"videoDetails":{"lengthSeconds":"60"}}"""
        val httpLogin = HttpClient(guestEngine({ loginBody }, { loginBody }))
        try {
            val yt = InnerTube(httpLogin)
            val outcome = runCatching { yt.stream("vidH4Error02", Quality.AUTO, AudioTier.NORMAL) }
            assertTrue(outcome.isFailure)
            val e = outcome.exceptionOrNull()
            assertIs<InnerTubeException>(e)
            assertTrue(e.loginRequired, "typed LOGIN_REQUIRED must be preserved")
            assertEquals("LOGIN_REQUIRED", e.playabilityStatus)
            assertEquals("LOGIN_REQUIRED", e.message)
            assertFalse(e.toString().contains(sentinel))
            assertFalse(yt.playbackDiagnostics().contains(sentinel))
        } finally {
            httpLogin.close()
        }

        val malformedResponse = """{"playabilityStatus":{"status":"OK"},"streamingData":{"adaptiveFormats":[{"x":"$sentinel"}]},"videoDetails":"$sentinel"}"""
        val httpMalformed = HttpClient(guestEngine({ malformedResponse }, { malformedResponse }))
        try {
            val yt = InnerTube(httpMalformed)
            val outcome = runCatching { yt.stream("vidH4Error03", Quality.AUTO, AudioTier.NORMAL) }
            assertTrue(outcome.isFailure)
            val e = outcome.exceptionOrNull()
            assertIs<InnerTubeException>(e)
            assertEquals("resolution_failed", e.message)
            assertFalse(e.toString().contains(sentinel))
            assertFalse(yt.playbackDiagnostics().contains(sentinel))
        } finally {
            httpMalformed.close()
        }

        val transportEngine = recordedEngine { _, _, _ -> throw IllegalStateException(sentinel) }
        val httpTransport = HttpClient(transportEngine)
        try {
            val yt = InnerTube(httpTransport)
            val outcome = runCatching { yt.stream("vidH4Error04", Quality.AUTO, AudioTier.NORMAL) }
            assertTrue(outcome.isFailure)
            val e = outcome.exceptionOrNull()
            assertIs<InnerTubeException>(e)
            assertEquals("resolution_failed", e.message)
            assertNull(e.cause)
            assertTrue(e.message.orEmpty().length <= 64)
            assertFalse(e.toString().contains(sentinel))
            assertFalse(e.toString().contains("rr1.googlevideo"))
            assertFalse(yt.playbackDiagnostics().contains(sentinel))
            val consumerText = e.message ?: e.toString()
            assertFalse(consumerText.contains(sentinel))
            assertFalse(consumerText.contains("https://"))
        } finally {
            httpTransport.close()
        }

        val truncated = "{\"playabilityStatus\":{\"status\":\"OK\"},\"streamingData\":{\"adaptiveFormats\":[{\"url\":\"$sentinel\""
        val httpTruncated = HttpClient(guestEngine({ truncated }, { truncated }))
        try {
            val yt = InnerTube(httpTruncated)
            val outcome = runCatching { yt.stream("vidH4Error05", Quality.AUTO, AudioTier.NORMAL) }
            assertTrue(outcome.isFailure)
            val e = outcome.exceptionOrNull()
            assertIs<InnerTubeException>(e)
            assertEquals("resolution_failed", e.message)
            assertNull(e.cause)
            assertFalse(e.toString().contains(sentinel))
            assertFalse(yt.playbackDiagnostics().contains(sentinel))
        } finally {
            httpTruncated.close()
        }
    }

    @Test
    fun staleWaitersValidateSuccessesAndFailuresAndExhaustWithTypedStaleOutcome() = runBlocking {
        val starts = List(3) { CompletableDeferred<Unit>() }
        val releases = List(3) { CompletableDeferred<Unit>() }
        var visionosCount = 0
        val engine = recordedEngine { client, _, _ ->
            if (client != "101") return@recordedEngine null
            val index = visionosCount
            visionosCount++
            if (index in starts.indices) {
                starts[index].complete(Unit)
                releases[index].await()
            }
            playerJson(
                opusJson(
                    251,
                    bitrate = 160_000,
                    url = "https://rr1.googlevideo.com/videoplayback?itag=251&req=${index + 1}",
                ),
            )
        }
        val http = HttpClient(engine)
        val manual = ManualDispatcher()
        try {
            val yt = InnerTube(http)
            yt.nowMs = { 1_700_000_000_000L }
            val dummy = FileIdentity("vidStale001", 251, "opus", "webm", "", 1000, 0, null)
            val owner1 = async { yt.stream("vidStale001", Quality.AUTO, AudioTier.NORMAL) }
            withTimeout(2_000) { starts[0].await() }
            val waiter = async(manual) { runCatching { yt.stream("vidStale001", Quality.AUTO, AudioTier.NORMAL) } }
            manual.runOne()
            assertFalse(waiter.isCompleted)
            yt.invalidateStream(dummy)
            val owner2 = async { yt.stream("vidStale001", Quality.AUTO, AudioTier.NORMAL) }
            withTimeout(2_000) { starts[1].await() }
            releases[0].complete(Unit)
            assertTrue(withTimeout(2_000) { owner1.await() }.url.contains("req=1"))
            manual.runOne()
            assertFalse(waiter.isCompleted)
            assertEquals(2, visionosCount)

            yt.invalidateStream(dummy)
            val owner3 = async { yt.stream("vidStale001", Quality.AUTO, AudioTier.NORMAL) }
            withTimeout(2_000) { starts[2].await() }
            releases[1].complete(Unit)
            assertTrue(withTimeout(2_000) { owner2.await() }.url.contains("req=2"))
            manual.runOne()
            assertFalse(waiter.isCompleted)
            assertEquals(3, visionosCount)

            yt.invalidateStream(dummy)
            releases[2].complete(Unit)
            assertTrue(withTimeout(2_000) { owner3.await() }.url.contains("req=3"))
            manual.pumpUntil(waiter)
            val waiterResult = withTimeout(2_000) { waiter.await() }
            assertTrue(waiterResult.isFailure)
            val stale = waiterResult.exceptionOrNull()
            assertIs<StreamStaleException>(stale)
            assertEquals("stream_stale", stale.message)
            assertEquals(3, visionosCount)
        } finally {
            manual.close()
            http.close()
        }
    }

    @Test
    fun staleFailureCompletionRetriesIntoReplacementFlightInSteadOfPropagating() = runBlocking {
        val oldStarted = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        val replacementStarted = CompletableDeferred<Unit>()
        val releaseReplacement = CompletableDeferred<Unit>()
        var visionosCount = 0
        val engine = recordedEngine { client, _, _ ->
            if (client != "101") return@recordedEngine null
            visionosCount++
            when (visionosCount) {
                1 -> {
                    oldStarted.complete(Unit)
                    releaseOld.await()
                    null
                }
                2 -> {
                    replacementStarted.complete(Unit)
                    releaseReplacement.await()
                    playerJson(
                        opusJson(
                            251,
                            bitrate = 160_000,
                            url = "https://rr1.googlevideo.com/videoplayback?itag=251&replacement=1",
                        ),
                    )
                }
                else -> null
            }
        }
        val http = HttpClient(engine)
        val manual = ManualDispatcher()
        try {
            val yt = InnerTube(http)
            yt.nowMs = { 1_700_000_000_000L }
            val dummy = FileIdentity("vidStale002", 251, "opus", "webm", "", 1000, 0, null)
            val old = async { runCatching { yt.stream("vidStale002", Quality.AUTO, AudioTier.NORMAL) } }
            withTimeout(2_000) { oldStarted.await() }
            val waiter = async(manual) { yt.stream("vidStale002", Quality.AUTO, AudioTier.NORMAL) }
            manual.runOne()
            assertFalse(waiter.isCompleted)
            yt.invalidateStream(dummy)
            val replacement = async { yt.stream("vidStale002", Quality.AUTO, AudioTier.NORMAL) }
            withTimeout(2_000) { replacementStarted.await() }
            releaseOld.complete(Unit)
            val oldResult = withTimeout(2_000) { old.await() }
            assertTrue(oldResult.isFailure)
            manual.runOne()
            assertFalse(waiter.isCompleted)
            assertEquals(2, visionosCount, "stale failure waiter joins the replacement instead of making another request")
            releaseReplacement.complete(Unit)
            val replacementInfo = withTimeout(2_000) { replacement.await() }
            manual.pumpUntil(waiter)
            val waiterInfo = withTimeout(2_000) { waiter.await() }
            assertTrue(replacementInfo.url.contains("replacement=1"))
            assertEquals(replacementInfo, waiterInfo)
            assertEquals(2, visionosCount)
        } finally {
            manual.close()
            http.close()
        }
    }

    @Test
    fun obsoleteOwnerHealthIsIgnoredAndThreeLiveFailuresStillDemote() = runBlocking {
        val oldStarted = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        var oldVisionosRequests = 0
        var androidRequests = 0
        val engine = recordedEngine { client, videoId, _ ->
            when (client) {
                "101" -> when {
                    videoId == "vidHlthOld01" -> {
                        oldVisionosRequests++
                        oldStarted.complete(Unit)
                        releaseOld.await()
                        playerJson(opusJson(251, bitrate = 160_000))
                    }
                    videoId.startsWith("vidHlthFail") -> null
                    else -> playerJson(opusJson(251, bitrate = 160_000))
                }
                "28" -> {
                    androidRequests++
                    playerJson(opusJson(251, bitrate = 160_000))
                }
                else -> null
            }
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http)
            yt.nowMs = { 1_700_000_000_000L }
            val old = async { yt.stream("vidHlthOld01", Quality.AUTO, AudioTier.NORMAL) }
            withTimeout(2_000) { oldStarted.await() }
            yt.setStreamSupport(StreamSupport(aacLc = true))

            repeat(2) { index ->
                val info = yt.stream("vidHlthFail${index + 1}", Quality.AUTO, AudioTier.NORMAL)
                assertEquals("ANDROID_VR", info.client)
            }
            // The old revision completes after the new generation's live failures; its late success must be ignored.
            releaseOld.complete(Unit)
            val oldInfo = withTimeout(2_000) { old.await() }
            assertEquals("VISIONOS", oldInfo.client)
            assertEquals(1, oldVisionosRequests)

            val third = yt.stream("vidHlthFail3", Quality.AUTO, AudioTier.NORMAL)
            assertEquals("ANDROID_VR", third.client)
            val androidBeforeCheck = androidRequests
            val after = yt.stream("vidHlthAfter", Quality.AUTO, AudioTier.NORMAL)
            assertEquals("ANDROID_VR", after.client)
            assertEquals(androidBeforeCheck + 1, androidRequests)
            assertTrue(yt.playbackDiagnostics().contains("VISIONOS: skipped (cooldown)"))
        } finally {
            http.close()
        }

        // Cookie-generation replacement has the same reverse-completion protection.
        val oldCookieStarted = CompletableDeferred<Unit>()
        val releaseOldCookie = CompletableDeferred<Unit>()
        val cookieEngine = recordedEngine { client, videoId, _ ->
            when (client) {
                "101" -> when {
                    videoId == "vidCookieOld" -> {
                        oldCookieStarted.complete(Unit)
                        releaseOldCookie.await()
                        playerJson(opusJson(251, bitrate = 160_000))
                    }
                    videoId.startsWith("vidCookieFai") -> null
                    else -> playerJson(opusJson(251, bitrate = 160_000))
                }
                "28" -> playerJson(opusJson(251, bitrate = 160_000))
                else -> null
            }
        }
        val httpCookie = HttpClient(cookieEngine)
        try {
            val yt = InnerTube(httpCookie)
            yt.nowMs = { 1_700_000_000_000L }
            val old = async { yt.stream("vidCookieOld", Quality.AUTO, AudioTier.NORMAL) }
            withTimeout(2_000) { oldCookieStarted.await() }
            yt.setCookie(null)
            repeat(2) { index ->
                assertEquals("ANDROID_VR", yt.stream("vidCookieFai$index", Quality.AUTO, AudioTier.NORMAL).client)
            }
            releaseOldCookie.complete(Unit)
            assertEquals("VISIONOS", withTimeout(2_000) { old.await() }.client)
            assertEquals("ANDROID_VR", yt.stream("vidCookieFai3", Quality.AUTO, AudioTier.NORMAL).client)
            assertEquals("ANDROID_VR", yt.stream("vidCookieAfter", Quality.AUTO, AudioTier.NORMAL).client)
            assertTrue(yt.playbackDiagnostics().contains("VISIONOS: skipped (cooldown)"))
        } finally {
            httpCookie.close()
        }
    }

    @Test
    fun identityInvalidationFencesDetachedOwnerHealthUpdates() = runBlocking {
        // A detached late success must not clear failure counts accumulated under the live scope.
        val oldStarted = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        var afterVisionosRequests = 0
        val successEngine = recordedEngine { client, videoId, _ ->
            when (client) {
                "101" -> when {
                    videoId == "vidInvOld001" -> {
                        oldStarted.complete(Unit)
                        releaseOld.await()
                        playerJson(opusJson(251, bitrate = 160_000))
                    }
                    videoId.startsWith("vidInvFail") -> null
                    videoId == "vidInvAfter1" -> {
                        afterVisionosRequests++
                        playerJson(opusJson(251, bitrate = 160_000))
                    }
                    else -> playerJson(opusJson(251, bitrate = 160_000))
                }
                "28" -> playerJson(opusJson(251, bitrate = 160_000))
                else -> null
            }
        }
        val httpSuccess = HttpClient(successEngine)
        try {
            val yt = InnerTube(httpSuccess)
            yt.nowMs = { 1_700_000_000_000L }
            repeat(2) { index ->
                assertEquals(
                    "ANDROID_VR",
                    yt.stream("vidInvFail${index + 1}", Quality.AUTO, AudioTier.NORMAL).client,
                )
            }
            val old = async { yt.stream("vidInvOld001", Quality.AUTO, AudioTier.NORMAL) }
            withTimeout(2_000) { oldStarted.await() }
            yt.invalidateStream(FileIdentity("vidInvOld001", 251, "opus", "webm", "", 1000, 0, null))
            releaseOld.complete(Unit)
            assertEquals("VISIONOS", withTimeout(2_000) { old.await() }.client)

            assertEquals("ANDROID_VR", yt.stream("vidInvFail3", Quality.AUTO, AudioTier.NORMAL).client)
            assertEquals("ANDROID_VR", yt.stream("vidInvAfter1", Quality.AUTO, AudioTier.NORMAL).client)
            assertEquals(0, afterVisionosRequests, "detached late success must not clear the demotion count")
            assertTrue(yt.playbackDiagnostics().contains("VISIONOS: skipped (cooldown)"))
        } finally {
            httpSuccess.close()
        }

        // A detached late failure must not count toward demotion.
        val oldFailStarted = CompletableDeferred<Unit>()
        val releaseOldFail = CompletableDeferred<Unit>()
        var checkVisionosRequests = 0
        val failureEngine = recordedEngine { client, videoId, _ ->
            when (client) {
                "101" -> when {
                    videoId == "vidInvFailOld" -> {
                        oldFailStarted.complete(Unit)
                        releaseOldFail.await()
                        null
                    }
                    videoId == "vidInvLive1" || videoId == "vidInvLive2" -> null
                    videoId == "vidInvCheck01" -> {
                        checkVisionosRequests++
                        playerJson(opusJson(251, bitrate = 160_000))
                    }
                    else -> playerJson(opusJson(251, bitrate = 160_000))
                }
                "28" -> if (videoId == "vidInvFailOld") null else playerJson(opusJson(251, bitrate = 160_000))
                else -> null
            }
        }
        val httpFailure = HttpClient(failureEngine)
        try {
            val yt = InnerTube(httpFailure)
            yt.nowMs = { 1_700_000_000_000L }
            assertEquals("ANDROID_VR", yt.stream("vidInvLive1", Quality.AUTO, AudioTier.NORMAL).client)
            val old = async { runCatching { yt.stream("vidInvFailOld", Quality.AUTO, AudioTier.NORMAL) } }
            withTimeout(2_000) { oldFailStarted.await() }
            yt.invalidateStream(FileIdentity("vidInvFailOld", 251, "opus", "webm", "", 1000, 0, null))
            releaseOldFail.complete(Unit)
            assertTrue(withTimeout(2_000) { old.await() }.isFailure)
            assertEquals("ANDROID_VR", yt.stream("vidInvLive2", Quality.AUTO, AudioTier.NORMAL).client)
            val check = yt.stream("vidInvCheck01", Quality.AUTO, AudioTier.NORMAL)
            assertEquals("VISIONOS", check.client, "only two live failures occurred; detached failure must not demote")
            assertEquals(1, checkVisionosRequests)
        } finally {
            httpFailure.close()
        }
    }

    @Test
    fun bestSeedsFromRecordedSuccessesSpendsBudgetOnlyOnUntriedAndTiesBreakToOpus() = runBlocking {
        // Review scenario: two 774 ciphers fail, ciphered 141 resolves, later 160 kbps 251 wins playback.
        // Best must reuse the recorded 141 success with zero extra solves/HTTP.
        val calls = mutableListOf<RecordedCall>()
        val solvedChallenges = mutableListOf<String>()
        val solver = ConfigurableSolver(
            answer = { _, sigs ->
                solvedChallenges += sigs
                val answers = sigs.filter { it == "CHAL_C" }.associateWith { "SOLVED_C" }
                emptyMap<String, String>() to answers
            },
        )
        val url774a = "https://rr1.googlevideo.com/videoplayback?itag=774&a=1"
        val url774b = "https://rr1.googlevideo.com/videoplayback?itag=774&b=2"
        val url141c = "https://rr1.googlevideo.com/videoplayback?itag=141&c=3"
        val webRemixResponse = responseWith(
            formats = listOf(
                cipherOfferJson(774, "audio/webm; codecs=\"opus\"", cipherFor("CHAL_A", url774a), bitrate = 256_000),
                cipherOfferJson(774, "audio/webm; codecs=\"opus\"", cipherFor("CHAL_B", url774b), bitrate = 256_000),
                cipherOfferJson(
                    141,
                    "audio/mp4; codecs=\"mp4a.40.2\"",
                    cipherFor("CHAL_C", url141c),
                    bitrate = 256_000,
                    extra = ", \"audioSampleRate\": \"44100\", \"audioChannels\": 2",
                ),
            ),
        )
        val visionosResponse = responseWith(
            formats = listOf(
                opusJson(251, bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&d=4"),
            ),
        )
        val scenarioEngine = recordedEngine(calls) { client, _, _ ->
            when (client) {
                "67" -> webRemixResponse
                "101" -> visionosResponse
                else -> null
            }
        }
        val httpScenario = HttpClient(scenarioEngine)
        try {
            val yt = InnerTube(httpScenario, null, solver)
            yt.nowMs = { 1_700_000_000_000L }
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            yt.setStreamSupport(StreamSupport(aacLc = true))
            val info = yt.stream("vidBestScen1", Quality.HIGH, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertEquals("VISIONOS", info.client)
            assertTrue(info.url.contains("d=4"))
            assertEquals(AudioFormat("aac", "mp4", 141, 256, 44_100, "lc"), info.best)
            assertEquals(3, solver.calls, "failed 774 solves and the solved 141 are not retried by best")
            assertEquals(listOf("CHAL_A", "CHAL_B", "CHAL_C"), solvedChallenges)
            assertEquals(calls.count { it.path.endsWith("/player") }, 4)
            assertEquals(
                listOf("67", "7", "101", "28"),
                calls.filter { it.path.endsWith("/player") }.mapNotNull { it.client },
            )
            assertEquals(7, calls.size, "best must not issue extra HTTP requests")
            assertEquals(true, yt.premiumState.value)
        } finally {
            httpScenario.close()
        }

        // Opus tie wins over AAC when both usable offers have equal bitrate.
        val httpTie = HttpClient(
            guestEngine(
                visionos = { playerJson(aacJson(141, bitrate = 160_000)) },
                androidVr = { playerJson(opusJson(251, bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&tie=1")) },
            ),
        )
        try {
            val yt = InnerTube(httpTie)
            yt.nowMs = { 1_700_000_000_000L }
            yt.setStreamSupport(StreamSupport(aacLc = true))
            val info = yt.stream("vidBestTie01", Quality.HIGH, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertEquals("ANDROID_VR", info.client)
            assertEquals(AudioFormat("opus", "webm", 251, 160, 0, ""), info.best)
        } finally {
            httpTie.close()
        }

        // Duplicate failing entries differing only in irrelevant JSON fields must not repeat solves.
        val duplicateUrl = "https://rr1.googlevideo.com/videoplayback?itag=774&dup=1"
        val duplicateOffers = (1..4).map { index ->
            cipherOfferJson(
                774,
                "audio/webm; codecs=\"opus\"",
                cipherFor("CHAL_DUP", duplicateUrl),
                bitrate = 256_000,
                extra = ", \"unusedField\": \"dup-$index\"",
            )
        }
        val duplicateResponse = responseWith(
            formats = duplicateOffers + opusJson(251, bitrate = 160_000),
        )
        val dupSolver = ConfigurableSolver()
        val httpDuplicate = HttpClient(
            recordedEngine { client, _, _ -> if (client == "67") duplicateResponse else null },
        )
        try {
            val yt = InnerTube(httpDuplicate, null, dupSolver)
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val info = yt.stream("vidBestDup01", Quality.HIGH, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertEquals(251, info.best?.itag)
            assertEquals(1, dupSolver.calls, "duplicate cipher entries share one playback solve")
        } finally {
            httpDuplicate.close()
        }

        // Extra best budget is spent on an untried contender and still avoids extra HTTP.
        val untriedCalls = mutableListOf<RecordedCall>()
        val untriedSolver = ConfigurableSolver(
            answer = { _, sigs ->
                emptyMap<String, String>() to sigs.associateWith { "SOLVED_U" }
            },
        )
        val untriedUrl = "https://rr1.googlevideo.com/videoplayback?itag=141&untried=1"
        val untriedResponse = responseWith(
            formats = listOf(
                opusJson(251, bitrate = 160_000),
                cipherOfferJson(
                    141,
                    "audio/mp4; codecs=\"mp4a.40.2\"",
                    cipherFor("CHAL_U", untriedUrl),
                    bitrate = 256_000,
                    extra = ", \"audioSampleRate\": \"44100\", \"audioChannels\": 2",
                ),
            ),
        )
        val httpUntried = HttpClient(
            recordedEngine(untriedCalls) { client, _, _ -> if (client == "67") untriedResponse else null },
        )
        try {
            val yt = InnerTube(httpUntried, null, untriedSolver)
            yt.nowMs = { 1_700_000_000_000L }
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            yt.setStreamSupport(StreamSupport(aacLc = true))
            val info = yt.stream("vidBestUntr1", Quality.HIGH, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertEquals(141, info.best?.itag)
            assertEquals(1, untriedSolver.calls)
            assertEquals(
                listOf("67", "7", "101", "28"),
                untriedCalls.filter { it.path.endsWith("/player") }.mapNotNull { it.client },
            )
            assertEquals(7, untriedCalls.size)
        } finally {
            httpUntried.close()
        }

        // Same identity with a different, untried bitrate is validated before becoming best.
        val now = 1_700_000_000_000L
        val live160 = audioJson(
            251,
            "audio/webm; codecs=\\\"opus\\\"",
            bitrate = 160_000,
            url = "https://rr1.googlevideo.com/videoplayback?itag=251&live160=1",
            lastModified = "v1",
        )
        val expired256 = audioJson(
            251,
            "audio/webm; codecs=\\\"opus\\\"",
            bitrate = 256_000,
            url = "https://rr1.googlevideo.com/videoplayback?itag=251&expired256=1&expire=${now / 1000 - 5}",
            lastModified = "v1",
        )
        val httpSameIdentity = HttpClient(
            guestEngine({ responseWith(formats = listOf(live160, expired256)) }, { null }),
        )
        try {
            val yt = InnerTube(httpSameIdentity)
            yt.nowMs = { now }
            val info = yt.stream("vidBestId001", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(251, info.itag)
            assertEquals(160, info.kbps)
            assertEquals(160, info.best?.kbps, "same-identity expired higher bitrate offer must not become best")
        } finally {
            httpSameIdentity.close()
        }
    }

    @Test
    fun uncachedModesDoNotJoinInflightOrFillSharedCache() = runBlocking {
        val ownerStarted = CompletableDeferred<Unit>()
        val releaseOwner = CompletableDeferred<Unit>()
        val calls = mutableListOf<RecordedCall>()
        val engine = recordedEngine(calls) { _, _, index ->
            when (index) {
                1 -> {
                    ownerStarted.complete(Unit)
                    releaseOwner.await()
                    playerJson(opusJson(251, bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&owner=1"))
                }
                2 -> playerJson(opusJson(251, bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&bypass=1"))
                3 -> playerJson(opusJson(251, bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&excluded=1"))
                4 -> playerJson(opusJson(251, bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&skipped=1"))
                else -> null
            }
        }
        val http = HttpClient(engine)
        val manual = ManualDispatcher()
        try {
            val yt = InnerTube(http)
            yt.nowMs = { 1_700_000_000_000L }
            val owner = async { yt.stream("vidUncache1", Quality.AUTO, AudioTier.NORMAL) }
            withTimeout(2_000) { ownerStarted.await() }
            val bypass = withTimeout(2_000) {
                yt.stream("vidUncache1", Quality.AUTO, AudioTier.NORMAL, bypassCache = true)
            }
            assertTrue(bypass.url.contains("bypass=1"))
            val excluded = withTimeout(2_000) {
                yt.stream(
                    "vidUncache1",
                    Quality.AUTO,
                    AudioTier.NORMAL,
                    exclude = setOf(FileIdentity("vidUncache1", 251, "opus", "webm", "", 999, 0, null)),
                )
            }
            assertTrue(excluded.url.contains("excluded=1"))
            val skipped = withTimeout(2_000) {
                yt.stream("vidUncache1", Quality.AUTO, AudioTier.NORMAL, skip = setOf("VISIONOS"))
            }
            assertTrue(skipped.url.contains("skipped=1"))
            assertEquals(
                listOf("101", "101", "101", "28"),
                calls.filter { it.path.endsWith("/player") }.mapNotNull { it.client },
            )
            // A normal caller must still join the original owner; a stray uncached fill would have completed it.
            val normal = async(manual) { yt.stream("vidUncache1", Quality.AUTO, AudioTier.NORMAL) }
            manual.runOne()
            assertFalse(normal.isCompleted, "normal caller must remain joined to the in-flight owner")
            assertEquals(4, calls.count { it.path.endsWith("/player") }, "joining must not issue another request")
            releaseOwner.complete(Unit)
            val ownerInfo = withTimeout(2_000) { owner.await() }
            assertTrue(ownerInfo.url.contains("owner=1"))
            manual.pumpUntil(normal)
            assertEquals(ownerInfo, withTimeout(2_000) { normal.await() })
            val cached = yt.stream("vidUncache1", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(ownerInfo, cached)
            assertEquals(4, calls.count { it.path.endsWith("/player") }, "uncached modes must not fill the LRU")
        } finally {
            manual.close()
            http.close()
        }
    }

    @Test
    fun actualExcludedIdentityFallsThroughAndDoesNotDisturbCachedOwner() = runBlocking {
        val calls = mutableListOf<RecordedCall>()
        val response = playerJson(
            opusJson(
                251,
                bitrate = 160_000,
                lastModified = "v1",
                url = "https://rr1.googlevideo.com/videoplayback?itag=251&first=1",
            ),
            opusJson(
                250,
                bitrate = 80_000,
                lastModified = "v1",
                url = "https://rr1.googlevideo.com/videoplayback?itag=250&second=1",
            ),
        )
        val engine = recordedEngine(calls) { client, _, _ ->
            if (client == "101") response else null
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http)
            yt.nowMs = { 1_700_000_000_000L }
            val first = yt.stream("vidExcIdent", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(251, first.itag)
            val afterExclude = yt.stream(
                "vidExcIdent",
                Quality.AUTO,
                AudioTier.NORMAL,
                exclude = setOf(first.identity),
            )
            assertEquals(250, afterExclude.itag, "the matching excluded 251 identity must be skipped")
            assertTrue(afterExclude.url.contains("second=1"))
            val requestsAfterExclude = calls.count { it.path.endsWith("/player") }
            val cached = yt.stream("vidExcIdent", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(first, cached)
            assertEquals(requestsAfterExclude, calls.count { it.path.endsWith("/player") })
        } finally {
            http.close()
        }
    }

    @Test
    fun failedAacDuringRecoveryFallsThroughToRemainingWebm() = runBlocking {
        val aacCipherUrl = "https://rr1.googlevideo.com/videoplayback?itag=140&aac=1"
        val response = responseWith(
            formats = listOf(
                cipherOfferJson(
                    140,
                    "audio/mp4; codecs=\"mp4a.40.2\"",
                    cipherFor("CHAL_AAC", aacCipherUrl),
                    bitrate = 128_000,
                    extra = ", \"audioSampleRate\": \"44100\", \"audioChannels\": 2",
                ),
                opusJson(251, bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&remaining=1"),
            ),
        )
        val http = HttpClient(guestEngine({ response }, { null }))
        try {
            val yt = InnerTube(http)
            yt.nowMs = { 1_700_000_000_000L }
            yt.setStreamSupport(StreamSupport(aacLc = true))
            val failed1 = FileIdentity("vidRecoveryF", 251, "opus", "webm", "", 999, 0, "old1")
            val failed2 = FileIdentity("vidRecoveryF", 251, "opus", "webm", "", 998, 0, "old2")
            val info = yt.stream(
                "vidRecoveryF",
                Quality.AUTO,
                AudioTier.HIGH,
                exclude = setOf(failed1, failed2),
            )
            assertEquals(251, info.itag, "a failed AAC candidate must fall through to remaining WebM")
            assertTrue(info.url.contains("remaining=1"))
        } finally {
            http.close()
        }
    }

    @Test
    fun invalid250And249OffersFailWhenIsolatedFromValid251() = runBlocking {
        val invalidOffers = listOf(
            """{"itag": 250, "mimeType": "audio/webm; codecs=\"opus\"", "url": "https://rr1.googlevideo.com/v/250", "contentLength": "1000", "averageBitrate": 70000, "audioChannels": 3, "approxDurationMs": "60000"}""",
            """{"itag": 249, "mimeType": "audio/webm; codecs=\"opus\"", "url": "https://rr1.googlevideo.com/v/249", "contentLength": "1000", "averageBitrate": 50000, "indexRange": {"start": "0", "end": "9999"}, "approxDurationMs": "60000"}""",
        )
        for (bad in invalidOffers) {
            val body = responseWith(formats = listOf(bad))
            val http = HttpClient(guestEngine({ body }, { body }))
            try {
                val yt = InnerTube(http)
                yt.nowMs = { 1_700_000_000_000L }
                assertTrue(
                    runCatching { yt.stream("vidIsolate01", Quality.AUTO, AudioTier.NORMAL) }.isFailure,
                    "invalid offer must not be masked by another valid higher-ranked offer",
                )
            } finally {
                http.close()
            }
        }
    }

    @Test
    fun signedInLowBypassesAuthenticatedClientsWithExactRequestCounts() = runBlocking {
        val calls = mutableListOf<RecordedCall>()
        val solver = FakeSolver()
        val response = playerJson(
            opusJson(250, bitrate = 70_000, url = "https://rr1.googlevideo.com/videoplayback?itag=250&low=1"),
        )
        val engine = recordedEngine(calls) { _, _, _ -> response }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http, null, solver)
            yt.nowMs = { 1_700_000_000_000L }
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val info = yt.stream("vidLowAuth01", Quality.LOW, AudioTier.LOW)
            assertEquals(250, info.itag)
            assertEquals(
                listOf("/youtubei/v1/music/get_search_suggestions", "/youtubei/v1/player"),
                calls.map { it.path },
            )
            assertEquals(listOf("101"), calls.filter { it.path.endsWith("/player") }.mapNotNull { it.client })
            assertEquals(0, solver.calls, "explicit LOW bypass must not use the authenticated solver path")
            assertFalse(calls.any { it.path == "/iframe_api" || it.path.startsWith("/s/player/") })
        } finally {
            http.close()
        }
    }

    @Test
    fun fallbackRetainsWinningResponseUserAgentAdExpiryLoudnessAndIndex() = runBlocking {
        val now = 1_700_000_000_000L
        val fallback251 = audioJson(
            251,
            "audio/webm; codecs=\\\"opus\\\"",
            bitrate = 160_000,
            url = "https://rr1.googlevideo.com/videoplayback?itag=251&fallback=1",
            extra = ", \"loudnessDb\": -7.5, \"indexRange\": {\"start\": \"0\", \"end\": \"99\"}",
            lastModified = "v1",
        )
        val visionosResponse = responseWith(
            formats = listOf(fallback251),
            expires = "600",
            adPlacements = adPlacement(5_000L),
        )
        val androidResponse = responseWith(
            formats = listOf(opusJson(250, bitrate = 80_000)),
            expires = "21600",
        )
        val http = HttpClient(guestEngine({ visionosResponse }, { androidResponse }))
        try {
            val yt = InnerTube(http)
            yt.nowMs = { now }
            val info = yt.stream("vidFallback1", Quality.AUTO, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertEquals("VISIONOS", info.client)
            assertEquals(PlayerClient.VISIONOS.userAgent, info.userAgent)
            assertEquals(now + 5_000L, info.availableAtMs)
            assertEquals(now + 600_000L, info.expiresAtMs)
            assertEquals(-7.5, info.loudnessDb)
            assertEquals(100L, info.indexEnd)
            assertEquals("v1", info.lastModified)
            assertEquals(60_000L, info.durationMs)
        } finally {
            http.close()
        }
    }

    @Test
    fun streamCacheLruEvictionAndTtlAndExpiryBoundaries() = runBlocking {
        // 40-entry LRU: a hit promotes the entry; inserting the 41st evicts the least recently used.
        val requestLock = Mutex()
        val requested = mutableMapOf<String, Int>()
        val lruEngine = recordedEngine { client, videoId, _ ->
            if (client != "101") return@recordedEngine null
            requestLock.withLock { requested[videoId] = (requested[videoId] ?: 0) + 1 }
            responseWith(
                formats = listOf(
                    opusJson(
                        251,
                        bitrate = 160_000,
                        url = "https://rr1.googlevideo.com/videoplayback?itag=251&vid=$videoId",
                    ),
                ),
            )
        }
        val httpLru = HttpClient(lruEngine)
        try {
            val yt = InnerTube(httpLru)
            val now = 1_700_000_000_000L
            yt.nowMs = { now }
            val ids = (0 until 40).map { "vidLru" + it.toString().padStart(5, '0') }
            for (id in ids) {
                assertEquals(251, yt.stream(id, Quality.AUTO, AudioTier.NORMAL).itag)
                assertEquals(1, requested[id])
            }
            // Access v0 so v1 becomes the oldest entry.
            assertEquals(251, yt.stream(ids[0], Quality.AUTO, AudioTier.NORMAL).itag)
            assertEquals(1, requested[ids[0]])
            val id40 = "vidLru" + 40.toString().padStart(5, '0')
            assertEquals(251, yt.stream(id40, Quality.AUTO, AudioTier.NORMAL).itag)
            assertEquals(1, requested[id40])
            assertEquals(251, yt.stream(ids[0], Quality.AUTO, AudioTier.NORMAL).itag)
            assertEquals(1, requested[ids[0]], "recently used v0 stays cached after 41st insert")
            assertEquals(251, yt.stream(id40, Quality.AUTO, AudioTier.NORMAL).itag)
            assertEquals(1, requested[id40], "newest entry stays cached")
            assertEquals(251, yt.stream(ids[39], Quality.AUTO, AudioTier.NORMAL).itag)
            assertEquals(1, requested[ids[39]], "older non-evicted entry stays cached")
            assertEquals(251, yt.stream(ids[1], Quality.AUTO, AudioTier.NORMAL).itag)
            assertEquals(2, requested[ids[1]], "least recently used entry is evicted on 41st insert")
        } finally {
            httpLru.close()
        }

        // 20-minute TTL boundary.
        var ttlRequests = 0
        val ttlEngine = guestEngine(
            visionos = {
                ttlRequests++
                playerJson(opusJson(251, bitrate = 160_000))
            },
            androidVr = { null },
        )
        val httpTtl = HttpClient(ttlEngine)
        try {
            val yt = InnerTube(httpTtl)
            var now = 1_700_000_000_000L
            yt.nowMs = { now }
            val first = yt.stream("vidTtl00001", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(1, ttlRequests)
            now += 20L * 60L * 1000L - 1L
            assertEquals(first, yt.stream("vidTtl00001", Quality.AUTO, AudioTier.NORMAL))
            assertEquals(1, ttlRequests, "20-minute TTL still holds one millisecond before expiry")
            now += 1L
            assertEquals(251, yt.stream("vidTtl00001", Quality.AUTO, AudioTier.NORMAL).itag)
            assertEquals(2, ttlRequests, "20-minute TTL expires at exactly 20 minutes")
        } finally {
            httpTtl.close()
        }

        // Expiry minus 60 s cache margin boundary.
        var expiryRequests = 0
        val expiryEngine = guestEngine(
            visionos = {
                expiryRequests++
                responseWith(expires = "300", formats = listOf(opusJson(251, bitrate = 160_000)))
            },
            androidVr = { null },
        )
        val httpExpiry = HttpClient(expiryEngine)
        try {
            val yt = InnerTube(httpExpiry)
            var now = 1_700_000_000_000L
            yt.nowMs = { now }
            val first = yt.stream("vidTtl00002", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(1, expiryRequests)
            now += 300_000L - 60_000L - 1L
            assertEquals(first, yt.stream("vidTtl00002", Quality.AUTO, AudioTier.NORMAL))
            assertEquals(1, expiryRequests, "cache still valid one millisecond before expiry-minus-60 s")
            now += 1L
            assertEquals(251, yt.stream("vidTtl00002", Quality.AUTO, AudioTier.NORMAL).itag)
            assertEquals(2, expiryRequests, "cache entry expires at expiry-minus-60 s")
        } finally {
            httpExpiry.close()
        }

        // The 60 s margin is cache-specific: a stream live for only 30 s is still returned, but not cached.
        var marginRequests = 0
        val marginUrl = "https://rr1.googlevideo.com/videoplayback?itag=251&expire=${1_700_000_000_000L / 1000 + 30}"
        val marginEngine = guestEngine(
            visionos = {
                marginRequests++
                playerJson(opusJson(251, bitrate = 160_000, url = marginUrl))
            },
            androidVr = { null },
        )
        val httpMargin = HttpClient(marginEngine)
        try {
            val yt = InnerTube(httpMargin)
            val now = 1_700_000_000_000L
            yt.nowMs = { now }
            val first = yt.stream("vidTtl00003", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(251, first.itag)
            assertEquals(now + 30_000L, first.expiresAtMs)
            assertEquals(251, yt.stream("vidTtl00003", Quality.AUTO, AudioTier.NORMAL).itag)
            assertEquals(2, marginRequests, "live result within the 60 s margin must not be cached")
        } finally {
            httpMargin.close()
        }
    }

    @Test
    fun secondBestPassSharesResolutionBudgetAndNeverReturnsExpiredWinner() = runBlocking {
        val start = 1_700_000_000_000L
        var now = start
        val solver = ConfigurableSolver(
            onSolve = { now += 1_000L },
            answer = { _, _ -> emptyMap<String, String>() to emptyMap() },
        )
        val offer250 = opusJson(
            250,
            bitrate = 70_000,
            url = "https://rr1.googlevideo.com/videoplayback?itag=250&expire=${start / 1000 + 3}",
        )
        val ciphers774 = (1..4).map { index ->
            val url = "https://rr1.googlevideo.com/videoplayback?itag=774&expire=${start / 1000 + 600}&n=$index"
            cipherOfferJson(
                774,
                "audio/webm; codecs=\"opus\"",
                cipherFor("CHAL_B$index", url),
                bitrate = 256_000,
            )
        }
        val webRemixResponse = responseWith(formats = listOf(offer250) + ciphers774)
        val tvResponse = responseWith(
            formats = listOf(
                opusJson(
                    251,
                    bitrate = 160_000,
                    url = "https://rr1.googlevideo.com/videoplayback?itag=251&expire=${start / 1000 + 1}",
                ),
            ),
        )
        val calls = mutableListOf<RecordedCall>()
        val http = HttpClient(
            recordedEngine(calls) { client, _, _ ->
                when (client) {
                    "67" -> webRemixResponse
                    "7" -> tvResponse
                    else -> null
                }
            },
        )
        try {
            val yt = InnerTube(http, null, solver)
            yt.nowMs = { now }
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val info = yt.stream("vidBest2Pass", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(2, solver.calls, "the resolution-wide extra best budget stays at two solves")
            assertEquals("WEB_REMIX", info.client)
            assertEquals(250, info.itag)
            assertEquals(250, info.best?.itag)
            assertEquals(start + 3_000L, info.expiresAtMs)
            assertTrue(info.expiresAtMs > now, "returned actual/best must still be live after the last solve")
            assertTrue(info.url.contains("itag=250"))
            assertEquals(listOf("67", "7"), calls.filter { it.path.endsWith("/player") }.mapNotNull { it.client })
            assertEquals(4, calls.size, "no extra HTTP from the second best pass")
        } finally {
            http.close()
        }
    }

    @Test
    fun expiredSelectionResumesUntriedObservedRowsAndRemainingClients() = runBlocking {
        val start = 1_700_000_000_000L

        // Same response: 251 fallback expires while ANDROID_VR fails; untried 250 in the observed response resumes.
        var now = start
        val visionosResponse = responseWith(
            formats = listOf(
                opusJson(
                    251,
                    bitrate = 160_000,
                    url = "https://rr1.googlevideo.com/videoplayback?itag=251&expire=${start / 1000 + 1}",
                ),
                opusJson(
                    250,
                    bitrate = 80_000,
                    url = "https://rr1.googlevideo.com/videoplayback?itag=250&expire=${start / 1000 + 600}&long=1",
                ),
            ),
        )
        val calls = mutableListOf<RecordedCall>()
        val http = HttpClient(
            recordedEngine(calls) { client, _, _ ->
                when (client) {
                    "101" -> visionosResponse
                    "28" -> {
                        now = start + 2_000L
                        null
                    }
                    else -> null
                }
            },
        )
        try {
            val yt = InnerTube(http)
            yt.nowMs = { now }
            val info = yt.stream("vidResume001", Quality.AUTO, AudioTier.HIGH)
            assertEquals(250, info.itag)
            assertEquals(250, info.best?.itag)
            assertTrue(info.url.contains("long=1"))
            assertEquals(start + 600_000L, info.expiresAtMs)
            assertEquals(
                listOf("101", "28"),
                calls.filter { it.path.endsWith("/player") }.mapNotNull { it.client },
            )
        } finally {
            http.close()
        }

        // Rank-zero choice expires during best solving; remaining clients resume and provide the live result.
        var bestNow = start
        val solver = ConfigurableSolver(
            onSolve = { bestNow += 1_000L },
            answer = { _, _ -> emptyMap<String, String>() to emptyMap() },
        )
        val rank0CipherUrl = "https://rr1.googlevideo.com/videoplayback?itag=774&expire=${start / 1000 + 600}"
        val webRemix = responseWith(
            formats = listOf(
                opusJson(
                    251,
                    bitrate = 160_000,
                    url = "https://rr1.googlevideo.com/videoplayback?itag=251&expire=${start / 1000 + 1}&short=1",
                ),
                cipherOfferJson(
                    774,
                    "audio/webm; codecs=\"opus\"",
                    cipherFor("CHAL_R0", rank0CipherUrl),
                    bitrate = 256_000,
                ),
            ),
        )
        val tvRank0 = responseWith(
            formats = listOf(
                opusJson(
                    251,
                    bitrate = 160_000,
                    url = "https://rr1.googlevideo.com/videoplayback?itag=251&expire=${start / 1000 + 600}&tv=1",
                ),
            ),
        )
        val calls2 = mutableListOf<RecordedCall>()
        val http2 = HttpClient(
            recordedEngine(calls2) { client, _, _ ->
                when (client) {
                    "67" -> webRemix
                    "7" -> tvRank0
                    else -> null
                }
            },
        )
        try {
            val yt = InnerTube(http2, null, solver)
            yt.nowMs = { bestNow }
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val info = yt.stream("vidResume002", Quality.AUTO, AudioTier.NORMAL)
            assertEquals("TVHTML5", info.client, "remaining clients resume after rank-zero expiry")
            assertEquals(251, info.itag)
            assertTrue(info.url.contains("tv=1"))
            assertEquals(1, solver.calls)
            assertEquals(
                listOf("67", "7"),
                calls2.filter { it.path.endsWith("/player") }.mapNotNull { it.client },
            )
        } finally {
            http2.close()
        }
    }

    @Test
    fun duplicateSolverMemoExpiredRowsAndNoBundleBestBudgetAreExact() = runBlocking {
        val now = 1_700_000_000_000L

        // Expired duplicate ciphers must not invoke the solver at all.
        val expiredCiphers = (1..4).map { index ->
            val url = "https://rr1.googlevideo.com/videoplayback?itag=774&expire=${now / 1000 - 5}&d=$index"
            cipherOfferJson(
                774,
                "audio/webm; codecs=\"opus\"",
                cipherFor("CHAL_EXP", url),
                bitrate = 256_000,
                extra = ", \"unusedField\": \"exp-$index\"",
            )
        }
        val expiredSolver = ConfigurableSolver()
        val expiredResponse = responseWith(
            formats = expiredCiphers + opusJson(251, bitrate = 160_000),
        )
        val httpExpired = HttpClient(
            recordedEngine { client, _, _ -> if (client == "67") expiredResponse else null },
        )
        try {
            val yt = InnerTube(httpExpired, null, expiredSolver)
            yt.nowMs = { now }
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val info = yt.stream("vidBestExp01", Quality.HIGH, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertEquals(0, expiredSolver.calls, "expired duplicate ciphers must fail liveness before solving")
        } finally {
            httpExpired.close()
        }

        // Best must not debit the budget for no-bundle candidates before a real solver run happens.
        val authUrl = "https://rr1.googlevideo.com/videoplayback?itag=141&auth=1"
        val authResponse = responseWith(
            formats = listOf(
                opusJson(251, bitrate = 160_000),
                cipherOfferJson(
                    141,
                    "audio/mp4; codecs=\"mp4a.40.2\"",
                    cipherFor("CHAL_AUTH", authUrl),
                    bitrate = 256_000,
                    extra = ", \"audioSampleRate\": \"44100\", \"audioChannels\": 2",
                ),
            ),
        )
        val guestOffers = listOf(opusJson(251, bitrate = 160_000)) + listOf(300_000, 290_000, 280_000).mapIndexed { i, bps ->
            val url = "https://rr1.googlevideo.com/videoplayback?itag=141&guest=${i + 1}"
            cipherOfferJson(
                141,
                "audio/mp4; codecs=\"mp4a.40.2\"",
                cipherFor("CHAL_G${i + 1}", url),
                bitrate = bps,
                extra = ", \"audioSampleRate\": \"44100\", \"audioChannels\": 2",
            )
        }
        val guestResponse = responseWith(formats = guestOffers)
        val budgetSolver = ConfigurableSolver(
            answer = { _, sigs ->
                emptyMap<String, String>() to sigs.associateWith { "SOLVED_AUTH" }
            },
        )
        val httpBudget = HttpClient(
            recordedEngine { client, _, _ ->
                when (client) {
                    "67" -> authResponse
                    "101" -> guestResponse
                    else -> null
                }
            },
        )
        try {
            val yt = InnerTube(httpBudget, null, budgetSolver)
            yt.nowMs = { now }
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            yt.setStreamSupport(StreamSupport(aacLc = true))
            val info = yt.stream("vidBestBdg01", Quality.HIGH, AudioTier.HIGH)
            assertEquals(1, budgetSolver.calls, "only the actual bundle-backed best solve consumes budget")
            assertEquals(251, info.itag)
            assertEquals(AudioFormat("aac", "mp4", 141, 256, 44_100, "lc"), info.best)
        } finally {
            httpBudget.close()
        }
    }

    @Test
    fun malformedQueryDeadlinesAndCipherTargetsRejectBeforeEvidence() = runBlocking {
        val now = 1_700_000_000_000L
        val liveDirect = opusJson(
            251,
            bitrate = 160_000,
            url = "https://rr1.googlevideo.com/videoplayback?itag=251&live=1",
        )
        val dupExpire = audioJson(
            141,
            "audio/mp4; codecs=\\\"mp4a.40.2\\\"",
            bitrate = 256_000,
            sampleRate = 44_100,
            channels = 2,
            url = "https://rr1.googlevideo.com/videoplayback?itag=141&expire=${now / 1000 + 600}&expire=${now / 1000 - 5}",
        )
        val spN = cipherOfferJson(
            774,
            "audio/webm; codecs=\"opus\"",
            cipherFor(
                "CHAL_N",
                "https://rr1.googlevideo.com/videoplayback?itag=774&n=nchal",
                sp = "n",
            ),
            bitrate = 256_000,
        )
        val dupCipherField = cipherOfferJson(
            774,
            "audio/webm; codecs=\"opus\"",
            "sp=sig&s=CHAL_1&s=CHAL_2&url=${InnerTube.urlEncode("https://rr1.googlevideo.com/videoplayback?itag=774&dups=1")}",
            bitrate = 256_000,
        )
        val spExpire = cipherOfferJson(
            774,
            "audio/webm; codecs=\"opus\"",
            cipherFor(
                "CHAL_E",
                "https://rr1.googlevideo.com/videoplayback?itag=774&expire=${now / 1000 + 600}",
                sp = "expire",
            ),
            bitrate = 256_000,
        )
        for ((index, bad) in listOf(dupExpire, spN, dupCipherField, spExpire).withIndex()) {
            val solver = ConfigurableSolver(
                answer = { n, sigs ->
                    n.associateWith { "SOLVED_N" } to sigs.associateWith { "SOLVED_SIG" }
                },
            )
            val body = responseWith(formats = listOf(bad, liveDirect))
            val http = HttpClient(recordedEngine { _, _, _ -> body })
            try {
                val yt = InnerTube(http, null, solver)
                yt.nowMs = { now }
                yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
                val info = yt.stream("vidBadQry0$index", Quality.HIGH, AudioTier.HIGH)
                assertEquals(251, info.itag, "malformed premium query offer $index must fall through")
                assertTrue(info.url.contains("live=1"))
                assertNull(yt.premiumState.value, "malformed premium offer $index must not prove Premium")
                assertEquals(0, solver.calls)
            } finally {
                http.close()
            }
        }
    }

    @Test
    fun visitorBootstrapCancellationStopsBeforePlayerHttp() = runBlocking {
        var suggestionRequests = 0
        var playerRequests = 0
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("/music/get_search_suggestions") -> {
                    suggestionRequests++
                    throw CancellationException("visitor bootstrap cancelled")
                }
                path.endsWith("/player") -> {
                    playerRequests++
                    respond(playerJson(opusJson(251, bitrate = 160_000)), HttpStatusCode.OK, jsonHeaders())
                }
                else -> respond("{}", HttpStatusCode.OK, jsonHeaders())
            }
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http)
            val result = runCatching { yt.stream("vidVisitor1", Quality.AUTO, AudioTier.NORMAL) }
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is CancellationException)
            assertEquals(1, suggestionRequests)
            assertEquals(0, playerRequests, "cancelled visitor bootstrap must not continue to player HTTP")
        } finally {
            http.close()
        }
    }

    @Test
    fun loginRequiredWithFallbackExpiringDuringBestKeepsTypedRefusal() = runBlocking {
        val start = 1_700_000_000_000L
        var now = start
        val solver = ConfigurableSolver(
            onSolve = { now += 1_000L },
            answer = { _, _ -> emptyMap<String, String>() to emptyMap() },
        )
        val webRemix = responseWith(
            formats = listOf(
                opusJson(
                    251,
                    bitrate = 160_000,
                    url = "https://rr1.googlevideo.com/videoplayback?itag=251&expire=${start / 1000 + 1}",
                ),
                cipherOfferJson(
                    141,
                    "audio/mp4; codecs=\"mp4a.40.2\"",
                    cipherFor("CHAL_L1", "https://rr1.googlevideo.com/videoplayback?itag=141&l=1"),
                    bitrate = 256_000,
                    extra = ", \"audioSampleRate\": \"44100\", \"audioChannels\": 2",
                ),
                cipherOfferJson(
                    141,
                    "audio/mp4; codecs=\"mp4a.40.2\"",
                    cipherFor("CHAL_L2", "https://rr1.googlevideo.com/videoplayback?itag=141&l=2"),
                    bitrate = 256_000,
                    extra = ", \"audioSampleRate\": \"44100\", \"audioChannels\": 2",
                ),
            ),
        )
        val loginResponse = """{"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"$sentinel"},"videoDetails":{"lengthSeconds":"60"}}"""
        var guestRequests = 0
        val http = HttpClient(
            recordedEngine { client, _, _ ->
                when (client) {
                    "67" -> webRemix
                    "7" -> loginResponse
                    "101", "28" -> {
                        guestRequests++
                        null
                    }
                    else -> null
                }
            },
        )
        try {
            val yt = InnerTube(http, null, solver)
            yt.nowMs = { now }
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            yt.setStreamSupport(StreamSupport(aacLc = true))
            val result = runCatching { yt.stream("vidLoginBst", Quality.HIGH, AudioTier.HIGH) }
            assertTrue(result.isFailure)
            val e = result.exceptionOrNull()
            assertIs<InnerTubeException>(e)
            assertTrue(e.loginRequired, "fallback expiry during best must keep typed LOGIN_REQUIRED")
            assertEquals("LOGIN_REQUIRED", e.playabilityStatus)
            assertEquals("LOGIN_REQUIRED", e.message)
            assertFalse(e.toString().contains(sentinel))
            assertEquals(2, solver.calls)
            assertEquals(0, guestRequests, "LOGIN_REQUIRED stop rule prevents guest client requests")
        } finally {
            http.close()
        }
    }

    @Test
    fun waiterExpiredDeliveryRetriesWithManualDispatch() = runBlocking {
        val start = 1_700_000_000_000L
        var now = start
        val ownerStarted = CompletableDeferred<Unit>()
        val releaseOwner = CompletableDeferred<Unit>()
        val calls = mutableListOf<RecordedCall>()
        val engine = recordedEngine(calls) { client, _, index ->
            if (client != "101") return@recordedEngine null
            when (index) {
                1 -> {
                    ownerStarted.complete(Unit)
                    releaseOwner.await()
                    playerJson(
                        opusJson(
                            251,
                            bitrate = 160_000,
                            url = "https://rr1.googlevideo.com/videoplayback?itag=251&expire=${start / 1000 + 1}&short=1",
                        ),
                    )
                }
                2 -> playerJson(
                    opusJson(
                        251,
                        bitrate = 160_000,
                        url = "https://rr1.googlevideo.com/videoplayback?itag=251&expire=${start / 1000 + 600}&fresh=1",
                    ),
                )
                else -> null
            }
        }
        val http = HttpClient(engine)
        val manual = ManualDispatcher()
        try {
            val yt = InnerTube(http)
            yt.nowMs = { now }
            val owner = async { yt.stream("vidWtrExp01", Quality.AUTO, AudioTier.NORMAL) }
            withTimeout(2_000) { ownerStarted.await() }
            val waiter = async(manual) { yt.stream("vidWtrExp01", Quality.AUTO, AudioTier.NORMAL) }
            manual.runOne()
            assertFalse(waiter.isCompleted)
            assertEquals(1, calls.count { it.path.endsWith("/player") })
            releaseOwner.complete(Unit)
            val ownerInfo = withTimeout(2_000) { owner.await() }
            assertTrue(ownerInfo.url.contains("short=1"))
            // The owner's complete deferred is queued on the manual dispatcher; expire it before consumption.
            now = start + 2_000L
            manual.pumpUntil(waiter)
            val waiterInfo = withTimeout(2_000) { waiter.await() }
            assertTrue(waiterInfo.url.contains("fresh=1"), "expired delivered URL must trigger a bounded stale retry")
            assertTrue(waiterInfo.expiresAtMs > now)
            assertEquals(2, calls.count { it.path.endsWith("/player") })
        } finally {
            manual.close()
            http.close()
        }
    }

    @Test
    fun delayedSetterCleanupRetiresOnlyOlderWork() = runBlocking {
        val rev1Entered = CompletableDeferred<Unit>()
        val releaseRev1 = CompletableDeferred<Unit>()
        val ownerStarted = CompletableDeferred<Unit>()
        val releaseOwner = CompletableDeferred<Unit>()
        var checkVisionos = 0
        val calls = mutableListOf<RecordedCall>()
        val engine = recordedEngine(calls) { client, videoId, _ ->
            when (client) {
                "101" -> when (videoId) {
                    "vidM2Owner1" -> {
                        ownerStarted.complete(Unit)
                        releaseOwner.await()
                        playerJson(opusJson(251, bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&owner=1"))
                    }
                    "vidM2Check1" -> {
                        checkVisionos++
                        playerJson(opusJson(251, bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&check=1"))
                    }
                    else -> null
                }
                "28" -> playerJson(opusJson(251, bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&android=1"))
                else -> null
            }
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http)
            yt.nowMs = { 1_700_000_000_000L }
            yt.beforeSupportCacheRetire = { revision ->
                if (revision == 1L) {
                    rev1Entered.complete(Unit)
                    runBlocking { releaseRev1.await() }
                }
            }
            val first = async(Dispatchers.Default) { yt.setStreamSupport(StreamSupport(aacLc = true)) }
            withTimeout(2_000) { rev1Entered.await() }
            val second = async(Dispatchers.Default) { yt.setStreamSupport(StreamSupport(aacLc = false)) }
            withTimeout(2_000) { second.await() }
            assertEquals(2L, yt.streamSupportRevision)

            repeat(2) { index ->
                assertEquals("ANDROID_VR", yt.stream("vidM2Fail${index + 1}", Quality.AUTO, AudioTier.NORMAL).client)
            }
            val owner = async { yt.stream("vidM2Owner1", Quality.AUTO, AudioTier.NORMAL) }
            withTimeout(2_000) { ownerStarted.await() }
            releaseRev1.complete(Unit)
            withTimeout(2_000) { first.await() }
            releaseOwner.complete(Unit)
            val ownerInfo = withTimeout(2_000) { owner.await() }
            assertEquals("VISIONOS", ownerInfo.client)
            assertTrue(ownerInfo.url.contains("owner=1"))

            val ownerRequests = calls.count { it.path.endsWith("/player") && it.client == "101" }
            val cachedOwner = yt.stream("vidM2Owner1", Quality.AUTO, AudioTier.NORMAL)
            assertEquals(ownerInfo, cachedOwner)
            assertEquals(ownerRequests, calls.count { it.path.endsWith("/player") && it.client == "101" },
                "delayed revision cleanup must not revoke or suppress the newer owner's cache fill")

            assertEquals("ANDROID_VR", yt.stream("vidM2Fail3", Quality.AUTO, AudioTier.NORMAL).client)
            val check = yt.stream("vidM2Check1", Quality.AUTO, AudioTier.NORMAL)
            assertEquals("VISIONOS", check.client, "newer owner's success must still update health")
            assertEquals(1, checkVisionos)
        } finally {
            releaseRev1.complete(Unit)
            releaseOwner.complete(Unit)
            http.close()
        }

        // Cookie generation cleanup has the same older-only retirement rule.
        val gen1Entered = CompletableDeferred<Unit>()
        val releaseGen1 = CompletableDeferred<Unit>()
        val cookieOwnerStarted = CompletableDeferred<Unit>()
        val releaseCookieOwner = CompletableDeferred<Unit>()
        var cookieVisionosCalls = 0
        val cookieEngine = recordedEngine { client, videoId, _ ->
            if (client != "101") return@recordedEngine null
            cookieVisionosCalls++
            if (videoId == "vidCookieOw1") {
                cookieOwnerStarted.complete(Unit)
                releaseCookieOwner.await()
            }
            playerJson(opusJson(251, bitrate = 160_000, url = "https://rr1.googlevideo.com/videoplayback?itag=251&cookie=1"))
        }
        val httpCookie = HttpClient(cookieEngine)
        try {
            val yt = InnerTube(httpCookie)
            yt.nowMs = { 1_700_000_000_000L }
            yt.beforeSessionCacheRetire = { generation ->
                if (generation == 1L) {
                    gen1Entered.complete(Unit)
                    runBlocking { releaseGen1.await() }
                }
            }
            val first = async(Dispatchers.Default) { yt.setCookie(null) }
            withTimeout(2_000) { gen1Entered.await() }
            val second = async(Dispatchers.Default) { yt.setCookie(null) }
            withTimeout(2_000) { second.await() }
            assertEquals(2L, yt.catalogGeneration)
            val owner = async { yt.stream("vidCookieOw1", Quality.AUTO, AudioTier.NORMAL) }
            withTimeout(2_000) { cookieOwnerStarted.await() }
            releaseGen1.complete(Unit)
            withTimeout(2_000) { first.await() }
            releaseCookieOwner.complete(Unit)
            val ownerInfo = withTimeout(2_000) { owner.await() }
            val callsAfterOwner = cookieVisionosCalls
            assertEquals(ownerInfo, yt.stream("vidCookieOw1", Quality.AUTO, AudioTier.NORMAL))
            assertEquals(callsAfterOwner, cookieVisionosCalls, "delayed cookie cleanup must not revoke newer generation work")
        } finally {
            releaseGen1.complete(Unit)
            releaseCookieOwner.complete(Unit)
            httpCookie.close()
        }
    }

    @Test
    fun unconfinedPremiumCollectorEnteringCacheDuringPublishDoesNotDeadlock() = runBlocking {
        val response = responseWith(
            formats = listOf(opusJson(251, bitrate = 160_000), aacJson(141, bitrate = 256_000)),
        )
        val http = HttpClient(recordedEngine { client, _, _ -> if (client == "67") response else null })
        try {
            val yt = InnerTube(http, null, ConfigurableSolver())
            yt.nowMs = { 1_700_000_000_000L }
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val collector = async(Dispatchers.Unconfined) {
                yt.premiumState.collect { value ->
                    if (value == true) {
                        yt.invalidateStream(FileIdentity("vidLock0001", 141, "aac", "mp4", "lc", 1000, 0, null))
                    }
                }
            }
            withTimeout(5_000) {
                val jobs = (1..4).map { launch(Dispatchers.Default) { yt.stream("vidLock0001", Quality.AUTO, AudioTier.NORMAL) } }
                jobs.forEach { it.join() }
            }
            collector.cancel()
        } finally {
            http.close()
        }
    }
}
