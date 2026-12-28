package win.milmanart.xmusic.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import win.milmanart.xmusic.tr
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopGoogleAuthTest {
    private val loopback: InetAddress = InetAddress.getByName("127.0.0.1")

    private fun freePort(): Int = ServerSocket(0, 1, loopback).use { it.localPort }

    private fun b64url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun jwt(aud: String, nonce: String?, expSeconds: Long = System.currentTimeMillis() / 1000L + 3600L): String {
        val header = b64url("""{"alg":"none","typ":"JWT"}""".toByteArray(Charsets.UTF_8))
        val payload = buildJsonObject {
            put("aud", aud)
            put("sub", "user-1")
            put("email", "user@example.com")
            put("exp", expSeconds)
            if (nonce != null) put("nonce", nonce)
        }.toString().toByteArray(Charsets.UTF_8)
        return "$header.${b64url(payload)}.sig"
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

    private data class HttpResult(val status: Int, val body: String, val contentType: String?)

    private fun httpRequestResult(method: String, url: String, body: String? = null): HttpResult {
        val connection = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5_000
            readTimeout = 5_000
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
        }
        try {
            if (body != null) connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return HttpResult(status, text, connection.contentType)
        } finally {
            connection.disconnect()
        }
    }

    private fun httpRequest(method: String, url: String, body: String? = null): Pair<Int, String> =
        httpRequestResult(method, url, body).let { it.status to it.body }

    private fun parseForm(body: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (part in body.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val k = URLDecoder.decode(if (eq < 0) part else part.substring(0, eq), "UTF-8")
            val v = if (eq < 0) "" else URLDecoder.decode(part.substring(eq + 1), "UTF-8")
            out[k] = v
        }
        return out
    }

    private fun s256(verifier: String): String =
        b64url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    @Test
    fun implicitFlowVerifiesStateAndNonceOverRealLoopback() = runBlocking {
        val busy = ServerSocket(0, 1, loopback)
        val freePort = freePort()
        try {
            val config = GoogleOAuthConfig(
                webClientId = "web-client-123.apps.googleusercontent.com",
                desktopClientId = null,
                ports = listOf(busy.localPort, freePort), // first port occupied -> falls back to the next one
            )
            val auth = DesktopGoogleAuth(config)
            var capturedToken = ""
            val result = auth.signIn(
                nonce = "broker-nonce-xyz",
                timeoutMs = 10_000,
                openBrowser = { url ->
                    val uri = URI(url)
                    assertEquals("accounts.google.com", uri.host)
                    val query = parseQuery(url)
                    assertEquals("web-client-123.apps.googleusercontent.com", query["client_id"])
                    assertEquals("id_token", query["response_type"])
                    assertEquals("http://127.0.0.1:$freePort/", query["redirect_uri"])
                    assertEquals("broker-nonce-xyz", query["nonce"])
                    assertTrue(!query["state"].isNullOrBlank())
                    assertTrue(query["scope"].orEmpty().contains("openid"))

                    // The loopback page serves the hash-extraction page (real HTTP).
                    val page = httpRequest("GET", "http://127.0.0.1:$freePort/")
                    assertEquals(200, page.first)
                    assertTrue(page.second.contains("location.hash"))

                    capturedToken = jwt("web-client-123.apps.googleusercontent.com", "broker-nonce-xyz")
                    val response = httpRequestResult(
                        "POST",
                        "http://127.0.0.1:$freePort/done",
                        formEncode(mapOf("id_token" to capturedToken, "state" to query.getValue("state"))),
                    )
                    assertEquals(200, response.status)
                    val signedInText = tr("Вход выполнен — вкладку можно закрыть", "Signed in — you can close this tab")
                    assertTrue(response.body.contains(signedInText))
                    // authPage writes r.text() into textContent, so the response must be short plain text, not HTML.
                    assertTrue(response.contentType.orEmpty().startsWith("text/plain"), "unexpected content type: ${response.contentType}")
                    assertFalse(response.body.contains("<html") || response.body.contains("<!doctype"), "raw HTML leaked into page text: ${response.body}")
                    assertTrue(response.body.trim().length < 200, "implicit response should stay short")
                    true
                },
            )
            assertTrue(result.isSuccess, "implicit sign-in failed: ${result.exceptionOrNull()?.message}")
            assertEquals(capturedToken, result.getOrNull())
        } finally {
            runCatching { busy.close() }
        }
    }

    private suspend fun implicitResult(
        nonce: String?,
        tokenNonce: String?,
        aud: String = "web-client",
        stateOverride: String? = null,
        timeoutMs: Long = 10_000,
    ): Result<String> {
        val port = freePort()
        val config = GoogleOAuthConfig(webClientId = "web-client", desktopClientId = null, ports = listOf(port))
        val auth = DesktopGoogleAuth(config)
        return auth.signIn(
            nonce = nonce,
            timeoutMs = timeoutMs,
            openBrowser = { url ->
                val query = parseQuery(url)
                val state = stateOverride ?: query.getValue("state")
                val token = jwt(aud, tokenNonce)
                httpRequest(
                    "POST",
                    "http://127.0.0.1:$port/done",
                    formEncode(mapOf("id_token" to token, "state" to state)),
                )
                true
            },
        )
    }

    @Test
    fun rejectsMismatchedStateOrNonce() = runBlocking<Unit> {
        // A wrong-state POST is treated as a stray request: the active sign-in keeps waiting and then times out.
        val badState = implicitResult(
            nonce = "n1",
            tokenNonce = "n1",
            stateOverride = "wrong-state",
            timeoutMs = 450,
        )
        assertTrue(badState.isFailure, "stray state must never produce a token")
        assertTrue(badState.exceptionOrNull() is SignInError)
        assertEquals(
            tr("Время ожидания входа истекло", "Sign-in timed out"),
            badState.exceptionOrNull()?.message,
            "wrong-state stray request must not fail the active sign-in",
        )

        val failedText = tr("Ошибка входа — вернитесь в xMusic", "Sign-in failed — return to xMusic")
        val badNonce = implicitResult(nonce = "expected-nonce", tokenNonce = "other-nonce")
        assertTrue(badNonce.isFailure, "mismatched nonce must be rejected")
        assertTrue(badNonce.exceptionOrNull() is SignInError)
        assertEquals(failedText, badNonce.exceptionOrNull()?.message)

        val badAud = implicitResult(nonce = "expected-nonce", tokenNonce = "expected-nonce", aud = "another-client")
        assertTrue(badAud.isFailure, "mismatched aud must be rejected")
        assertEquals(failedText, badAud.exceptionOrNull()?.message)

        val missingConfig = DesktopGoogleAuth(GoogleOAuthConfig(null, null, listOf(freePort())))
        val unconfigured = missingConfig.signIn(timeoutMs = 1_000, openBrowser = { true })
        assertTrue(unconfigured.isFailure)
        assertEquals(
            tr("OAuth не настроен", "Google sign-in is not configured"),
            unconfigured.exceptionOrNull()?.message,
        )
    }

    @Test
    fun strayWrongStateAndWrongFlowRequestsDoNotCancelActiveImplicitSignIn() = runBlocking {
        val port = freePort()
        val config = GoogleOAuthConfig(webClientId = "web-client", desktopClientId = null, ports = listOf(port))
        val auth = DesktopGoogleAuth(config)
        val successText = tr("Вход выполнен — вкладку можно закрыть", "Signed in — you can close this tab")
        val errorText = tr("Ошибка входа — вернитесь в xMusic", "Sign-in failed — return to xMusic")
        val token = jwt("web-client", "nonce-1")
        val result = auth.signIn(
            nonce = "nonce-1",
            timeoutMs = 10_000,
            openBrowser = { url ->
                val state = parseQuery(url).getValue("state")
                // Wrong-state POST gets a plain-text error and leaves the active attempt waiting.
                val stray = httpRequestResult(
                    "POST",
                    "http://127.0.0.1:$port/done",
                    formEncode(mapOf("id_token" to jwt("web-client", "nonce-1"), "state" to "bogus-state")),
                )
                assertEquals(200, stray.status)
                assertTrue(stray.contentType.orEmpty().startsWith("text/plain"))
                assertTrue(stray.body.contains(errorText), "stray response: ${stray.body}")
                assertFalse(stray.body.contains(successText))
                // A wrong-state /?code=... GET is also a stray and must not kill the sign-in.
                val strayCode = httpRequest("GET", "http://127.0.0.1:$port/?code=evil&state=bogus-state")
                assertTrue(strayCode.second.contains(errorText), "stray code page: ${strayCode.second}")
                assertFalse(strayCode.second.contains(successText))
                // The active attempt is still alive and can complete with a valid POST /done.
                val valid = httpRequestResult(
                    "POST",
                    "http://127.0.0.1:$port/done",
                    formEncode(mapOf("id_token" to token, "state" to state)),
                )
                assertEquals(200, valid.status)
                assertTrue(valid.contentType.orEmpty().startsWith("text/plain"))
                assertTrue(valid.body.contains(successText))
                true
            },
        )
        assertTrue(result.isSuccess, "stray requests must not cancel the active sign-in: ${result.exceptionOrNull()?.message}")
        assertEquals(token, result.getOrNull())
    }

    @Test
    fun implicitRejectsCodeCallback() = runBlocking {
        val port = freePort()
        val config = GoogleOAuthConfig(webClientId = "web-client", desktopClientId = null, ports = listOf(port))
        val auth = DesktopGoogleAuth(config)
        val errorText = tr("Ошибка входа — вернитесь в xMusic", "Sign-in failed — return to xMusic")
        val result = auth.signIn(
            nonce = "nonce-2",
            timeoutMs = 5_000,
            openBrowser = { url ->
                val state = parseQuery(url).getValue("state")
                val response = httpRequest("GET", "http://127.0.0.1:$port/?code=fake-code&state=$state")
                assertTrue(response.second.contains(errorText), "expected error page: ${response.second}")
                true
            },
        )
        assertTrue(result.isFailure, "implicit flow must not accept a code callback")
        assertEquals(errorText, result.exceptionOrNull()?.message)
    }

    @Test
    fun openBrowserFailureReturnsDistinctLocalizedError() = runBlocking {
        val auth = DesktopGoogleAuth(GoogleOAuthConfig("web-client", null, listOf(freePort())))
        val result = auth.signIn(timeoutMs = 5_000, openBrowser = { false })
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is SignInError)
        assertEquals(
            tr("Не удалось открыть браузер", "Could not open the browser"),
            result.exceptionOrNull()?.message,
        )
        assertFalse(
            result.exceptionOrNull()?.message == tr("Вход отменён", "Sign-in cancelled"),
            "browser open failure must not be masked as user cancellation",
        )
    }

    @Test
    fun cancellationPropagatesAndStopsLoopbackServer() = runBlocking {
        val port = freePort()
        val auth = DesktopGoogleAuth(GoogleOAuthConfig("web-client", null, listOf(port)))
        val opened = CompletableDeferred<Unit>()
        val pending = async(Dispatchers.Default) {
            auth.signIn(nonce = "cancel-nonce", timeoutMs = 30_000, openBrowser = { opened.complete(Unit); true })
        }
        withTimeout(3_000) { opened.await() }
        delay(50)
        pending.cancelAndJoin()
        assertTrue(pending.isCancelled)
        assertFailsWith<CancellationException> { pending.await() }
        // The loopback port is released again after cancellation.
        var bound = false
        val deadline = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < deadline) {
            val socket = runCatching { ServerSocket(port, 1, loopback) }.getOrNull()
            if (socket != null) {
                bound = true
                socket.close()
                break
            }
            Thread.sleep(25)
        }
        assertTrue(bound, "loopback server must stop on cancellation")
    }

    @Test
    fun pkceCodeFlowExchangesCodeWithVerifier() = runBlocking<Unit> {
        val tokenServer = HttpServer.create(InetSocketAddress(loopback, 0), 0)
        val tokenHits = AtomicInteger()
        val issuedToken = AtomicReference("")
        val capturedChallenge = AtomicReference("")
        val capturedRedirect = AtomicReference("")
        val capturedNonce = AtomicReference("")
        val tokenError = AtomicReference<String?>(null)
        tokenServer.createContext("/token") { exchange ->
            try {
                tokenHits.incrementAndGet()
                val body = exchange.requestBody.use { it.readBytes().toString(Charsets.UTF_8) }
                val form = parseForm(body)
                if (form["grant_type"] != "authorization_code") tokenError.set("bad grant_type")
                if (form["code"] != "auth-code-123") tokenError.set("bad code")
                if (form["client_id"] != "desktop-client-456") tokenError.set("bad client_id")
                if (form["redirect_uri"] != capturedRedirect.get()) tokenError.set("bad redirect_uri")
                val verifier = form["code_verifier"].orEmpty()
                if (verifier.isEmpty() || s256(verifier) != capturedChallenge.get()) tokenError.set("bad PKCE verifier")
                val token = jwt("desktop-client-456", capturedNonce.get())
                issuedToken.set(token)
                val error = tokenError.get()
                val payload = if (error == null) {
                    buildJsonObject {
                        put("id_token", token)
                        put("access_token", "access-1")
                        put("expires_in", 3600)
                        put("token_type", "Bearer")
                    }.toString()
                } else {
                    buildJsonObject { put("error", "invalid_grant"); put("error_description", error) }.toString()
                }.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(if (error == null) 200 else 400, payload.size.toLong())
                exchange.responseBody.use { it.write(payload) }
            } finally {
                runCatching { exchange.close() }
            }
        }
        tokenServer.start()
        val tokenPort = tokenServer.address.port
        try {
            val port = freePort()
            val config = GoogleOAuthConfig(
                webClientId = "web-client",
                desktopClientId = "desktop-client-456",
                ports = listOf(port),
            )
            val auth = DesktopGoogleAuth(
                config = config,
                tokenEndpoint = "http://127.0.0.1:$tokenPort/token",
            )
            val result = auth.signIn(
                nonce = "pkce-broker-nonce",
                timeoutMs = 10_000,
                openBrowser = { url ->
                    val query = parseQuery(url)
                    assertEquals("code", query["response_type"])
                    assertEquals("desktop-client-456", query["client_id"])
                    assertEquals("S256", query["code_challenge_method"])
                    assertFalse(query.containsKey("id_token"))
                    assertFalse(query["code_challenge"].isNullOrBlank())
                    val state = query.getValue("state")
                    capturedChallenge.set(query.getValue("code_challenge"))
                    capturedNonce.set(query.getValue("nonce"))
                    assertEquals("pkce-broker-nonce", query["nonce"])
                    val redirectUri = query.getValue("redirect_uri")
                    assertEquals("http://127.0.0.1:$port/", redirectUri)
                    capturedRedirect.set(redirectUri)
                    val response = httpRequest("GET", "$redirectUri?code=auth-code-123&state=$state")
                    assertEquals(200, response.first)
                    true
                },
            )
            assertTrue(
                result.isSuccess,
                "PKCE sign-in failed: ${result.exceptionOrNull()?.message}; token server error: ${tokenError.get()}",
            )
            assertNull(tokenError.get())
            assertEquals(issuedToken.get(), result.getOrNull())
            assertEquals(1, tokenHits.get())
            assertFalse(issuedToken.get().isEmpty())
            assertNotNull(capturedChallenge.get().takeIf { it.isNotEmpty() })
        } finally {
            runCatching { tokenServer.stop(0) }
        }
    }

    @Test
    fun pkceExchangeFailureShowsErrorPageNotSuccess() = runBlocking {
        val tokenServer = HttpServer.create(InetSocketAddress(loopback, 0), 0)
        val tokenHits = AtomicInteger()
        tokenServer.createContext("/token") { exchange ->
            try {
                tokenHits.incrementAndGet()
                val payload = buildJsonObject {
                    put("error", "invalid_grant")
                    put("error_description", "bad code")
                }.toString().toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(400, payload.size.toLong())
                exchange.responseBody.use { it.write(payload) }
            } finally {
                runCatching { exchange.close() }
            }
        }
        tokenServer.start()
        val tokenPort = tokenServer.address.port
        try {
            val port = freePort()
            val auth = DesktopGoogleAuth(
                config = GoogleOAuthConfig("web-client", "desktop-client-456", listOf(port)),
                tokenEndpoint = "http://127.0.0.1:$tokenPort/token",
            )
            val successText = tr("Вход выполнен — вкладку можно закрыть", "Signed in — you can close this tab")
            val errorText = tr("Ошибка входа — вернитесь в xMusic", "Sign-in failed — return to xMusic")
            val result = auth.signIn(
                nonce = "pkce-fail-nonce",
                timeoutMs = 5_000,
                openBrowser = { url ->
                    val query = parseQuery(url)
                    val state = query.getValue("state")
                    val response = httpRequest("GET", "http://127.0.0.1:$port/?code=bad-code&state=$state")
                    assertEquals(200, response.first)
                    assertTrue(response.second.contains(errorText), "expected PKCE error page: ${response.second}")
                    assertFalse(response.second.contains(successText), "failure must not show a success page")
                    true
                },
            )
            assertTrue(result.isFailure, "failed token exchange must fail sign-in")
            assertEquals(errorText, result.exceptionOrNull()?.message)
            assertEquals(1, tokenHits.get(), "token exchange must happen before the browser success page")
        } finally {
            runCatching { tokenServer.stop(0) }
        }
    }
}
