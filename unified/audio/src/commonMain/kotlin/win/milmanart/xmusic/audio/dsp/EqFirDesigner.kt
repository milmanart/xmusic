package win.milmanart.xmusic.audio.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Designs the 10-band EQ's linear-phase FIR exactly like `xmusic/audio/eq.py`:
 * interpolate the band gains on a log10 frequency grid to obtain a real, even magnitude spectrum,
 * inverse-FFT it, centre the impulse response at `taps / 2` and apply a symmetric Hann window.
 *
 * Pure Kotlin (commonMain), deterministic, suitable for desktop and Android. The returned filter
 * is a float32 array of `taps` samples with the preamp baked in; a flat curve yields a unit
 * impulse at index `taps / 2` (scaled by the Hann peak, 0.99999988f for 4096 taps, matching
 * Python). Applying the FIR to PCM is not part of this class.
 */
object EqFirDesigner {
    const val DEFAULT_TAPS: Int = 4096
    private const val TWO_PI = 2.0 * PI

    private val LOG_BANDS: DoubleArray = DoubleArray(EqBands.COUNT) {
        log10(EqBands.frequencies[it].toDouble())
    }

    /** List overload of [design]. */
    fun design(gainsDb: List<Double>, sampleRate: Int, taps: Int = DEFAULT_TAPS): FloatArray =
        design(gainsDb.toDoubleArray(), sampleRate, taps)

    /**
     * @param gainsDb band gains in dB aligned with [EqBands.frequencies]. Values are clipped to
     *   ±12 dB without rounding; missing bands count as 0, extra bands are ignored, and
     *   non-finite values become 0.0 (deliberate deviation: Python's `np.clip(nan)` would poison
     *   the whole filter; [parseGains] is the user-facing normaliser that also rounds to 0.1).
     * @param sampleRate sample rate in Hz (48000 / 44100).
     * @param taps FIR length; must be a power of two >= 2 (default 4096).
     */
    fun design(gainsDb: DoubleArray, sampleRate: Int, taps: Int = DEFAULT_TAPS): FloatArray {
        require(sampleRate > 0) { "sampleRate must be positive: $sampleRate" }
        require(taps >= 2 && (taps and (taps - 1)) == 0) { "taps must be a power of two >= 2: $taps" }

        val gains = clipGains(gainsDb)
        val preamp = preampFor(gains)

        val n = taps
        val half = n ushr 1
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        for (k in 0..half) {
            val frequency = k.toDouble() * sampleRate / n
            val logf = log10(if (frequency > 1.0) frequency else 1.0)
            val db = interpolateLog(logf, gains) + preamp
            val magnitude = 10.0.pow(db / 20.0)
            re[k] = magnitude
            if (k in 1 until half) re[n - k] = magnitude
        }

        // The spectrum is real and even (Hermitian), so irfft(mag) equals the real part of the
        // forward FFT divided by n.
        Radix2Fft.forward(re, im)

        val out = FloatArray(n)
        val invN = 1.0 / n
        val windowDenominator = (n - 1).toDouble()
        for (i in 0 until n) {
            val source = (i + half) and (n - 1) // np.roll(h, taps // 2)
            val window = 0.5 - 0.5 * cos(TWO_PI * i / windowDenominator) // np.hanning(taps)
            out[i] = (re[source] * invN * window).toFloat()
        }
        return out
    }

    /**
     * Ideal (unwindowed) response in dB at [frequencyHz]: band-gain interpolation on the log10
     * frequency axis plus preamp, flat beyond 31 Hz and 16 kHz. Mirrors the `db` line of Python's
     * `design`; useful for UI curves and as the target for tests.
     */
    fun idealResponseDb(gainsDb: List<Double>, frequencyHz: Double): Double =
        idealResponseDb(gainsDb.toDoubleArray(), frequencyHz)

    fun idealResponseDb(gainsDb: DoubleArray, frequencyHz: Double): Double {
        val gains = clipGains(gainsDb)
        val preamp = preampFor(gains)
        val frequency = if (frequencyHz > 1.0) frequencyHz else 1.0
        return interpolateLog(log10(frequency), gains) + preamp
    }

    /**
     * |H(f)| of a designed FIR at an arbitrary frequency: direct DTFT sum
     * `Σ h[n] · e^(-i·2π·f·n/sr)`.
     */
    fun magnitudeAt(filter: FloatArray, frequencyHz: Double, sampleRate: Int): Double {
        require(sampleRate > 0) { "sampleRate must be positive: $sampleRate" }
        val omega = TWO_PI * frequencyHz / sampleRate
        var sumRe = 0.0
        var sumIm = 0.0
        for (n in filter.indices) {
            val h = filter[n].toDouble()
            if (h == 0.0) continue
            val angle = omega * n
            sumRe += h * cos(angle)
            sumIm -= h * sin(angle)
        }
        return sqrt(sumRe * sumRe + sumIm * sumIm)
    }

    /** [magnitudeAt] in dB (`20·log10`). */
    fun magnitudeDbAt(filter: FloatArray, frequencyHz: Double, sampleRate: Int): Double =
        20.0 * log10(magnitudeAt(filter, frequencyHz, sampleRate))

    /**
     * Unnormalised magnitude spectrum |Σ h[n]·e^(-i·2π·k·n/fftSize)| at FFT bins
     * `k = 0..fftSize/2` (bin k is at `k * sampleRate / fftSize` Hz when the filter is designed
     * for that rate). [fftSize] must be a power of two >= filter length; zero-padding gives a
     * denser DTFT grid, matching `np.abs(np.fft.rfft(h, fftSize))`.
     */
    fun magnitudeResponse(filter: FloatArray, fftSize: Int = DEFAULT_TAPS): DoubleArray {
        require(fftSize >= filter.size) { "fftSize $fftSize must be >= filter length ${filter.size}" }
        require(fftSize >= 2 && (fftSize and (fftSize - 1)) == 0) {
            "fftSize must be a power of two >= 2: $fftSize"
        }
        val re = DoubleArray(fftSize)
        val im = DoubleArray(fftSize)
        for (i in filter.indices) re[i] = filter[i].toDouble()
        Radix2Fft.forward(re, im)
        val half = fftSize ushr 1
        return DoubleArray(half + 1) { k -> sqrt(re[k] * re[k] + im[k] * im[k]) }
    }

    /**
     * Filter latency in seconds when the EQ is engaged: `(taps - 1) / (2 * sampleRate)`, matching
     * Python `Equalizer.latency_seconds()`. When [flat] is true (bypass) the latency is 0.0.
     */
    fun groupDelaySeconds(sampleRate: Int, taps: Int = DEFAULT_TAPS, flat: Boolean = false): Double {
        require(sampleRate > 0) { "sampleRate must be positive: $sampleRate" }
        require(taps >= 2) { "taps must be >= 2: $taps" }
        return if (flat) 0.0 else (taps - 1) / (2.0 * sampleRate)
    }

    /** Latency for [gainsDb]: 0.0 for a flat curve (bypass), otherwise the engaged delay. */
    fun groupDelaySeconds(gainsDb: List<Double>, sampleRate: Int, taps: Int = DEFAULT_TAPS): Double =
        if (EqBands.isFlat(gainsDb)) 0.0 else groupDelaySeconds(sampleRate, taps)

    /** Array overload of `groupDelaySeconds(gainsDb, sampleRate, taps)`. */
    fun groupDelaySeconds(gainsDb: DoubleArray, sampleRate: Int, taps: Int = DEFAULT_TAPS): Double =
        if (EqBands.isFlat(gainsDb)) 0.0 else groupDelaySeconds(sampleRate, taps)

    private fun clipGains(gainsDb: DoubleArray): DoubleArray =
        DoubleArray(EqBands.COUNT) { i ->
            val raw = gainsDb.getOrNull(i) ?: 0.0
            if (!raw.isFinite()) 0.0 else raw.coerceIn(-EqBands.MAX_DB, EqBands.MAX_DB)
        }

    /** Negated largest positive gain; positive zero when nothing boosts (avoids -0.0 preamp). */
    private fun preampFor(gains: DoubleArray): Double {
        var max = 0.0
        for (g in gains) if (g > max) max = g
        return if (max == 0.0) 0.0 else -max
    }

    /** `np.interp(logf, log10(BANDS), gains)`: linear interpolation, clamped beyond outer bands. */
    private fun interpolateLog(logf: Double, gains: DoubleArray): Double {
        if (logf <= LOG_BANDS[0]) return gains[0]
        val last = LOG_BANDS.size - 1
        if (logf >= LOG_BANDS[last]) return gains[last]
        for (i in 0 until last) {
            if (logf <= LOG_BANDS[i + 1]) {
                val slope = (gains[i + 1] - gains[i]) / (LOG_BANDS[i + 1] - LOG_BANDS[i])
                return slope * (logf - LOG_BANDS[i]) + gains[i]
            }
        }
        return gains[last]
    }
}
