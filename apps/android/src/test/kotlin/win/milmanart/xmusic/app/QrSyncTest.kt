package win.milmanart.xmusic.app

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QrSyncTest {
    @Test
    fun parsesValidUriAndRejectsForeignOrMalformed() {
        val key = ByteArray(32) { it.toByte() }
        val keyB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(key)
        val parsed = parseYtSyncUri("xmusic://yt-sync?d=d_pc1&s=sid_99&k=$keyB64")
        assertNotNull(parsed)
        assertEquals("d_pc1", parsed.deviceId)
        assertEquals("sid_99", parsed.sid)
        assertContentEquals(key, parsed.key)

        // Combined sender QR and the alias host carry the same E2EE payload; the extra c= pair code is ignored.
        val combined = parseYtSyncUri("xmusic://yt-sync?d=d_pc1&s=sid_99&k=$keyB64&c=123456")
        assertNotNull(combined)
        assertEquals("d_pc1", combined.deviceId)
        assertEquals("sid_99", combined.sid)
        assertContentEquals(key, combined.key)
        val link = parseYtSyncUri("xmusic://link?c=123456&d=d_pc1&s=sid_99&k=$keyB64")
        assertNotNull(link)
        assertEquals("d_pc1", link.deviceId)
        assertContentEquals(key, link.key)

        assertNull(parseYtSyncUri("https://example.com/?d=a&s=b&k=$keyB64"))
        assertNull(parseYtSyncUri("xmusic://yt-sync?d=d_pc1&s=sid_99&k=short"))
        assertNull(parseYtSyncUri("xmusic://yt-sync?s=sid_99&k=$keyB64"))
        assertNull(parseYtSyncUri("xmusic://link?d=d_pc1&s=sid_99"))
    }

    @Test
    fun decryptsAesGcmWithMatchingAadAndRejectsMismatch() {
        val rng = SecureRandom()
        val key = ByteArray(32).also { rng.nextBytes(it) }
        val nonce = ByteArray(12).also { rng.nextBytes(it) }
        val sid = "sid_abc"
        val senderDid = "d_pc1"
        val did = "d_phone42"
        val challenge = "ch_qr_99"
        val cookies = "SAPISID=secret1; __Secure-3PAPISID=secret2"

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD("$sid:$senderDid:$did:$challenge".toByteArray(Charsets.UTF_8))
        val ct = cipher.doFinal(cookies.toByteArray(Charsets.UTF_8))

        val enc = Base64.getUrlEncoder().withoutPadding()
        val nonceB64 = enc.encodeToString(nonce)
        val ctB64 = enc.encodeToString(ct)

        assertEquals(cookies, decryptYtSync(key, sid, senderDid, did, challenge, nonceB64, ctB64))
        assertFailsWith<Throwable> { decryptYtSync(key, sid, senderDid, "d_other", challenge, nonceB64, ctB64) }
        assertFailsWith<Throwable> { decryptYtSync(key, sid, "d_wrong", did, challenge, nonceB64, ctB64) }
        assertFailsWith<Throwable> { decryptYtSync(key, sid, senderDid, did, "ch_wrong", nonceB64, ctB64) }
        assertFailsWith<Throwable> { decryptYtSync(ByteArray(32), sid, senderDid, did, challenge, nonceB64, ctB64) }
    }

    @Test
    fun theOfferQrIsReadableByTheScanner() {
        val offer = createYtSyncOffer("d_phone42")
        val parsed = parseYtSyncUri(assertNotNull(offer.uri))
        assertNotNull(parsed)
        assertEquals("d_phone42", parsed.deviceId)
        assertEquals(offer.sid, parsed.sid)
        assertEquals(32, offer.key.size)
        assertContentEquals(offer.key, parsed.key)
    }

    @Test
    fun theSealedSessionDecryptsOnTheOtherDeviceOnly() {
        val offer = createYtSyncOffer("d_phone42")
        val challenge = "ch_qr_99"
        val cookies = "SAPISID=secret1; __Secure-3PAPISID=secret2"
        val (nonce, ct) = sealYtSync(offer.key, offer.sid, "d_phone42", "d_phone7", challenge, cookies)

        assertEquals(cookies, decryptYtSync(offer.key, offer.sid, "d_phone42", "d_phone7", challenge, nonce, ct))
        assertFailsWith<Throwable> { decryptYtSync(offer.key, offer.sid, "d_phone42", "d_other", challenge, nonce, ct) }
        assertFailsWith<Throwable> { decryptYtSync(offer.key, offer.sid, "d_phone42", "d_phone7", "ch_wrong", nonce, ct) }
    }

    @Test
    fun syncedCookiesAreSanitizedAndBounded() {
        assertEquals("SAPISID=abc;   __Secure-3PAPISID=def", sanitizeYouTubeCookieHeader("SAPISID=abc;\r\n\t__Secure-3PAPISID=def\u0001"))
        assertNull(sanitizeYouTubeCookieHeader("   "))
        assertNull(sanitizeYouTubeCookieHeader("SAPISID=abc; pad=" + "x".repeat(MAX_YOUTUBE_COOKIE_BYTES + 1)))
        assertTrue(hasYouTubeSessionCookie("SAPISID=abc"))
        assertFalse(hasYouTubeSessionCookie("PREF=abc"))

        val offer = createYtSyncOffer("d_phone42")
        val challenge = "ch_qr_99"
        val dirty = "SAPISID=s1;\n__Secure-3PAPISID=s2\r\nX=1"
        val (nonce, ct) = sealYtSync(offer.key, offer.sid, "d_phone42", "d_phone7", challenge, dirty)
        val clean = decryptYtSync(offer.key, offer.sid, "d_phone42", "d_phone7", challenge, nonce, ct)
        assertFalse('\n' in clean || '\r' in clean)
        assertTrue("SAPISID=s1" in clean && "__Secure-3PAPISID=s2" in clean)

        val huge = "SAPISID=s1; __Secure-3PAPISID=s2; pad=" + "x".repeat(MAX_YOUTUBE_COOKIE_BYTES + 1)
        val (hugeNonce, hugeCt) = sealYtSync(offer.key, offer.sid, "d_phone42", "d_phone7", challenge, huge)
        assertFailsWith<Throwable> { decryptYtSync(offer.key, offer.sid, "d_phone42", "d_phone7", challenge, hugeNonce, hugeCt) }

        val (noSessionNonce, noSessionCt) = sealYtSync(offer.key, offer.sid, "d_phone42", "d_phone7", challenge, "PREF=abc")
        assertFailsWith<Throwable> { decryptYtSync(offer.key, offer.sid, "d_phone42", "d_phone7", challenge, noSessionNonce, noSessionCt) }

        var rawPlain: ByteArray? = null
        var plainCopy: ByteArray? = null
        val wiped = decryptYtSyncObserved(offer.key, offer.sid, "d_phone42", "d_phone7", challenge, nonce, ct) { raw ->
            rawPlain = raw
            plainCopy = raw.copyOf()
        }
        assertEquals(clean, wiped)
        val rawBytes = assertNotNull(rawPlain)
        val observedCopy = assertNotNull(plainCopy)
        assertTrue(rawBytes.all { it == 0.toByte() }, "decrypted plaintext bytes must be zeroed")
        assertContentEquals(observedCopy, dirty.toByteArray(Charsets.UTF_8))
    }

    @Test
    fun ackErrorsAreFixedCategoriesNotRawMessages() {
        assertEquals("expired", stableYtSyncAckCategory(win.milmanart.xmusic.connect.ConnectException("expired")))
        assertEquals("failed", stableYtSyncAckCategory(win.milmanart.xmusic.connect.ConnectException("SECRET-MARKER")))
        assertEquals("failed", stableYtSyncAckCategory(IllegalStateException("SECRET-MARKER token=abc")))
        assertEquals(
            "failed",
            stableYtSyncAckCategory(win.milmanart.xmusic.connect.ConnectException("x", "SECRET-MARKER broker text")),
        )
    }
}
