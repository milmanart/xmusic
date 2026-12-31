package win.milmanart.xmusic.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.tr
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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

    private class FakeJwksFetcher(
        var document: GoogleJwksDocument,
    ) : GoogleJwksFetcher {
        val fetchCount = AtomicInteger()
        var failure: Throwable? = null

        override fun fetch(): GoogleJwksDocument {
            fetchCount.incrementAndGet()
            failure?.let { throw it }
            return document
        }
    }

    private fun freePort(): Int = ServerSocket(0, 1, loopback).use { it.localPort }

    private fun b64url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun unsignedBytes(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        return if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
    }

    private fun jwksJson(vararg keys: Pair<String, PublicKey>): String {
        val entries = keys.joinToString(",") { (kid, key) ->
            val rsa = key as RSAPublicKey
            val n = b64url(unsignedBytes(rsa.modulus))
            val e = b64url(unsignedBytes(rsa.publicExponent))
            """{"kty":"RSA","alg":"RS256","use":"sig","kid":"$kid","n":"$n","e":"$e"}"""
        }
        return """{"keys":[$entries]}"""
    }

    private fun defaultFetcher(): FakeJwksFetcher =
        FakeJwksFetcher(GoogleJwksDocument(jwksJson("test-key-1" to RSA_KEY.public), "public, max-age=3600"))

    private fun signedJwt(
        payloadJson: String,
        key: PrivateKey = RSA_KEY.private,
        kid: String? = "test-key-1",
        alg: String = "RS256",
    ): String {
        val header = buildJsonObject {
            put("alg", alg)
            put("typ", "JWT")
            if (kid != null) put("kid", kid)
        }.toString()
        val h = b64url(header.toByteArray(Charsets.UTF_8))
        val p = b64url(payloadJson.toByteArray(Charsets.UTF_8))
        val sig = if (alg == "RS256") {
            val signer = Signature.getInstance("SHA256withRSA")
            signer.initSign(key)
            signer.update("$h.$p".toByteArray(Charsets.US_ASCII))
            b64url(signer.sign())
        } else {
            b64url("not-a-valid-signature".toByteArray(Charsets.UTF_8))
        }
        return "$h.$p.$sig"
    }

    private fun claims(
        aud: JsonElement = JsonPrimitive("web-client"),
        nonce: String? = "nonce-1",
        issuer: String? = ISSUER_HTTPS,
        exp: Long? = FIXED_NOW_SECONDS + 3600L,
        iat: Long? = FIXED_NOW_SECONDS,
        sub: String? = "user-1",
        azp: String? = null,
    ): JsonObject = buildJsonObject {
        if (issuer != null) put("iss", issuer)
        put("aud", aud)
        if (nonce != null) put("nonce", nonce)
        if (exp != null) put("exp", exp)
        if (iat != null) put("iat", iat)
        if (sub != null) put("sub", sub)
        if (azp != null) put("azp", azp)
    }

    /** Signed token with a real-clock expiry for loopback flow tests. */
    private fun jwt(
        aud: String,
        nonce: String?,
        expSeconds: Long = System.currentTimeMillis() / 1000L + 3600L,
    ): String {
        val payload = buildJsonObject {
            put("iss", ISSUER_HTTPS)
            put("aud", aud)
            put("sub", "user-1")
            put("email", "user@example.com")
            put("exp", expSeconds)
            put("iat", System.currentTimeMillis() / 1000L)
            if (nonce != null) put("nonce", nonce)
        }
        return signedJwt(payload.toString())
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

    private data class HttpResult(val status: Int, val body: String, val contentType: String?, val csp: String?)

    private fun httpRequestResult(
        method: String,
        url: String,
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): HttpResult {
        val connection = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5_000
            readTimeout = 5_000
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            for ((name, value) in headers) setRequestProperty(name, value)
        }
        try {
            if (body != null) connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return HttpResult(status, text, connection.contentType, connection.getHeaderField("Content-Security-Policy"))
        } finally {
            connection.disconnect()
        }
    }

    private fun rawHttp(port: Int, request: String): Pair<Int, String> {
        Socket(loopback, port).use { socket ->
            socket.soTimeout = 1_500
            socket.getOutputStream().write(request.toByteArray(Charsets.UTF_8))
            socket.getOutputStream().flush()
            val out = StringBuilder()
            val input = socket.getInputStream()
            val buf = ByteArray(4096)
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.append(String(buf, 0, n, Charsets.UTF_8))
                }
            } catch (_: java.net.SocketTimeoutException) {
                // Keep whatever status/headers/body were already written.
            }
            val text = out.toString()
            val status = text.lineSequence().firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: 0
            return status to text
        }
    }

    private fun httpRequest(method: String, url: String, body: String? = null): Pair<Int, String> =
        httpRequestResult(method, url, body).let { it.status to it.body }

    private fun extractCsrf(pageHtml: String): String =
        Regex("var csrf = \"([A-Za-z0-9_-]+)\"").find(pageHtml)?.groupValues?.getOrNull(1)
            ?: error("CSRF token missing from auth page")

    private fun csrfFor(port: Int): String = LoopbackHttpTestClient.authPageCsrf(port)

    private fun postDone(
        port: Int,
        body: String,
        csrf: String,
        origin: String? = "http://127.0.0.1:$port",
        secFetchSite: String? = null,
    ): HttpResult {
        val response = LoopbackHttpTestClient.postDone(port, body, csrf, origin, secFetchSite)
        return HttpResult(response.status, response.body, response.contentType, response.csp)
    }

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
    fun strictVerifierAcceptsValidSignedTokenAndIssuerForms() {
        val fetcher = defaultFetcher()
        val verifier = GoogleIdTokenVerifier(fetcher) { FIXED_NOW_MS }
        val token = signedJwt(claims().toString())
        assertTrue(verifier.verify(token, "web-client", "nonce-1"))
        assertTrue(verifier.verify(signedJwt(claims(issuer = ISSUER_BARE).toString()), "web-client", "nonce-1"))
        assertEquals(1, fetcher.fetchCount.get(), "second verification must reuse cached JWKS")
        assertFalse(verifier.verify(token, "", "nonce-1"))
        assertFalse(verifier.verify(token, "web-client", ""))
    }

    @Test
    fun strictVerifierRejectsBadSignaturesKidsAndAlgorithms() {
        val fetcher = defaultFetcher()
        val verifier = GoogleIdTokenVerifier(fetcher) { FIXED_NOW_MS }
        val payload = claims().toString()
        val good = signedJwt(payload)
        assertTrue(verifier.verify(good, "web-client", "nonce-1"))

        // Signed by a different RSA key while naming a trusted kid.
        assertFalse(verifier.verify(signedJwt(payload, key = OTHER_RSA_KEY.private), "web-client", "nonce-1"))
        // Tampered signature.
        val parts = good.split('.')
        val tampered = "${parts[0]}.${parts[1]}.${b64url(ByteArray(256) { 0x5A })}"
        assertFalse(verifier.verify(tampered, "web-client", "nonce-1"))
        // Wrong/missing kid.
        assertFalse(verifier.verify(signedJwt(payload, kid = "unknown-kid"), "web-client", "nonce-1"))
        assertFalse(verifier.verify(signedJwt(payload, kid = null), "web-client", "nonce-1"))
        // alg none / HS* / RS512 / lowercase variants.
        assertFalse(verifier.verify(signedJwt(payload, alg = "none"), "web-client", "nonce-1"))
        assertFalse(verifier.verify(signedJwt(payload, alg = "HS256"), "web-client", "nonce-1"))
        assertFalse(verifier.verify(signedJwt(payload, alg = "RS512"), "web-client", "nonce-1"))
        assertFalse(verifier.verify(signedJwt(payload, alg = "rs256"), "web-client", "nonce-1"))
        val noneHeader = b64url("""{"alg":"none","typ":"JWT"}""".toByteArray(Charsets.UTF_8))
        val p = b64url(payload.toByteArray(Charsets.UTF_8))
        assertFalse(verifier.verify("$noneHeader.$p.", "web-client", "nonce-1"))
        assertFalse(verifier.verify("$noneHeader.$p.${b64url(byteArrayOf(1, 2, 3))}", "web-client", "nonce-1"))
        // Ambiguous critical header extensions are rejected.
        val critHeader = b64url("""{"alg":"RS256","kid":"test-key-1","crit":["exp"]}""".toByteArray(Charsets.UTF_8))
        assertFalse(verifier.verify("$critHeader.$p.${parts[2]}", "web-client", "nonce-1"))
    }

    @Test
    fun strictVerifierEnforcesIssuerAudienceNonceExpiryAndSubject() {
        val fetcher = defaultFetcher()
        val verifier = GoogleIdTokenVerifier(fetcher) { FIXED_NOW_MS }
        fun check(payload: JsonObject, expected: Boolean, label: String) {
            val token = signedJwt(payload.toString())
            assertEquals(expected, verifier.verify(token, "web-client", "nonce-1"), label)
        }
        check(claims(), true, "baseline")
        check(claims(issuer = "https://evil.example"), false, "wrong issuer")
        check(claims(issuer = null), false, "missing issuer")
        check(claims(aud = JsonPrimitive("other-client")), false, "wrong aud")
        check(claims(aud = JsonPrimitive("web-client")), true, "scalar aud")
        check(claims(aud = buildJsonArray { add(JsonPrimitive("web-client")) }), true, "single-element aud array")
        check(
            claims(aud = buildJsonArray { add(JsonPrimitive("other")); add(JsonPrimitive("web-client")) }),
            false,
            "multi aud without azp",
        )
        check(
            claims(
                aud = buildJsonArray { add(JsonPrimitive("other")); add(JsonPrimitive("web-client")) },
                azp = "web-client",
            ),
            true,
            "multi aud with matching azp",
        )
        check(
            claims(
                aud = buildJsonArray { add(JsonPrimitive("other")); add(JsonPrimitive("web-client")) },
                azp = "other",
            ),
            false,
            "multi aud with wrong azp",
        )
        check(claims(azp = "other"), false, "scalar aud with wrong azp")
        check(claims(nonce = "wrong-nonce"), false, "wrong nonce")
        check(claims(nonce = null), false, "missing nonce")
        check(claims(exp = null), false, "missing exp")
        check(claims(exp = FIXED_NOW_SECONDS - 61), false, "expired beyond skew")
        check(claims(exp = FIXED_NOW_SECONDS - 30), true, "expired within skew")
        check(claims(iat = null), false, "missing iat")
        check(claims(iat = FIXED_NOW_SECONDS + 61), false, "iat too far future")
        check(claims(iat = FIXED_NOW_SECONDS + 30), true, "iat within skew")
        val stringIat = buildJsonObject {
            put("iss", ISSUER_HTTPS)
            put("aud", "web-client")
            put("nonce", "nonce-1")
            put("exp", FIXED_NOW_SECONDS + 3600L)
            put("iat", FIXED_NOW_SECONDS.toString())
            put("sub", "user-1")
        }
        check(stringIat, false, "string iat must be rejected")
        check(claims(sub = null), false, "missing sub")
        check(claims(sub = ""), false, "empty sub")
        check(claims(sub = "   "), false, "blank sub")
        val stringExp = buildJsonObject {
            put("iss", ISSUER_HTTPS)
            put("aud", "web-client")
            put("nonce", "nonce-1")
            put("exp", (FIXED_NOW_SECONDS + 3600L).toString())
            put("iat", FIXED_NOW_SECONDS)
            put("sub", "user-1")
        }
        check(stringExp, false, "string exp must be rejected")
        val numericSub = buildJsonObject {
            put("iss", ISSUER_HTTPS)
            put("aud", "web-client")
            put("nonce", "nonce-1")
            put("exp", FIXED_NOW_SECONDS + 3600L)
            put("iat", FIXED_NOW_SECONDS)
            put("sub", 12345)
        }
        check(numericSub, false, "numeric sub must be rejected")
    }

    @Test
    fun strictVerifierRejectsMalformedOversizedAndDuplicateClaims() {
        val fetcher = defaultFetcher()
        val verifier = GoogleIdTokenVerifier(fetcher) { FIXED_NOW_MS }
        val payload = claims().toString()
        val good = signedJwt(payload)
        assertTrue(verifier.verify(good, "web-client", "nonce-1"))

        assertFalse(verifier.verify("", "web-client", "nonce-1"), "empty token")
        assertFalse(verifier.verify("abc", "web-client", "nonce-1"), "no segments")
        assertFalse(verifier.verify("a.b", "web-client", "nonce-1"), "two segments")
        val parts = good.split('.')
        assertFalse(verifier.verify("${parts[0]}.${parts[1]}.${parts[2]}.extra", "web-client", "nonce-1"), "four segments")
        assertFalse(
            verifier.verify("${b64url(byteArrayOf(1, 2, 3))}.${parts[1]}.${parts[2]}", "web-client", "nonce-1"),
            "non-JSON header",
        )
        assertFalse(verifier.verify("!!.??.**", "web-client", "nonce-1"), "non-base64url segments")
        assertFalse(verifier.verify(signedJwt("not-json"), "web-client", "nonce-1"), "signed non-JSON payload")

        val freshFetcher = defaultFetcher()
        val freshVerifier = GoogleIdTokenVerifier(freshFetcher) { FIXED_NOW_MS }
        val hugePayload = claims().toString().dropLast(1) + ""","pad":"${"a".repeat(20_000)}"}"""
        val hugeToken = signedJwt(hugePayload)
        assertFalse(freshVerifier.verify(hugeToken, "web-client", "nonce-1"), "oversized token")
        assertEquals(0, freshFetcher.fetchCount.get(), "oversized token must be rejected before fetching JWKS")
        val hugeHeaderJson = buildJsonObject {
            put("alg", "RS256")
            put("kid", "test-key-1")
            put("pad", "a".repeat(5_000))
        }.toString()
        val hugeHeader = b64url(hugeHeaderJson.toByteArray(Charsets.UTF_8))
        val hugeHeaderToken = "$hugeHeader.${parts[1]}.${parts[2]}"
        assertFalse(freshVerifier.verify(hugeHeaderToken, "web-client", "nonce-1"), "oversized header")
        assertEquals(0, freshFetcher.fetchCount.get(), "oversized header must be rejected before fetching JWKS")

        val duplicateExp = """{"iss":"$ISSUER_HTTPS","aud":"web-client","nonce":"nonce-1","exp":${FIXED_NOW_SECONDS + 3600},"exp":${FIXED_NOW_SECONDS - 9999},"sub":"user-1"}"""
        assertFalse(verifier.verify(signedJwt(duplicateExp), "web-client", "nonce-1"), "duplicate exp")
        val duplicateIss = """{"iss":"$ISSUER_HTTPS","iss":"https://evil.example","aud":"web-client","nonce":"nonce-1","exp":${FIXED_NOW_SECONDS + 3600},"sub":"user-1"}"""
        assertFalse(verifier.verify(signedJwt(duplicateIss), "web-client", "nonce-1"), "duplicate iss")
        val duplicateSub = """{"iss":"$ISSUER_HTTPS","aud":"web-client","nonce":"nonce-1","exp":${FIXED_NOW_SECONDS + 3600},"sub":"user-1","sub":"user-2"}"""
        assertFalse(verifier.verify(signedJwt(duplicateSub), "web-client", "nonce-1"), "duplicate sub")

        val tamperedPayload = b64url(claims(sub = "attacker").toString().toByteArray(Charsets.UTF_8))
        assertFalse(verifier.verify("${parts[0]}.$tamperedPayload.${parts[2]}", "web-client", "nonce-1"), "tampered payload")
    }

    @Test
    fun strictVerifierCachesJwksRefreshesAndFailsClosed() {
        val clock = AtomicLong(FIXED_NOW_MS)
        val fetcher = defaultFetcher()
        val verifier = GoogleIdTokenVerifier(fetcher) { clock.get() }
        val key1Token = signedJwt(claims(exp = FIXED_NOW_SECONDS + 1_000_000L).toString(), key = RSA_KEY.private, kid = "test-key-1")
        val key2Token = signedJwt(claims(exp = FIXED_NOW_SECONDS + 1_000_000L).toString(), key = OTHER_RSA_KEY.private, kid = "test-key-2")
        assertTrue(verifier.verify(key1Token, "web-client", "nonce-1"))
        assertEquals(1, fetcher.fetchCount.get())
        assertTrue(verifier.verify(key1Token, "web-client", "nonce-1"))
        assertEquals(1, fetcher.fetchCount.get(), "JWKS must be reused within max-age")

        // max-age=3600: still cached shortly before expiry.
        clock.addAndGet(3_600_000L - 1_000L)
        assertTrue(verifier.verify(key1Token, "web-client", "nonce-1"))
        assertEquals(1, fetcher.fetchCount.get())

        // After expiry the verifier refreshes and learns the rotated key.
        clock.addAndGet(2_000L)
        fetcher.document = GoogleJwksDocument(jwksJson("test-key-2" to OTHER_RSA_KEY.public), "public, max-age=3600")
        assertTrue(verifier.verify(key2Token, "web-client", "nonce-1"))
        assertEquals(2, fetcher.fetchCount.get(), "expired JWKS must be refreshed")
        // Old kid is unknown in the fresh cache; refresh is rate-limited.
        assertFalse(verifier.verify(key1Token, "web-client", "nonce-1"))
        assertEquals(2, fetcher.fetchCount.get(), "unknown-kid refresh must be rate limited")

        // Once the refresh interval passes, an unknown kid triggers a refresh.
        clock.addAndGet(5_000L)
        fetcher.document = GoogleJwksDocument(
            jwksJson("test-key-1" to RSA_KEY.public, "test-key-2" to OTHER_RSA_KEY.public),
            "public, max-age=3600",
        )
        assertTrue(verifier.verify(key1Token, "web-client", "nonce-1"))
        assertEquals(3, fetcher.fetchCount.get())

        // Expired cache + fetch failure fails closed instead of using stale keys.
        clock.addAndGet(3_601_000L)
        fetcher.failure = IllegalStateException("offline")
        assertFalse(verifier.verify(key2Token, "web-client", "nonce-1"))
        val failures = fetcher.fetchCount.get()
        // Failure backoff prevents hammering while still failing closed.
        assertFalse(verifier.verify(key2Token, "web-client", "nonce-1"))
        assertEquals(failures, fetcher.fetchCount.get())
        // Recovery after backoff.
        clock.addAndGet(6_000L)
        fetcher.failure = null
        assertTrue(verifier.verify(key2Token, "web-client", "nonce-1"))
        assertEquals(failures + 1, fetcher.fetchCount.get())

        // Malformed JWKS initial fetch fails closed.
        val failingFetcher = FakeJwksFetcher(GoogleJwksDocument("not-json", "max-age=3600"))
        val failingVerifier = GoogleIdTokenVerifier(failingFetcher) { FIXED_NOW_MS }
        assertFalse(failingVerifier.verify(key1Token, "web-client", "nonce-1"), "malformed JWKS must fail closed")

        // max-age=0 disables caching.
        val zeroFetcher = FakeJwksFetcher(GoogleJwksDocument(jwksJson("test-key-1" to RSA_KEY.public), "public, max-age=0"))
        val zeroVerifier = GoogleIdTokenVerifier(zeroFetcher) { FIXED_NOW_MS }
        assertTrue(zeroVerifier.verify(key1Token, "web-client", "nonce-1"))
        assertTrue(zeroVerifier.verify(key1Token, "web-client", "nonce-1"))
        assertEquals(2, zeroFetcher.fetchCount.get(), "max-age=0 must not cache")

        // Huge max-age is bounded to a finite TTL.
        val boundedFetcher = FakeJwksFetcher(
            GoogleJwksDocument(jwksJson("test-key-1" to RSA_KEY.public), "public, max-age=999999"),
        )
        val boundedClock = AtomicLong(FIXED_NOW_MS)
        val boundedVerifier = GoogleIdTokenVerifier(boundedFetcher) { boundedClock.get() }
        assertTrue(boundedVerifier.verify(key1Token, "web-client", "nonce-1"))
        assertEquals(1, boundedFetcher.fetchCount.get())
        boundedClock.addAndGet(7 * 3600 * 1000L)
        assertTrue(boundedVerifier.verify(key1Token, "web-client", "nonce-1"))
        assertEquals(2, boundedFetcher.fetchCount.get(), "oversized max-age must be clamped")
    }

    @Test
    fun implicitFlowRejectsUnsignedToken() = runBlocking {
        val port = freePort()
        val auth = DesktopGoogleAuth(
            GoogleOAuthConfig(webClientId = "web-client", desktopClientId = null, ports = listOf(port)),
            jwksFetcher = defaultFetcher(),
        )
        val failedText = tr("Ошибка входа — вернитесь в xMusic", "Sign-in failed — return to xMusic")
        val result = auth.signIn(
            nonce = "nonce-1",
            timeoutMs = 5_000,
            openBrowser = { url ->
                val state = parseQuery(url).getValue("state")
                val signed = jwt("web-client", "nonce-1")
                val payloadPart = signed.split('.')[1]
                val noneHeader = b64url("""{"alg":"none","typ":"JWT"}""".toByteArray(Charsets.UTF_8))
                val response = postDone(
                    port,
                    formEncode(mapOf("id_token" to "$noneHeader.$payloadPart.", "state" to state)),
                    csrf = csrfFor(port),
                )
                assertTrue(response.body.contains(failedText), "unsigned token must be rejected: ${response.body}")
                true
            },
        )
        assertTrue(result.isFailure)
        assertEquals(failedText, result.exceptionOrNull()?.message)
    }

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
            val auth = DesktopGoogleAuth(config, jwksFetcher = defaultFetcher())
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
                    val page = httpRequestResult("GET", "http://127.0.0.1:$freePort/")
                    assertEquals(200, page.status)
                    assertTrue(page.body.contains("location.hash"))

                    capturedToken = jwt("web-client-123.apps.googleusercontent.com", "broker-nonce-xyz")
                    val response = postDone(
                        freePort,
                        formEncode(mapOf("id_token" to capturedToken, "state" to query.getValue("state"))),
                        csrf = extractCsrf(page.body),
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
        val auth = DesktopGoogleAuth(config, jwksFetcher = defaultFetcher())
        return auth.signIn(
            nonce = nonce,
            timeoutMs = timeoutMs,
            openBrowser = { url ->
                val query = parseQuery(url)
                val state = stateOverride ?: query.getValue("state")
                val token = jwt(aud, tokenNonce)
                postDone(
                    port,
                    formEncode(mapOf("id_token" to token, "state" to state)),
                    csrf = csrfFor(port),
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
        val auth = DesktopGoogleAuth(config, jwksFetcher = defaultFetcher())
        val successText = tr("Вход выполнен — вкладку можно закрыть", "Signed in — you can close this tab")
        val errorText = tr("Ошибка входа — вернитесь в xMusic", "Sign-in failed — return to xMusic")
        val token = jwt("web-client", "nonce-1")
        val result = auth.signIn(
            nonce = "nonce-1",
            timeoutMs = 10_000,
            openBrowser = { url ->
                val state = parseQuery(url).getValue("state")
                val csrf = csrfFor(port)
                // Wrong-state POST gets a plain-text error and leaves the active attempt waiting.
                val stray = postDone(
                    port,
                    formEncode(mapOf("id_token" to jwt("web-client", "nonce-1"), "state" to "bogus-state")),
                    csrf = csrf,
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
                val valid = postDone(
                    port,
                    formEncode(mapOf("id_token" to token, "state" to state)),
                    csrf = csrf,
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
        val auth = DesktopGoogleAuth(config, jwksFetcher = defaultFetcher())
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
    fun concurrentSignInSerializesCompleteLoopbackLifetimeThroughCleanup() = runBlocking {
        val port = freePort()
        val auth = DesktopGoogleAuth(
            GoogleOAuthConfig(webClientId = "web-client", desktopClientId = null, ports = listOf(port)),
            jwksFetcher = defaultFetcher(),
        )
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val opened = CopyOnWriteArrayList<String>()
        val first = async(Dispatchers.Default) {
            auth.signIn(
                nonce = "first-nonce",
                timeoutMs = 30_000,
                openBrowser = { url ->
                    opened += parseQuery(url)["nonce"].orEmpty()
                    entered.complete(Unit)
                    release.await(5, TimeUnit.SECONDS)
                    true
                },
            )
        }
        withTimeout(3_000) { entered.await() }
        val second = async(Dispatchers.Default) {
            auth.signIn(
                nonce = "second-nonce",
                timeoutMs = 10_000,
                openBrowser = { url ->
                    val query = parseQuery(url)
                    assertEquals("second-nonce", query["nonce"])
                    opened += "second-nonce"
                    val token = jwt("web-client", "second-nonce")
                    postDone(
                        port,
                        formEncode(mapOf("id_token" to token, "state" to query.getValue("state"))),
                        csrf = csrfFor(port),
                    ).status == 200
                },
            )
        }
        try {
            delay(150)
            assertFalse(second.isCompleted, "second sign-in must wait for the first loopback cleanup")
            assertEquals(listOf("first-nonce"), opened.toList())
            first.cancel()
            release.countDown()
            first.cancelAndJoin()
            val secondResult = withTimeout(6_000) { second.await() }
            assertTrue(secondResult.isSuccess, "second sign-in must reuse the port after cleanup: ${secondResult.exceptionOrNull()?.message}")
            assertEquals(listOf("first-nonce", "second-nonce"), opened.toList())
        } finally {
            release.countDown()
            runCatching { first.cancelAndJoin() }
            runCatching { second.cancelAndJoin() }
        }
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
                jwksFetcher = defaultFetcher(),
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
    fun pkceExchangeRejectsUnverifiedIdToken() = runBlocking {
        val tokenServer = HttpServer.create(InetSocketAddress(loopback, 0), 0)
        tokenServer.createContext("/token") { exchange ->
            try {
                exchange.requestBody.use { it.readBytes() }
                val header = b64url("""{"alg":"none","typ":"JWT"}""".toByteArray(Charsets.UTF_8))
                val payloadPart = b64url(claims(nonce = "pkce-bad-nonce").toString().toByteArray(Charsets.UTF_8))
                val body = buildJsonObject {
                    put("id_token", "$header.$payloadPart.")
                }.toString().toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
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
                jwksFetcher = defaultFetcher(),
            )
            val errorText = tr("Ошибка входа — вернитесь в xMusic", "Sign-in failed — return to xMusic")
            val result = auth.signIn(
                nonce = "pkce-bad-nonce",
                timeoutMs = 5_000,
                openBrowser = { url ->
                    val query = parseQuery(url)
                    val response = httpRequest(
                        "GET",
                        "http://127.0.0.1:$port/?code=bad-code&state=${query.getValue("state")}",
                    )
                    assertTrue(response.second.contains(errorText), "expected PKCE error page: ${response.second}")
                    true
                },
            )
            assertTrue(result.isFailure, "PKCE exchange must reject an unverified id_token")
            assertEquals(errorText, result.exceptionOrNull()?.message)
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
                jwksFetcher = defaultFetcher(),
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

    @Test
    fun l1RejectsJsonEscapedDuplicateClaimsAndNestedJwkDuplicates() {
        val payload = claims().toString()
        val escapedDuplicate = """{"iss":"$ISSUER_HTTPS","aud":"web-client","nonce":"nonce-1","n\u006fnce":"other","exp":${FIXED_NOW_SECONDS + 3600},"sub":"user-1"}"""
        val fetcher = defaultFetcher()
        val verifier = GoogleIdTokenVerifier(fetcher) { FIXED_NOW_MS }
        assertTrue(verifier.verify(signedJwt(payload), "web-client", "nonce-1"))
        assertFalse(
            verifier.verify(signedJwt(escapedDuplicate), "web-client", "nonce-1"),
            "escaped duplicate claim must be rejected",
        )

        val baseJwks = jwksJson("test-key-1" to RSA_KEY.public)
        val dupN = baseJwks.replace("\"n\":\"", "\"n\":\"AAAA\",\"n\":\"")
        assertFalse(
            GoogleIdTokenVerifier(FakeJwksFetcher(GoogleJwksDocument(dupN))) { FIXED_NOW_MS }
                .verify(signedJwt(payload), "web-client", "nonce-1"),
            "duplicate JWK n must fail closed",
        )
        val dupKid = baseJwks.replace("\"kid\":\"test-key-1\"", "\"kid\":\"test-key-1\",\"kid\":\"test-key-1\"")
        assertFalse(
            GoogleIdTokenVerifier(FakeJwksFetcher(GoogleJwksDocument(dupKid))) { FIXED_NOW_MS }
                .verify(signedJwt(payload), "web-client", "nonce-1"),
            "duplicate JWK kid must fail closed",
        )
        val escapedDupKid = baseJwks.replace(
            "\"kid\":\"test-key-1\"",
            "\"kid\":\"test-key-1\",\"k\\u0069d\":\"test-key-1\"",
        )
        assertFalse(
            GoogleIdTokenVerifier(FakeJwksFetcher(GoogleJwksDocument(escapedDupKid))) { FIXED_NOW_MS }
                .verify(signedJwt(payload), "web-client", "nonce-1"),
            "escaped duplicate JWK key must fail closed",
        )
    }

    @Test
    fun l1ParseJwksSkipsNonRs256CompanionKeysButFailsWhenNoUsableKeyRemains() {
        val payload = claims().toString()
        val token = signedJwt(payload)
        val rsaEntry = jwksJson("test-key-1" to RSA_KEY.public).removePrefix("{\"keys\":[").removeSuffix("]}")
        val companion = """{"kty":"EC","crv":"P-256","use":"sig","alg":"ES256","kid":"ec-1","x":"AAAA","y":"AAAA"}"""
        val encRsa = """{"kty":"RSA","use":"enc","alg":"RSA-OAEP","kid":"enc-1","n":"AAAA","e":"AQAB"}"""
        val mixed = """{"keys":[$rsaEntry,$companion,$encRsa]}"""
        val verifier = GoogleIdTokenVerifier(FakeJwksFetcher(GoogleJwksDocument(mixed))) { FIXED_NOW_MS }
        assertTrue(verifier.verify(token, "web-client", "nonce-1"), "companion keys must not discard RS256 keys")

        val ecOnly = """{"keys":[$companion]}"""
        val noUsable = GoogleIdTokenVerifier(FakeJwksFetcher(GoogleJwksDocument(ecOnly))) { FIXED_NOW_MS }
        assertFalse(noUsable.verify(token, "web-client", "nonce-1"), "JWKS without RS256 keys must fail closed")

        val malformed = """{"keys":[{"kty":"RSA","alg":"RS256","use":"sig","kid":"broken"}]}"""
        val broken = GoogleIdTokenVerifier(FakeJwksFetcher(GoogleJwksDocument(malformed))) { FIXED_NOW_MS }
        assertFalse(broken.verify(token, "web-client", "nonce-1"), "malformed JWK entry must fail closed")
    }

    @Test
    fun implicitAuthPageSetsStrictCspAndScrubsFragment() = runBlocking {
        val port = freePort()
        val auth = DesktopGoogleAuth(
            GoogleOAuthConfig(webClientId = "web-client", desktopClientId = null, ports = listOf(port)),
            jwksFetcher = defaultFetcher(),
        )
        val result = auth.signIn(
            nonce = "nonce-csp",
            timeoutMs = 10_000,
            openBrowser = { url ->
                val state = parseQuery(url).getValue("state")
                val page = httpRequestResult("GET", "http://127.0.0.1:$port/")
                assertEquals(200, page.status)
                assertTrue(page.body.contains("location.hash"))
                assertTrue(page.body.contains("history.replaceState"), "auth page must clear #id_token from URL/history")
                val csp = page.csp.orEmpty()
                assertTrue(csp.contains("default-src 'none'"), "unexpected CSP: $csp")
                assertTrue(csp.contains("script-src 'sha256-"), "CSP must allow only the page script hash: $csp")
                assertTrue(csp.contains("connect-src 'self'"))
                assertTrue(page.body.contains("X-XMusic-Csrf"), "auth page script must send the per-attempt CSRF header")
                val token = jwt("web-client", "nonce-csp")
                val done = postDone(
                    port,
                    formEncode(mapOf("id_token" to token, "state" to state)),
                    csrf = extractCsrf(page.body),
                )
                assertEquals(200, done.status)
                true
            },
        )
        assertTrue(result.isSuccess, "implicit sign-in failed: ${result.exceptionOrNull()?.message}")
    }

    @Test
    fun preStateMalformedAndOversizedRequestsDoNotAbortActiveImplicitSignIn() = runBlocking {
        val port = freePort()
        val auth = DesktopGoogleAuth(
            GoogleOAuthConfig(webClientId = "web-client", desktopClientId = null, ports = listOf(port)),
            jwksFetcher = defaultFetcher(),
        )
        val successText = tr("Вход выполнен — вкладку можно закрыть", "Signed in — you can close this tab")
        val token = jwt("web-client", "nonce-1")
        val result = auth.signIn(
            nonce = "nonce-1",
            timeoutMs = 10_000,
            openBrowser = { url ->
                val state = parseQuery(url).getValue("state")
                val csrf = csrfFor(port)
                // Malformed percent-encoding in the query string: HTTP 400, active attempt stays alive.
                val (malformedStatus, malformedBody) = rawHttp(
                    port,
                    "GET /?%ZZ HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n",
                )
                assertEquals(400, malformedStatus)
                assertFalse(malformedBody.contains(successText))
                // Oversized POST /done body (>64 KiB): HTTP 413, active attempt stays alive.
                val oversized = postDone(
                    port,
                    "id_token=" + "a".repeat(70 * 1024) + "&state=$state",
                    csrf = csrf,
                )
                assertEquals(413, oversized.status)
                // Malformed percent-encoding in the form body: HTTP 400, active attempt stays alive.
                val malformedForm = postDone(
                    port,
                    "id_token=$token&state=%ZZ",
                    csrf = csrf,
                )
                assertEquals(400, malformedForm.status)
                // Wrong Origin on POST /done is rejected without failing the active attempt.
                val conn = (URI("http://127.0.0.1:$port/done").toURL().openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                    setRequestProperty("Origin", "https://evil.example")
                }
                try {
                    conn.outputStream.use {
                        it.write(formEncode(mapOf("id_token" to token, "state" to state)).toByteArray(Charsets.UTF_8))
                    }
                    assertEquals(403, conn.responseCode)
                } finally {
                    conn.disconnect()
                }
                val valid = postDone(
                    port,
                    formEncode(mapOf("id_token" to token, "state" to state)),
                    csrf = csrf,
                )
                assertEquals(200, valid.status)
                assertTrue(valid.body.contains(successText))
                true
            },
        )
        assertTrue(result.isSuccess, "active sign-in must survive pre-state errors: ${result.exceptionOrNull()?.message}")
        assertEquals(token, result.getOrNull())
    }

    @Test
    fun loopbackRequiresExactHostOriginSameSiteAndCsrf() = runBlocking<Unit> {
        val port = freePort()
        val auth = DesktopGoogleAuth(
            GoogleOAuthConfig(webClientId = "web-client", desktopClientId = null, ports = listOf(port)),
            jwksFetcher = defaultFetcher(),
        )
        val successText = tr("Вход выполнен — вкладку можно закрыть", "Signed in — you can close this tab")
        val token = jwt("web-client", "nonce-loopback-safe")
        val result = auth.signIn(
            nonce = "nonce-loopback-safe",
            timeoutMs = 10_000,
            openBrowser = { url ->
                val state = parseQuery(url).getValue("state")
                val csrf = csrfFor(port)
                val body = formEncode(mapOf("id_token" to token, "state" to state))

                // HTTP/1.0 with no Host header must be rejected.
                val (noHostStatus, noHostBody) = rawHttp(
                    port,
                    "GET / HTTP/1.0\r\nConnection: close\r\n\r\n",
                )
                assertEquals(400, noHostStatus, "missing Host must be rejected")
                assertFalse(noHostBody.contains(successText))

                val (wrongHostStatus, _) = rawHttp(
                    port,
                    "GET / HTTP/1.1\r\nHost: evil.example\r\nConnection: close\r\n\r\n",
                )
                assertEquals(400, wrongHostStatus, "foreign Host must be rejected")

                val noOrigin = postDone(port, body, csrf, origin = null)
                assertEquals(403, noOrigin.status, "missing Origin must be rejected")
                assertFalse(noOrigin.body.contains(successText))

                val foreignOrigin = postDone(port, body, csrf, origin = "https://evil.example")
                assertEquals(403, foreignOrigin.status, "foreign Origin must be rejected")

                val crossSite = postDone(
                    port,
                    body,
                    csrf,
                    origin = "http://127.0.0.1:$port",
                    secFetchSite = "cross-site",
                )
                assertEquals(403, crossSite.status, "cross-site Sec-Fetch-Site must be rejected")

                val missingCsrf = httpRequestResult(
                    "POST",
                    "http://127.0.0.1:$port/done",
                    body,
                    headers = mapOf("Origin" to "http://127.0.0.1:$port"),
                )
                assertEquals(403, missingCsrf.status, "missing CSRF header must be rejected")

                val wrongCsrf = postDone(port, body, "wrong-csrf")
                assertEquals(403, wrongCsrf.status, "wrong CSRF header must be rejected")

                val (preflightStatus, preflightRaw) = rawHttp(
                    port,
                    "OPTIONS /done HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
                        "Origin: https://evil.example\r\nAccess-Control-Request-Headers: x-xmusic-csrf\r\n" +
                        "Connection: close\r\n\r\n",
                )
                assertEquals(403, preflightStatus, "cross-origin preflight must be rejected")
                assertFalse(preflightRaw.contains("Access-Control-Allow-Origin", ignoreCase = true))

                // The legitimate same-origin request with the per-attempt CSRF header still succeeds.
                val valid = postDone(port, body, csrf, secFetchSite = "same-origin")
                assertEquals(200, valid.status)
                assertTrue(valid.body.contains(successText))
                true
            },
        )
        assertTrue(result.isSuccess, "legitimate loopback request must still succeed: ${result.exceptionOrNull()?.message}")
        assertEquals(token, result.getOrNull())
    }

    @Test
    fun pkceRejectsImplicitDoneAndAuthPageThenCompletesCodeFlow() = runBlocking<Unit> {
        val tokenServer = HttpServer.create(InetSocketAddress(loopback, 0), 0)
        val capturedNonce = AtomicReference("")
        val issuedToken = AtomicReference("")
        tokenServer.createContext("/token") { exchange ->
            try {
                exchange.requestBody.use { it.readBytes() }
                val token = jwt("desktop-client-456", capturedNonce.get())
                issuedToken.set(token)
                val body = buildJsonObject { put("id_token", token) }.toString().toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            } finally {
                runCatching { exchange.close() }
            }
        }
        tokenServer.start()
        try {
            val port = freePort()
            val auth = DesktopGoogleAuth(
                config = GoogleOAuthConfig("web-client", "desktop-client-456", listOf(port)),
                tokenEndpoint = "http://127.0.0.1:${tokenServer.address.port}/token",
                jwksFetcher = defaultFetcher(),
            )
            val successText = tr("Вход выполнен — вкладку можно закрыть", "Signed in — you can close this tab")
            val result = auth.signIn(
                nonce = "pkce-nonce",
                timeoutMs = 10_000,
                openBrowser = { url ->
                    val query = parseQuery(url)
                    val state = query.getValue("state")
                    capturedNonce.set(query.getValue("nonce"))
                    val page = httpRequestResult("GET", "http://127.0.0.1:$port/")
                    assertEquals(404, page.status, "PKCE mode must not serve implicit auth page")
                    assertFalse(page.body.contains("location.hash"))
                    assertEquals(404, rawHttp(
                        port,
                        "POST /done HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nOrigin: http://127.0.0.1:$port\r\n" +
                            "Content-Type: application/x-www-form-urlencoded\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                    ).first)
                    val implicitDone = httpRequestResult(
                        "POST",
                        "http://127.0.0.1:$port/done",
                        formEncode(mapOf("id_token" to jwt("desktop-client-456", capturedNonce.get()), "state" to state)),
                    )
                    assertEquals(404, implicitDone.status, "PKCE mode must reject implicit POST /done")
                    assertFalse(implicitDone.body.contains(successText))
                    val callback = httpRequestResult(
                        "GET",
                        "http://127.0.0.1:$port/?code=auth-code-123&state=$state",
                    )
                    assertEquals(200, callback.status)
                    assertTrue(callback.body.contains(successText))
                    true
                },
            )
            assertTrue(result.isSuccess, "PKCE flow failed: ${result.exceptionOrNull()?.message}")
            assertEquals(issuedToken.get(), result.getOrNull())
        } finally {
            runCatching { tokenServer.stop(0) }
        }
    }

    @Test
    fun pkceExchangeRejectsRedirectsAndOversizedTokenResponses() = runBlocking<Unit> {
        val tokenServer = HttpServer.create(InetSocketAddress(loopback, 0), 0)
        val mode = AtomicReference("redirect")
        val redirectTargetHits = AtomicInteger()
        tokenServer.createContext("/token") { exchange ->
            try {
                exchange.requestBody.use { it.readBytes() }
                when (mode.get()) {
                    "redirect" -> {
                        exchange.responseHeaders.set("Location", "http://127.0.0.1:${tokenServer.address.port}/token2")
                        exchange.sendResponseHeaders(302, -1)
                    }
                    else -> {
                        val huge = """{"id_token":"${"a".repeat(70 * 1024)}"}""".toByteArray(Charsets.UTF_8)
                        exchange.responseHeaders.set("Content-Type", "application/json")
                        exchange.sendResponseHeaders(200, huge.size.toLong())
                        exchange.responseBody.use { it.write(huge) }
                    }
                }
            } finally {
                runCatching { exchange.close() }
            }
        }
        tokenServer.createContext("/token2") { exchange ->
            redirectTargetHits.incrementAndGet()
            try {
                val body = """{"id_token":"${jwt("desktop-client-456", "pkce-nonce")}"}""".toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            } finally {
                runCatching { exchange.close() }
            }
        }
        tokenServer.start()
        try {
            val errorText = tr("Ошибка входа — вернитесь в xMusic", "Sign-in failed — return to xMusic")
            for (modeCase in listOf("redirect", "oversized")) {
                mode.set(modeCase)
                val port = freePort()
                val auth = DesktopGoogleAuth(
                    config = GoogleOAuthConfig("web-client", "desktop-client-456", listOf(port)),
                    tokenEndpoint = "http://127.0.0.1:${tokenServer.address.port}/token",
                    jwksFetcher = defaultFetcher(),
                )
                val result = auth.signIn(
                    nonce = "pkce-nonce",
                    timeoutMs = 10_000,
                    openBrowser = { url ->
                        val state = parseQuery(url).getValue("state")
                        val callback = httpRequestResult("GET", "http://127.0.0.1:$port/?code=code-$modeCase&state=$state")
                        assertTrue(callback.body.contains(errorText), "$modeCase must show error page: ${callback.body}")
                        true
                    },
                )
                assertTrue(result.isFailure, "$modeCase token response must fail sign-in")
                assertEquals(errorText, result.exceptionOrNull()?.message)
            }
            assertEquals(0, redirectTargetHits.get(), "token exchange must not follow redirects")
        } finally {
            runCatching { tokenServer.stop(0) }
        }
    }

    private companion object {
        const val ISSUER_HTTPS = "https://accounts.google.com"
        const val ISSUER_BARE = "accounts.google.com"
        const val FIXED_NOW_SECONDS = 1_700_000_000L
        const val FIXED_NOW_MS = FIXED_NOW_SECONDS * 1000L

        val RSA_KEY: KeyPair by lazy {
            KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        }
        val OTHER_RSA_KEY: KeyPair by lazy {
            KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        }
    }
}
