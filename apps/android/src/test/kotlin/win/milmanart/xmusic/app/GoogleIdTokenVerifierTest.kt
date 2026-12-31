package win.milmanart.xmusic.app

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.connect.GoogleIdTokenVerifier
import win.milmanart.xmusic.connect.GoogleJwksDocument
import win.milmanart.xmusic.connect.GoogleJwksFetcher
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Android JVM mirror of the desktop strict GoogleIdTokenVerifier regression suite. */
class GoogleIdTokenVerifierTest {
    private class FakeFetcher(var document: GoogleJwksDocument) : GoogleJwksFetcher {
        val fetchCount = AtomicInteger()
        override fun fetch(): GoogleJwksDocument {
            fetchCount.incrementAndGet()
            return document
        }
    }

    private fun b64url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun unsigned(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        return if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
    }

    private fun jwksJson(vararg keys: Pair<String, PublicKey>): String {
        val entries = keys.joinToString(",") { (kid, key) ->
            val rsa = key as RSAPublicKey
            """{"kty":"RSA","alg":"RS256","use":"sig","kid":"$kid","n":"${b64url(unsigned(rsa.modulus))}","e":"${b64url(unsigned(rsa.publicExponent))}"}"""
        }
        return """{"keys":[$entries]}"""
    }

    private fun fetcher(): FakeFetcher = FakeFetcher(GoogleJwksDocument(jwksJson("test-key-1" to RSA_KEY.public), "public, max-age=3600"))

    private fun signedJwt(
        payloadJson: String,
        key: PrivateKey = RSA_KEY.private,
        kid: String? = "test-key-1",
        alg: String = "RS256",
        payloadBytes: ByteArray? = null,
    ): String {
        val header = buildJsonObject {
            put("alg", alg)
            put("typ", "JWT")
            if (kid != null) put("kid", kid)
        }.toString()
        val h = b64url(header.toByteArray(Charsets.UTF_8))
        val p = b64url(payloadBytes ?: payloadJson.toByteArray(Charsets.UTF_8))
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
        aud: JsonElement = JsonPrimitive("android-client"),
        nonce: String? = "nonce-1",
        issuer: String? = ISSUER_HTTPS,
        exp: Long? = NOW_SECONDS + 3600L,
        iat: Long? = NOW_SECONDS,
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

    @Test
    fun strictVerifierAcceptsValidSignedTokenAndIssuerForms() {
        val fetcher = fetcher()
        val verifier = GoogleIdTokenVerifier(fetcher) { NOW_MS }
        val token = signedJwt(claims().toString())
        assertTrue(verifier.verify(token, "android-client", "nonce-1"))
        assertTrue(verifier.verify(signedJwt(claims(issuer = "accounts.google.com").toString()), "android-client", "nonce-1"))
        assertEquals(1, fetcher.fetchCount.get(), "second verification must reuse cached JWKS")
        assertFalse(verifier.verify(token, "", "nonce-1"))
        assertFalse(verifier.verify(token, "android-client", ""))
    }

    @Test
    fun rejectsBadSignaturesKidsAlgorithmsAndCritHeader() {
        val verifier = GoogleIdTokenVerifier(fetcher()) { NOW_MS }
        val payload = claims().toString()
        val good = signedJwt(payload)
        assertTrue(verifier.verify(good, "android-client", "nonce-1"))
        assertFalse(verifier.verify(signedJwt(payload, key = OTHER_RSA_KEY.private), "android-client", "nonce-1"), "bad signature")
        val parts = good.split('.')
        val tampered = "${parts[0]}.${parts[1]}.${b64url(ByteArray(256) { 0x5A })}"
        assertFalse(verifier.verify(tampered, "android-client", "nonce-1"), "tampered signature")
        assertFalse(verifier.verify(signedJwt(payload, kid = "unknown-kid"), "android-client", "nonce-1"))
        assertFalse(verifier.verify(signedJwt(payload, kid = null), "android-client", "nonce-1"))
        assertFalse(verifier.verify(signedJwt(payload, alg = "none"), "android-client", "nonce-1"))
        assertFalse(verifier.verify(signedJwt(payload, alg = "HS256"), "android-client", "nonce-1"))
        assertFalse(verifier.verify(signedJwt(payload, alg = "RS512"), "android-client", "nonce-1"))
        assertFalse(verifier.verify(signedJwt(payload, alg = "rs256"), "android-client", "nonce-1"))
        val critHeader = b64url("""{"alg":"RS256","kid":"test-key-1","crit":["exp"]}""".toByteArray(Charsets.UTF_8))
        val p = b64url(payload.toByteArray(Charsets.UTF_8))
        assertFalse(verifier.verify("$critHeader.$p.${parts[2]}", "android-client", "nonce-1"))
    }

    @Test
    fun enforcesIssuerAudienceNonceExpiryIatAndSubject() {
        val verifier = GoogleIdTokenVerifier(fetcher()) { NOW_MS }
        fun check(payload: JsonObject, expected: Boolean, label: String) {
            assertEquals(expected, verifier.verify(signedJwt(payload.toString()), "android-client", "nonce-1"), label)
        }
        check(claims(), true, "baseline")
        check(claims(issuer = "https://evil.example"), false, "wrong issuer")
        check(claims(issuer = null), false, "missing issuer")
        check(claims(aud = JsonPrimitive("other-client")), false, "wrong aud")
        check(claims(aud = buildJsonArray { add(JsonPrimitive("android-client")) }), true, "single aud array")
        check(
            claims(aud = buildJsonArray { add(JsonPrimitive("other")); add(JsonPrimitive("android-client")) }),
            false,
            "multi aud without azp",
        )
        check(
            claims(
                aud = buildJsonArray { add(JsonPrimitive("other")); add(JsonPrimitive("android-client")) },
                azp = "android-client",
            ),
            true,
            "multi aud with matching azp",
        )
        check(claims(azp = "other"), false, "scalar aud with wrong azp")
        check(claims(nonce = "wrong"), false, "wrong nonce")
        check(claims(nonce = null), false, "missing nonce")
        check(claims(exp = null), false, "missing exp")
        check(claims(exp = NOW_SECONDS - 61), false, "expired")
        check(claims(exp = NOW_SECONDS - 30), true, "within exp skew")
        check(claims(iat = null), false, "missing iat")
        check(claims(iat = NOW_SECONDS + 61), false, "future iat")
        check(claims(iat = NOW_SECONDS + 30), true, "within iat skew")
        val stringIat = buildJsonObject {
            put("iss", ISSUER_HTTPS)
            put("aud", "android-client")
            put("nonce", "nonce-1")
            put("exp", NOW_SECONDS + 3600L)
            put("iat", NOW_SECONDS.toString())
            put("sub", "user-1")
        }
        check(stringIat, false, "string iat")
        check(claims(sub = null), false, "missing sub")
        check(claims(sub = ""), false, "empty sub")
        check(claims(sub = "   "), false, "blank sub")
        val stringExp = buildJsonObject {
            put("iss", ISSUER_HTTPS)
            put("aud", "android-client")
            put("nonce", "nonce-1")
            put("exp", (NOW_SECONDS + 3600L).toString())
            put("iat", NOW_SECONDS)
            put("sub", "user-1")
        }
        check(stringExp, false, "string exp")
        val numericSub = buildJsonObject {
            put("iss", ISSUER_HTTPS)
            put("aud", "android-client")
            put("nonce", "nonce-1")
            put("exp", NOW_SECONDS + 3600L)
            put("iat", NOW_SECONDS)
            put("sub", 12345)
        }
        check(numericSub, false, "numeric sub")
    }

    @Test
    fun hybridTokenAllowsOnlyExplicitlyConfiguredAndroidPresenter() {
        val fetcher = fetcher()
        val androidPresenter = "123456-android-presenter.apps.googleusercontent.com"
        val verifier = GoogleIdTokenVerifier(
            fetcher,
            allowedPresenters = setOf(androidPresenter),
        ) { NOW_MS }
        val hybrid = signedJwt(claims(azp = androidPresenter).toString())
        assertTrue(verifier.verify(hybrid, "android-client", "nonce-1"), "allowlisted Android presenter is valid")
        val multiAudHybrid = signedJwt(
            claims(
                aud = buildJsonArray {
                    add(JsonPrimitive("android-client"))
                    add(JsonPrimitive("other-client"))
                },
                azp = androidPresenter,
            ).toString(),
        )
        assertTrue(verifier.verify(multiAudHybrid, "android-client", "nonce-1"))

        // Any other presenter remains rejected, even with a valid signature/audience/nonce.
        assertFalse(verifier.verify(signedJwt(claims(azp = "999-unexpected.apps.googleusercontent.com").toString()), "android-client", "nonce-1"))
        assertFalse(verifier.verify(signedJwt(claims(azp = "   ").toString()), "android-client", "nonce-1"))
        // Without the explicit allowlist the hybrid presenter is rejected (configuration-dependent, fail closed).
        val strict = GoogleIdTokenVerifier(fetcher) { NOW_MS }
        assertFalse(strict.verify(hybrid, "android-client", "nonce-1"))
        assertTrue(strict.verify(signedJwt(claims(azp = "android-client").toString()), "android-client", "nonce-1"))
        assertFalse(strict.verify(signedJwt(claims(azp = "other").toString()), "android-client", "nonce-1"))
        assertEquals(setOf(androidPresenter), googleAllowedPresenters("  $androidPresenter  "))
        assertTrue(googleAllowedPresenters("bad id").isEmpty())
    }

    @Test
    fun rejectsDuplicateKeysMalformedUtf8OversizedAndBadJwks() {
        val verifier = GoogleIdTokenVerifier(fetcher()) { NOW_MS }
        val payload = claims().toString()
        val good = signedJwt(payload)
        assertTrue(verifier.verify(good, "android-client", "nonce-1"))
        val parts = good.split('.')
        assertFalse(verifier.verify("", "android-client", "nonce-1"))
        assertFalse(verifier.verify("${parts[0]}.${parts[1]}.${parts[2]}.extra", "android-client", "nonce-1"))
        assertFalse(verifier.verify("!!.??.**", "android-client", "nonce-1"))
        assertFalse(verifier.verify(signedJwt("not-json"), "android-client", "nonce-1"), "signed non-JSON payload")

        val hugePayload = claims().toString().dropLast(1) + ""","pad":"${"a".repeat(20_000)}"}"""
        val hugeFetcher = fetcher()
        val hugeVerifier = GoogleIdTokenVerifier(hugeFetcher) { NOW_MS }
        assertFalse(hugeVerifier.verify(signedJwt(hugePayload), "android-client", "nonce-1"), "oversized token")
        assertEquals(0, hugeFetcher.fetchCount.get(), "oversized token must be rejected before fetching JWKS")

        val invalidUtf8 = byteArrayOf(0x7B, 0x22, 0xC3.toByte(), 0x28, 0x22, 0x7D)
        assertFalse(
            verifier.verify(signedJwt("", payloadBytes = invalidUtf8), "android-client", "nonce-1"),
            "invalid UTF-8 payload must be rejected",
        )

        val duplicateExp = """{"iss":"$ISSUER_HTTPS","aud":"android-client","nonce":"nonce-1","exp":${NOW_SECONDS + 3600},"exp":${NOW_SECONDS - 9999},"sub":"user-1","iat":$NOW_SECONDS}"""
        assertFalse(verifier.verify(signedJwt(duplicateExp), "android-client", "nonce-1"), "duplicate exp")
        val duplicateIss = """{"iss":"$ISSUER_HTTPS","iss":"https://evil.example","aud":"android-client","nonce":"nonce-1","exp":${NOW_SECONDS + 3600},"sub":"user-1","iat":$NOW_SECONDS}"""
        assertFalse(verifier.verify(signedJwt(duplicateIss), "android-client", "nonce-1"), "duplicate iss")
        val escapedDuplicate = """{"iss":"$ISSUER_HTTPS","aud":"android-client","nonce":"nonce-1","n\u006fnce":"other","exp":${NOW_SECONDS + 3600},"sub":"user-1","iat":$NOW_SECONDS}"""
        assertFalse(verifier.verify(signedJwt(escapedDuplicate), "android-client", "nonce-1"), "escaped duplicate nonce")

        val baseJwks = jwksJson("test-key-1" to RSA_KEY.public)
        val dupN = baseJwks.replace("\"n\":\"", "\"n\":\"AAAA\",\"n\":\"")
        assertFalse(
            GoogleIdTokenVerifier(FakeFetcher(GoogleJwksDocument(dupN))) { NOW_MS }
                .verify(signedJwt(payload), "android-client", "nonce-1"),
            "duplicate JWK n must fail closed",
        )
        val dupKid = baseJwks.replace("\"kid\":\"test-key-1\"", "\"kid\":\"test-key-1\",\"kid\":\"test-key-1\"")
        assertFalse(
            GoogleIdTokenVerifier(FakeFetcher(GoogleJwksDocument(dupKid))) { NOW_MS }
                .verify(signedJwt(payload), "android-client", "nonce-1"),
            "duplicate JWK kid must fail closed",
        )
        val escapedDupKid = baseJwks.replace(
            "\"kid\":\"test-key-1\"",
            "\"kid\":\"test-key-1\",\"k\\u0069d\":\"test-key-1\"",
        )
        assertFalse(
            GoogleIdTokenVerifier(FakeFetcher(GoogleJwksDocument(escapedDupKid))) { NOW_MS }
                .verify(signedJwt(payload), "android-client", "nonce-1"),
            "escaped duplicate JWK key must fail closed",
        )
        assertFalse(
            GoogleIdTokenVerifier(FakeFetcher(GoogleJwksDocument("not-json"))) { NOW_MS }
                .verify(signedJwt(payload), "android-client", "nonce-1"),
            "malformed JWKS must fail closed",
        )
    }

    @Test
    fun cachesJwksRefreshesAndFailsClosed() {
        val clock = AtomicLong(NOW_MS)
        val fetcher = fetcher()
        val verifier = GoogleIdTokenVerifier(fetcher) { clock.get() }
        val key1 = signedJwt(claims(exp = NOW_SECONDS + 1_000_000L).toString())
        val key2 = signedJwt(
            claims(exp = NOW_SECONDS + 1_000_000L).toString(),
            key = OTHER_RSA_KEY.private,
            kid = "test-key-2",
        )
        assertTrue(verifier.verify(key1, "android-client", "nonce-1"))
        assertEquals(1, fetcher.fetchCount.get())
        assertTrue(verifier.verify(key1, "android-client", "nonce-1"))
        assertEquals(1, fetcher.fetchCount.get())
        clock.addAndGet(3_601_000L)
        fetcher.document = GoogleJwksDocument(jwksJson("test-key-2" to OTHER_RSA_KEY.public), "public, max-age=3600")
        assertTrue(verifier.verify(key2, "android-client", "nonce-1"))
        assertEquals(2, fetcher.fetchCount.get())
        assertFalse(verifier.verify(key1, "android-client", "nonce-1"))
        assertEquals(2, fetcher.fetchCount.get(), "unknown-kid refresh is rate limited")
    }

    private companion object {
        const val ISSUER_HTTPS = "https://accounts.google.com"
        const val NOW_SECONDS = 1_800_000_000L
        const val NOW_MS = NOW_SECONDS * 1000L
        val RSA_KEY: KeyPair by lazy {
            KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        }
        val OTHER_RSA_KEY: KeyPair by lazy {
            KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        }
    }
}
