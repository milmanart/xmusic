package win.milmanart.xmusic.app.update

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** RFC 8032 §7.1 TEST 1..3 plus the malformed inputs that must be rejected instead of throwing. */
class Ed25519Test {
    private fun bytes(hex: String): ByteArray = hexOrNull(hex) ?: error("bad hex in the test data")

    // RFC 8032 §7.1
    private val test1Pk = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
    private val test1Sig = "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
        "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
    private val test2Pk = "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c"
    private val test2Sig = "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
        "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"
    private val test3Pk = "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025"
    private val test3Sig = "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac" +
        "18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a"

    @Test
    fun rfc8032Test1() {
        assertTrue(Ed25519.verify(bytes(test1Pk), ByteArray(0), bytes(test1Sig)))
    }

    @Test
    fun rfc8032Test2() {
        assertTrue(Ed25519.verify(bytes(test2Pk), bytes("72"), bytes(test2Sig)))
    }

    @Test
    fun rfc8032Test3() {
        assertTrue(Ed25519.verify(bytes(test3Pk), bytes("af82"), bytes(test3Sig)))
    }

    @Test
    fun testManifestSignatureVerifies() {
        assertTrue(Ed25519.verify(bytes(TEST_PUB), VALID_JSON.encodeToByteArray(), bytes(VALID_SIG)))
    }

    @Test
    fun anotherMessageDoesNotVerify() {
        // TEST 1 signs the empty message: one flipped byte of input must break it.
        assertFalse(Ed25519.verify(bytes(test1Pk), bytes("00"), bytes(test1Sig)))
        assertFalse(Ed25519.verify(bytes(test1Pk), "xMusic".encodeToByteArray(), bytes(test1Sig)))
    }

    @Test
    fun anotherKeyDoesNotVerify() {
        assertFalse(Ed25519.verify(bytes(test2Pk), ByteArray(0), bytes(test1Sig)))
        assertFalse(Ed25519.verify(bytes(test1Pk), VALID_JSON.encodeToByteArray(), bytes(OTHER_KEY_SIG)))
    }

    @Test
    fun signatureWithSAtOrAboveLIsRejected() {
        assertFalse(Ed25519.verify(bytes(TEST_PUB), VALID_JSON.encodeToByteArray(), bytes(SIG_S_GE_L)))
    }

    @Test
    fun truncatedSignatureIsRejected() {
        val short = bytes(SIG_TRUNC)  // 60 bytes instead of 64
        assertFalse(Ed25519.verify(bytes(TEST_PUB), VALID_JSON.encodeToByteArray(), short))
        assertFalse(Ed25519.verify(bytes(TEST_PUB), VALID_JSON.encodeToByteArray(), ByteArray(0)))
    }

    @Test
    fun nonCanonicalOrShortPublicKeyIsRejected() {
        assertFalse(Ed25519.verify(bytes(PK_NONCANON), VALID_JSON.encodeToByteArray(), bytes(VALID_SIG)))
        assertFalse(Ed25519.verify(bytes(PK_SHORT), VALID_JSON.encodeToByteArray(), bytes(VALID_SIG)))
        assertFalse(Ed25519.verify(ByteArray(0), VALID_JSON.encodeToByteArray(), bytes(VALID_SIG)))
    }

    @Test
    fun garbageNeverThrows() {
        val rnd = Random(8032)
        repeat(40) {
            val key = rnd.nextBytes(32)
            val sig = rnd.nextBytes(64)
            assertFalse(Ed25519.verify(key, rnd.nextBytes(16), sig))
        }
        assertFalse(Ed25519.verify(bytes(test1Pk), ByteArray(0), ByteArray(64)))
        assertFalse(Ed25519.verify(ByteArray(32), ByteArray(0), ByteArray(64)))
    }
}
