package win.milmanart.xmusic.qr

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PairLinkCodeTest {
    @Test
    fun parsesRawSixDigitCodeWithSurroundingWhitespace() {
        assertEquals("123456", parsePairLinkCode("123456"))
        assertEquals("654321", parsePairLinkCode("  654321\n"))
    }

    @Test
    fun parsesPairUriForms() {
        assertEquals("123456", parsePairLinkCode("xmusic://pair?code=123456"))
        assertEquals("654321", parsePairLinkCode("xmusic://link?c=654321"))
        assertEquals("111222", parsePairLinkCode("XMUSIC://PAIR?foo=1&code=111222#frag"))
    }

    @Test
    fun rejectsUnrelatedOrMalformedPayloads() {
        assertNull(parsePairLinkCode(""))
        assertNull(parsePairLinkCode("12345"))
        assertNull(parsePairLinkCode("1234567"))
        assertNull(parsePairLinkCode("12a456"))
        assertNull(parsePairLinkCode("xmusic://yt-sync?d=dev&s=sid&k=key"))
        assertNull(parsePairLinkCode("xmusic://pair?code=12345"))
        assertNull(parsePairLinkCode("https://example.com/?code=123456"))
    }
}
