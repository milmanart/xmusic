package win.milmanart.xmusic.innertube

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InnerTubeSessionBoundaryTest {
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

    private fun playerJson(itag: Int = 774): String = """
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
                "averageBitrate": 256000,
                "approxDurationMs": "60000"
              }
            ]
          },
          "videoDetails": {"lengthSeconds": "60"}
        }
    """.trimIndent()

    @Test
    fun lateUnauthorizedCannotClearReplacementSession() = runBlocking {
        val oldStarted = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        var requests = 0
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
                path.endsWith("/account/account_menu") -> {
                    requests++
                    if (requests == 1) {
                        oldStarted.complete(Unit)
                        releaseOld.await()
                        respond("", HttpStatusCode.Unauthorized)
                    } else {
                        respond("", HttpStatusCode.Unauthorized)
                    }
                }
                else -> respond("{}", HttpStatusCode.OK, jsonHeaders())
            }
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http)
            var mono = 1_000L
            yt.monoMs = { mono }
            var callbacks = 0
            yt.onUnauthorized = { callbacks++ }
            yt.setCookie("SAPISID=old-sid; __Secure-3PAPISID=old-psid")
            val oldCall = async { runCatching { yt.accountInfo() } }
            withTimeout(2_000) { oldStarted.await() }

            // Replace the session while the old authorized request is still in flight.
            yt.setCookie("SAPISID=new-sid; __Secure-3PAPISID=new-psid")
            mono = 5_000L
            releaseOld.complete(Unit)
            assertTrue(oldCall.await().isFailure)
            assertEquals(0, callbacks, "late 401 from the replaced session must be ignored")
            assertEquals(
                0,
                callbacks,
                "the stale 401 must not consume the new session's unauthorized debounce",
            )

            // The replacement session has a fresh debounce slot and is reported once.
            assertTrue(runCatching { yt.accountInfo() }.isFailure)
            assertEquals(1, callbacks, "current session 401 must notify once")
            mono += 9_999L
            assertTrue(runCatching { yt.accountInfo() }.isFailure)
            assertEquals(1, callbacks, "10 second debounce is preserved")
            mono += 1L
            assertTrue(runCatching { yt.accountInfo() }.isFailure)
            assertEquals(2, callbacks)
        } finally {
            http.close()
        }
    }

    @Test
    fun stalePremiumAndInflightCannotCrossCookieChange() = runBlocking {
        // ---- stale Premium probe result ----
        val probeStarted = CompletableDeferred<Unit>()
        val releaseProbe = CompletableDeferred<Unit>()
        var probePlayerRequests = 0
        val probeEngine = MockEngine { request ->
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
                    probePlayerRequests++
                    if (probePlayerRequests == 1) {
                        probeStarted.complete(Unit)
                        releaseProbe.await()
                    }
                    respond(playerJson(774), HttpStatusCode.OK, jsonHeaders())
                }
                else -> respond("{}", HttpStatusCode.OK, jsonHeaders())
            }
        }
        val probeHttp = HttpClient(probeEngine)
        try {
            val yt = InnerTube(probeHttp, null, FakeSolver())
            yt.setCookie("SAPISID=old; __Secure-3PAPISID=old-psid")
            val probe = async { yt.probePremium() }
            withTimeout(2_000) { probeStarted.await() }
            yt.setCookie("SAPISID=new; __Secure-3PAPISID=new-psid")
            assertNull(yt.premiumState.value, "new session resets Premium to unknown")
            releaseProbe.complete(Unit)
            assertFalse(probe.await(), "stale premium probe must not report success for the new session")
            assertNull(yt.premiumState.value, "stale premium probe must not publish Premium into the new session")

            assertTrue(yt.probePremium(), "new session can still publish its own confirmed Premium")
            assertEquals(true, yt.premiumState.value)
        } finally {
            probeHttp.close()
        }

        // ---- in-flight stream from the old session is not shared with the new session ----
        val oldStarted = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        var playerRequests = 0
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
                path.endsWith("/player") -> {
                    playerRequests++
                    if (playerRequests == 1) {
                        oldStarted.complete(Unit)
                        releaseOld.await()
                    }
                    respond(playerJson(774), HttpStatusCode.OK, jsonHeaders())
                }
                else -> respond("{}", HttpStatusCode.OK, jsonHeaders())
            }
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http, null, FakeSolver())
            yt.setCookie("SAPISID=a; __Secure-3PAPISID=a-psid")
            val old = async { yt.stream("vidSession01", Quality.HIGH, AudioTier.HIGH) }
            withTimeout(2_000) { oldStarted.await() }
            // true -> true replacement must still start a new generation.
            yt.setCookie("SAPISID=b; __Secure-3PAPISID=b-psid")
            val fresh = async { yt.stream("vidSession01", Quality.HIGH, AudioTier.HIGH) }
            val freshInfo = withTimeout(2_000) { fresh.await() }
            assertEquals(774, freshInfo.itag)
            assertEquals(2, playerRequests, "new session must not join the old session's in-flight request")
            releaseOld.complete(Unit)
            assertEquals(774, withTimeout(2_000) { old.await() }.itag)

            // Normal single-flight completion is preserved: concurrent callers in the same session share one request.
            val before = playerRequests
            val a = async { yt.stream("vidSession02", Quality.HIGH, AudioTier.HIGH) }
            val b = async { yt.stream("vidSession02", Quality.HIGH, AudioTier.HIGH) }
            assertEquals(a.await(), b.await())
            assertEquals(before + 1, playerRequests, "same-session concurrent callers must still share one request")
        } finally {
            http.close()
        }
    }

    @Test
    fun cancelledWarmerDoesNotCancelForegroundWaiter() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var playerRequests = 0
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
                path.endsWith("/player") -> {
                    playerRequests++
                    if (playerRequests == 1) {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    }
                    respond(playerJson(774), HttpStatusCode.OK, jsonHeaders())
                }
                else -> respond("{}", HttpStatusCode.OK, jsonHeaders())
            }
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http, null, FakeSolver())
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val warner = launch { runCatching { yt.warm("vidWarm0001", Quality.HIGH, AudioTier.HIGH) } }
            withTimeout(2_000) { firstStarted.await() }
            val foreground = async { yt.stream("vidWarm0001", Quality.HIGH, AudioTier.HIGH) }
            // Give the foreground waiter time to join the existing shared request.
            delay(60)
            assertEquals(1, playerRequests, "foreground waiter must share the warmer's in-flight request")
            warner.cancelAndJoin()
            val info = withTimeout(2_500) { foreground.await() }
            assertEquals(774, info.itag, "active foreground caller must retry and succeed after warmer cancellation")
            assertEquals(2, playerRequests, "retry uses a fresh request and current key")
            releaseFirst.complete(Unit)
            delay(50)
            assertEquals(2, playerRequests, "cancelled owner must not start further retries")
        } finally {
            http.close()
        }
    }

    @Test
    fun cancelledWaiterDoesNotStartRetry() = runBlocking {
        val ownerStarted = CompletableDeferred<Unit>()
        val releaseOwner = CompletableDeferred<Unit>()
        var playerRequests = 0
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
                path.endsWith("/player") -> {
                    playerRequests++
                    if (playerRequests == 1) {
                        ownerStarted.complete(Unit)
                        releaseOwner.await()
                    }
                    respond(playerJson(774), HttpStatusCode.OK, jsonHeaders())
                }
                else -> respond("{}", HttpStatusCode.OK, jsonHeaders())
            }
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http, null, FakeSolver())
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val owner = async { yt.stream("vidWaiter001", Quality.HIGH, AudioTier.HIGH) }
            withTimeout(2_000) { ownerStarted.await() }
            val waiter = launch { yt.stream("vidWaiter001", Quality.HIGH, AudioTier.HIGH) }
            delay(60)
            waiter.cancelAndJoin()
            delay(100)
            assertEquals(1, playerRequests, "cancelled waiter must not start a retry or another request")
            releaseOwner.complete(Unit)
            assertEquals(774, withTimeout(2_000) { owner.await() }.itag)
            assertEquals(1, playerRequests, "owner continues unaffected by waiter cancellation")
        } finally {
            http.close()
        }
    }
    @Test
    fun authenticatedPlayerResponse401NotifiesUnauthorizedOnce() = runBlocking {
        var playerCalls = 0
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
                path.endsWith("/player") -> {
                    playerCalls++
                    respond("", HttpStatusCode.Unauthorized)
                }
                else -> respond("{}", HttpStatusCode.OK, jsonHeaders())
            }
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http, null, FakeSolver())
            var callbacks = 0
            yt.onUnauthorized = { callbacks++ }
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            assertTrue(runCatching { yt.stream("vid401Auth01", Quality.HIGH, AudioTier.HIGH) }.isFailure)
            assertTrue(playerCalls >= 1, "authenticated player call must reach /player")
            assertEquals(1, callbacks, "authenticated player 401 must notify once")
            assertTrue(runCatching { yt.stream("vid401Auth02", Quality.HIGH, AudioTier.HIGH) }.isFailure)
            assertEquals(1, callbacks, "401 notifications must stay debounced")

            yt.setCookie(null)
            assertTrue(runCatching { yt.stream("vid401Guest1", Quality.HIGH, AudioTier.HIGH) }.isFailure)
            assertEquals(1, callbacks, "guest player 401 must not raise the authenticated unauthorized callback")
        } finally {
            http.close()
        }
    }

    @Test
    fun authenticatedRemixRejectsRedirectWithoutFollowingOrLeakingCookie() = runBlocking {
        data class Seen(val host: String, val path: String, val cookie: String?)
        val seen = ArrayList<Seen>()
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            seen += Seen(request.url.host, path, request.headers[HttpHeaders.Cookie])
            when {
                path.endsWith("/music/get_search_suggestions") -> respond(
                    """{"responseContext":{"visitorData":"VDtest"}}""",
                    HttpStatusCode.OK,
                    jsonHeaders(),
                )
                path.endsWith("/account/account_menu") -> respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "https://evil.example/steal"),
                )
                else -> respond("{}", HttpStatusCode.OK, jsonHeaders())
            }
        }
        val redirecting = HttpClient(engine) { followRedirects = true }
        val safe = HttpClient(engine) { followRedirects = false }
        try {
            val yt = InnerTube(redirecting, httpNoRedirect = safe)
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            assertTrue(runCatching { yt.accountInfo() }.isFailure, "302 response must fail closed")
            val accountRequests = seen.filter { it.path.endsWith("/account/account_menu") }
            assertEquals(1, accountRequests.size, "redirect must not be followed")
            assertEquals("music.youtube.com", accountRequests.single().host)
            assertTrue(accountRequests.single().cookie.orEmpty().contains("SAPISID=sid"))
            assertTrue(seen.none { it.host == "evil.example" }, "Cookie must never be forwarded cross-host")
        } finally {
            redirecting.close()
            safe.close()
        }
    }

    @Test
    fun authenticatedPlayerRejectsRedirectWithoutFollowingOrLeakingCookie() = runBlocking {
        data class Seen(val host: String, val path: String, val cookie: String?)
        val seen = ArrayList<Seen>()
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            seen += Seen(request.url.host, path, request.headers[HttpHeaders.Cookie])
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
                path.endsWith("/player") -> respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "https://evil.example/steal"),
                )
                else -> respond("{}", HttpStatusCode.OK, jsonHeaders())
            }
        }
        val redirecting = HttpClient(engine) { followRedirects = true }
        val safe = HttpClient(engine) { followRedirects = false }
        try {
            val yt = InnerTube(redirecting, null, FakeSolver(), httpNoRedirect = safe)
            yt.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            assertTrue(runCatching { yt.stream("vidRedirect1", Quality.HIGH, AudioTier.HIGH) }.isFailure)
            val playerRequests = seen.filter { it.path.endsWith("/player") }
            assertTrue(playerRequests.isNotEmpty(), "player endpoint must be called")
            assertTrue(
                playerRequests.all { it.host == "www.youtube.com" || it.host == "music.youtube.com" },
                "player redirect must not be followed: ${playerRequests.map { it.host }}",
            )
            assertTrue(
                playerRequests.any { it.cookie.orEmpty().contains("SAPISID=sid") },
                "authenticated player request must carry the cookie on the original host",
            )
            assertTrue(
                playerRequests.filter { it.cookie.orEmpty().contains("SAPISID=sid") }
                    .all { it.host == "www.youtube.com" || it.host == "music.youtube.com" },
                "cookie must only be sent to the original YouTube hosts",
            )
            assertTrue(seen.none { it.host == "evil.example" }, "Cookie must never be forwarded cross-host")
        } finally {
            redirecting.close()
            safe.close()
        }
    }

    @Test
    fun authenticated401WithRealSessionClearStopsSubsequentRequestsAndNeverReusesOldHeaders() = runBlocking {
        data class SeenPlayer(val cookie: String?, val authorization: String?)
        val seenPlayers = ArrayList<SeenPlayer>()
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path == "/iframe_api" -> respond(
                    "www.youtube.com/s/player/abc123DEF45/tv-player-ias.vflset/tv-player-ias.js",
                    HttpStatusCode.OK,
                )
                path.startsWith("/s/player/") -> respond("signatureTimestamp: 20000;", HttpStatusCode.OK)
                path.endsWith("/player") -> {
                    seenPlayers += SeenPlayer(
                        request.headers[HttpHeaders.Cookie],
                        request.headers[HttpHeaders.Authorization],
                    )
                    respond("", HttpStatusCode.Unauthorized)
                }
                else -> respond("{}", HttpStatusCode.OK, jsonHeaders())
            }
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http, null, FakeSolver(), httpNoRedirect = http)
            yt.setCookie("SAPISID=old-sid; __Secure-3PAPISID=old-psid")
            yt.onUnauthorizedForGeneration = { generation ->
                if (yt.catalogGeneration == generation) yt.setCookie(null)
            }
            assertTrue(runCatching { yt.stream("vid401Real1", Quality.HIGH, AudioTier.HIGH) }.isFailure)
            assertEquals(1, seenPlayers.size, "401 must stop before any further authenticated player request")
            assertTrue(seenPlayers.single().cookie?.contains("old-sid") == true)
            assertNotNull(seenPlayers.single().authorization)
            assertFalse(yt.signedIn.value, "real callback must clear the session")
            assertTrue(
                seenPlayers.all { it.cookie?.contains("old-sid") == true },
                "invalidated credentials must not be reused by a fallback client",
            )
        } finally {
            http.close()
        }
    }

    @Test
    fun stale401AcrossReplacementLoginCannotClearNewerSession() = runBlocking {
        val oldStarted = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        val seenCookies = ArrayList<String?>()
        var calls = 0
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("/account/account_menu") -> {
                    calls++
                    seenCookies += request.headers[HttpHeaders.Cookie]
                    if (calls == 1) {
                        oldStarted.complete(Unit)
                        releaseOld.await()
                        respond("", HttpStatusCode.Unauthorized)
                    } else {
                        respond("{}", HttpStatusCode.OK, jsonHeaders())
                    }
                }
                else -> respond("{}", HttpStatusCode.OK, jsonHeaders())
            }
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http, null)
            yt.setCookie("SAPISID=old-sid; __Secure-3PAPISID=old-psid")
            var staleCallbacks = 0
            yt.onUnauthorizedForGeneration = { generation ->
                if (yt.catalogGeneration == generation) {
                    yt.setCookie(null)
                } else {
                    staleCallbacks++
                }
            }
            val oldCall = async { runCatching { yt.accountInfo() } }
            withTimeout(2_000) { oldStarted.await() }
            yt.setCookie("SAPISID=new-sid; __Secure-3PAPISID=new-psid")
            releaseOld.complete(Unit)
            assertTrue(oldCall.await().isFailure)
            assertEquals(0, staleCallbacks, "late 401 from replaced session must not invoke the expiry callback")
            assertTrue(yt.signedIn.value, "newer RAM session must survive old 401")
            assertTrue(runCatching { yt.accountInfo() }.isSuccess)
            assertEquals(2, seenCookies.size)
            assertTrue(seenCookies[1]?.contains("new-sid") == true, "subsequent request must use newer credentials")
            assertTrue(seenCookies[1]?.contains("old-sid") != true)
        } finally {
            http.close()
        }
    }
}
