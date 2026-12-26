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
import kotlin.test.assertNotNull
import kotlin.test.assertNull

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

        assertNull(parseYtSyncUri("https://example.com/?d=a&s=b&k=$keyB64"))
        assertNull(parseYtSyncUri("xmusic://yt-sync?d=d_pc1&s=sid_99&k=short"))
        assertNull(parseYtSyncUri("xmusic://yt-sync?s=sid_99&k=$keyB64"))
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
        val parsed = parseYtSyncUri(offer.uri)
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
}
