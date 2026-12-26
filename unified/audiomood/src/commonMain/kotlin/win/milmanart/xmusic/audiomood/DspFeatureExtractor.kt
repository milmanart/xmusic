package win.milmanart.xmusic.audiomood

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure Kotlin 512-point radix-2 FFT, Hann window, Slaney unit_tri mel filterbank, and 48-feature DSP extractor.
 * Numerically aligned with `tools/audiomood/dsp_features.py` and `tools/audiomood/essentia_frontend.py`.
 */
object AudioDsp {
    const val SAMPLE_RATE = 16_000
    const val N_FFT = 512
    const val HOP = 256
    const val N_FREQS = N_FFT / 2 + 1
    const val DSP_DIM = 48
    const val N_MFCC = 13

    val HANN: FloatArray = FloatArray(N_FFT) { n ->
        (0.5 * (1.0 - cos(2.0 * PI * n / N_FFT))).toFloat()
    }

    /** Mono downmix + 3-tap FIR decimation: interleaved stereo s16 48 kHz -> mono float32 16 kHz. */
    fun decimate48kStereoTo16kMono(stereoS16: ShortArray, frames: Int): FloatArray {
        val usableFrames = min(frames, stereoS16.size / 2)
        val outLen = usableFrames / 3
        if (outLen <= 0) return FloatArray(0)
        val out = FloatArray(outLen)
        val inv = 1.0f / (3.0f * 32768.0f * 2.0f)
        for (i in 0 until outLen) {
            val base = i * 6
            val s0 = stereoS16[base].toFloat() + stereoS16[base + 1].toFloat()
            val s1 = stereoS16[base + 2].toFloat() + stereoS16[base + 3].toFloat()
            val s2 = stereoS16[base + 4].toFloat() + stereoS16[base + 5].toFloat()
            out[i] = (s0 + s1 + s2) * inv
        }
        return out
    }

    /** Iterative in-place radix-2 Cooley-Tukey FFT of size 512. */
    fun fft512(re: FloatArray, im: FloatArray) {
        var j = 0
        for (i in 1 until N_FFT) {
            var bit = N_FFT ushr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit ushr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= N_FFT) {
            val half = len ushr 1
            val ang = -2.0 * PI / len
            val wLenRe = cos(ang).toFloat()
            val wLenIm = sin(ang).toFloat()
            var i = 0
            while (i < N_FFT) {
                var wRe = 1f
                var wIm = 0f
                for (k in 0 until half) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + half] * wRe - im[i + k + half] * wIm
                    val vIm = re[i + k + half] * wIm + im[i + k + half] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + half] = uRe - vRe
                    im[i + k + half] = uIm - vIm
                    val nRe = wRe * wLenRe - wIm * wLenIm
                    wIm = wRe * wLenIm + wIm * wLenRe
                    wRe = nRe
                }
                i += len
            }
            len = len shl 1
        }
    }

    /** Computes magnitude spectrum (size 257) for one Hann-windowed frame starting at [offset]. */
    fun frameMagnitude(audio: FloatArray, offset: Int, outMag: FloatArray, reBuf: FloatArray, imBuf: FloatArray) {
        for (n in 0 until N_FFT) {
            reBuf[n] = audio[offset + n] * HANN[n]
            imBuf[n] = 0f
        }
        fft512(reBuf, imBuf)
        for (k in 0 until N_FREQS) {
            outMag[k] = sqrt(reBuf[k] * reBuf[k] + imBuf[k] * imBuf[k])
        }
    }

    fun hzToMelSlaney(hz: Double): Double {
        val fSp = 200.0 / 3.0
        val minLogHz = 1000.0
        val minLogMel = minLogHz / fSp
        val logStep = ln(6.4) / 27.0
        return if (hz >= minLogHz) minLogMel + ln(max(hz, 1e-12) / minLogHz) / logStep else hz / fSp
    }

    fun melToHzSlaney(mel: Double): Double {
        val fSp = 200.0 / 3.0
        val minLogHz = 1000.0
        val minLogMel = minLogHz / fSp
        val logStep = ln(6.4) / 27.0
        return if (mel >= minLogMel) minLogHz * exp(logStep * (mel - minLogMel)) else mel * fSp
    }

    /** Slaney unit_tri mel filterbank: returns `nMels` rows of length `N_FREQS`. */
    fun buildSlaneyFilterbank(nMels: Int, sr: Int = SAMPLE_RATE): Array<FloatArray> {
        val fMax = sr / 2.0
        val melMin = hzToMelSlaney(0.0)
        val melMax = hzToMelSlaney(fMax)
        val hzPts = DoubleArray(nMels + 2) { i ->
            melToHzSlaney(melMin + (melMax - melMin) * i / (nMels + 1))
        }
        val freqs = DoubleArray(N_FREQS) { k -> fMax * k / (N_FREQS - 1) }
        return Array(nMels) { m ->
            val fL = hzPts[m]; val fC = hzPts[m + 1]; val fR = hzPts[m + 2]
            val row = FloatArray(N_FREQS)
            if (fC > fL && fR > fC) {
                val norm = 2.0 / (fR - fL)
                for (k in 0 until N_FREQS) {
                    val f = freqs[k]
                    val up = (f - fL) / (fC - fL)
                    val down = (fR - f) / (fR - fC)
                    val tri = max(0.0, min(up, down))
                    row[k] = (tri * norm).toFloat()
                }
            }
            row
        }
    }

    fun windowRmsDbfs(audio: FloatArray, start: Int, end: Int): Double {
        val s = start.coerceIn(0, audio.size)
        val e = end.coerceIn(s, audio.size)
        if (e <= s) return -120.0
        var sumSq = 0.0
        for (i in s until e) {
            val v = audio[i].toDouble()
            sumSq += v * v
        }
        val rms = sqrt(sumSq / (e - s))
        return if (rms <= 1e-12) -120.0 else 20.0 * log10(rms)
    }

    private val fb40 by lazy { buildSlaneyFilterbank(40) }
    private val dct by lazy {
        Array(N_MFCC) { k ->
            val scale = if (k == 0) sqrt(1.0 / 40.0) else sqrt(2.0 / 40.0)
            FloatArray(40) { n -> (cos(PI / 40.0 * (n + 0.5) * k) * scale).toFloat() }
        }
    }

    fun extractDsp48(audio: FloatArray, sr: Int = SAMPLE_RATE): FloatArray {
        val out = FloatArray(DSP_DIM)
        if (audio.size < N_FFT) return out
        val nFrames = 1 + (audio.size - N_FFT) / HOP
        val rms = DoubleArray(nFrames)
        val zcr = DoubleArray(nFrames)
        val cent = DoubleArray(nFrames)
        val roll = DoubleArray(nFrames)
        val flat = DoubleArray(nFrames)
        val flux = DoubleArray(max(1, nFrames - 1))
        val onset = DoubleArray(max(1, nFrames - 1))
        val mfccSums = DoubleArray(N_MFCC)
        val mfccSq = DoubleArray(N_MFCC)

        val reBuf = FloatArray(N_FFT)
        val imBuf = FloatArray(N_FFT)
        val mag = FloatArray(N_FREQS)
        val prevMag = FloatArray(N_FREQS)
        val nyq = sr / 2.0
        val freqs = DoubleArray(N_FREQS) { k -> nyq * k / (N_FREQS - 1) }

        var bassSum = 0.0; var midSum = 0.0; var trebleSum = 0.0
        for (f in 0 until nFrames) {
            val off = f * HOP
            var sq = 0.0
            var crossings = 0
            for (n in 0 until N_FFT) {
                val v = audio[off + n].toDouble()
                sq += v * v
                if (n > 0 && (audio[off + n] < 0f) != (audio[off + n - 1] < 0f)) crossings++
            }
            rms[f] = sqrt(sq / N_FFT)
            zcr[f] = crossings.toDouble() / (N_FFT - 1)

            frameMagnitude(audio, off, mag, reBuf, imBuf)
            var magSum = 0.0; var weighted = 0.0; var powTotal = 0.0; var logSum = 0.0
            for (k in 0 until N_FREQS) {
                val m = mag[k].toDouble()
                val p = m * m
                magSum += m
                weighted += m * freqs[k]
                powTotal += p
                logSum += ln(max(m, 1e-12))
                if (freqs[k] < 150.0) bassSum += p
                else if (freqs[k] <= 4000.0) midSum += p
                else trebleSum += p
            }
            cent[f] = weighted / (max(magSum, 1e-12) * nyq)
            val target = 0.85 * max(powTotal, 1e-12)
            var acc = 0.0; var rIdx = 0
            for (k in 0 until N_FREQS) {
                acc += mag[k].toDouble() * mag[k].toDouble()
                if (acc >= target) { rIdx = k; break }
            }
            roll[f] = rIdx.toDouble() / max(1, N_FREQS - 1)
            val geo = exp(logSum / N_FREQS)
            val arith = max(magSum / N_FREQS, 1e-12)
            flat[f] = (geo / arith).coerceIn(0.0, 1.0)

            if (f > 0) {
                var flSq = 0.0; var onSum = 0.0
                for (k in 0 until N_FREQS) {
                    val d = max(0.0, mag[k].toDouble() - prevMag[k].toDouble())
                    flSq += d * d
                    onSum += d
                }
                flux[f - 1] = sqrt(flSq / N_FREQS)
                onset[f - 1] = onSum / N_FREQS
            }
            mag.copyInto(prevMag)

            val logMel = FloatArray(40) { m ->
                var s = 0f
                val row = fb40[m]
                for (k in 0 until N_FREQS) s += mag[k] * row[k]
                ln(max(s, 1e-6f))
            }
            for (c in 0 until N_MFCC) {
                var v = 0.0
                val row = dct[c]
                for (m in 0 until 40) v += logMel[m] * row[m]
                mfccSums[c] += v
                mfccSq[c] += v * v
            }
        }

        val eSum = max(bassSum + midSum + trebleSum, 1e-12)
        val sortedRms = rms.sortedArray()
        val p10 = percentile(sortedRms, 0.10)
        val p90 = percentile(sortedRms, 0.90)
        val (tempoNorm, clarity) = estimateTempo(onset, sr.toDouble() / HOP)

        out[0] = mean(rms).toFloat(); out[1] = std(rms).toFloat()
        out[2] = p10.toFloat(); out[3] = p90.toFloat(); out[4] = (p90 - p10).toFloat()
        out[5] = mean(zcr).toFloat(); out[6] = std(zcr).toFloat()
        out[7] = mean(cent).toFloat(); out[8] = std(cent).toFloat()
        out[9] = mean(roll).toFloat(); out[10] = std(roll).toFloat()
        out[11] = mean(flat).toFloat(); out[12] = std(flat).toFloat()
        out[13] = mean(flux).toFloat(); out[14] = std(flux).toFloat()
        out[15] = (bassSum / eSum).toFloat()
        out[16] = (midSum / eSum).toFloat()
        out[17] = (trebleSum / eSum).toFloat()
        out[18] = mean(onset).toFloat(); out[19] = std(onset).toFloat()
        out[20] = tempoNorm.toFloat(); out[21] = clarity.toFloat()
        for (c in 0 until N_MFCC) {
            val mu = mfccSums[c] / nFrames
            val vr = max(0.0, mfccSq[c] / nFrames - mu * mu)
            out[22 + c] = mu.toFloat()
            out[35 + c] = sqrt(vr).toFloat()
        }
        for (i in out.indices) if (!out[i].isFinite()) out[i] = 0f
        return out
    }

    fun heuristicArousal(features: FloatArray): Float {
        if (features.size < DSP_DIM) return 0.5f
        val rmsS = (features[0] / 0.25f).coerceIn(0f, 1f)
        val centS = (features[7] / 0.45f).coerceIn(0f, 1f)
        val onsetS = (features[18] / 0.15f).coerceIn(0f, 1f)
        val tempoS = features[20].coerceIn(0f, 1f) * (0.4f + 0.6f * features[21].coerceIn(0f, 1f))
        return (0.40f * rmsS + 0.25f * centS + 0.25f * onsetS + 0.10f * tempoS).coerceIn(0f, 1f)
    }

    private fun estimateTempo(onset: DoubleArray, fps: Double): Pair<Double, Double> {
        val minLag = max(1, kotlin.math.round(fps * 60.0 / 190.0).toInt())
        val maxLag = min(max(minLag + 1, onset.size / 2), kotlin.math.round(fps * 60.0 / 60.0).toInt())
        if (onset.size <= minLag + 2 || maxLag <= minLag) return 0.0 to 0.0
        val mu = mean(onset)
        var denom = 0.0
        for (v in onset) denom += (v - mu) * (v - mu)
        if (denom <= 1e-12) return 0.0 to 0.0
        var bestC = -1.0; var bestLag = minLag
        for (lag in minLag..maxLag) {
            var num = 0.0
            for (i in 0 until onset.size - lag) num += (onset[i] - mu) * (onset[i + lag] - mu)
            val c = num / denom
            if (c > bestC) { bestC = c; bestLag = lag }
        }
        val bpm = 60.0 * fps / max(1, bestLag)
        return (bpm / 200.0).coerceIn(0.0, 1.0) to bestC.coerceIn(0.0, 1.0)
    }

    private fun mean(a: DoubleArray): Double = if (a.isEmpty()) 0.0 else a.sum() / a.size
    private fun std(a: DoubleArray): Double {
        if (a.isEmpty()) return 0.0
        val m = mean(a)
        var s = 0.0
        for (v in a) s += (v - m) * (v - m)
        return sqrt(s / a.size)
    }
    private fun percentile(sorted: DoubleArray, frac: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val pos = frac * (sorted.size - 1)
        val lo = pos.toInt().coerceIn(0, sorted.size - 1)
        val hi = min(lo + 1, sorted.size - 1)
        val t = pos - lo
        return sorted[lo] * (1.0 - t) + sorted[hi] * t
    }
}
