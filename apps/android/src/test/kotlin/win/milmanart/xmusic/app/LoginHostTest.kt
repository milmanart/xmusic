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

    private fun b64(json: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))
}
