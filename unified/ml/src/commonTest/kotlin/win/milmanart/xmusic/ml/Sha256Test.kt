package win.milmanart.xmusic.ml

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Sha256Test {

    @Test
    fun knownVectorsEmptyAndShortStrings() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            Sha256.hex(ByteArray(0)),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Sha256.hex("abc".encodeToByteArray()),
        )
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            sha256Hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray()),
        )
        assertEquals(
            "d7a8fbb307d7809469ca9abcb0082e4f8d5651e46d3cdb762d02d0bf37c9e592",
            Sha256.hex("The quick brown fox jumps over the lazy dog".encodeToByteArray()),
        )
    }

    @Test
    fun knownVectorMillionAs() {
        val data = ByteArray(1_000_000) { 'a'.code.toByte() }
        assertEquals(
            "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0",
            Sha256.hex(data),
        )
    }

    @Test
    fun blockBoundaryLengthsMatchKnownVectors() {
        // NIST-style boundary lengths around the 55/56/64-byte padding thresholds.
        val cases = listOf(
            "a".repeat(55) to "9f4390f8d30c2dd92ec9f095b65e2b9ae9b0a925a5258e241c9f1e910f734318",
            "a".repeat(56) to "b35439a4ac6f0948b6d6f9e3c6af0f5f590ce20f1bde7090ef7970686ec6738a",
            "a".repeat(63) to "7d3e74a05d7db15bce4ad9ec0658ea98e3f06eeecf16b4c6fff2da457ddc2f34",
            "a".repeat(64) to "ffe054fe7ae0cb6dc65c3af9b61d5209f439851db43d0ba5997337df154668eb",
            "a".repeat(65) to "635361c48bb9eab14198e76ea8ab7f1a41685d6ad62aa9146d301d4f17eb0ae0",
        )
        for ((input, expected) in cases) {
            assertEquals(expected, Sha256.hex(input.encodeToByteArray()), "length ${input.length}")
        }
    }

    @Test
    fun streamingInArbitraryChunksEqualsOneShot() {
        val data = ByteArray(3000) { (it * 31 + 7).toByte() }
        val expected = Sha256.hex(data)
        for (chunk in listOf(1, 2, 3, 7, 63, 64, 65, 127, 1000)) {
            val h = Sha256()
            var pos = 0
            while (pos < data.size) {
                val n = minOf(chunk, data.size - pos)
                h.update(data, pos, n)
                pos += n
            }
            assertEquals(expected, h.digestHex(), "chunk=$chunk")
        }
    }

    @Test
    fun updateWithOffsetAndSingleByteUpdate() {
        val data = ByteArray(200) { (it + 1).toByte() }
        val part = ByteArray(150) { data[it + 20] }
        val h = Sha256()
        h.update(data, 20, 150)
        assertEquals(Sha256.hex(part), h.digestHex())

        val single = Sha256()
        for (b in data) single.update(b.toInt())
        assertEquals(Sha256.hex(data), single.digestHex())
    }

    @Test
    fun digestIs32BytesAndCannotBeReused() {
        val h = Sha256()
        h.update("abc".encodeToByteArray())
        val digest = h.digest()
        assertEquals(32, digest.size)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Sha256.toHex(digest))
        assertFailsWith<IllegalStateException> { h.update(1) }
        assertFailsWith<IllegalStateException> { h.digest() }
    }

    @Test
    fun constantTimeEqualsHexAndHexEncoding() {
        val a = "00ff10ab"
        assertTrue(Sha256.constantTimeEqualsHex(a, "00ff10ab"))
        assertFalse(Sha256.constantTimeEqualsHex(a, "00ff10ac"))
        assertFalse(Sha256.constantTimeEqualsHex(a, "00ff10"))
        assertEquals("00ff107f80", Sha256.toHex(byteArrayOf(0, -1, 0x10, 127, 0x80.toByte())))
    }
}
