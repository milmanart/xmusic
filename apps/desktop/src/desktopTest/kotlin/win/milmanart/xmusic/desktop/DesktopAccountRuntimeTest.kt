package win.milmanart.xmusic.desktop

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.DeviceInfo
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.YouTubeAccountInfo
import win.milmanart.xmusic.tr
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopAccountRuntimeTest {
    private class FakeSecretStore(
        var stored: String? = null,
        override val isPersistent: Boolean = true,
    ) : DesktopSecretStore {
        val getCalls = AtomicInteger()
        val putCalls = AtomicInteger()
        val clearCalls = AtomicInteger()
        var failClearCount = 0
        var failPut = false

        override fun get(): String? {
            getCalls.incrementAndGet()
            return stored
        }

        override fun put(json: String) {
            putCalls.incrementAndGet()
            if (failPut) throw IllegalStateException("simulated put failure")
            stored = json
        }

        override fun clear() {
            clearCalls.incrementAndGet()
            if (failClearCount > 0) {
                failClearCount--
                throw IllegalStateException("simulated clear failure")
            }
            stored = null
        }

        override fun close() = Unit
    }

    private class FakeYt(private val client: HttpClient = HttpClient()) : InnerTube(client) {
        val http = client
        var cookieHeader: String? = null
        val setCookieCalls = AtomicInteger()
        @Volatile var info: YouTubeAccountInfo? =
            YouTubeAccountInfo("Test User", "user@example.com", "@testuser", null)
        @Volatile var probeResult = false
        @Volatile var accountGate: CompletableDeferred<Unit>? = null
        @Volatile var probeGate: CompletableDeferred<Unit>? = null
        @Volatile var probeEntered: CompletableDeferred<Unit>? = null
        val accountCalls = AtomicInteger()
        val probeCalls = AtomicInteger()

        override fun setCookie(raw: String?) {
            setCookieCalls.incrementAndGet()
            cookieHeader = raw
            super.setCookie(raw)
        }

        override suspend fun accountInfo(): YouTubeAccountInfo? {
            accountCalls.incrementAndGet()
            accountGate?.await()
            return if (cookieHeader == null) null else info
        }

        override suspend fun probePremium(probeVideoId: String): Boolean {
            probeCalls.incrementAndGet()
            probeEntered?.complete(Unit)
            probeGate?.await()
            return if (cookieHeader == null) false else probeResult
        }
    }

    private class MemoryPrefs : Prefs {
        private val values = LinkedHashMap<String, String>()
        @Synchronized override fun get(key: String): String? = values[key]
        @Synchronized override fun put(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }
    }

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-acc-runtime-test-")
    private fun delete(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 4_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            delay(15)
        }
        return condition()
    }

    private suspend fun withLang(lang: String, block: suspend () -> Unit) {
        val prev = Lang.current
        Lang.set(lang)
        try { block() } finally { Lang.set(prev) }
    }

    private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    private fun b64url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private class TestJwksFetcher(private val body: String) : GoogleJwksFetcher {
        override fun fetch(): GoogleJwksDocument = GoogleJwksDocument(body, "public, max-age=3600")
    }

    private fun testJwks(): String {
        val rsa = RSA_KEY.public as RSAPublicKey
        fun unsigned(value: BigInteger): ByteArray {
            val bytes = value.toByteArray()
            return if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
        }
        val n = b64url(unsigned(rsa.modulus))
        val e = b64url(unsigned(rsa.publicExponent))
        return """{"keys":[{"kty":"RSA","alg":"RS256","use":"sig","kid":"test-key-1","n":"$n","e":"$e"}]}"""
    }

    private fun jwt(aud: String, nonce: String): String {
        val header = buildJsonObject {
            put("alg", "RS256")
            put("typ", "JWT")
            put("kid", "test-key-1")
        }.toString()
        val payload = buildJsonObject {
            put("iss", "https://accounts.google.com")
            put("aud", aud)
            put("sub", "user-1")
            put("exp", System.currentTimeMillis() / 1000L + 3600L)
            put("iat", System.currentTimeMillis() / 1000L)
            put("nonce", nonce)
        }.toString()
        val h = b64url(header.toByteArray(Charsets.UTF_8))
        val p = b64url(payload.toByteArray(Charsets.UTF_8))
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(RSA_KEY.private)
        signer.update("$h.$p".toByteArray(Charsets.US_ASCII))
        return "$h.$p.${b64url(signer.sign())}"
    }

    private fun parseQuery(url: String): Map<String, String> {
        val raw = runCatching { URI(url).rawQuery }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (part in raw.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val k = URLDecoder.decode(if (eq < 0) part else part.substring(0, eq), "UTF-8")
            val v = if (eq < 0) "" else URLDecoder.decode(part.substring(eq + 1), "UTF-8")
            out[k] = v
        }
        return out
    }

    private fun formEncode(params: Map<String, String>): String =
        params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }

    @Test
    fun unconfiguredConnectDoesNotLaunchBrowser() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val store = FakeSecretStore()
            val yt = FakeYt()
            val solver = DesktopJsSolver(denoPath = null)
            try {
                val prefs = FilePrefs(dir.resolve("prefs.json"))
                val browsers = AtomicInteger()
                val runtime = DesktopAccountRuntime(
                    yt = yt,
                    youtubeSecrets = store,
                    solver = solver,
                    scope = scope,
                    prefs = prefs,
                    connect = null,
                    connectConfigured = true,
                    googleConfig = GoogleOAuthConfig(null, null, GoogleOAuthConfig.DEFAULT_PORTS),
                    openBrowser = { browsers.incrementAndGet(); true },
                )
                runtime.restoreOnce()
                val state = runtime.youtubeCapability()
                assertIs<FeatureState.Unavailable>(state)
                assertFalse(state.isReady)
                assertNotNull(runtime.accountUi.value.googleNotice)
                assertFalse(runtime.googleConfigured)
                val result = runtime.signInWithGoogle("challenge-1")
                assertTrue(result.isFailure)
                assertEquals(0, browsers.get(), "missing OAuth configuration must never open a browser")
                runtime.stopAndJoin()
            } finally {
                solver.close()
                yt.http.close()
                scope.cancel()
                delete(dir)
            }
        }
    }

    @Test
    fun challengePassedExactlyOnce() = runBlocking {
        val dir = tempDir()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = FakeSecretStore()
        val yt = FakeYt()
        val solver = DesktopJsSolver(denoPath = null)
        val port = freePort()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            val config = GoogleOAuthConfig(
                webClientId = "web-client-123.apps.googleusercontent.com",
                desktopClientId = null,
                ports = listOf(port),
            )
            val openedUrls = CopyOnWriteArrayList<String>()
            val runtime = DesktopAccountRuntime(
                yt = yt,
                youtubeSecrets = store,
                solver = solver,
                scope = scope,
                prefs = prefs,
                connect = null,
                connectConfigured = true,
                googleConfig = config,
                googleAuthFactory = { cfg -> DesktopGoogleAuth(cfg, jwksFetcher = TestJwksFetcher(testJwks())) },
                openBrowser = { url ->
                    openedUrls += url
                    val query = parseQuery(url)
                    val token = jwt("web-client-123.apps.googleusercontent.com", query.getValue("nonce"))
                    val status = LoopbackHttpTestClient.postDone(
                        port,
                        formEncode(mapOf("id_token" to token, "state" to query.getValue("state"))),
                        csrf = LoopbackHttpTestClient.authPageCsrf(port),
                    ).status
                    status == 200
                },
            )
            assertTrue(runtime.googleConfigured)
            assertTrue(runtime.signInWithGoogle("   ").isFailure, "empty challenge must be rejected")
            assertEquals(0, openedUrls.size)
            var issuedToken = ""
            val result = runtime.signInWithGoogle("broker-challenge-1")
            assertTrue(result.isSuccess, "loopback sign-in failed: ${result.exceptionOrNull()?.message}")
            assertEquals(1, openedUrls.size, "one browser attempt per challenge")
            val url = openedUrls.single()
            assertEquals("broker-challenge-1", parseQuery(url)["nonce"], "Connect challenge passed unchanged")
            assertEquals("web-client-123.apps.googleusercontent.com", parseQuery(url)["client_id"])
            assertTrue(result.getOrNull().orEmpty().startsWith("eyJ"), "ID token returned from loopback")
            assertEquals(1, openedUrls.size, "no second challenge/browser launch from the host")
            runtime.stopAndJoin()
        } finally {
            solver.close()
            yt.http.close()
            scope.cancel()
            delete(dir)
        }
    }

    @Test
    fun overlappingGoogleSignInCancelsPriorAttempt() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val store = FakeSecretStore()
            val yt = FakeYt()
            val solver = DesktopJsSolver(denoPath = null)
            try {
                val entered = CompletableDeferred<Unit>()
                val cancelled = AtomicBoolean(false)
                val calls = AtomicInteger()
                val runtime = DesktopAccountRuntime(
                    yt = yt,
                    youtubeSecrets = store,
                    solver = solver,
                    scope = scope,
                    prefs = FilePrefs(dir.resolve("prefs.json")),
                    connect = null,
                    connectConfigured = true,
                    googleConfig = GoogleOAuthConfig(
                        webClientId = "web-client-123.apps.googleusercontent.com",
                        desktopClientId = null,
                        ports = listOf(freePort()),
                    ),
                    googleSignInRunner = { nonce, _ ->
                        if (calls.incrementAndGet() == 1) {
                            entered.complete(Unit)
                            try {
                                awaitCancellation()
                            } finally {
                                cancelled.set(true)
                            }
                        } else {
                            Result.success("token-$nonce")
                        }
                    },
                )
                val first = async { runtime.signInWithGoogle("challenge-1") }
                withTimeout(3_000) { entered.await() }
                val second = async { runtime.signInWithGoogle("challenge-2") }
                val secondResult = withTimeout(3_000) { second.await() }
                assertTrue(secondResult.isSuccess, "new attempt must win: ${secondResult.exceptionOrNull()?.message}")
                assertEquals("token-challenge-2", secondResult.getOrNull())
                val firstResult = withTimeout(3_000) { first.await() }
                assertTrue(firstResult.isFailure, "overlapping attempt must not report success")
                assertTrue(cancelled.get(), "prior OIDC job must be cancelled when a new attempt starts")
                runtime.stopAndJoin()
            } finally {
                solver.close()
                yt.http.close()
                scope.cancel()
                delete(dir)
            }
        }
    }

    @Test
    fun olderGatedOidcRegistrationCannotCancelNewerOwnedAttempt() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val store = FakeSecretStore()
            val yt = FakeYt()
            val solver = DesktopJsSolver(denoPath = null)
            try {
                val registerEntered = CompletableDeferred<Unit>()
                val releaseRegister = CompletableDeferred<Unit>()
                val hookOnce = AtomicBoolean(true)
                val newerStarted = CompletableDeferred<Unit>()
                val releaseNewer = CompletableDeferred<Unit>()
                val calls = AtomicInteger()
                val runtime = DesktopAccountRuntime(
                    yt = yt,
                    youtubeSecrets = store,
                    solver = solver,
                    scope = scope,
                    prefs = FilePrefs(dir.resolve("prefs.json")),
                    connect = null,
                    connectConfigured = true,
                    googleConfig = GoogleOAuthConfig(
                        webClientId = "web-client-123.apps.googleusercontent.com",
                        desktopClientId = null,
                        ports = listOf(freePort()),
                    ),
                    googleSignInRunner = { nonce, _ ->
                        calls.incrementAndGet()
                        if (nonce == "challenge-newer") {
                            newerStarted.complete(Unit)
                            releaseNewer.await()
                            Result.success("token-$nonce")
                        } else {
                            Result.success("token-$nonce")
                        }
                    },
                )
                runtime.beforeOidcRegisterForTest = {
                    if (hookOnce.compareAndSet(true, false)) {
                        registerEntered.complete(Unit)
                        releaseRegister.await()
                    }
                }
                val older = async { runtime.signInWithGoogle("challenge-older") }
                withTimeout(3_000) { registerEntered.await() }
                val newer = async { runtime.signInWithGoogle("challenge-newer") }
                withTimeout(3_000) { newerStarted.await() }
                releaseRegister.complete(Unit)
                val olderResult = withTimeout(3_000) { older.await() }
                assertTrue(olderResult.isFailure, "older invocation must lose ownership without cancelling newer")
                releaseNewer.complete(Unit)
                val newerResult = withTimeout(3_000) { newer.await() }
                assertTrue(newerResult.isSuccess, "newer attempt must remain owned: ${newerResult.exceptionOrNull()}")
                assertEquals("token-challenge-newer", newerResult.getOrNull())
                assertEquals(1, calls.get(), "only the owned newer OIDC attempt may start")
                runtime.stopAndJoin()
            } finally {
                solver.close()
                yt.http.close()
                scope.cancel()
                delete(dir)
            }
        }
    }

    @Test
    fun overlappingOidcOnSingleConfiguredPortWaitsForCleanupAndReusesPort() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val store = FakeSecretStore()
            val yt = FakeYt()
            val solver = DesktopJsSolver(denoPath = null)
            val port = freePort()
            try {
                val opened = AtomicInteger()
                val firstOpened = CompletableDeferred<Unit>()
                val runtime = DesktopAccountRuntime(
                    yt = yt,
                    youtubeSecrets = store,
                    solver = solver,
                    scope = scope,
                    prefs = FilePrefs(dir.resolve("prefs.json")),
                    connect = null,
                    connectConfigured = true,
                    googleConfig = GoogleOAuthConfig(
                        webClientId = "web-client-123.apps.googleusercontent.com",
                        desktopClientId = null,
                        ports = listOf(port),
                    ),
                    googleAuthFactory = { cfg -> DesktopGoogleAuth(cfg, jwksFetcher = TestJwksFetcher(testJwks())) },
                    openBrowser = { url ->
                        when (opened.incrementAndGet()) {
                            1 -> {
                                firstOpened.complete(Unit)
                                true // keep the first loopback server waiting for a callback
                            }
                            else -> {
                                val query = parseQuery(url)
                                val token = jwt("web-client-123.apps.googleusercontent.com", query.getValue("nonce"))
                                LoopbackHttpTestClient.postDone(
                                    port,
                                    formEncode(mapOf("id_token" to token, "state" to query.getValue("state"))),
                                    csrf = LoopbackHttpTestClient.authPageCsrf(port),
                                ).status == 200
                            }
                        }
                    },
                )
                val first = async { runtime.signInWithGoogle("challenge-port-first") }
                withTimeout(3_000) { firstOpened.await() }
                val second = async { runtime.signInWithGoogle("challenge-port-second") }
                val secondResult = withTimeout(6_000) { second.await() }
                assertTrue(secondResult.isSuccess, "replacement must reuse the single configured port: ${secondResult.exceptionOrNull()}")
                assertTrue(secondResult.getOrNull().orEmpty().startsWith("eyJ"))
                val firstResult = withTimeout(3_000) { first.await() }
                assertTrue(firstResult.isFailure, "cancelled first attempt must fail")
                assertEquals(2, opened.get(), "both attempts opened the browser exactly once")
                runtime.stopAndJoin()
            } finally {
                solver.close()
                yt.http.close()
                scope.cancel()
                delete(dir)
            }
        }
    }

    @Test
    fun threeOverlappingOidcAttemptsSerializeLoopbackCleanupOnSinglePort() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val store = FakeSecretStore()
            val yt = FakeYt()
            val solver = DesktopJsSolver(denoPath = null)
            val port = freePort()
            try {
                val openedNonces = CopyOnWriteArrayList<String>()
                val aOpened = CompletableDeferred<Unit>()
                val releaseA = CountDownLatch(1)
                val bRelease = CompletableDeferred<Unit>()
                val bEnteredHook = CompletableDeferred<Unit>()
                val hookBlocked = AtomicBoolean(false)
                val runtime = DesktopAccountRuntime(
                    yt = yt,
                    youtubeSecrets = store,
                    solver = solver,
                    scope = scope,
                    prefs = FilePrefs(dir.resolve("prefs.json")),
                    connect = null,
                    connectConfigured = true,
                    googleConfig = GoogleOAuthConfig(
                        webClientId = "web-client-123.apps.googleusercontent.com",
                        desktopClientId = null,
                        ports = listOf(port),
                    ),
                    googleAuthFactory = { cfg -> DesktopGoogleAuth(cfg, jwksFetcher = TestJwksFetcher(testJwks())) },
                    openBrowser = { url ->
                        val query = parseQuery(url)
                        val nonce = query["nonce"].orEmpty()
                        openedNonces += nonce
                        when (nonce) {
                            "challenge-A" -> {
                                aOpened.complete(Unit)
                                releaseA.await(5, TimeUnit.SECONDS)
                                true
                            }
                            "challenge-C" -> {
                                assertEquals(
                                    "http://127.0.0.1:$port/",
                                    query["redirect_uri"],
                                    "replacement must reuse the single configured port after cleanup",
                                )
                                val token = jwt("web-client-123.apps.googleusercontent.com", nonce)
                                LoopbackHttpTestClient.postDone(
                                    port,
                                    formEncode(mapOf("id_token" to token, "state" to query.getValue("state"))),
                                    csrf = LoopbackHttpTestClient.authPageCsrf(port),
                                ).status == 200
                            }
                            else -> false
                        }
                    },
                )
                val a = async { runtime.signInWithGoogle("challenge-A") }
                withTimeout(5_000) { aOpened.await() }
                runtime.beforeOidcRegisterForTest = {
                    if (hookBlocked.compareAndSet(false, true)) {
                        bEnteredHook.complete(Unit)
                        bRelease.await()
                    }
                }
                // B registers and cancels A, but is held before it can start its lazy attempt.
                val b = async { runtime.signInWithGoogle("challenge-B") }
                withTimeout(3_000) { bEnteredHook.await() }
                // C replaces B before B starts; C must still wait for A's loopback server cleanup.
                val c = async { runtime.signInWithGoogle("challenge-C") }
                delay(150)
                assertFalse(c.isCompleted, "C must not bypass A's outstanding loopback cleanup")
                assertFalse(b.isCompleted)
                assertEquals(listOf("challenge-A"), openedNonces.toList(), "only A opened the browser so far")
                releaseA.countDown()
                val cResult = withTimeout(6_000) { c.await() }
                assertTrue(cResult.isSuccess, "C must reuse the single port after A cleanup: ${cResult.exceptionOrNull()?.message}")
                assertTrue(cResult.getOrNull().orEmpty().startsWith("eyJ"))
                bRelease.complete(Unit)
                val aResult = withTimeout(3_000) { a.await() }
                val bResult = withTimeout(3_000) { b.await() }
                assertTrue(aResult.isFailure, "cancelled A must fail")
                assertTrue(bResult.isFailure, "B cancelled before start must fail")
                assertEquals(listOf("challenge-A", "challenge-C"), openedNonces.toList(), "B must never open a browser")
                runtime.stopAndJoin()
            } finally {
                solver.close()
                yt.http.close()
                scope.cancel()
                delete(dir)
            }
        }
    }

    @Test
    fun oidcCleanupTimeoutFailsExplicitlyWithoutStartingReplacement() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val store = FakeSecretStore()
            val yt = FakeYt()
            val solver = DesktopJsSolver(denoPath = null)
            val port = freePort()
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val opened = CopyOnWriteArrayList<String>()
            try {
                val runtime = DesktopAccountRuntime(
                    yt = yt,
                    youtubeSecrets = store,
                    solver = solver,
                    scope = scope,
                    prefs = FilePrefs(dir.resolve("prefs.json")),
                    connect = null,
                    connectConfigured = true,
                    googleConfig = GoogleOAuthConfig(
                        webClientId = "web-client-123.apps.googleusercontent.com",
                        desktopClientId = null,
                        ports = listOf(port),
                    ),
                    googleAuthFactory = { cfg -> DesktopGoogleAuth(cfg, jwksFetcher = TestJwksFetcher(testJwks())) },
                    openBrowser = { url ->
                        val query = parseQuery(url)
                        val nonce = query["nonce"].orEmpty()
                        opened += nonce
                        if (nonce == "blocked-A") {
                            entered.complete(Unit)
                            release.await(5, TimeUnit.SECONDS)
                            true
                        } else {
                            val token = jwt("web-client-123.apps.googleusercontent.com", nonce)
                            LoopbackHttpTestClient.postDone(
                                port,
                                formEncode(mapOf("id_token" to token, "state" to query.getValue("state"))),
                                csrf = LoopbackHttpTestClient.authPageCsrf(port),
                            ).status == 200
                        }
                    },
                )
                runtime.oidcCleanupTimeoutMsForTest = 250L
                try {
                    val blocked = async { runtime.signInWithGoogle("blocked-A") }
                    withTimeout(5_000) { entered.await() }
                    val timedOut = withTimeout(3_000) { runtime.signInWithGoogle("blocked-B") }
                    assertTrue(timedOut.isFailure, "cleanup timeout must be reported as failure")
                    val error = timedOut.exceptionOrNull()
                    assertTrue(error is SignInError)
                    assertFalse("blocked-B" in opened, "replacement must not open a browser before cleanup")
                    release.countDown()
                    val aResult = withTimeout(3_000) { blocked.await() }
                    assertTrue(aResult.isFailure)
                    runtime.oidcCleanupTimeoutMsForTest = null
                    // After cleanup, a fresh attempt can reuse the same port normally.
                    val next = withTimeout(3_000) { runtime.signInWithGoogle("challenge-next") }
                    assertTrue(next.isSuccess, "fresh attempt should work: ${next.exceptionOrNull()}")
                    assertTrue(next.getOrNull().orEmpty().startsWith("eyJ"))
                    assertFalse("blocked-B" in opened)
                    runtime.stopAndJoin()
                } finally {
                    release.countDown()
                    runCatching { runtime.stopAndJoin() }
                }
            } finally {
                solver.close()
                yt.http.close()
                scope.cancel()
                delete(dir)
            }
        }
    }

    @Test
    fun oidcTimeoutAfterLifetimeAcquisitionReleasesMutexAndNextLoginSucceeds() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val store = FakeSecretStore()
            val yt = FakeYt()
            val solver = DesktopJsSolver(denoPath = null)
            try {
                val calls = AtomicInteger()
                val hookEntered = CompletableDeferred<Unit>()
                val hookOnce = AtomicBoolean(true)
                val runtime = DesktopAccountRuntime(
                    yt = yt,
                    youtubeSecrets = store,
                    solver = solver,
                    scope = scope,
                    prefs = FilePrefs(dir.resolve("prefs.json")),
                    connect = null,
                    connectConfigured = true,
                    googleConfig = GoogleOAuthConfig(
                        webClientId = "web-client-123.apps.googleusercontent.com",
                        desktopClientId = null,
                        ports = listOf(freePort()),
                    ),
                    googleSignInRunner = { nonce, _ ->
                        calls.incrementAndGet()
                        Result.success("token-$nonce")
                    },
                )
                runtime.oidcCleanupTimeoutMsForTest = 150L
                runtime.afterOidcLifetimeLockedForTest = {
                    if (hookOnce.compareAndSet(true, false)) {
                        hookEntered.complete(Unit)
                        awaitCancellation()
                    }
                }
                val first = async { runtime.signInWithGoogle("challenge-timeout") }
                withTimeout(3_000) { hookEntered.await() }
                val firstResult = withTimeout(3_000) { first.await() }
                assertTrue(firstResult.isFailure, "timeout after lifetime acquisition must fail")
                assertEquals(0, calls.get(), "timed-out attempt must never start its OIDC job")
                runtime.oidcCleanupTimeoutMsForTest = null
                runtime.afterOidcLifetimeLockedForTest = null
                val next = withTimeout(3_000) { runtime.signInWithGoogle("challenge-next") }
                assertTrue(next.isSuccess, "lifetime mutex must be released after lost acquisition result: ${next.exceptionOrNull()}")
                assertEquals("token-challenge-next", next.getOrNull())
                assertEquals(1, calls.get())
                runtime.stopAndJoin()
            } finally {
                solver.close()
                yt.http.close()
                scope.cancel()
                delete(dir)
            }
        }
    }

    @Test
    fun oidcCancellationAtLifetimeAcquisitionReleasesMutexAndNextLoginSucceeds() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val store = FakeSecretStore()
            val yt = FakeYt()
            val solver = DesktopJsSolver(denoPath = null)
            try {
                val calls = AtomicInteger()
                val hookEntered = CompletableDeferred<Unit>()
                val runtime = DesktopAccountRuntime(
                    yt = yt,
                    youtubeSecrets = store,
                    solver = solver,
                    scope = scope,
                    prefs = FilePrefs(dir.resolve("prefs.json")),
                    connect = null,
                    connectConfigured = true,
                    googleConfig = GoogleOAuthConfig(
                        webClientId = "web-client-123.apps.googleusercontent.com",
                        desktopClientId = null,
                        ports = listOf(freePort()),
                    ),
                    googleSignInRunner = { nonce, _ ->
                        calls.incrementAndGet()
                        Result.success("token-$nonce")
                    },
                )
                runtime.afterOidcLifetimeLockedForTest = {
                    hookEntered.complete(Unit)
                    awaitCancellation()
                }
                val attempt = async { runtime.signInWithGoogle("challenge-cancel") }
                withTimeout(3_000) { hookEntered.await() }
                attempt.cancelAndJoin()
                assertEquals(0, calls.get(), "cancelled attempt must never start its OIDC job")
                runtime.afterOidcLifetimeLockedForTest = null
                val next = withTimeout(3_000) { runtime.signInWithGoogle("challenge-next") }
                assertTrue(next.isSuccess, "lifetime mutex must be released after cancellation: ${next.exceptionOrNull()}")
                assertEquals("token-challenge-next", next.getOrNull())
                assertEquals(1, calls.get())
                runtime.stopAndJoin()
            } finally {
                solver.close()
                yt.http.close()
                scope.cancel()
                delete(dir)
            }
        }
    }

    @Test
    fun completedButUndeliveredOidcResultCannotWinAfterReplacement() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val store = FakeSecretStore()
            val yt = FakeYt()
            val solver = DesktopJsSolver(denoPath = null)
            try {
                val calls = AtomicInteger()
                val firstHookEntered = CompletableDeferred<Unit>()
                val releaseFirstHook = CompletableDeferred<Unit>()
                val hookOnce = AtomicBoolean(true)
                val runtime = DesktopAccountRuntime(
                    yt = yt,
                    youtubeSecrets = store,
                    solver = solver,
                    scope = scope,
                    prefs = FilePrefs(dir.resolve("prefs.json")),
                    connect = null,
                    connectConfigured = true,
                    googleConfig = GoogleOAuthConfig(
                        webClientId = "web-client-123.apps.googleusercontent.com",
                        desktopClientId = null,
                        ports = listOf(freePort()),
                    ),
                    googleSignInRunner = { nonce, _ ->
                        calls.incrementAndGet()
                        Result.success("token-$nonce")
                    },
                )
                runtime.beforeOidcResultCheckForTest = {
                    if (hookOnce.compareAndSet(true, false)) {
                        firstHookEntered.complete(Unit)
                        releaseFirstHook.await()
                    }
                }
                val first = async { runtime.signInWithGoogle("challenge-1") }
                withTimeout(3_000) { firstHookEntered.await() }
                // First job has completed but its result is not yet consumed; a new attempt replaces ownership.
                val second = async { runtime.signInWithGoogle("challenge-2") }
                val secondResult = withTimeout(3_000) { second.await() }
                assertTrue(secondResult.isSuccess, "new attempt must win: ${secondResult.exceptionOrNull()}")
                assertEquals("token-challenge-2", secondResult.getOrNull())
                releaseFirstHook.complete(Unit)
                val firstResult = withTimeout(3_000) { first.await() }
                assertTrue(firstResult.isFailure, "completed-but-undelivered prior result must fail after replacement")
                assertNull(firstResult.getOrNull())
                runtime.stopAndJoin()
            } finally {
                solver.close()
                yt.http.close()
                scope.cancel()
                delete(dir)
            }
        }
    }

    @Test
    fun signOutDuringOidcRegistrationInvalidatesLazyAttempt() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val store = FakeSecretStore()
            val yt = FakeYt()
            val solver = DesktopJsSolver(denoPath = null)
            try {
                val calls = AtomicInteger()
                val registerEntered = CompletableDeferred<Unit>()
                val releaseRegister = CompletableDeferred<Unit>()
                val hookOnce = AtomicBoolean(true)
                val runtime = DesktopAccountRuntime(
                    yt = yt,
                    youtubeSecrets = store,
                    solver = solver,
                    scope = scope,
                    prefs = FilePrefs(dir.resolve("prefs.json")),
                    connect = null,
                    connectConfigured = true,
                    googleConfig = GoogleOAuthConfig(
                        webClientId = "web-client-123.apps.googleusercontent.com",
                        desktopClientId = null,
                        ports = listOf(freePort()),
                    ),
                    googleSignInRunner = { nonce, _ ->
                        calls.incrementAndGet()
                        Result.success("token-$nonce")
                    },
                )
                runtime.beforeOidcRegisterForTest = {
                    if (hookOnce.compareAndSet(true, false)) {
                        registerEntered.complete(Unit)
                        releaseRegister.await()
                    }
                }
                val attempt = async { runtime.signInWithGoogle("challenge-signout") }
                withTimeout(3_000) { registerEntered.await() }
                runCatching { runtime.signOutAll() }
                releaseRegister.complete(Unit)
                val result = withTimeout(3_000) { attempt.await() }
                assertTrue(result.isFailure, "sign-out during registration must cancel the attempt")
                assertEquals(0, calls.get(), "lazy OIDC job must never start after sign-out invalidated it")
                runtime.beforeOidcRegisterForTest = null

                // A fresh attempt after sign-out owns a new generation and succeeds.
                val next = withTimeout(3_000) { runtime.signInWithGoogle("challenge-next") }
                assertTrue(next.isSuccess, "post-sign-out attempt should work: ${next.exceptionOrNull()}")
                assertEquals("token-challenge-next", next.getOrNull())
                assertEquals(1, calls.get())
                runtime.stopAndJoin()
            } finally {
                solver.close()
                yt.http.close()
                scope.cancel()
                delete(dir)
            }
        }
    }

    @Test
    fun restoreRunsOnceAndLatePremiumUpgradesBadge() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val validCookie = "SAPISID=abc; __Secure-3PAPISID=def; PREF=f1=1"
            val store = FakeSecretStore(validCookie)
            val yt = FakeYt()
            val gate = CompletableDeferred<Unit>()
            yt.probeGate = gate
            val solver = DesktopJsSolver(denoPath = null)
            try {
                val prefs = FilePrefs(dir.resolve("prefs.json"))
                val runtime = DesktopAccountRuntime(
                    yt = yt,
                    youtubeSecrets = store,
                    solver = solver,
                    scope = scope,
                    prefs = prefs,
                    connect = null,
                    connectConfigured = false,
                    googleConfig = GoogleOAuthConfig(null, null, GoogleOAuthConfig.DEFAULT_PORTS),
                )
                runtime.restoreOnce()
                assertTrue(awaitTrue { runtime.accountUi.value.signedIn && runtime.accountUi.value.loading })
                val genWhileLoading = runtime.accountUi.value.sessionGeneration
                assertTrue(runtime.accountUi.value.account == null)
                // A second restore request is a no-op: local storage and cookie application happen exactly once.
                runtime.restoreOnce()
                assertEquals(1, store.getCalls.get(), "secrets restored exactly once")
                assertEquals(1, yt.setCookieCalls.get(), "cookie applied exactly once")
                // The account/premium refresh is launched asynchronously after the state flips to loading.
                assertTrue(awaitTrue { yt.accountCalls.get() == 1 }, "account info requested exactly once")
                assertTrue(runtime.youtubeCapability() == FeatureState.Probing)
                yt.probeResult = true
                gate.complete(Unit)
                assertTrue(awaitTrue {
                    runtime.accountUi.value.loading.not() && runtime.accountUi.value.signedIn &&
                        runtime.accountUi.value.premium == true && runtime.accountUi.value.account != null
                })
                assertEquals("Test User", runtime.accountUi.value.account?.name)
                assertTrue(runtime.accountUi.value.sessionGeneration >= genWhileLoading)
                assertEquals(1, yt.probeCalls.get(), "no duplicate account/probe request from Main")
                runtime.stopAndJoin()
            } finally {
                solver.close()
                yt.http.close()
                scope.cancel()
                delete(dir)
            }
        }
    }

    @Test
    fun missingDenoAndRamStayLimited() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val store = FakeSecretStore("SAPISID=abc; __Secure-3PAPISID=def", isPersistent = false)
            val yt = FakeYt()
            val solver = DesktopJsSolver(denoPath = null)
            try {
                val prefs = FilePrefs(dir.resolve("prefs.json"))
                val runtime = DesktopAccountRuntime(
                    yt = yt,
                    youtubeSecrets = store,
                    solver = solver,
                    scope = scope,
                    prefs = prefs,
                    connect = null,
                    connectConfigured = false,
                    googleConfig = GoogleOAuthConfig(null, null, GoogleOAuthConfig.DEFAULT_PORTS),
                )
                runtime.restoreOnce()
                assertTrue(awaitTrue { runtime.accountUi.value.signedIn && !runtime.accountUi.value.loading })
                val cap = runtime.youtubeCapability()
                assertIs<FeatureState.Degraded>(cap)
                assertEquals(ReasonCode.RUNTIME_MISSING, cap.reasonCode)
                assertTrue(cap.isUsable, "basic signed-in playback/library remains available")
                assertTrue(cap.message.contains(denoSolverUnavailableMessage()), cap.message)
                assertTrue(
                    cap.message.contains(tr("Сеанс действует до закрытия приложения", "This session lasts until you close the app")),
                    cap.message,
                )
                assertFalse(cap.isReady)
                assertFalse(store.isPersistent)
                assertNotNull(runtime.accountUi.value.onSignOutAll)
                runtime.stopAndJoin()
            } finally {
                solver.close()
                yt.http.close()
                scope.cancel()
                delete(dir)
            }
        }
    }

    @Test
    fun unauthorizedClearsOnlyYoutubeAndShowsOneNotice() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val validCookie = "SAPISID=abc; __Secure-3PAPISID=def"
            val store = FakeSecretStore(validCookie)
            val yt = FakeYt()
            val solver = DesktopJsSolver(denoPath = null)
            DesktopTestBroker().use { broker ->
                broker.nextIdentity("a1", "pc1")
                val http = HttpClient { install(WebSockets) }
                val client = ConnectClient(
                    http = http,
                    secrets = InMemorySecretStore(),
                    prefs = MemoryPrefs(),
                    device = { DeviceInfo("pc1", "windows", "model", "1.0") },
                    urlProvider = { broker.url() },
                    userAgent = "xMusic/test",
                )
                try {
                    assertTrue(client.pair("123456").isSuccess)
                    assertTrue(awaitTrue(5_000) { client.ui.value.ready && client.ui.value.deviceId == "pc1" })
                    val prefs = FilePrefs(dir.resolve("prefs.json"))
                    val runtime = DesktopAccountRuntime(
                        yt = yt,
                        youtubeSecrets = store,
                        solver = solver,
                        scope = scope,
                        prefs = prefs,
                        connect = client,
                        connectConfigured = true,
                        googleConfig = GoogleOAuthConfig(null, null, GoogleOAuthConfig.DEFAULT_PORTS),
                    )
                    val notices = CopyOnWriteArrayList<String>()
                    runtime.setNoticeHandler { notices += it }
                    runtime.restoreOnce()
                    assertTrue(awaitTrue { runtime.accountUi.value.signedIn && !runtime.accountUi.value.loading })
                    val genBefore = runtime.accountUi.value.sessionGeneration

                    val hook = assertNotNull(yt.onUnauthorized, "DesktopYouTubeAuth must install the 401 hook")
                    hook.invoke()
                    assertTrue(awaitTrue { !runtime.accountUi.value.signedIn })
                    assertEquals(
                        listOf(tr("Сессия YouTube Music истекла — войдите снова", "YouTube Music session expired — sign in again")),
                        notices.toList(),
                        "401 must produce exactly one notice",
                    )
                    assertFalse(runtime.accountUi.value.signedIn)
                    assertNull(runtime.accountUi.value.account)
                    assertNull(runtime.accountUi.value.premium)
                    assertTrue(runtime.accountUi.value.sessionGeneration > genBefore)
                    assertNull(store.get(), "YouTube secret cleared")
                    assertNull(yt.cookieHeader, "YouTube cookie cleared")
                    assertTrue(client.ui.value.linked && client.ui.value.ready, "401 must not unlink Connect")
                    val prefsText = prefs.file.toFile().takeIf { it.isFile }?.readText().orEmpty()
                    assertFalse("SAPISID" in prefsText || "abc" in prefsText, "no session data in prefs")
                    assertTrue(notices.none { "SAPISID" in it || "abc" in it || "def" in it })
                    runtime.stopAndJoin()
                } finally {
                    runCatching { client.close() }
                    runCatching { http.close() }
                }
            }
            runCatching { solver.close() }
            yt.http.close()
            scope.cancel()
            delete(dir)
        }
    }

    @Test
    fun cancelOr401DuringProbeCannotRestoreLogin() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val solver = DesktopJsSolver(denoPath = null)
            val sourceCookie = "SAPISID=new; __Secure-3PAPISID=new-psid"
            try {
                // Cancellation during the probe must roll back the in-memory session and never persist it.
                val store1 = FakeSecretStore()
                val yt1 = FakeYt()
                val entered = CompletableDeferred<Unit>()
                val gate = CompletableDeferred<Unit>()
                yt1.probeEntered = entered
                yt1.probeGate = gate
                val runtime1 = DesktopAccountRuntime(
                    yt = yt1, youtubeSecrets = store1, solver = solver, scope = scope,
                    prefs = FilePrefs(dir.resolve("p1.json")), connect = null, connectConfigured = false,
                )
                val attempt = async { runCatching { runtime1.auth.applyCookies(sourceCookie) } }
                withTimeout(3_000) { entered.await() }
                assertTrue(runtime1.auth.state.value.loading)
                attempt.cancelAndJoin()
                gate.complete(Unit)
                delay(100)
                assertFalse(runtime1.auth.state.value.signedIn)
                assertFalse(runtime1.auth.state.value.loading)
                assertNull(store1.get(), "cancelled probe must not persist cookies")
                assertEquals(0, store1.putCalls.get())
                assertNull(yt1.cookieHeader, "cancelled probe must clear InnerTube cookies")
                runtime1.stopAndJoin()
                yt1.http.close()

                // 401 arriving during the probe invalidates the operation and cannot publish signedIn=true.
                val store2 = FakeSecretStore()
                val yt2 = object : InnerTube(HttpClient()) {
                    val http = HttpClient()
                    var cookieHeader: String? = null
                    override fun setCookie(raw: String?) {
                        cookieHeader = raw
                        super.setCookie(raw)
                    }
                    override suspend fun accountInfo(): YouTubeAccountInfo =
                        YouTubeAccountInfo("Test User", "u@example.com", null, null)
                    override suspend fun probePremium(probeVideoId: String): Boolean {
                        onUnauthorized?.invoke()
                        return false
                    }
                }
                val runtime2 = DesktopAccountRuntime(
                    yt = yt2, youtubeSecrets = store2, solver = solver, scope = scope,
                    prefs = FilePrefs(dir.resolve("p2.json")), connect = null, connectConfigured = false,
                )
                val result = runtime2.auth.applyCookies("SAPISID=other; __Secure-3PAPISID=other-psid")
                assertTrue(result.isFailure, "401 during probe must not report success")
                assertFalse(runtime2.auth.state.value.signedIn)
                assertFalse(runtime2.auth.state.value.loading)
                assertTrue(runtime2.auth.state.value.sessionExpiredNotice)
                assertNull(store2.get())
                assertEquals(0, store2.putCalls.get())
                assertNull(yt2.cookieHeader)
                runtime2.stopAndJoin()
                yt2.http.close()
            } finally {
                solver.close()
                scope.cancel()
                delete(dir)
            }
        }
    }

    @Test
    fun failedLogoutRetriesBeforeNextRestore() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val validCookie = "SAPISID=abc; __Secure-3PAPISID=def"
            val store = FakeSecretStore(validCookie)
            store.failClearCount = 1
            val yt = FakeYt()
            val solver = DesktopJsSolver(denoPath = null)
            try {
                val prefs = FilePrefs(dir.resolve("prefs.json"))
                val runtime = DesktopAccountRuntime(
                    yt = yt, youtubeSecrets = store, solver = solver, scope = scope,
                    prefs = prefs, connect = null, connectConfigured = false,
                )
                runtime.restoreOnce()
                assertTrue(awaitTrue { runtime.accountUi.value.signedIn && !runtime.accountUi.value.loading })
                val result = runtime.signOutAll()
                assertTrue(result.isFailure, "failed durable deletion must be reported honestly")
                assertEquals("1", prefs.get(PREF_YOUTUBE_CLEAR_PENDING), "pending clear marker saved")
                assertFalse(runtime.auth.state.value.signedIn)
                assertNotNull(store.stored, "failed clear leaves the old blob until retried")
                runtime.stopAndJoin()
                yt.http.close()

                // Next start retries the pending clear before restore and never resurrects the session.
                val yt2 = FakeYt()
                val runtime2 = DesktopAccountRuntime(
                    yt = yt2, youtubeSecrets = store, solver = solver, scope = scope,
                    prefs = prefs, connect = null, connectConfigured = false,
                )
                runtime2.restoreOnce()
                assertFalse(runtime2.accountUi.value.signedIn)
                assertNull(store.get(), "pending clear removed the stored session before restore")
                assertNull(prefs.get(PREF_YOUTUBE_CLEAR_PENDING), "marker removed after successful retry")
                assertNull(yt2.cookieHeader)
                assertTrue(store.clearCalls.get() >= 2)
                runtime2.stopAndJoin()
                yt2.http.close()
            } finally {
                solver.close()
                scope.cancel()
                delete(dir)
            }
        }
    }

    private class HangingHost(
        connect: ConnectClient,
        scope: CoroutineScope,
        auth: DesktopYouTubeAuth,
    ) : DesktopYtSyncHost(connect, scope, auth) {
        val entered = CompletableDeferred<Unit>()
        val cancelled = AtomicBoolean(false)
        override suspend fun receiveFromUri(rawUri: String, linkId: String?, expectedSender: String?): Result<String> {
            entered.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.set(true)
            }
        }
    }

    private class StallingShowHost(
        connect: ConnectClient,
        scope: CoroutineScope,
        auth: DesktopYouTubeAuth,
        private val onCookieRead: () -> Unit,
    ) : DesktopYtSyncHost(
        connect = connect,
        scope = scope,
        cookiesProvider = {
            onCookieRead()
            auth.currentCookieHeader()
        },
        onCookiesReceived = { auth.applySyncedCookies(it) },
        sessionIdentity = { auth.sessionEpoch },
    )

    @Test
    fun cancelQrInvalidatesAuthorizationSynchronouslyWhileQrConsumerStalled() = runBlocking {
        withLang("en") {
            val dir = tempDir()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val validCookie = "SAPISID=abc; __Secure-3PAPISID=def"
            val store = FakeSecretStore(validCookie)
            val yt = FakeYt()
            val solver = DesktopJsSolver(denoPath = null)
            DesktopTestBroker().use { broker ->
                broker.nextIdentity("a1", "pc1")
                val http = HttpClient { install(WebSockets) }
                val client = ConnectClient(
                    http = http,
                    secrets = InMemorySecretStore(),
                    prefs = MemoryPrefs(),
                    device = { DeviceInfo("pc1", "windows", "model", "1.0") },
                    urlProvider = { broker.url() },
                    userAgent = "xMusic/test",
                )
                try {
                    assertTrue(client.pair("123456").isSuccess)
                    assertTrue(awaitTrue(5_000) { client.ui.value.ready && client.ui.value.deviceId == "pc1" })
                    val stallRefresh = AtomicBoolean(false)
                    val showStalled = CountDownLatch(1)
                    val releaseShow = CountDownLatch(1)
                    val releaseTimedOut = AtomicBoolean(false)
                    val qrCompletions = Channel<Unit>(Channel.UNLIMITED)
                    var hostRef: DesktopYtSyncHost? = null
                    val runtime = DesktopAccountRuntime(
                        yt = yt,
                        youtubeSecrets = store,
                        solver = solver,
                        scope = scope,
                        prefs = FilePrefs(dir.resolve("prefs.json")),
                        connect = client,
                        connectConfigured = true,
                        googleConfig = GoogleOAuthConfig(null, null, GoogleOAuthConfig.DEFAULT_PORTS),
                        hostFactory = { c, s, a ->
                            StallingShowHost(c, s, a) {
                                if (stallRefresh.compareAndSet(true, false)) {
                                    showStalled.countDown()
                                    if (!releaseShow.await(5, TimeUnit.SECONDS)) releaseTimedOut.set(true)
                                }
                            }.also { hostRef = it }
                        },
                    )
                    runtime.onQrOperationCompletedForTest = { qrCompletions.trySend(Unit) }
                    try {
                        runtime.restoreOnce()
                        assertTrue(awaitTrue { runtime.accountUi.value.signedIn && !runtime.accountUi.value.loading })
                        val host = assertNotNull(hostRef)
                        runtime.showQr()
                        withTimeout(5_000) { qrCompletions.receive() }
                        assertNotNull(host.ui.value.uri, "initial QR offer was not published")
                        val parsed = assertNotNull(parseYtSyncUri(assertNotNull(host.ui.value.uri)))
                        // Stall the single QR consumer inside a refresh's cookie read, then close the sheet.
                        stallRefresh.set(true)
                        runtime.refreshQr()
                        assertTrue(showStalled.await(5, TimeUnit.SECONDS), "refresh did not reach the stalled consumer")
                        runtime.cancelQr()
                        // Cancellation must revoke and clear the offer synchronously even while the single QR
                        // consumer remains blocked inside the suspended refresh's cookie read.
                        assertNull(host.ui.value.uri, "cancelQr must clear the offer while the QR consumer is stalled")
                        assertNull(host.activeOfferKeyForTest(), "cancelQr must wipe the one-time key synchronously")
                        broker.pushRaw(buildJsonObject {
                            put("t", "yt.sync.req")
                            put("from", "phone1")
                            put("id", 91)
                            put("sid", parsed.sid)
                            put("challenge", "ch-stalled-cancel")
                        })
                        assertTrue(
                            awaitTrue(5_000) { broker.receivedMessages("yt.sync.res").isNotEmpty() },
                            "request against a cancelled offer must receive the expired refusal",
                        )
                        val refusal = broker.receivedMessages("yt.sync.res").last()
                        assertEquals("expired", refusal["error"]?.jsonPrimitive?.contentOrNull)
                        assertNull(refusal["nonce"]?.jsonPrimitive?.contentOrNull)
                        assertNull(refusal["ct"]?.jsonPrimitive?.contentOrNull)
                        releaseShow.countDown()
                        // Wait for the stalled refresh operation itself to settle at its publication decision.
                        withTimeout(5_000) { qrCompletions.receive() }
                        assertFalse(releaseTimedOut.get(), "refresh release latch timed out")
                        assertNull(host.ui.value.uri, "suspended refresh must not publish after cancellation")
                        assertNull(host.activeOfferKeyForTest())
                    } finally {
                        releaseShow.countDown()
                        runtime.stopAndJoin()
                    }
                } finally {
                    runCatching { client.close() }
                    runCatching { http.close() }
                }
            }
            runCatching { solver.close() }
            yt.http.close()
            scope.cancel()
            delete(dir)
        }
    }

    @Test
    fun shutdownCancelsOidcAndReceive() = runBlocking {
        val dir = tempDir()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = FakeSecretStore()
        val yt = FakeYt()
        val solver = DesktopJsSolver(denoPath = null)
        val http = HttpClient { install(WebSockets) }
        val client = ConnectClient(
            http = http,
            secrets = InMemorySecretStore(),
            prefs = MemoryPrefs(),
            device = { DeviceInfo("pc1", "windows", "model", "1.0") },
            urlProvider = { "ws://127.0.0.1:1/ws" },
            userAgent = "xMusic/test",
        )
        try {
            val oidcEntered = CompletableDeferred<Unit>()
            val oidcCancelled = AtomicBoolean(false)
            var fakeHost: HangingHost? = null
            val runtime = DesktopAccountRuntime(
                yt = yt,
                youtubeSecrets = store,
                solver = solver,
                scope = scope,
                prefs = FilePrefs(dir.resolve("prefs.json")),
                connect = client,
                connectConfigured = true,
                googleConfig = GoogleOAuthConfig("web-client", null, listOf(freePort())),
                googleSignInRunner = { _, _ ->
                    oidcEntered.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        oidcCancelled.set(true)
                    }
                },
                hostFactory = { c, s, a -> HangingHost(c, s, a).also { fakeHost = it } },
            )
            val host = assertNotNull(fakeHost)
            val oidc = async { runtime.signInWithGoogle("challenge-x") }
            val receive = async { runtime.receiveUri("xmusic://yt-sync?d=phone&s=sid&k=short") }
            withTimeout(3_000) { oidcEntered.await() }
            withTimeout(3_000) { host.entered.await() }
            assertFalse(oidc.isCompleted)
            assertFalse(receive.isCompleted)
            withTimeout(3_000) { runtime.stopAndJoin() }
            val oidcResult = withTimeout(3_000) { oidc.await() }
            val receiveResult = withTimeout(3_000) { receive.await() }
            assertTrue(oidcResult.isFailure, "shutdown must not report cancelled OIDC as success")
            assertTrue(receiveResult.isFailure, "shutdown must cancel active receive")
            assertTrue(oidcCancelled.get(), "OIDC job must be cancelled")
            assertTrue(host.cancelled.get(), "receive job must be cancelled")
            assertEquals(0, store.putCalls.get())
            withTimeout(1_000) { runtime.stopAndJoin() }
        } finally {
            runCatching { client.close() }
            runCatching { http.close() }
            solver.close()
            yt.http.close()
            scope.cancel()
            delete(dir)
        }
    }

    private companion object {
        val RSA_KEY: KeyPair by lazy {
            KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        }
    }
}
