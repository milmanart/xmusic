package win.milmanart.xmusic.ml

/**
 * Pure-Kotlin SHA-256 (FIPS 180-4), usable from `commonMain` on every target without
 * `java.security.MessageDigest` or platform crypto APIs.
 *
 * Streaming: call [update] zero or more times, then [digest] or [digestHex] exactly once.
 * Instances are not thread-safe; create one per hash operation.
 */
class Sha256 {
    private val state = intArrayOf(
        0x6a09e667, 0xbb67ae85.toInt(), 0x3c6ef372, 0xa54ff53a.toInt(),
        0x510e527f, 0x9b05688c.toInt(), 0x1f83d9ab, 0x5be0cd19,
    )
    private val buffer = ByteArray(64)
    private var bufferLen = 0
    private var totalBytes = 0L
    private val schedule = IntArray(64)
    private var finished = false

    /** Feeds [length] bytes of [data] starting at [offset]. */
    fun update(data: ByteArray, offset: Int = 0, length: Int = data.size - offset) {
        check(!finished) { "Sha256 is already finalized" }
        require(offset >= 0 && length >= 0 && offset + length <= data.size) {
            "invalid offset/length: offset=$offset length=$length size=${data.size}"
        }
        if (length == 0) return
        totalBytes += length
        var pos = offset
        var remaining = length

        if (bufferLen > 0) {
            val take = minOf(remaining, 64 - bufferLen)
            data.copyInto(buffer, bufferLen, pos, pos + take)
            bufferLen += take
            pos += take
            remaining -= take
            if (bufferLen == 64) {
                compress(buffer, 0)
                bufferLen = 0
            }
        }
        while (remaining >= 64) {
            compress(data, pos)
            pos += 64
            remaining -= 64
        }
        if (remaining > 0) {
            data.copyInto(buffer, 0, pos, pos + remaining)
            bufferLen = remaining
        }
    }

    /** Feeds a single byte (low 8 bits of [value]). */
    fun update(value: Int) {
        check(!finished) { "Sha256 is already finalized" }
        totalBytes += 1
        buffer[bufferLen++] = value.toByte()
        if (bufferLen == 64) {
            compress(buffer, 0)
            bufferLen = 0
        }
    }

    /** Finalizes the hash and returns the 32-byte digest. The instance cannot be updated afterwards. */
    fun digest(): ByteArray {
        check(!finished) { "Sha256 is already finalized" }
        finished = true
        val bitLength = totalBytes * 8L
        // Append 0x80, then zero padding until length ≡ 56 (mod 64), then 64-bit big-endian bit length.
        buffer[bufferLen++] = 0x80.toByte()
        if (bufferLen > 56) {
            while (bufferLen < 64) buffer[bufferLen++] = 0
            compress(buffer, 0)
            bufferLen = 0
        }
        while (bufferLen < 56) buffer[bufferLen++] = 0
        for (i in 0 until 8) {
            buffer[56 + i] = (bitLength ushr (56 - 8 * i)).toByte()
        }
        compress(buffer, 0)

        val out = ByteArray(32)
        for (i in 0 until 8) {
            val v = state[i]
            out[i * 4] = (v ushr 24).toByte()
            out[i * 4 + 1] = (v ushr 16).toByte()
            out[i * 4 + 2] = (v ushr 8).toByte()
            out[i * 4 + 3] = v.toByte()
        }
        return out
    }

    /** Finalizes the hash and returns lowercase hexadecimal (64 chars). */
    fun digestHex(): String = toHex(digest())

    private fun compress(block: ByteArray, offset: Int) {
        val w = schedule
        for (i in 0 until 16) {
            val j = offset + i * 4
            w[i] = ((block[j].toInt() and 0xff) shl 24) or
                ((block[j + 1].toInt() and 0xff) shl 16) or
                ((block[j + 2].toInt() and 0xff) shl 8) or
                (block[j + 3].toInt() and 0xff)
        }
        for (i in 16 until 64) {
            val x = w[i - 15]
            val y = w[i - 2]
            val s0 = rotr(x, 7) xor rotr(x, 18) xor (x ushr 3)
            val s1 = rotr(y, 17) xor rotr(y, 19) xor (y ushr 10)
            w[i] = w[i - 16] + s0 + w[i - 7] + s1
        }
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        for (i in 0 until 64) {
            val s1 = rotr(e, 6) xor rotr(e, 11) xor rotr(e, 25)
            val ch = (e and f) xor (e.inv() and g)
            val t1 = h + s1 + ch + K[i] + w[i]
            val s0 = rotr(a, 2) xor rotr(a, 13) xor rotr(a, 22)
            val maj = (a and b) xor (a and c) xor (b and c)
            val t2 = s0 + maj
            h = g
            g = f
            f = e
            e = d + t1
            d = c
            c = b
            b = a
            a = t1 + t2
        }
        state[0] += a
        state[1] += b
        state[2] += c
        state[3] += d
        state[4] += e
        state[5] += f
        state[6] += g
        state[7] += h
    }

    companion object {
        private const val HEX = "0123456789abcdef"

        /** SHA-256 of [data] as 32 bytes. */
        fun hash(data: ByteArray): ByteArray = Sha256().apply { update(data) }.digest()

        /** SHA-256 of [data] as 64 lowercase hex characters. */
        fun hex(data: ByteArray): String = Sha256().apply { update(data) }.digestHex()

        /** Lowercase hex encoding of arbitrary bytes. */
        fun toHex(bytes: ByteArray): String {
            val out = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val v = b.toInt() and 0xff
                out.append(HEX[v ushr 4])
                out.append(HEX[v and 0x0f])
            }
            return out.toString()
        }

        /**
         * Constant-time comparison for equal-length hex strings (avoids leaking how many leading
         * characters of a hash matched). Returns false for length mismatch.
         */
        fun constantTimeEqualsHex(a: String, b: String): Boolean {
            if (a.length != b.length) return false
            var diff = 0
            for (i in a.indices) {
                diff = diff or (a[i].code xor b[i].code)
            }
            return diff == 0
        }

        private fun rotr(x: Int, n: Int): Int = (x ushr n) or (x shl (32 - n))

        private val K = intArrayOf(
            0x428a2f98, 0x71374491, 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(), 0x3956c25b, 0x59f111f1,
            0x923f82a4.toInt(), 0xab1c5ed5.toInt(), 0xd807aa98.toInt(), 0x12835b01, 0x243185be,
            0x550c7dc3, 0x72be5d74, 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
            0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa,
            0x5cb0a9dc, 0x76f988da, 0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(),
            0xbf597fc7.toInt(), 0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351, 0x14292967,
            0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e.toInt(),
            0x92722c85.toInt(), 0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(),
            0xc76c51a3.toInt(), 0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(),
            0x106aa070, 0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a,
            0x5b9cca4f, 0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814.toInt(), 0x8cc70208.toInt(),
            0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt(),
        )
    }
}

/** Convenience: SHA-256 of [data] as 64 lowercase hex characters. */
fun sha256Hex(data: ByteArray): String = Sha256.hex(data)
