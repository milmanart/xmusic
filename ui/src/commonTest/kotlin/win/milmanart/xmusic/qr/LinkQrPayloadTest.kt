package win.milmanart.xmusic.qr

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinkQrPayloadTest {
    private val key = "A".repeat(43)
    private fun ytUri(did: String = "sender-device", sid: String = "sid-123") =
        "xmusic://yt-sync?d=$did&s=$sid&k=$key"

    @Test
    fun parsesPairOnlyForms() {
        assertEquals(LinkQrPayload.PairOnly("123456"), parseLinkQrPayload("123456"))
        assertEquals(LinkQrPayload.PairOnly("654321"), parseLinkQrPayload("  654321\n"))
        assertEquals(LinkQrPayload.PairOnly("123456"), parseLinkQrPayload("xmusic://pair?code=123456"))
        assertEquals(LinkQrPayload.PairOnly("654321"), parseLinkQrPayload("xmusic://link?c=654321"))
        assertNull(parseLinkQrPayload("XMUSIC://PAIR?foo=1&code=111222#frag"))
        assertEquals(LinkQrPayload.PairOnly("111222"), parseLinkQrPayload("xmusic://pair?foo=1&code=111222#frag"))
        assertNull(parseLinkQrPayload("xmusic://pair?code=111222&code=333444"))
    }

    @Test
    fun parsesYouTubeOnlyAndCombinedForms() {
        val yt = assertIs<LinkQrPayload.YouTubeOnly>(parseLinkQrPayload(ytUri()))
        assertEquals("sender-device", yt.senderDeviceId)
        assertEquals("sid-123", yt.sid)

        val combined = assertIs<LinkQrPayload.Combined>(parseLinkQrPayload("${ytUri()}&c=123456"))
        assertEquals("123456", combined.pairCode)
        assertEquals("sender-device", combined.senderDeviceId)
        assertEquals("sid-123", combined.sid)

        val linkCombined = assertIs<LinkQrPayload.Combined>(
            parseLinkQrPayload("xmusic://link?code=654321&d=pc&s=sid&k=$key"),
        )
        assertEquals("654321", linkCombined.pairCode)
        assertEquals("pc", linkCombined.senderDeviceId)

        val linkYt = assertIs<LinkQrPayload.YouTubeOnly>(
            parseLinkQrPayload("xmusic://link?d=pc&s=sid&k=$key"),
        )
        assertEquals("pc", linkYt.senderDeviceId)
    }

    @Test
    fun rejectsMalformedOrUnrelatedPayloads() {
        assertNull(parseLinkQrPayload(""))
        assertNull(parseLinkQrPayload("12345"))
        assertNull(parseLinkQrPayload("1234567"))
        assertNull(parseLinkQrPayload("12a456"))
        assertNull(parseLinkQrPayload("xmusic://pair?code=12345"))
        assertNull(parseLinkQrPayload("xmusic://pair?code=123456&d=dev&s=sid&k=$key"))
        assertNull(parseLinkQrPayload("https://example.com/?code=123456"))
        assertNull(parseLinkQrPayload("xmusic://other?code=123456"))
        assertNull(parseLinkQrPayload("xmusic://yt-sync?d=dev&s=sid&k=short"))
        assertNull(parseLinkQrPayload("xmusic://yt-sync?d=dev&s=sid&k=${"!".repeat(43)}"))
        assertNull(parseLinkQrPayload("xmusic://yt-sync?d=dev&s=sid&k=${"A".repeat(44)}"))
        assertNull(parseLinkQrPayload("xmusic://yt-sync?d=dev&s=sid&k=${"A".repeat(42)}B"))
        assertNull(parseLinkQrPayload("xmusic://yt-sync?d=dev&s=sid"))
        assertNull(parseLinkQrPayload("xmusic://yt-sync?d=dev&s=sid&k=$key&c=12345"))
        assertNull(parseLinkQrPayload("xmusic://yt-sync?d=dev&s=sid&k=$key&c=1234567"))
        assertNull(parseLinkQrPayload("123456\u0000"))
        assertNull(parseLinkQrPayload("x" + "a".repeat(2048)))
    }

    @Test
    fun buildsCombinedUriCompatibleWithLegacyYtSyncParser() {
        val yt = ytUri()
        val combined = assertNotNull(buildCombinedLinkQrUri("123456", yt))
        assertTrue(combined.startsWith("$yt&c=123456"))
        val parsed = assertIs<LinkQrPayload.Combined>(parseLinkQrPayload(combined))
        assertEquals("123456", parsed.pairCode)
        // Extra c= is ignored by the legacy parser shape: d, s and k remain unchanged.
        assertEquals(yt, combined.substringBefore("&c=123456"))

        assertEquals("123456", buildCombinedLinkQrUri("123456", null))
        assertEquals(yt, buildCombinedLinkQrUri(null, yt))
        assertNull(buildCombinedLinkQrUri("123456", "xmusic://yt-sync?d=dev&s=sid&k=bad"))
        assertEquals(combined, buildCombinedLinkQrUri("123456", combined))
        assertNull(buildCombinedLinkQrUri("999999", combined))
        assertNull(buildCombinedLinkQrUri("bad", null))
        assertNull(buildCombinedLinkQrUri("bad", yt))
    }

    @Test
    fun combinedQrFitsSupportedVersionCapacity() {
        val did = "d".repeat(64)
        val combined = assertNotNull(buildCombinedLinkQrUri("123456", ytUri(did = did, sid = "s".repeat(32))))
        val matrix = qrMatrix(combined)
        assertTrue(matrix.isNotEmpty())
        assertTrue(matrix.size >= 21)
    }

    @Test
    fun sha256FingerprintMatchesKnownVectors() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sha256Hex("abc"),
        )
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            sha256Hex(""),
        )
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            sha256Hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"),
        )
        assertTrue(sha256Hex("xmusic://yt-sync?d=a").length == 64)
    }
}
