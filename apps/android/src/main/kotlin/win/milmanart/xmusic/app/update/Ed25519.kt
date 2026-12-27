package win.milmanart.xmusic.app.update

import java.math.BigInteger
import java.security.MessageDigest

/**
 * Ed25519 signature verification (RFC 8032 §5.1.7), ported from the RFC's own reference code (§6).
 * Verification only: there is no secret key here. Broken input (wrong lengths, S ≥ L, points that do not
 * decode) returns false and never throws.
 */
object Ed25519 {
    private val ZERO = BigInteger.ZERO
    private val ONE = BigInteger.ONE
    private val TWO = BigInteger.valueOf(2)
    private val Q: BigInteger = TWO.pow(255).subtract(BigInteger.valueOf(19))
    /** The order of the base point (2^252 + 27742317777372353535851937790883648493). */
    private val L: BigInteger = TWO.pow(252).add(BigInteger("27742317777372353535851937790883648493"))
    private val D: BigInteger = BigInteger.valueOf(-121665).multiply(inv(BigInteger.valueOf(121666))).mod(Q)
    private val I: BigInteger = TWO.modPow(Q.subtract(ONE).divide(BigInteger.valueOf(4)), Q)
    private val B: Point = run {
        val by = BigInteger.valueOf(4).multiply(inv(BigInteger.valueOf(5))).mod(Q)
        Point(xrecover(by), by)
    }

    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean = try {
        if (publicKey.size != 32 || signature.size != 64) {
            false
        } else {
            val a = decodePoint(publicKey)
            val r = decodePoint(signature.copyOfRange(0, 32))
            val s = decodeInt(signature.copyOfRange(32, 64))
            if (a == null || r == null || s >= L) {
                false
            } else {
                val k = decodeInt(sha512(signature.copyOfRange(0, 32) + publicKey + message)).mod(L)
                // [S]B == R + [k]A (the RFC allows this simpler form; the cofactored check is not needed here).
                scalarmult(B, s) == edwards(r, scalarmult(a, k))
            }
        }
    } catch (e: Exception) {
        false
    }

    private data class Point(val x: BigInteger, val y: BigInteger)

    private fun inv(x: BigInteger): BigInteger = x.modPow(Q.subtract(TWO), Q)

    /** Recovers x from y: x² = (y²-1)/(d·y²+1). */
    private fun xrecover(y: BigInteger): BigInteger {
        val yy = y.multiply(y).mod(Q)
        val xx = yy.subtract(ONE).multiply(inv(D.multiply(yy).add(ONE))).mod(Q)
        var x = xx.modPow(Q.add(BigInteger.valueOf(3)).divide(BigInteger.valueOf(8)), Q)
        if (!x.multiply(x).subtract(xx).mod(Q).equals(ZERO)) x = x.multiply(I).mod(Q)
        if (x.testBit(0)) x = Q.subtract(x)
        return x
    }

    /** −x² + y² = 1 + d·x²·y² (twisted Edwards, a = −1). */
    private fun onCurve(p: Point): Boolean =
        p.y.multiply(p.y).subtract(p.x.multiply(p.x)).subtract(ONE)
            .subtract(D.multiply(p.x).multiply(p.x).multiply(p.y).multiply(p.y)).mod(Q) == ZERO

    private fun edwards(p: Point, q: Point): Point {
        val dxy = D.multiply(p.x).multiply(q.x).multiply(p.y).multiply(q.y).mod(Q)
        val x = p.x.multiply(q.y).add(q.x.multiply(p.y)).multiply(inv(ONE.add(dxy))).mod(Q)
        val y = p.y.multiply(q.y).add(p.x.multiply(q.x)).multiply(inv(ONE.subtract(dxy))).mod(Q)
        return Point(x, y)
    }

    private fun scalarmult(p: Point, e: BigInteger): Point {
        var r = Point(ZERO, ONE)
        for (i in e.bitLength() - 1 downTo 0) {
            r = edwards(r, r)
            if (e.testBit(i)) r = edwards(r, p)
        }
        return r
    }

    /** Little-endian unsigned integer. */
    private fun decodeInt(s: ByteArray): BigInteger {
        val be = ByteArray(s.size + 1)  // a leading zero keeps the value unsigned
        for (i in s.indices) be[s.size - i] = s[i]
        return BigInteger(be)
    }

    /** RFC 8032 §5.1.3 with the two extra checks that make the encoding canonical (y < q, no -0). */
    private fun decodePoint(s: ByteArray): Point? {
        if (s.size != 32) return null
        val y = decodeInt(s).and(ONE.shiftLeft(255).subtract(ONE))
        if (y >= Q) return null
        val sign = (s[31].toInt() ushr 7) and 1
        var x = xrecover(y)
        if ((if (x.testBit(0)) 1 else 0) != sign) x = Q.subtract(x)
        if (x.signum() == 0 && sign == 1) return null
        val p = Point(x, y)
        return if (onCurve(p)) p else null
    }

    private fun sha512(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(bytes)
}
