package win.milmanart.xmusic.app

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The locked-down login WebView (item 36): only Google hosts, and the id_token must carry our nonce. */
class LoginHostTest {
    @Test
    fun allowsOnlyGoogleOwnedHttpsPages() {
        assertTrue(isAllowedLoginHost("https://accounts.google.com/ServiceLogin?service=youtube"))
        assertTrue(isAllowedLoginHost("https://google.com/"))
        assertTrue(isAllowedLoginHost("https://music.youtube.com/"))
        assertTrue(isAllowedLoginHost("https://www.youtube.com/watch?v=1"))
        assertTrue(isAllowedLoginHost("HTTPS://Accounts.Google.Com/x"))

        assertFalse(isAllowedLoginHost("http://accounts.google.com/"), "cleartext is never a login page")
        assertFalse(isAllowedLoginHost("https://google.com.evil.example/"))
        assertFalse(isAllowedLoginHost("https://evil.example/?next=https://google.com/"))
        assertFalse(isAllowedLoginHost("https://notgoogle.com/"))
        assertFalse(isAllowedLoginHost("https://youtube.com@evil.example/"))
        assertFalse(isAllowedLoginHost(""))
        assertFalse(isAllowedLoginHost("about:blank"))
    }

    @Test
    fun readsTheNonceClaimFromTheIdTokenPayload() {
        val payload = b64("""{"nonce":"abc123","sub":"x"}""")
        assertEquals("abc123", idTokenNonce("eyJhbGciOiJub25lIn0.$payload.sig"))

        val withoutNonce = b64("""{"sub":"x"}""")
        assertNull(idTokenNonce("h.$withoutNonce.s"))
        assertNull(idTokenNonce("not-a-token"))
        assertNull(idTokenNonce("a.!!!.c"))
        assertNull(idTokenNonce(""))
    }

    @Test
    fun validatesGoogleIdTokenClaimsLocally() {
        val now = 1_700_000_000L
        fun token(
            header: String = """{"alg":"RS256","typ":"JWT"}""",
            payload: String = """{"iss":"https://accounts.google.com","aud":"web-client","nonce":"nonce-1","sub":"user-1","exp":${now + 3600},"iat":$now}""",
        ): String = "${b64(header)}.${b64(payload)}.sig"

        assertEquals("user-1", validateGoogleIdTokenClaims(token(), "web-client", "nonce-1", now))
        assertNull(
            validateGoogleIdTokenClaims(
                token(payload = """{"iss":"https://accounts.google.com","aud":"other","nonce":"nonce-1","sub":"user-1","exp":${now + 3600},"iat":$now}"""),
                "web-client",
                "nonce-1",
                now,
            ),
        )
        assertNull(
            validateGoogleIdTokenClaims(
                token(payload = """{"iss":"https://accounts.google.com","aud":"web-client","nonce":"wrong","sub":"user-1","exp":${now + 3600},"iat":$now}"""),
                "web-client",
                "nonce-1",
                now,
            ),
        )
        assertNull(
            validateGoogleIdTokenClaims(
                token(payload = """{"iss":"https://accounts.google.com","aud":"web-client","nonce":"nonce-1","sub":"user-1","exp":${now - 120},"iat":$now}"""),
                "web-client",
                "nonce-1",
                now,
            ),
        )
        assertNull(
            validateGoogleIdTokenClaims(
                token(payload = """{"iss":"https://accounts.google.com","aud":"web-client","nonce":"nonce-1","sub":"user-1","exp":${now + 3600}}"""),
                "web-client",
                "nonce-1",
                now,
            ),
            "missing iat must be rejected",
        )
        assertNull(
            validateGoogleIdTokenClaims(
                token(payload = """{"iss":"https://accounts.google.com","aud":"web-client","nonce":"nonce-1","sub":"user-1","exp":${now + 3600},"iat":${now + 61}}"""),
                "web-client",
                "nonce-1",
                now,
            ),
            "future iat must be rejected",
        )
        assertNull(
            validateGoogleIdTokenClaims(
                token(payload = """{"iss":"https://accounts.google.com","aud":"web-client","nonce":"nonce-1","sub":"user-1","exp":${now + 3600},"iat":"$now"}"""),
                "web-client",
                "nonce-1",
                now,
            ),
            "string iat must be rejected",
        )
        assertNull(
            validateGoogleIdTokenClaims(
                token(header = """{"alg":"none","typ":"JWT"}"""),
                "web-client",
                "nonce-1",
                now,
            ),
        )
        assertNull(
            validateGoogleIdTokenClaims(
                token(header = """{"alg":"RS256","crit":["exp"]}"""),
                "web-client",
                "nonce-1",
                now,
            ),
        )
        assertNull(
            validateGoogleIdTokenClaims(
                token(payload = """{"iss":"https://accounts.google.com","aud":"web-client","nonce":"nonce-1","sub":"","exp":${now + 3600},"iat":$now}"""),
                "web-client",
                "nonce-1",
                now,
            ),
        )
        assertTrue(constantTimeStringEquals("abc", "abc"))
        assertFalse(constantTimeStringEquals("abc", "abd"))
    }

    private fun b64(json: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))
}
