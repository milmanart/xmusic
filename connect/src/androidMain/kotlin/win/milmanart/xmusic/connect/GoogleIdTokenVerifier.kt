package win.milmanart.xmusic.connect

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64

// JVM/Android mirror of apps/desktop/.../GoogleIdTokenVerifier.kt (keep logic identical; no java.* in commonMain).

/** Google's OpenID Connect signing-certificate endpoint (HTTPS only). */
internal const val GOOGLE_CERTS_URL = "https://www.googleapis.com/oauth2/v3/certs"

private const val JWKS_CONNECT_TIMEOUT_MS = 5_000
private const val JWKS_READ_TIMEOUT_MS = 5_000
private const val MAX_JWKS_BYTES = 64 * 1024

/** Google ID token issuer values accepted by Google's OpenID Connect verification guidance. */
internal const val GOOGLE_ISSUER_HTTPS = "https://accounts.google.com"
internal const val GOOGLE_ISSUER_BARE = "accounts.google.com"

/** A JWKS document returned by a [GoogleJwksFetcher]. */
data class GoogleJwksDocument(
    val body: String,
    /** Raw HTTP `Cache-Control` header value, when available. */
    val cacheControl: String? = null,
)

/** Injectable source of Google's ID-token signing keys; production uses [HttpGoogleJwksFetcher]. */
fun interface GoogleJwksFetcher {
    fun fetch(): GoogleJwksDocument
}

/**
 * HTTPS-only fetcher for [GOOGLE_CERTS_URL] with bounded response size and timeouts. Never follows
 * redirects and rejects non-200 responses; any failure propagates so the verifier fails closed.
 */
class HttpGoogleJwksFetcher(
    private val certsUrl: String = GOOGLE_CERTS_URL,
) : GoogleJwksFetcher {
    init {
        val uri = runCatching { URI(certsUrl) }.getOrNull()
        require(uri != null && uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrEmpty()) {
            "Google JWKS URL must be HTTPS"
        }
    }

    override fun fetch(): GoogleJwksDocument {
        val connection = (URI(certsUrl).toURL().openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = JWKS_CONNECT_TIMEOUT_MS
            readTimeout = JWKS_READ_TIMEOUT_MS
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json")
        }
        try {
            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) throw IOException("JWKS endpoint returned HTTP $status")
            val bytes = connection.inputStream.use { readLimitedBytes(it, MAX_JWKS_BYTES) }
            val body = decodeUtf8Strict(bytes) ?: throw IOException("JWKS response is not valid UTF-8")
            return GoogleJwksDocument(body = body, cacheControl = connection.getHeaderField("Cache-Control"))
        } finally {
            connection.disconnect()
        }
    }
}

/**
 * Authoritative verifier for Google ID tokens (RS256 JWTs issued by Google).
 *
 * Follows Google's OpenID Connect ID-token verification guidance:
 * - compact JWT with exactly three base64url segments and bounded sizes;
 * - header requires `alg == "RS256"` and a `kid` present in Google's JWKS;
 * - RS256 signature verified against the matching RSA public key from Google's JWKS endpoint;
 * - `iss` must be `https://accounts.google.com` or `accounts.google.com`;
 * - `aud` must contain the expected client id; multiple audiences require `azp == client id`;
 * - `nonce` must match the expected value in constant time;
 * - `exp` is required and enforced with at most 60 seconds of clock skew;
 * - `iat` is required (OIDC Core 1.0 §2) and must be numeric and not too far in the future;
 * - `nbf`, when present, must be numeric and not too far in the future;
 * - `sub` must be non-empty; duplicate top-level claims/header fields are rejected.
 *
 * JWKS documents are cached according to `Cache-Control: max-age`, with a bounded TTL, and any
 * fetch/parse failure clears the cache and fails closed (no stale or partial key fallback).
 */
class GoogleIdTokenVerifier(
    private val jwksFetcher: GoogleJwksFetcher = HttpGoogleJwksFetcher(),
    /**
     * Explicitly allowlisted authorized presenters (`azp`) distinct from the expected web audience, e.g. the
     * registered Android OAuth client for hybrid Credential Manager tokens. Values must be exact client ids.
     */
    private val allowedPresenters: Set<String> = emptySet(),
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private var cachedKeys: Map<String, PublicKey>? = null
    private var cacheExpiresAtMs: Long = 0L
    private var lastFetchMs: Long? = null
    private var lastFailureMs: Long? = null

    fun verify(idToken: String, expectedAud: String, expectedNonce: String): Boolean {
        if (expectedAud.isBlank() || expectedNonce.isEmpty()) return false
        return try {
            verifyInternal(idToken, expectedAud, expectedNonce)
        } catch (_: Throwable) {
            false
        }
    }

    private fun verifyInternal(idToken: String, expectedAud: String, expectedNonce: String): Boolean {
        if (idToken.isEmpty() || idToken.length > MAX_ID_TOKEN_CHARS) return false
        val parts = idToken.split('.')
        if (parts.size != 3) return false
        val headerB64 = parts[0]
        val payloadB64 = parts[1]
        val signatureB64 = parts[2]
        if (headerB64.isEmpty() || payloadB64.isEmpty() || signatureB64.isEmpty()) return false

        val headerBytes = decodeBase64UrlSegment(headerB64, MAX_HEADER_BYTES) ?: return false
        val payloadBytes = decodeBase64UrlSegment(payloadB64, MAX_PAYLOAD_BYTES) ?: return false
        val signatureBytes = decodeBase64UrlSegment(signatureB64, MAX_SIGNATURE_BYTES) ?: return false

        val headerText = decodeUtf8Strict(headerBytes) ?: return false
        if (hasDuplicateTopLevelKeys(headerText)) return false
        val header = runCatching { json.parseToJsonElement(headerText) as? JsonObject }.getOrNull() ?: return false
        if (header.containsKey("crit")) return false
        val alg = stringValue(header, "alg") ?: return false
        if (alg != "RS256") return false
        val kid = stringValue(header, "kid")?.takeIf { it.isNotBlank() && it.length <= MAX_KID_CHARS } ?: return false

        val key = resolveKey(kid) ?: return false
        val signingInput = "$headerB64.$payloadB64".toByteArray(Charsets.US_ASCII)
        val signatureOk = runCatching {
            val verifier = Signature.getInstance("SHA256withRSA")
            verifier.initVerify(key)
            verifier.update(signingInput)
            verifier.verify(signatureBytes)
        }.getOrDefault(false)
        if (!signatureOk) return false

        val payloadText = decodeUtf8Strict(payloadBytes) ?: return false
        if (hasDuplicateTopLevelKeys(payloadText)) return false
        val payload = runCatching { json.parseToJsonElement(payloadText) as? JsonObject }.getOrNull() ?: return false

        val issuer = stringValue(payload, "iss") ?: return false
        if (issuer != GOOGLE_ISSUER_HTTPS && issuer != GOOGLE_ISSUER_BARE) return false

        when (val aud = payload["aud"]) {
            is JsonPrimitive -> {
                if (!aud.isString || aud.content != expectedAud) return false
            }
            is JsonArray -> {
                if (aud.isEmpty()) return false
                val audiences = ArrayList<String>(aud.size)
                for (entry in aud) {
                    if (entry !is JsonPrimitive || !entry.isString) return false
                    val value = entry.content
                    if (value.isEmpty()) return false
                    audiences.add(value)
                }
                if (expectedAud !in audiences) return false
                if (audiences.size > 1 && stringValue(payload, "azp") == null) return false
            }
            else -> return false
        }
        if (payload.containsKey("azp")) {
            val azp = stringValue(payload, "azp") ?: return false
            if (azp.isBlank()) return false
            if (azp != expectedAud && azp !in allowedPresenters) return false
        }

        val tokenNonce = stringValue(payload, "nonce") ?: return false
        if (!constantTimeEquals(tokenNonce, expectedNonce)) return false

        if (stringValue(payload, "sub")?.isNotBlank() != true) return false

        val nowSeconds = nowMs() / 1000L
        val exp = longValue(payload, "exp") ?: return false
        if (exp < nowSeconds - CLOCK_SKEW_SECONDS) return false
        // OIDC Core 1.0 §2 requires iat; missing/non-numeric/future values are rejected.
        val iat = longValue(payload, "iat") ?: return false
        if (iat > nowSeconds + CLOCK_SKEW_SECONDS) return false
        if (payload.containsKey("nbf")) {
            val nbf = longValue(payload, "nbf") ?: return false
            if (nbf > nowSeconds + CLOCK_SKEW_SECONDS) return false
        }
        return true
    }

    private fun resolveKey(kid: String): PublicKey? {
        val now = nowMs()
        synchronized(lock) {
            val cacheFresh = cachedKeys != null && now < cacheExpiresAtMs
            if (cacheFresh) {
                cachedKeys?.get(kid)?.let { return it }
            }
            val failedAt = lastFailureMs
            if (failedAt != null && now - failedAt in 0 until FAILURE_BACKOFF_MS) return null
            if (!cacheFresh) {
                return fetchKeysLocked(now)?.get(kid)
            }
            // Fresh key set without this kid: refresh for key rotation at a bounded rate.
            val fetchedAt = lastFetchMs
            if (fetchedAt != null && now - fetchedAt in 0 until MIN_REFRESH_INTERVAL_MS) return null
            return fetchKeysLocked(now)?.get(kid)
        }
    }

    private fun fetchKeysLocked(now: Long): Map<String, PublicKey>? {
        val document = try {
            jwksFetcher.fetch()
        } catch (_: Throwable) {
            invalidateOnFailureLocked(now)
            return null
        }
        val keys = try {
            parseJwks(document.body)
        } catch (_: Throwable) {
            null
        }
        if (keys.isNullOrEmpty()) {
            invalidateOnFailureLocked(now)
            return null
        }
        val ttlMs = cacheTtlMs(document.cacheControl)
        cachedKeys = keys
        cacheExpiresAtMs = if (ttlMs <= 0L) 0L else now + ttlMs
        lastFetchMs = now
        lastFailureMs = null
        return keys
    }

    private fun invalidateOnFailureLocked(now: Long) {
        cachedKeys = null
        cacheExpiresAtMs = 0L
        lastFailureMs = now
    }

    private fun parseJwks(body: String): Map<String, PublicKey> {
        if (body.isEmpty() || body.length > MAX_JWKS_CHARS) throw IllegalArgumentException("bad JWKS size")
        // Reject duplicate JSON keys anywhere in the JWKS document (root fields and every nested JWK entry),
        // including keys written with JSON escape sequences that decode to the same name.
        if (hasDuplicateJsonKeys(body)) throw IllegalArgumentException("duplicate JWKS fields")
        val root = json.parseToJsonElement(body) as? JsonObject ?: throw IllegalArgumentException("bad JWKS")
        val keys = root["keys"] as? JsonArray ?: throw IllegalArgumentException("missing keys")
        if (keys.isEmpty()) throw IllegalArgumentException("empty keys")
        val factory = KeyFactory.getInstance("RSA")
        val result = LinkedHashMap<String, PublicKey>()
        val seenKids = HashSet<String>()
        for (entry in keys) {
            val obj = entry as? JsonObject ?: throw IllegalArgumentException("bad JWKS key entry")
            val kty = stringValue(obj, "kty") ?: throw IllegalArgumentException("missing key type")
            val entryKid = stringValue(obj, "kid")?.takeIf { it.isNotBlank() && it.length <= MAX_KID_CHARS }
            if (kty != "RSA") {
                // Companion keys for other algorithms (ES256, encryption, ...) are valid RFC 7517 content; skip them
                // without discarding otherwise usable RS256 signing keys, while still watching duplicate kids.
                if (entryKid != null && !seenKids.add(entryKid)) throw IllegalArgumentException("duplicate kid")
                continue
            }
            if (obj.containsKey("use")) {
                val use = stringValue(obj, "use") ?: throw IllegalArgumentException("bad key use")
                if (use != "sig") {
                    if (entryKid != null && !seenKids.add(entryKid)) throw IllegalArgumentException("duplicate kid")
                    continue
                }
            }
            if (obj.containsKey("alg")) {
                val alg = stringValue(obj, "alg") ?: throw IllegalArgumentException("bad key algorithm")
                if (alg != "RS256") {
                    if (entryKid != null && !seenKids.add(entryKid)) throw IllegalArgumentException("duplicate kid")
                    continue
                }
            }
            val kid = entryKid ?: throw IllegalArgumentException("missing kid")
            if (!seenKids.add(kid)) throw IllegalArgumentException("duplicate kid")
            val nBytes = decodeBase64UrlSegment(stringValue(obj, "n") ?: throw IllegalArgumentException("missing n"), MAX_RSA_KEY_BYTES)
                ?: throw IllegalArgumentException("bad n")
            val eBytes = decodeBase64UrlSegment(stringValue(obj, "e") ?: throw IllegalArgumentException("missing e"), MAX_RSA_EXPONENT_BYTES)
                ?: throw IllegalArgumentException("bad e")
            val modulus = BigInteger(1, nBytes)
            val exponent = BigInteger(1, eBytes)
            if (modulus.bitLength() < MIN_RSA_BITS || !modulus.testBit(0)) {
                throw IllegalArgumentException("RSA key too small or invalid modulus")
            }
            if (exponent <= BigInteger.ONE || !exponent.testBit(0)) throw IllegalArgumentException("bad RSA exponent")
            result[kid] = factory.generatePublic(RSAPublicKeySpec(modulus, exponent))
        }
        if (result.isEmpty()) throw IllegalArgumentException("no usable RS256 signing keys")
        return result
    }

    private fun cacheTtlMs(cacheControl: String?): Long {
        if (cacheControl.isNullOrBlank()) return DEFAULT_CACHE_TTL_SECONDS * 1000L
        var maxAgeSeconds: Long? = null
        var noCache = false
        var malformedMaxAge = false
        for (part in cacheControl.split(',')) {
            val directive = part.trim()
            if (directive.isEmpty()) continue
            val name = directive.substringBefore('=').trim().lowercase()
            val value = if ('=' in directive) directive.substringAfter('=').trim().trim('"') else ""
            when (name) {
                "no-store", "no-cache" -> noCache = true
                "max-age" -> {
                    val seconds = value.toLongOrNull()
                    if (seconds == null || seconds < 0L) malformedMaxAge = true else maxAgeSeconds = seconds
                }
            }
        }
        if (noCache || malformedMaxAge) return 0L
        val seconds = maxAgeSeconds ?: return DEFAULT_CACHE_TTL_SECONDS * 1000L
        return seconds.coerceAtMost(MAX_CACHE_TTL_SECONDS) * 1000L
    }

    private fun stringValue(obj: JsonObject, key: String): String? {
        val primitive = obj[key] as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.contentOrNull
    }

    private fun longValue(obj: JsonObject, key: String): Long? {
        val primitive = obj[key] as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.longOrNull
    }

    private fun constantTimeEquals(a: String, b: String): Boolean = runCatching {
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }.getOrDefault(false)

    private companion object {
        const val MAX_ID_TOKEN_CHARS = 16 * 1024
        const val MAX_HEADER_BYTES = 4 * 1024
        const val MAX_PAYLOAD_BYTES = 12 * 1024
        const val MAX_SIGNATURE_BYTES = 1024
        const val MAX_JWKS_CHARS = 64 * 1024
        const val MAX_KID_CHARS = 256
        const val MAX_RSA_KEY_BYTES = 1024
        const val MAX_RSA_EXPONENT_BYTES = 16
        const val MIN_RSA_BITS = 2048
        const val CLOCK_SKEW_SECONDS = 60L
        const val MIN_REFRESH_INTERVAL_MS = 5_000L
        const val FAILURE_BACKOFF_MS = 5_000L
        const val DEFAULT_CACHE_TTL_SECONDS = 300L
        const val MAX_CACHE_TTL_SECONDS = 6 * 3600L
    }
}

private val B64URL_SEGMENT = Regex("[A-Za-z0-9_-]+")

private fun decodeBase64UrlSegment(raw: String, maxBytes: Int): ByteArray? {
    if (raw.isEmpty() || !B64URL_SEGMENT.matches(raw)) return null
    if (raw.length > ((maxBytes.toLong() + 2L) / 3L) * 4L) return null
    val padding = (4 - raw.length % 4) % 4
    val padded = raw + "=".repeat(padding)
    val decoded = runCatching { Base64.getUrlDecoder().decode(padded) }.getOrNull() ?: return null
    return decoded.takeIf { it.size <= maxBytes }
}

private fun decodeUtf8Strict(bytes: ByteArray): String? = runCatching {
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
}.getOrNull()

private fun readLimitedBytes(input: InputStream, max: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(4096)
    var total = 0
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        total += n
        if (total > max) throw IOException("response body too large")
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}

/**
 * Detects duplicate keys in the top-level JSON object of [text]. Kept as the narrow security-claim helper for
 * JWT header/payload strings; decoded JSON string escapes are compared by their actual value.
 */
internal fun hasDuplicateTopLevelKeys(text: String): Boolean = hasDuplicateJsonKeys(text)

/**
 * Detects duplicate member names in any JSON object in [text], including nested JWK objects, after decoding JSON
 * string escapes (`\uXXXX`, surrogate pairs, `\/`, ...). Invalid string syntax fails closed (returns true).
 */
internal fun hasDuplicateJsonKeys(text: String): Boolean {
    class Frame(val isObject: Boolean) {
        val keys = HashSet<String>()
        var expectingKey = false
    }
    val stack = ArrayList<Frame>()
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        when (ch) {
            '"' -> {
                val parsed = parseJsonStringLiteral(text, i) ?: return true
                val frame = stack.lastOrNull()
                if (frame != null && frame.isObject && frame.expectingKey) {
                    if (!frame.keys.add(parsed.first)) return true
                    frame.expectingKey = false
                }
                i = parsed.second
            }
            '{' -> {
                stack.add(Frame(isObject = true).apply { expectingKey = true })
                i++
            }
            '[' -> {
                stack.add(Frame(isObject = false))
                i++
            }
            '}' -> {
                if (stack.isEmpty() || !stack.last().isObject) return true
                stack.removeAt(stack.lastIndex)
                i++
            }
            ']' -> {
                if (stack.isEmpty() || stack.last().isObject) return true
                stack.removeAt(stack.lastIndex)
                i++
            }
            ',' -> {
                stack.lastOrNull()?.let { if (it.isObject) it.expectingKey = true }
                i++
            }
            ':' -> {
                stack.lastOrNull()?.let { if (it.isObject) it.expectingKey = false }
                i++
            }
            else -> i++
        }
    }
    return false
}

/** Parses one JSON string literal starting at [start] (a quote); returns its decoded value and the next index. */
private fun parseJsonStringLiteral(text: String, start: Int): Pair<String, Int>? {
    if (start >= text.length || text[start] != '"') return null
    val out = StringBuilder()
    var i = start + 1
    while (i < text.length) {
        val ch = text[i]
        when {
            ch == '"' -> return out.toString() to (i + 1)
            ch == '\\' -> {
                i++
                if (i >= text.length) return null
                when (val esc = text[i]) {
                    '"' -> out.append('"')
                    '\\' -> out.append('\\')
                    '/' -> out.append('/')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000C')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    'u' -> {
                        if (i + 4 >= text.length) return null
                        val hex = text.substring(i + 1, i + 5)
                        val code = hex.toIntOrNull(16) ?: return null
                        out.append(code.toChar())
                        i += 4
                    }
                    else -> return null
                }
                i++
            }
            ch.code < 0x20 -> return null
            else -> {
                out.append(ch)
                i++
            }
        }
    }
    return null
}
