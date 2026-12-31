package win.milmanart.xmusic.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import win.milmanart.xmusic.tr
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.BindException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Raised for every sign-in failure; [message] is already localized and never contains tokens. */
class SignInError(message: String) : Exception(message)

private const val DEFAULT_AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
private const val DEFAULT_TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
private const val MAX_BODY_BYTES = 64 * 1024
private const val MAX_TOKEN_RESPONSE_BYTES = 64 * 1024
private const val DEFAULT_CSP = "default-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"

/** Public OAuth client configuration (`google_oauth.json`); no client secret is ever read or stored. */
data class GoogleOAuthConfig(
    val webClientId: String?,
    val desktopClientId: String?,
    val ports: List<Int>,
) {
    companion object {
        const val RESOURCE = "/google_oauth.json"
        val DEFAULT_PORTS: List<Int> = listOf(53682, 53683, 53684)

        @Serializable
        private data class Raw(
            @SerialName("web_client_id") val webClientId: String? = null,
            @SerialName("desktop_client_id") val desktopClientId: String? = null,
            val ports: List<Int>? = null,
        )

        private val json = Json { ignoreUnknownKeys = true }

        fun load(
            resource: String = RESOURCE,
            loader: ClassLoader? = GoogleOAuthConfig::class.java.classLoader,
        ): GoogleOAuthConfig {
            val text = runCatching {
                val stream = GoogleOAuthConfig::class.java.getResourceAsStream(resource)
                    ?: loader?.getResourceAsStream(resource.removePrefix("/"))
                    ?: return GoogleOAuthConfig(null, null, DEFAULT_PORTS)
                stream.use { it.readBytes().toString(Charsets.UTF_8) }
            }.getOrNull()
            val raw = text?.let { runCatching { json.decodeFromString(Raw.serializer(), it) }.getOrNull() }
                ?: return GoogleOAuthConfig(null, null, DEFAULT_PORTS)
            val ports = raw.ports
                ?.filter { it in 1..65535 }
                ?.takeIf { it.isNotEmpty() }
                ?: DEFAULT_PORTS
            return GoogleOAuthConfig(
                webClientId = raw.webClientId?.trim()?.takeIf { it.isNotEmpty() },
                desktopClientId = raw.desktopClientId?.trim()?.takeIf { it.isNotEmpty() },
                ports = ports,
            )
        }
    }
}

/** Opens a URL in the default system browser (returns false when no browser could be started). */
fun openSystemBrowser(url: String): Boolean = runCatching {
    if (!isAllowedExternalUrl(url)) return false
    if (java.awt.Desktop.isDesktopSupported() &&
        java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.BROWSE)
    ) {
        java.awt.Desktop.getDesktop().browse(URI(url))
        true
    } else {
        val os = System.getProperty("os.name").orEmpty()
        val command = when {
            os.contains("win", ignoreCase = true) -> listOf("rundll32", "url.dll,FileProtocolHandler", url)
            os.contains("mac", ignoreCase = true) -> listOf("open", url)
            else -> listOf("xdg-open", url)
        }
        ProcessBuilder(command).start()
        true
    }
}.getOrDefault(false)

/**
 * Google OIDC loopback sign-in (RFC 8252) on `127.0.0.1`:
 *
 * - When `desktop_client_id` is configured: Authorization Code + PKCE (`S256`) with a local token exchange.
 * - Otherwise: implicit `response_type=id_token`; the loopback page extracts `#id_token`/`state` and posts them
 *   to `/done`.
 *
 * Both flows verify `state` in constant time and strictly verify the RS256-signed Google `id_token`
 * ([GoogleIdTokenVerifier]): signature against Google's JWKS, issuer, audience/azp, nonce, required
 * expiration and subject. The `id_token` is never logged. The one-shot [HttpServer] is always stopped in
 * `finally`.
 */
class DesktopGoogleAuth internal constructor(
    private val config: GoogleOAuthConfig = GoogleOAuthConfig.load(),
    private val authEndpoint: String = DEFAULT_AUTH_ENDPOINT,
    private val tokenEndpoint: String = DEFAULT_TOKEN_ENDPOINT,
    jwksFetcher: GoogleJwksFetcher = HttpGoogleJwksFetcher(),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val idTokenVerifier = GoogleIdTokenVerifier(jwksFetcher)
    /** Serializes the complete loopback-server lifetime (bind -> browser -> callback -> stop/executor cleanup). */
    private val lifetimeMutex = Mutex()

    init {
        // Endpoint injection is internal (tests only); production always uses Google's HTTPS endpoints. Loopback
        // HTTP is allowed only for local test servers.
        require(isAllowedOAuthEndpoint(authEndpoint)) { "auth endpoint must be HTTPS or loopback HTTP" }
        require(isAllowedOAuthEndpoint(tokenEndpoint)) { "token endpoint must be HTTPS or loopback HTTP" }
    }

    suspend fun signIn(
        nonce: String? = null,
        timeoutMs: Long = 300_000L,
        openBrowser: (String) -> Boolean = ::openSystemBrowser,
    ): Result<String> {
        val desktopId = config.desktopClientId?.trim()?.takeIf { it.isNotEmpty() }
        val webId = config.webClientId?.trim()?.takeIf { it.isNotEmpty() }
        val usePkce = desktopId != null
        val clientId = desktopId ?: webId
            ?: return Result.failure(SignInError(tr("OAuth не настроен", "Google sign-in is not configured")))
        val expectedNonce = nonce?.trim()?.takeIf { it.isNotEmpty() } ?: randomToken(16)
        val state = randomToken(16)
        val verifier = if (usePkce) randomToken(32) else null
        val challenge = verifier?.let { pkceChallenge(it) }

        // A loopback server from an earlier attempt must finish its cleanup before this attempt may bind a port.
        lifetimeMutex.lock()
        var server: HttpServer? = null
        var executor: ExecutorService? = null
        var boundPort = -1
        try {
            for (port in config.ports) {
                try {
                    val candidate = HttpServer.create(
                        InetSocketAddress(InetAddress.getByName("127.0.0.1"), port),
                        0,
                    )
                    server = candidate
                    boundPort = port
                    break
                } catch (_: BindException) {
                } catch (_: IOException) {
                }
            }
            val srv = server
            if (srv == null || boundPort <= 0) {
                return Result.failure(
                    SignInError(tr("Не удалось запустить локальный сервер входа", "Could not start the local sign-in server")),
                )
            }
            val result = CompletableDeferred<Result<String>>()
            val attempt = Attempt(
                usePkce = usePkce,
                clientId = clientId,
                expectedNonce = expectedNonce,
                state = state,
                verifier = verifier,
                challenge = challenge,
                port = boundPort,
                result = result,
            )
            // Bounded pool: a stalled local connection must not block every other loopback request for the timeout.
            val exec = Executors.newFixedThreadPool(4) { runnable ->
                Thread(runnable, "xmusic-google-auth").apply { isDaemon = true }
            }
            executor = exec
            srv.executor = exec
            srv.createContext("/") { exchange -> attempt.handle(exchange) }
            srv.start()

            val opened = withContext(Dispatchers.IO) {
                runCatching { openBrowser(attempt.authUrl()) }.getOrDefault(false)
            }
            if (!opened) {
                result.complete(Result.failure(SignInError(tr("Не удалось открыть браузер", "Could not open the browser"))))
            }
            // CancellationException intentionally propagates: sign-in cancellation follows structured concurrency.
            return withTimeoutOrNull(timeoutMs) { result.await() }
                ?: Result.failure(SignInError(tr("Время ожидания входа истекло", "Sign-in timed out")))
        } finally {
            try {
                // A short grace lets an already-written HTTP response drain after the exchange was closed explicitly.
                runCatching { server?.stop(1) }
                executor?.shutdownNow()
            } finally {
                lifetimeMutex.unlock()
            }
        }
    }

    private inner class Attempt(
        private val usePkce: Boolean,
        private val clientId: String,
        private val expectedNonce: String,
        private val state: String,
        private val verifier: String?,
        private val challenge: String?,
        private val port: Int,
        private val result: CompletableDeferred<Result<String>>,
    ) {
        private val redirectUri = "http://127.0.0.1:$port/"
        private val csrf = randomToken(16)

        fun authUrl(): String {
            val params = LinkedHashMap<String, String>()
            params["client_id"] = clientId
            params["redirect_uri"] = redirectUri
            params["response_type"] = if (usePkce) "code" else "id_token"
            params["scope"] = "openid email profile"
            params["state"] = state
            params["nonce"] = expectedNonce
            if (usePkce) {
                params["code_challenge"] = challenge.orEmpty()
                params["code_challenge_method"] = "S256"
            }
            val query = params.entries.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
            val separator = if ('?' in authEndpoint) '&' else '?'
            return "$authEndpoint$separator$query"
        }

        fun handle(exchange: HttpExchange) {
            try {
                val method = exchange.requestMethod.uppercase()
                val path = exchange.requestURI.path ?: "/"
                val host = exchange.requestHeaders.getFirst("Host")
                // Host is mandatory: HTTP/1.0 requests without it (or with a foreign Host) are rejected.
                if (host != "127.0.0.1:$port") {
                    respondHtml(exchange, errorPage(), 400)
                    closeExchange(exchange)
                    return
                }
                // Explicitly reject CORS preflights: the loopback page is same-origin and never authorizes
                // cross-origin reads or custom headers.
                if (method == "OPTIONS") {
                    respondText(exchange, signInFailedMessage(), 403)
                    closeExchange(exchange)
                    return
                }
                val query = parseQuery(exchange.requestURI.rawQuery)
                if (query == null) {
                    // Malformed percent-encoding is a bad request, never a reason to abort the active sign-in.
                    respondHtml(exchange, errorPage(), 400)
                    closeExchange(exchange)
                    return
                }
                when {
                    method == "POST" && path == "/done" -> {
                        if (usePkce) {
                            // Implicit fragment extraction / POST /done is not part of the PKCE code flow.
                            respondHtml(exchange, errorPage(), 404)
                        } else {
                            handleDone(exchange)
                        }
                    }
                    method == "GET" && path == "/" && query.containsKey("code") -> handleCode(exchange, query)
                    method == "GET" && path == "/" && query.containsKey("error") -> {
                        // Only an error explicitly tied to this attempt's state fails the active sign-in.
                        val matches = constantTimeEquals(query["state"].orEmpty(), state)
                        respondHtml(exchange, errorPage())
                        closeExchange(exchange)
                        if (matches) fail()
                    }
                    method == "GET" && path == "/" -> {
                        if (usePkce) {
                            // PKCE mode must never serve the implicit fragment-extractor page.
                            respondHtml(exchange, errorPage(), 404)
                        } else {
                            val page = authPage()
                            respondHtml(exchange, page.first, csp = page.second)
                        }
                    }
                    else -> respondHtml(exchange, errorPage(), 404)
                }
            } catch (_: Throwable) {
                // Unexpected request errors (before state verification) must not abort the legitimate callback.
                runCatching { respondHtml(exchange, errorPage(), 500) }
                runCatching { exchange.close() }
            } finally {
                closeExchange(exchange)
            }
        }

        private fun closeExchange(exchange: HttpExchange) {
            runCatching { exchange.close() }
        }

        private fun handleCode(exchange: HttpExchange, query: Map<String, String>) {
            val gotState = query["state"].orEmpty()
            val code = query["code"].orEmpty()
            if (!constantTimeEquals(gotState, state)) {
                // A stray request with a foreign state must not kill the active sign-in.
                respondHtml(exchange, errorPage())
                closeExchange(exchange)
                return
            }
            val v = verifier
            if (!usePkce || v == null || code.isEmpty()) {
                // /?code=... is only valid in the PKCE code flow; reject it explicitly.
                respondHtml(exchange, errorPage())
                closeExchange(exchange)
                fail()
                return
            }
            if (result.isCompleted) {
                respondHtml(exchange, errorPage())
                closeExchange(exchange)
                return
            }
            // Exchange and validate before telling the browser that sign-in succeeded.
            val exchanged = exchangeCode(code, v)
            if (result.isCompleted) {
                respondHtml(exchange, errorPage())
                closeExchange(exchange)
                return
            }
            respondHtml(exchange, if (exchanged.isSuccess) successPage() else errorPage())
            closeExchange(exchange)
            result.complete(exchanged)
        }

        private fun handleDone(exchange: HttpExchange) {
            val expectedOrigin = "http://127.0.0.1:$port"
            val origin = exchange.requestHeaders.getFirst("Origin")
            if (origin != expectedOrigin) {
                respondText(exchange, signInFailedMessage(), 403)
                closeExchange(exchange)
                return
            }
            val fetchSite = exchange.requestHeaders.getFirst("Sec-Fetch-Site")
            if (fetchSite != null && !fetchSite.equals("same-origin", ignoreCase = true)) {
                respondText(exchange, signInFailedMessage(), 403)
                closeExchange(exchange)
                return
            }
            val csrfHeader = exchange.requestHeaders.getFirst("X-XMusic-Csrf").orEmpty()
            if (!constantTimeEquals(csrfHeader, csrf)) {
                respondText(exchange, signInFailedMessage(), 403)
                closeExchange(exchange)
                return
            }
            val bodyBytes = try {
                readLimitedBytes(exchange.requestBody, MAX_BODY_BYTES)
            } catch (_: IOException) {
                // Oversized/malformed request body: reject this request without aborting the active sign-in.
                // Drain a bounded remainder first so a loopback client still writing the body receives the
                // 413 response instead of racing a connection reset/broken pipe (notably on Windows).
                runCatching {
                    val sink = ByteArray(4096)
                    var drained = 0
                    while (drained < MAX_BODY_BYTES * 2) {
                        val n = exchange.requestBody.read(sink)
                        if (n < 0) break
                        drained += n
                    }
                }
                respondText(exchange, signInFailedMessage(), 413)
                closeExchange(exchange)
                return
            }
            val body = decodeUtf8Strict(bodyBytes)
            if (body == null) {
                respondText(exchange, signInFailedMessage(), 400)
                closeExchange(exchange)
                return
            }
            val form = parseQuery(body)
            if (form == null) {
                respondText(exchange, signInFailedMessage(), 400)
                closeExchange(exchange)
                return
            }
            val gotState = form["state"].orEmpty()
            val idToken = form["id_token"]?.trim().orEmpty()
            if (!constantTimeEquals(gotState, state)) {
                // Stray/bogus POSTs (wrong state) get a plain-text error and never cancel the active sign-in.
                respondText(exchange, signInFailedMessage())
                closeExchange(exchange)
                return
            }
            if (idToken.isEmpty() || !validateIdToken(idToken, clientId, expectedNonce)) {
                respondText(exchange, signInFailedMessage())
                closeExchange(exchange)
                fail()
                return
            }
            if (result.isCompleted) {
                respondText(exchange, signInFailedMessage())
                closeExchange(exchange)
                return
            }
            // The page inserts this short text into textContent, so respond with text/plain (not HTML).
            respondText(exchange, tr("Вход выполнен — вкладку можно закрыть", "Signed in — you can close this tab"))
            closeExchange(exchange)
            result.complete(Result.success(idToken))
        }

        private fun fail() {
            if (!result.isCompleted) {
                result.complete(Result.failure(SignInError(signInFailedMessage())))
            }
        }

        private fun exchangeCode(code: String, codeVerifier: String): Result<String> {
            return runCatching {
                val form = listOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "code_verifier" to codeVerifier,
                    "client_id" to clientId,
                    "redirect_uri" to redirectUri,
                ).joinToString("&") { (k, v) -> "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}" }
                val connection = (URI(tokenEndpoint).toURL().openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 15_000
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                    setRequestProperty("Accept", "application/json")
                }
                val status: Int
                val text: String
                try {
                    connection.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
                    status = connection.responseCode
                    val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                    val responseBytes = stream?.use { readLimitedBytes(it, MAX_TOKEN_RESPONSE_BYTES) } ?: ByteArray(0)
                    text = decodeUtf8Strict(responseBytes) ?: throw IllegalStateException("token response is not UTF-8")
                } finally {
                    connection.disconnect()
                }
                if (status !in 200..299) throw IllegalStateException("token exchange HTTP $status")
                val obj = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
                val idToken = (obj?.get("id_token") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (idToken.isEmpty() || !validateIdToken(idToken, clientId, expectedNonce)) {
                    throw IllegalStateException("invalid id_token")
                }
                idToken
            }.fold(
                onSuccess = { Result.success(it) },
                onFailure = { Result.failure(SignInError(signInFailedMessage())) },
            )
        }

        private fun authPage(): Pair<String, String> {
            val script = """
            (function () {
              var hash = location.hash ? location.hash.substring(1) : "";
              if (location.hash) { try { history.replaceState(null, "", "/"); } catch (e) {} }
              var hp = new URLSearchParams(hash);
              var qp = new URLSearchParams(location.search);
              var idToken = hp.get("id_token");
              var state = hp.get("state") || qp.get("state") || "";
              var error = hp.get("error") || qp.get("error");
              var csrf = "$csrf";
              if (!idToken && !error) return;
              fetch("/done", {
                method: "POST",
                headers: {"Content-Type": "application/x-www-form-urlencoded", "X-XMusic-Csrf": csrf},
                body: new URLSearchParams({id_token: idToken || "", state: state, error: error || ""}).toString()
              }).then(function (r) { return r.text(); }).then(function (t) {
                var el = document.getElementById("status");
                if (el) el.textContent = t;
              });
            })();
            """.trimIndent()
            val hash = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(script.toByteArray(Charsets.UTF_8)),
            )
            val csp = "default-src 'none'; script-src 'sha256-$hash'; connect-src 'self'; " +
                "base-uri 'none'; form-action 'none'; frame-ancestors 'none'"
            // Insert the script verbatim (no extra whitespace/newlines) so the CSP hash matches its exact content.
            val html = "<!doctype html><html><head><meta charset=\"utf-8\"><title>xMusic</title></head>" +
                "<body><p id=\"status\">...</p><script>$script</script></body></html>"
            return html to csp
        }
    }

    private fun validateIdToken(idToken: String, expectedAud: String, expectedNonce: String): Boolean =
        idTokenVerifier.verify(idToken, expectedAud, expectedNonce)

    private fun respondHtml(exchange: HttpExchange, html: String, status: Int = 200, csp: String = DEFAULT_CSP) {
        respond(exchange, "text/html; charset=utf-8", html, status, csp)
    }

    private fun respondText(exchange: HttpExchange, text: String, status: Int = 200) {
        respond(exchange, "text/plain; charset=utf-8", text, status, DEFAULT_CSP)
    }

    private fun respond(exchange: HttpExchange, contentType: String, body: String, status: Int, csp: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", contentType)
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.responseHeaders.set("Pragma", "no-cache")
        exchange.responseHeaders.set("Referrer-Policy", "no-referrer")
        exchange.responseHeaders.set("X-Content-Type-Options", "nosniff")
        exchange.responseHeaders.set("X-Frame-Options", "DENY")
        exchange.responseHeaders.set("Content-Security-Policy", csp)
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun successPage(): String =
        "<!doctype html><html><head><meta charset=\"utf-8\"><title>xMusic</title></head><body><p>" +
            htmlEscape(tr("Вход выполнен — вкладку можно закрыть", "Signed in — you can close this tab")) +
            "</p></body></html>"

    private fun errorPage(): String =
        "<!doctype html><html><head><meta charset=\"utf-8\"><title>xMusic</title></head><body><p>" +
            htmlEscape(tr("Ошибка входа — вернитесь в xMusic", "Sign-in failed — return to xMusic")) +
            "</p></body></html>"

    private fun signInFailedMessage(): String =
        tr("Ошибка входа — вернитесь в xMusic", "Sign-in failed — return to xMusic")

    private fun parseQuery(raw: String?): Map<String, String>? {
        if (raw.isNullOrEmpty()) return emptyMap()
        return try {
            val out = LinkedHashMap<String, String>()
            for (part in raw.split('&')) {
                if (part.isEmpty()) continue
                val eq = part.indexOf('=')
                val k = URLDecoder.decode(if (eq < 0) part else part.substring(0, eq), "UTF-8")
                val v = if (eq < 0) "" else URLDecoder.decode(part.substring(eq + 1), "UTF-8")
                out[k] = v
            }
            out
        } catch (_: Exception) {
            null
        }
    }

    private fun readLimitedBytes(input: InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        var total = 0
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > max) throw IOException("request body too large")
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String? = runCatching {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    }.getOrNull()

    private fun isAllowedOAuthEndpoint(raw: String): Boolean {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (uri.host.isNullOrBlank()) return false
        if (scheme == "https") return true
        if (scheme == "http") return uri.host == "127.0.0.1" || uri.host.equals("localhost", ignoreCase = true)
        return false
    }

    private fun randomToken(bytes: Int): String {
        val data = ByteArray(bytes).also { SecureRandom().nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data)
    }

    private fun pkceChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    private fun constantTimeEquals(a: String, b: String): Boolean = runCatching {
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }.getOrDefault(false)

    private fun htmlEscape(s: String): String = buildString(s.length) {
        for (c in s) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(c)
            }
        }
    }

}
