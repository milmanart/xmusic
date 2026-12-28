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
import kotlin.test.assertFalse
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

    private fun jsonHeaders() = headersOf(HttpHeaders.ContentType, "application/json")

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

            body = playerJson(opusJson(251, bitrate = 160_000, lastModified = "100"))
            val refreshed = yt.stream("vidIdentity1", Quality.AUTO, AudioTier.NORMAL, sameFileAs = first)
            assertEquals(first.identity, refreshed.identity)
        } finally {
            http.close()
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
}
