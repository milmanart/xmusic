package win.milmanart.xmusic.audio.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Minimal in-place radix-2 complex FFT (forward, negative exponent) used by the FIR designer.
 * Pure Kotlin so it runs on every KMP target. Sizes must be powers of two >= 2.
 */
internal object Radix2Fft {
    fun forward(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        require(im.size == n) { "re/im length mismatch: ${re.size} vs ${im.size}" }
        require(n >= 2 && (n and (n - 1)) == 0) { "FFT size must be a power of two >= 2: $n" }

        val half = n ushr 1
        val cosTable = DoubleArray(half)
        val sinTable = DoubleArray(half)
        val stepAngle = -2.0 * PI / n
        for (k in 0 until half) {
            val angle = stepAngle * k
            cosTable[k] = cos(angle)
            sinTable[k] = sin(angle)
        }

        // Bit-reversal permutation.
        var j = 0
        for (i in 1 until n) {
            var bit = n ushr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit ushr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]
                re[i] = re[j]
                re[j] = tr
                val ti = im[i]
                im[i] = im[j]
                im[j] = ti
            }
        }

        // Cooley-Tukey butterflies.
        var len = 2
        while (len <= n) {
            val halfLen = len ushr 1
            val twiddleStep = n / len
            var start = 0
            while (start < n) {
                var k = 0
                for (m in 0 until halfLen) {
                    val wr = cosTable[k]
                    val wi = sinTable[k]
                    val i0 = start + m
                    val i1 = i0 + halfLen
                    val tr = re[i1] * wr - im[i1] * wi
                    val ti = re[i1] * wi + im[i1] * wr
                    re[i1] = re[i0] - tr
                    im[i1] = im[i0] - ti
                    re[i0] += tr
                    im[i0] += ti
                    k += twiddleStep
                }
                start += len
            }
            len = len shl 1
        }
    }
}
