package win.milmanart.xmusic.app

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The locked-down login WebView: only Google-owned HTTPS pages are allowed. */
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
    fun constantTimeComparisonStillMatchesExactStringsOnly() {
        assertTrue(constantTimeStringEquals("abc", "abc"))
        assertFalse(constantTimeStringEquals("abc", "abd"))
        assertFalse(constantTimeStringEquals("abc", "abcd"))
    }
}
