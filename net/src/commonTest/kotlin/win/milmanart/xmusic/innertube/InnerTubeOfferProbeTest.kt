package win.milmanart.xmusic.innertube

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InnerTubeOfferProbeTest {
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

    private fun opusOffer(itag: Int, bitrate: Int = 160_000): String =
        """{"itag": $itag, "mimeType": "audio/webm; codecs=\"opus\"", "url": "https://rr1.googlevideo.com/videoplayback?itag=$itag&dur=1", "contentLength": "1000", "averageBitrate": $bitrate, "approxDurationMs": "60000"}"""

    private fun aacOffer(itag: Int, bitrate: Int = 256_000, codecs: String = "mp4a.40.2"): String =
        """{"itag": $itag, "mimeType": "audio/mp4; codecs=\"$codecs\"", "url": "https://rr1.googlevideo.com/videoplayback?itag=$itag&dur=1", "contentLength": "1000", "averageBitrate": $bitrate, "audioSampleRate": "44100", "audioChannels": 2, "approxDurationMs": "60000"}"""

    private fun playerJson(vararg formats: String, videoId: String? = null): String {
        val vd = videoId?.let { ", \"videoId\": \"$it\"" } ?: ""
        return """
            {
              "playabilityStatus": {"status": "OK"},
              "streamingData": {
                "expiresInSeconds": "21600",
                "adaptiveFormats": [${formats.joinToString(",")}]
              },
              "videoDetails": {"lengthSeconds": "60"$vd}
            }
        """.trimIndent()
    }

    private data class ProbeCall(val client: String, val cookie: String?, val authorization: String?)

    private fun signedInEngine(
        calls: MutableList<ProbeCall>? = null,
        body: suspend (String) -> String?,
    ): MockEngine = MockEngine { request ->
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
            path.endsWith("/player") -> {
                val client = request.headers["X-YouTube-Client-Name"].orEmpty()
                calls?.add(
                    ProbeCall(
                        client = client,
                        cookie = request.headers[HttpHeaders.Cookie],
                        authorization = request.headers[HttpHeaders.Authorization],
                    ),
                )
                val content = body(client)
                if (content != null) respond(content, HttpStatusCode.OK, jsonHeaders())
                else respond("", HttpStatusCode.InternalServerError)
            }
            else -> respond("{}", HttpStatusCode.OK, jsonHeaders())
        }
    }

    private fun guestEngine(body: (String) -> String?): MockEngine = MockEngine { request ->
        val path = request.url.encodedPath
        when {
            path.endsWith("/music/get_search_suggestions") -> respond(
                """{"responseContext":{"visitorData":"VDtest"}}""",
                HttpStatusCode.OK,
                jsonHeaders(),
            )
            path.endsWith("/player") -> {
                val client = request.headers["X-YouTube-Client-Name"].orEmpty()
                val content = body(client)
                if (content != null) respond(content, HttpStatusCode.OK, jsonHeaders())
                else respond("", HttpStatusCode.InternalServerError)
            }
            else -> respond("{}", HttpStatusCode.OK, jsonHeaders())
        }
    }

    @Test
    fun selected251WithOffered141ConfirmsPremiumWhileAacIsDisabled() = runBlocking {
        val body = playerJson(opusOffer(251, 160_000), aacOffer(141, 256_000))
        val http = HttpClient(signedInEngine { body })
        try {
            val yt = InnerTube(http, null, FakeSolver())
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val info = yt.stream("vidOffer001", Quality.HIGH, AudioTier.HIGH)
            assertEquals(251, info.itag, "MF is off, so the actual stream stays WebM")
            assertEquals(true, yt.premiumState.value, "a valid authenticated 141 offer proves Premium even when 251 wins")
            assertEquals(251, info.best?.itag, "unsupported 141 is not a usable best format while AAC is disabled")
        } finally {
            http.close()
        }

        val only251 = playerJson(opusOffer(251, 160_000))
        val httpNoPremium = HttpClient(signedInEngine { only251 })
        try {
            val yt = InnerTube(httpNoPremium, null, FakeSolver())
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            yt.stream("vidOffer002", Quality.HIGH, AudioTier.HIGH)
            assertNull(yt.premiumState.value, "ordinary resolution is positive-only and never publishes false")
        } finally {
            httpNoPremium.close()
        }
    }

    @Test
    fun probeChecksAuthenticatedOffersBeforeCapabilityFilteringAndSolving() = runBlocking {
        val calls = mutableListOf<ProbeCall>()
        val solver = FakeSolver()
        val engine = signedInEngine(calls) { playerJson(aacOffer(141, 256_000)) }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http, null, solver)
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            assertTrue(yt.probePremium("vidProbe1411"))
            assertEquals(true, yt.premiumState.value)
            assertEquals(0, solver.calls, "probe inspects offers without solving URLs")
            assertEquals(1, calls.size, "probe stops at the first valid premium offer")
            assertEquals("67", calls.single().client)
            assertTrue(calls.single().cookie?.contains("SAPISID=sid") == true)
            assertTrue(calls.single().authorization?.startsWith("SAPISIDHASH ") == true)
        } finally {
            http.close()
        }

        val negCalls = mutableListOf<ProbeCall>()
        val httpNegative = HttpClient(signedInEngine(negCalls) { playerJson(opusOffer(251, 160_000)) })
        try {
            val yt = InnerTube(httpNegative, null, FakeSolver())
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            assertFalse(yt.probePremium("vidProbe2511"))
            assertEquals(false, yt.premiumState.value)
            assertEquals(listOf("67", "7"), negCalls.map { it.client }, "a conclusive negative checks both authenticated clients")
            assertTrue(negCalls.all { it.cookie != null && it.authorization?.startsWith("SAPISIDHASH ") == true })
        } finally {
            httpNegative.close()
        }

        var signedOutRequests = 0
        val httpSignedOut = HttpClient(guestEngine {
            signedOutRequests++
            playerJson(aacOffer(141, 256_000))
        })
        try {
            val yt = InnerTube(httpSignedOut, null, FakeSolver())
            assertFalse(yt.probePremium("vidSignedOut"))
            assertNull(yt.premiumState.value)
            assertEquals(0, signedOutRequests, "signed-out probe must not issue guest requests")
        } finally {
            httpSignedOut.close()
        }
    }

    @Test
    fun inconclusiveProbeOutcomesNeverPublishFalse() = runBlocking {
        suspend fun outcome(body: suspend (String) -> String?): Pair<Boolean, Boolean?> {
            val http = HttpClient(signedInEngine(body = body))
            return try {
                val yt = InnerTube(http, null, FakeSolver())
                yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
                yt.probePremium("vidInconcl01") to yt.premiumState.value
            } finally {
                http.close()
            }
        }

        // Partial failure: one authenticated client fails, the other returns ordinary valid audio.
        val partial = outcome { client ->
            if (client == "67") playerJson(opusOffer(251, 160_000)) else null
        }
        assertEquals(false to null, partial, "partial failure keeps Premium unknown")

        // Empty adaptive formats.
        val empty = outcome { playerJson() }
        assertEquals(false to null, empty, "empty audio list is inconclusive")

        // Playability refusal.
        val unplayable = outcome {
            """{"playabilityStatus":{"status":"UNPLAYABLE","reason":"Private video"},"videoDetails":{"lengthSeconds":"60"}}"""
        }
        assertEquals(false to null, unplayable, "unplayable result is inconclusive")

        // Mismatched requested id when videoDetails.videoId is returned.
        val mismatched = outcome { playerJson(opusOffer(251, 160_000), videoId = "otherVid001") }
        assertEquals(false to null, mismatched, "a response for another video id is inconclusive")

        // Malformed 141 (audio/mp4 without codec token) is not valid ordinary audio.
        val malformed = outcome { playerJson(aacOffer(141, 256_000, codecs = "")) }
        assertEquals(false to null, malformed, "audio/mp4 alone is not valid AAC LC evidence")

        // A valid ordinary stream with a malformed 141 is a valid negative for Premium.
        val validNegative = outcome {
            playerJson(
                opusOffer(251, 160_000),
                """{"itag": 141, "mimeType": "audio/mp4", "url": "https://rr1.googlevideo.com/videoplayback?itag=141", "contentLength": "1000", "averageBitrate": 256000, "approxDurationMs": "60000"}""",
            )
        }
        assertEquals(false to false, validNegative, "malformed 141 cannot count as a Premium offer")

        // CONTENT_CHECK_REQUIRED accepts the response but proves nothing.
        val contentCheck = outcome {
            """{"playabilityStatus":{"status":"CONTENT_CHECK_REQUIRED"},"streamingData":{"expiresInSeconds":"21600","adaptiveFormats":[${aacOffer(141, 256_000)}]},"videoDetails":{"lengthSeconds":"60"}}"""
        }
        assertEquals(false to null, contentCheck, "CONTENT_CHECK_REQUIRED is inconclusive")

        // Malformed returned video id forms are not treated as an omitted id.
        val numericId = outcome {
            """{"playabilityStatus":{"status":"OK"},"streamingData":{"expiresInSeconds":"21600","adaptiveFormats":[${aacOffer(141, 256_000)}]},"videoDetails":{"lengthSeconds":"60","videoId":12345}}"""
        }
        assertEquals(false to null, numericId, "a numeric video id is malformed, not absent")
        val objectId = outcome {
            """{"playabilityStatus":{"status":"OK"},"streamingData":{"expiresInSeconds":"21600","adaptiveFormats":[${aacOffer(141, 256_000)}]},"videoDetails":{"lengthSeconds":"60","videoId":{"id":"vidInconcl01"}}}"""
        }
        assertEquals(false to null, objectId, "an object video id is malformed, not absent")

        // Explicitly empty cipher signature and blank cipher fields are malformed before evidence collection.
        val emptySignature = outcome {
            """{"playabilityStatus":{"status":"OK"},"streamingData":{"expiresInSeconds":"21600","adaptiveFormats":[{"itag":141,"mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","signatureCipher":"sp=sig&s=&url=https%3A%2F%2Frr1.googlevideo.com%2Fvideoplayback%3Fitag%3D141","contentLength":"1000","averageBitrate":256000,"audioSampleRate":"44100","audioChannels":2,"approxDurationMs":"60000"}]},"videoDetails":{"lengthSeconds":"60"}}"""
        }
        assertEquals(false to null, emptySignature, "an explicitly empty cipher signature is malformed")
        val blankCipher = outcome {
            """{"playabilityStatus":{"status":"OK"},"streamingData":{"expiresInSeconds":"21600","adaptiveFormats":[{"itag":141,"mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","signatureCipher":"   ","contentLength":"1000","averageBitrate":256000,"audioSampleRate":"44100","audioChannels":2,"approxDurationMs":"60000"}]},"videoDetails":{"lengthSeconds":"60"}}"""
        }
        assertEquals(false to null, blankCipher, "a blank cipher without a direct URL is not a valid offer")

        val malformedJson = outcome { "{not json sentinel" }
        assertEquals(false to null, malformedJson, "malformed JSON is inconclusive")
    }

    @Test
    fun blankCredentialsAreNotAcceptedAsAuthenticatedEvidence() = runBlocking {
        var requests = 0
        val engine = signedInEngine { requests++; playerJson(aacOffer(141, 256_000)) }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http, null, FakeSolver())
            yt.setCookie("__Secure-3PAPISID=; SAPISID=   ; __Secure-1PAPISID=")
            assertFalse(yt.signedIn.value, "blank credentials must not sign in")
            assertFalse(yt.probePremium("vidBlankCred"))
            assertNull(yt.premiumState.value)
            assertEquals(0, requests, "blank credentials must not issue authenticated evidence requests")

            // An empty higher-priority SID falls back to the next nonblank credential.
            yt.setCookie("__Secure-3PAPISID=; SAPISID=valid-sid")
            assertTrue(yt.signedIn.value)
            assertTrue(yt.probePremium("vidBlankCred"))
            assertTrue(requests > 0)
        } finally {
            http.close()
        }
    }

    @Test
    fun malformedPremiumEntriesAndContentCheckNeverProvePremiumDuringResolution() = runBlocking {
        val badPremium = listOf(
            """{"itag":141,"mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","url":"https://rr1.googlevideo.com/videoplayback?itag=141&b=1","contentLength":"1000","averageBitrate":256000,"audioSampleRate":"96000","audioChannels":2,"approxDurationMs":"60000"}""",
            """{"itag":141,"mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","url":"https://rr1.googlevideo.com/videoplayback?itag=141&b=2","contentLength":"1000","averageBitrate":256000,"audioSampleRate":"44100","audioChannels":2,"indexRange":{"start":"500","end":"99"},"approxDurationMs":"60000"}""",
            """{"itag":141,"mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","url":"https://rr1.googlevideo.com/videoplayback?itag=141&b=3","contentLength":"1000","averageBitrate":256000,"audioSampleRate":"44100","audioChannels":2,"drmFamilies":["com.widevine.alpha"],"approxDurationMs":"60000"}""",
            """{"itag":141,"mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","url":"https://rr1.googlevideo.com/videoplayback?itag=141&b=4","contentLength":"1000","averageBitrate":256000,"audioSampleRate":"44100","audioChannels":2,"lastModified":"","approxDurationMs":"60000"}""",
            """{"itag":141,"mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","signatureCipher":"sp=sig&s=&url=https%3A%2F%2Frr1.googlevideo.com%2Fvideoplayback%3Fitag%3D141%26b%3D5","contentLength":"1000","averageBitrate":256000,"audioSampleRate":"44100","audioChannels":2,"approxDurationMs":"60000"}""",
            """{"itag":774,"mimeType":"audio/webm; codecs=\"opus\"","url":"https://rr1.googlevideo.com/videoplayback?itag=774&b=6","contentLength":"1000","averageBitrate":256000,"audioChannels":2,"encrypted":"false","approxDurationMs":"60000"}""",
        )
        for ((index, bad) in badPremium.withIndex()) {
            val body = playerJson(bad, opusOffer(251, 160_000))
            val http = HttpClient(signedInEngine { body })
            try {
                val yt = InnerTube(http, null, FakeSolver())
                yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
                val info = yt.stream("vidBadPrem0$index", Quality.HIGH, AudioTier.HIGH)
                assertEquals(251, info.itag, "malformed premium offer $index must not win or block 251")
                assertNull(yt.premiumState.value, "malformed premium offer $index must not prove Premium")
            } finally {
                http.close()
            }
        }

        // CONTENT_CHECK_REQUIRED responses do not prove Premium even when offers are present.
        val contentCheckBody = """{"playabilityStatus":{"status":"CONTENT_CHECK_REQUIRED"},"streamingData":{"expiresInSeconds":"21600","adaptiveFormats":[${opusOffer(251, 160_000)},${aacOffer(141, 256_000)}]},"videoDetails":{"lengthSeconds":"60"}}"""
        val httpCheck = HttpClient(signedInEngine { contentCheckBody })
        try {
            val yt = InnerTube(httpCheck, null, FakeSolver())
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val info = yt.stream("vidCheckReq01", Quality.HIGH, AudioTier.HIGH)
            assertEquals(251, info.itag)
            assertNull(yt.premiumState.value, "CONTENT_CHECK_REQUIRED must not publish Premium")
        } finally {
            httpCheck.close()
        }
    }

    @Test
    fun conclusiveNegativeProbeAfterTruePreservesEstablishedPositive() = runBlocking {
        var body = playerJson(aacOffer(141, 256_000))
        val http = HttpClient(signedInEngine { body })
        try {
            val yt = InnerTube(http, null, FakeSolver())
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            assertTrue(yt.probePremium("vidNegAfter1"))
            assertEquals(true, yt.premiumState.value)
            body = playerJson(opusOffer(251, 160_000))
            assertFalse(yt.probePremium("vidNegAfter1"))
            assertEquals(true, yt.premiumState.value, "a later negative probe within the live generation must not erase true")
        } finally {
            http.close()
        }
    }

    @Test
    fun signedOutAndGuestPositivesAreIgnored() = runBlocking {
        val guest774 = playerJson(opusOffer(774, 256_000))
        var guestRequests = 0
        val httpGuest = HttpClient(guestEngine {
            guestRequests++
            guest774
        })
        try {
            val yt = InnerTube(httpGuest)
            val info = yt.stream("vidGuest7741", Quality.HIGH, AudioTier.HIGH)
            assertEquals(774, info.itag)
            assertNull(yt.premiumState.value, "a guest 774 must not prove Premium")
            assertFalse(yt.probePremium("vidGuest7742"))
            assertNull(yt.premiumState.value)
            assertEquals(1, guestRequests, "signed-out probe must not issue guest requests")
        } finally {
            httpGuest.close()
        }

        // Signed in with a solver, but only the guest fallback answers with 774.
        val guestOnly = signedInEngine { client ->
            if (client == "101" || client == "28") guest774 else null
        }
        val httpGuestOnly = HttpClient(guestOnly)
        try {
            val yt = InnerTube(httpGuestOnly, null, FakeSolver())
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val info = yt.stream("vidGuest7743", Quality.HIGH, AudioTier.HIGH)
            assertEquals(774, info.itag)
            assertEquals("VISIONOS", info.client)
            assertNull(yt.premiumState.value, "guest 774 is not authenticated evidence")
        } finally {
            httpGuestOnly.close()
        }
    }

    @Test
    fun probeCancellationRethrowsAndLateOldProbeCannotPublishIntoNewSession() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val httpCancel = HttpClient(
            signedInEngine {
                started.complete(Unit)
                delay(30_000)
                playerJson(aacOffer(141, 256_000))
            },
        )
        try {
            val yt = InnerTube(httpCancel, null, FakeSolver())
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val probe = async { yt.probePremium("vidCancel001") }
            withTimeout(2_000) { started.await() }
            probe.cancelAndJoin()
            assertTrue(probe.isCancelled)
            assertNull(yt.premiumState.value, "cancelled probe must not publish a null-to-false result")
        } finally {
            httpCancel.close()
        }

        val oldStarted = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        var playerCalls = 0
        val httpLate = HttpClient(
            signedInEngine { _ ->
                playerCalls++
                if (playerCalls == 1) {
                    oldStarted.complete(Unit)
                    releaseOld.await()
                }
                playerJson(aacOffer(141, 256_000))
            },
        )
        try {
            val yt = InnerTube(httpLate, null, FakeSolver())
            yt.setCookie("SAPISID=old; __Secure-3PAPISID=old-psid")
            val old = async { yt.probePremium("vidOldProbe1") }
            withTimeout(2_000) { oldStarted.await() }
            yt.setCookie("SAPISID=new; __Secure-3PAPISID=new-psid")
            assertNull(yt.premiumState.value)
            releaseOld.complete(Unit)
            assertFalse(old.await(), "stale probe must not report success for the new session")
            assertNull(yt.premiumState.value, "stale probe must not publish Premium into the new session")

            assertTrue(yt.probePremium("vidNewProbe1"))
            assertEquals(true, yt.premiumState.value)
        } finally {
            httpLate.close()
        }
    }

    @Test
    fun cancelledWarmerStillRetriesForegroundAndKeepsPositiveEvidence() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var playerCalls = 0
        val body = playerJson(opusOffer(251, 160_000), aacOffer(141, 256_000))
        val engine = signedInEngine { _ ->
            playerCalls++
            if (playerCalls == 1) {
                firstStarted.complete(Unit)
                releaseFirst.await()
            }
            body
        }
        val http = HttpClient(engine)
        val manual = ManualDispatcher()
        try {
            val yt = InnerTube(http, null, FakeSolver())
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val warmer = launch { runCatching { yt.warm("vidWarmCanc1", Quality.HIGH, AudioTier.HIGH) } }
            withTimeout(2_000) { firstStarted.await() }
            val foreground = async(manual) { yt.stream("vidWarmCanc1", Quality.HIGH, AudioTier.HIGH) }
            manual.runOne()
            assertFalse(foreground.isCompleted, "foreground must join the warmer's in-flight request")
            assertEquals(1, playerCalls)
            warmer.cancelAndJoin()
            manual.pumpUntil(foreground)
            val info = withTimeout(3_000) { foreground.await() }
            assertEquals(251, info.itag)
            assertEquals(true, yt.premiumState.value, "the retried foreground response still yields positive offer evidence")
            releaseFirst.complete(Unit)
            Unit
        } finally {
            manual.close()
            http.close()
        }
    }

    @Test
    fun probeBypassesCachedFallbackAndSignedInHighFallbackTtlStillExpiresAt30Seconds() = runBlocking {
        var calls = 0
        var body = playerJson(opusOffer(251, 160_000))
        val engine = signedInEngine { _ ->
            calls++
            body
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http, null, FakeSolver())
            var now = 2_000_000L
            yt.nowMs = { now }
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val first = yt.stream("vidTtlProbe1", Quality.HIGH, AudioTier.HIGH)
            assertEquals(251, first.itag)
            val afterFirst = calls
            assertNull(yt.premiumState.value)

            assertEquals(first, yt.stream("vidTtlProbe1", Quality.HIGH, AudioTier.HIGH))
            assertEquals(afterFirst, calls, "fallback is cached within the short TTL")

            // The stream cache still holds the 251 fallback; a later probe with 141 must not be suppressed by it.
            body = playerJson(opusOffer(251, 160_000), aacOffer(141, 256_000))
            assertTrue(yt.probePremium("vidTtlProbe1"))
            assertEquals(true, yt.premiumState.value)

            val afterProbe = calls
            now += 29_999L
            assertEquals(first, yt.stream("vidTtlProbe1", Quality.HIGH, AudioTier.HIGH))
            assertEquals(afterProbe, calls, "30-second TTL still holds at 29.999 s")

            now += 1L
            val refreshed = yt.stream("vidTtlProbe1", Quality.HIGH, AudioTier.HIGH)
            assertEquals(251, refreshed.itag)
            assertTrue(calls > afterProbe, "signed-in HIGH non-premium fallback expires at 30 s")
        } finally {
            http.close()
        }
    }

    @Test
    fun signedInProbeWithoutSolverIssuesNoHttpAndKeepsPremiumUnknown() = runBlocking {
        var requests = 0
        val engine = MockEngine {
            requests++
            respond("{}", HttpStatusCode.OK, jsonHeaders())
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http, null, null)
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            assertTrue(yt.signedIn.value)
            assertFalse(yt.probePremium("vidNoSolver1"))
            assertNull(yt.premiumState.value)
            assertEquals(0, requests, "signed-in probe without a solver must not issue HTTP")
        } finally {
            http.close()
        }
    }
}
