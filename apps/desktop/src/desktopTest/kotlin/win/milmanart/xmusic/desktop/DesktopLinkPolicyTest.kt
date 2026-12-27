package win.milmanart.xmusic.desktop

import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopLinkPolicyTest {
    @Test
    fun allowsHttpAndHttpsAndRejectsDangerousSchemes() {
        assertTrue(isAllowedExternalUrl("https://music.youtube.com"))
        assertTrue(isAllowedExternalUrl("http://example.com/path?q=1#frag"))
        assertTrue(isAllowedExternalUrl("HTTPS://EXAMPLE.COM/"))

        assertFalse(isAllowedExternalUrl("file:///C:/Windows/calc.exe"))
        assertFalse(isAllowedExternalUrl("javascript:alert(1)"))
        assertFalse(isAllowedExternalUrl("\\\\evil\\share"))
        assertFalse(isAllowedExternalUrl("cmd://x"))
        assertFalse(isAllowedExternalUrl("mailto:user@example.com"))
        assertFalse(isAllowedExternalUrl("ftp://example.com/file"))
        assertFalse(isAllowedExternalUrl("https://"))
        assertFalse(isAllowedExternalUrl("https:///no-host"))
        assertFalse(isAllowedExternalUrl("https://example.com/\nInjected"))
        assertFalse(isAllowedExternalUrl("https://example.com/" + "a".repeat(2048)))
        assertFalse(isAllowedExternalUrl(""))
        assertFalse(isAllowedExternalUrl("not a url"))

        var opened: URI? = null
        assertTrue(openExternalUrl("https://music.youtube.com/") { opened = it })
        assertEquals("https://music.youtube.com/", opened.toString())

        var dangerousCalls = 0
        assertFalse(openExternalUrl("javascript:alert(1)") { dangerousCalls++ })
        assertFalse(openExternalUrl("file:///C:/Windows/calc.exe") { dangerousCalls++ })
        assertEquals(0, dangerousCalls, "rejected URLs must never reach the opener")

        assertFalse(
            openExternalUrl("https://music.youtube.com") { throw IllegalStateException("no browser") },
            "opener failures are swallowed and reported as false",
        )
    }
}
