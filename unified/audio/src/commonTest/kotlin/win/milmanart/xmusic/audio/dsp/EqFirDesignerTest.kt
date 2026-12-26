package win.milmanart.xmusic.audio.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class EqFirDesignerTest {
    private val sampleRates = listOf(48_000, 44_100)

    @Test
    fun designReturnsFloatArrayOfRequestedTaps() {
        val h = EqFirDesigner.design(EqPresets.clarity.gains, 48_000)
        assertEquals(4096, h.size)
        assertTrue(h.all { it.isFinite() })
        assertEquals(2048, EqFirDesigner.design(EqPresets.bass.gains, 48_000, 2048).size)
        assertEquals(1024, EqFirDesigner.design(EqPresets.bass.gains.toDoubleArray(), 44_100, 1024).size)

        assertFailsWith<IllegalArgumentException> { EqFirDesigner.design(EqPresets.flat.gains, 0) }
        assertFailsWith<IllegalArgumentException> { EqFirDesigner.design(EqPresets.flat.gains, -48_000) }
        assertFailsWith<IllegalArgumentException> { EqFirDesigner.design(EqPresets.flat.gains, 48_000, 0) }
        assertFailsWith<IllegalArgumentException> { EqFirDesigner.design(EqPresets.flat.gains, 48_000, 1) }
        assertFailsWith<IllegalArgumentException> { EqFirDesigner.design(EqPresets.flat.gains, 48_000, 4095) }
        assertFailsWith<IllegalArgumentException> { EqFirDesigner.design(EqPresets.flat.gains, 48_000, 6000) }
    }

    @Test
    fun flatCurveYieldsUnitImpulseAtTapHalf() {
        // Python: design((0,)*10) -> np.roll(delta, 2048) * np.hanning(4096); Hann peak is
        // 0.9999998528596039 at indices 2047/2048, so the impulse lands at index 2048.
        for (sr in sampleRates) {
            val h = EqFirDesigner.design(EqPresets.flat.gains, sr)
            assertEquals(4096, h.size)
            assertEquals(2048, h.indices.maxByOrNull { abs(h[it]) })
            assertEquals(0.99999988f, h[2048], 1e-6f, "flat impulse at sr=$sr")
            for (i in h.indices) {
                if (i != 2048) assertEquals(0f, h[i], 1e-9f, "flat tap[$i] at sr=$sr")
            }
        }
        // Same behaviour for another power-of-two tap count: centre is taps/2.
        val short = EqFirDesigner.design(EqPresets.flat.gains, 48_000, 1024)
        assertEquals(1024, short.size)
        assertEquals(1f, short[512], 1e-4f)
        for (i in short.indices) {
            if (i != 512) assertEquals(0f, short[i], 1e-9f, "flat short tap[$i]")
        }
    }

    @Test
    fun impulseResponseIsNearlySymmetricAroundTapHalf() {
        // Python centres the impulse response at taps/2 via np.roll(h, taps//2), so the filter is
        // symmetric around index 2048 (h[2048+d] ~= h[2048-d]) and circularly even
        // (h[i] ~= h[(taps-i) % taps]). Symmetric Hann multiplication leaves <= ~2e-7 asymmetry.
        val presets = listOf(EqPresets.clarity, EqPresets.bass, EqPresets.electronic, EqPresets.vocal, EqPresets.acoustic)
        for (preset in presets) {
            for (sr in sampleRates) {
                val h = EqFirDesigner.design(preset.gains, sr)
                val taps = h.size
                val half = taps / 2
                var maxAsymCenter = 0f
                for (d in 0..half) {
                    val right = h[(half + d) % taps]
                    val left = h[((half - d) % taps + taps) % taps]
                    maxAsymCenter = maxOf(maxAsymCenter, abs(right - left))
                }
                var maxAsymCircular = 0f
                for (i in 0 until taps) {
                    maxAsymCircular = maxOf(maxAsymCircular, abs(h[i] - h[(taps - i) % taps]))
                }
                assertTrue(maxAsymCenter < 1e-5f, "${preset.id}@$sr center asymmetry $maxAsymCenter")
                assertTrue(maxAsymCircular < 1e-5f, "${preset.id}@$sr circular asymmetry $maxAsymCircular")
            }
        }
    }

    @Test
    fun bandCentresFollowTargetDbForPresetsAndCustomCurves() {
        for (preset in EqPresets.all) {
            val gains = preset.gains
            val preamp = -maxOf(0.0, gains.max())
            for (sr in sampleRates) {
                val h = EqFirDesigner.design(gains, sr)
                for ((i, band) in EqBands.bands.withIndex()) {
                    val frequency = band.frequencyHz.toDouble()
                    val target = EqFirDesigner.idealResponseDb(gains, frequency)
                    assertEquals(gains[i] + preamp, target, 1e-9, "ideal at band $i")
                    val actual = EqFirDesigner.magnitudeDbAt(h, frequency, sr)
                    // Hann-window smoothing shifts the lowest bands (31 Hz = ~2.6 bins at 48 kHz)
                    // by up to ~0.15 dB (worst preset: electronic/bass); every preset stays well
                    // inside 0.25 dB.
                    assertEquals(target, actual, 0.25, "${preset.id} band $i (${band.frequencyHz} Hz) at sr=$sr")
                }
            }
        }
        // Steeper custom curves (0 -> +3 dB between 31 and 62 Hz) deviate more where the
        // log-frequency ramp spans only ~2.6 FFT bins; Python measures up to 0.643 dB at 62 Hz
        // and the response still follows the target within 0.75 dB.
        val customGains = listOf(0.0, 3.0, -2.0, 1.0, -1.0, 2.0, -2.0, 3.0, -3.0, 4.0)
        for (sr in sampleRates) {
            val h = EqFirDesigner.design(customGains, sr)
            for ((i, band) in EqBands.bands.withIndex()) {
                val actual = EqFirDesigner.magnitudeDbAt(h, band.frequencyHz.toDouble(), sr)
                val target = EqFirDesigner.idealResponseDb(customGains, band.frequencyHz.toDouble())
                assertEquals(target, actual, 0.75, "custom band $i at sr=$sr")
            }
        }
    }

    @Test
    fun preampKeepsDenseSpectrumAtOrBelowZeroDb() {
        val fftSize = 1 shl 16
        for (preset in EqPresets.all) {
            for (sr in sampleRates) {
                val h = EqFirDesigner.design(preset.gains, sr)
                val spectrum = EqFirDesigner.magnitudeResponse(h, fftSize)
                assertEquals(fftSize / 2 + 1, spectrum.size)
                val peak = spectrum.max()
                // Measured Python peaks: worst preset is acoustic@48k at 1.0001578 (+0.0014 dB)
                // from Hann main-lobe overshoot; the preamp keeps everything within 0.0003 of 0 dB.
                assertTrue(peak <= 1.0003, "${preset.id}@$sr dense peak |H| = $peak")
            }
        }
        // A max-boost shelf is cancelled by its -12 dB preamp as well.
        val maxBoost = EqFirDesigner.design(listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 12.0), 48_000)
        val peak = EqFirDesigner.magnitudeResponse(maxBoost, fftSize).max()
        assertTrue(peak <= 1.0003, "12 dB shelf peak |H| = $peak")
        // Sanity check that the preamp is really applied: bass has +6 dB at 31 Hz and preamp -6 dB,
        // so at 62 Hz (-1 dB relative to the 0 dB ceiling) the magnitude is ~0.891 (-1.02 dB).
        val bass = EqFirDesigner.design(EqPresets.bass.gains, 48_000)
        assertEquals(-1.021496, EqFirDesigner.magnitudeDbAt(bass, 62.0, 48_000), 1e-3)
    }

    @Test
    fun groupDelayMatchesPythonLatency() {
        // Python: Equalizer.latency_seconds() -> (taps - 1) / (2.0 * sr) when engaged, 0.0 when flat.
        assertEquals(4095.0 / 96_000.0, EqFirDesigner.groupDelaySeconds(48_000), 1e-15)
        assertEquals(0.04265625, EqFirDesigner.groupDelaySeconds(48_000), 1e-12)
        assertEquals(4095.0 / 88_200.0, EqFirDesigner.groupDelaySeconds(44_100), 1e-15)
        assertEquals(0.04642857142857143, EqFirDesigner.groupDelaySeconds(44_100), 1e-12)
        assertEquals(2047.0 / 96_000.0, EqFirDesigner.groupDelaySeconds(48_000, 2048), 1e-15)
        assertEquals(0.0, EqFirDesigner.groupDelaySeconds(48_000, 4096, flat = true))
        assertEquals(0.0, EqFirDesigner.groupDelaySeconds(EqPresets.flat.gains, 48_000))
        assertEquals(0.0, EqFirDesigner.groupDelaySeconds(List(10) { 0.04 }, 48_000))
        assertEquals(0.0, EqFirDesigner.groupDelaySeconds(List(10) { -0.04 }.toDoubleArray(), 44_100))
        assertEquals(0.04265625, EqFirDesigner.groupDelaySeconds(EqPresets.clarity.gains, 48_000), 1e-12)
        assertEquals(
            0.04642857142857143,
            EqFirDesigner.groupDelaySeconds(EqPresets.bass.gains.toDoubleArray(), 44_100),
            1e-12,
        )

        assertFailsWith<IllegalArgumentException> { EqFirDesigner.groupDelaySeconds(0) }
        assertFailsWith<IllegalArgumentException> { EqFirDesigner.groupDelaySeconds(-1) }
        assertFailsWith<IllegalArgumentException> { EqFirDesigner.groupDelaySeconds(48_000, 1) }
    }

    @Test
    fun idealResponseInterpolatesLogFrequencyAndClamps() {
        val gains = EqPresets.clarity.gains
        val preamp = -4.5
        for ((i, band) in EqBands.bands.withIndex()) {
            val frequency = band.frequencyHz.toDouble()
            assertEquals(gains[i] + preamp, EqFirDesigner.idealResponseDb(gains, frequency), 1e-12, "band $i")
            assertEquals(
                gains[i] + preamp,
                EqFirDesigner.idealResponseDb(gains.toDoubleArray(), frequency),
                1e-12,
                "band $i array",
            )
        }
        // Flat beyond the outer bands (np.interp clamps at the endpoints).
        assertEquals(gains[0] + preamp, EqFirDesigner.idealResponseDb(gains, 10.0), 1e-12)
        assertEquals(gains[9] + preamp, EqFirDesigner.idealResponseDb(gains, 16_000.0), 1e-12)
        assertEquals(gains[9] + preamp, EqFirDesigner.idealResponseDb(gains, 22_050.0), 1e-12)

        // Linear in log10(f): geometric midpoint averages neighbouring gains.
        val geometricMid = sqrt(1000.0 * 2000.0)
        assertEquals(
            (gains[5] + gains[6]) / 2.0 + preamp,
            EqFirDesigner.idealResponseDb(gains, geometricMid),
            1e-12,
        )
        val quarterFrequency = 10.0.pow(log10(1000.0) + 0.25 * (log10(2000.0) - log10(1000.0)))
        assertEquals(
            gains[5] + 0.25 * (gains[6] - gains[5]) + preamp,
            EqFirDesigner.idealResponseDb(gains, quarterFrequency),
            1e-12,
        )

        // Gains are clipped to ±12 and missing / non-finite values count as 0.0.
        assertEquals(0.0, EqFirDesigner.idealResponseDb(doubleArrayOf(20.0), 31.0), 1e-12)
        assertEquals(
            -12.0,
            EqFirDesigner.idealResponseDb(
                doubleArrayOf(Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, 12.0),
                31.0,
            ),
            1e-12,
        )
        assertEquals(0.0, EqFirDesigner.idealResponseDb(emptyList(), 1000.0), 1e-12)
    }

    @Test
    fun designClipsGainsAndIgnoresNonFiniteEntries() {
        val clipped = EqFirDesigner.design(listOf(20.0, -20.0, 3.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), 48_000)
        val inRange = EqFirDesigner.design(listOf(12.0, -12.0, 3.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), 48_000)
        assertTrue(clipped.contentEquals(inRange))

        // Non-finite gains normalize to 0.0 instead of poisoning the filter; missing bands are 0.
        val messy = EqFirDesigner.design(listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY), 48_000)
        val flat = EqFirDesigner.design(EqPresets.flat.gains, 48_000)
        assertTrue(messy.contentEquals(flat))

        // design() clips but does NOT round to 0.1 dB (unlike parseGains).
        val precise = EqFirDesigner.design(listOf(3.14159), 48_000)
        val rounded = EqFirDesigner.design(listOf(3.1), 48_000)
        assertTrue(!precise.contentEquals(rounded))
        // 3.14159 at 31 Hz sets the -3.14159 dB preamp applied to the flat 16 kHz band.
        assertEquals(-3.14159, EqFirDesigner.idealResponseDb(listOf(3.14159), 16_000.0), 1e-12)
    }

    @Test
    fun magnitudeHelpersAgreeWithEachOtherAndDft() {
        val sr = 48_000
        val h = EqFirDesigner.design(EqPresets.clarity.gains, sr)
        val bins = EqFirDesigner.magnitudeResponse(h, 4096)
        assertEquals(2049, bins.size)
        for (k in listOf(0, 1, 2, 50, 100, 256, 1000, 2047, 2048)) {
            val frequency = k.toDouble() * sr / 4096
            assertEquals(bins[k], EqFirDesigner.magnitudeAt(h, frequency, sr), 1e-6, "bin $k")
        }
        val bin100 = 100.0 * sr / 4096
        assertEquals(20.0 * log10(bins[100]), EqFirDesigner.magnitudeDbAt(h, bin100, sr), 1e-9)
        assertEquals(20.0 * log10(EqFirDesigner.magnitudeAt(h, 1000.0, sr)), EqFirDesigner.magnitudeDbAt(h, 1000.0, sr), 1e-9)

        assertFailsWith<IllegalArgumentException> { EqFirDesigner.magnitudeResponse(h, 2048) }
        assertFailsWith<IllegalArgumentException> { EqFirDesigner.magnitudeResponse(h, 5000) }
        assertFailsWith<IllegalArgumentException> { EqFirDesigner.magnitudeAt(h, 1000.0, 0) }
    }

    @Test
    fun radix2FftMatchesDirectDft() {
        val n = 16
        val inputRe = DoubleArray(n) { sin(0.3 * it) + 0.5 * cos(1.7 * it) }
        val inputIm = DoubleArray(n) { 0.25 * cos(0.1 * it * it) }
        val re = inputRe.copyOf()
        val im = inputIm.copyOf()
        Radix2Fft.forward(re, im)
        for (k in 0 until n) {
            var expectRe = 0.0
            var expectIm = 0.0
            for (t in 0 until n) {
                val angle = -2.0 * PI * k * t / n
                val c = cos(angle)
                val s = sin(angle)
                expectRe += inputRe[t] * c - inputIm[t] * s
                expectIm += inputRe[t] * s + inputIm[t] * c
            }
            assertEquals(expectRe, re[k], 1e-9, "re[$k]")
            assertEquals(expectIm, im[k], 1e-9, "im[$k]")
        }

        // Round-trip: ifft(X) = conj(fft(conj(X))) / n, where re/im currently hold X = fft(input).
        val backIm = DoubleArray(n) { -im[it] }
        val backRe = re.copyOf()
        Radix2Fft.forward(backRe, backIm)
        for (t in 0 until n) {
            assertEquals(inputRe[t], backRe[t] / n, 1e-9, "ifft re[$t]")
            assertEquals(inputIm[t], -backIm[t] / n, 1e-9, "ifft im[$t]")
        }

        // A delta transforms to all ones; a shifted impulse transforms to e^{-2*pi*i*k*shift/n}.
        val deltaRe = DoubleArray(8)
        val deltaIm = DoubleArray(8)
        deltaRe[0] = 1.0
        Radix2Fft.forward(deltaRe, deltaIm)
        for (k in 0 until 8) {
            assertEquals(1.0, deltaRe[k], 1e-12)
            assertEquals(0.0, deltaIm[k], 1e-12)
        }
        val shiftRe = DoubleArray(8)
        val shiftIm = DoubleArray(8)
        shiftRe[1] = 1.0
        Radix2Fft.forward(shiftRe, shiftIm)
        for (k in 0 until 8) {
            assertEquals(cos(-2.0 * PI * k / 8), shiftRe[k], 1e-12)
            assertEquals(sin(-2.0 * PI * k / 8), shiftIm[k], 1e-12)
        }

        assertFailsWith<IllegalArgumentException> { Radix2Fft.forward(DoubleArray(12), DoubleArray(12)) }
        assertFailsWith<IllegalArgumentException> { Radix2Fft.forward(DoubleArray(8), DoubleArray(4)) }
    }

    // ---- Golden values generated from xmusic/audio/eq.py (numpy 2.5.5) ----
    // python: eq.design(eq.PRESETS[preset][1], sr, 4096)
    // taps: float(h[i]) for i in TAP_INDICES (float32 tap values as decimal literals)
    // mags: 20*log10(|sum(h[n] * exp(-2j*pi*f*n/sr))|) for f in MAG_FREQUENCIES

    private class GoldenCase(
        val presetId: String,
        val sampleRate: Int,
        val taps: FloatArray,
        val magnitudesDb: DoubleArray,
    )

    @Test
    fun designMatchesPythonGoldens() {
        for (case in goldens) {
            val gains = EqPresets.find(case.presetId)!!.gains
            val h = EqFirDesigner.design(gains, case.sampleRate)
            assertEquals(4096, h.size)
            for (i in TAP_INDICES.indices) {
                val index = TAP_INDICES[i]
                assertEquals(
                    case.taps[i],
                    h[index],
                    1e-5f,
                    "${case.presetId}@${case.sampleRate} tap[$index] (expected ${case.taps[i]}, got ${h[index]})",
                )
            }
            for (i in MAG_FREQUENCIES.indices) {
                val frequency = MAG_FREQUENCIES[i].toDouble()
                val actual = EqFirDesigner.magnitudeDbAt(h, frequency, case.sampleRate)
                assertEquals(
                    case.magnitudesDb[i],
                    actual,
                    1e-3,
                    "${case.presetId}@${case.sampleRate} ${MAG_FREQUENCIES[i]} Hz",
                )
            }
        }
    }

    private companion object {
        val TAP_INDICES = intArrayOf(0, 1, 2, 3, 5, 16, 64, 256, 1024, 2047, 2048, 2049, 3071, 4095)
        val MAG_FREQUENCIES = intArrayOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000, 20000)

        val goldens = listOf(
            GoldenCase(
                presetId = "clarity",
                sampleRate = 48_000,
                taps = floatArrayOf(
                    -0f, -4.5278837e-14f, -1.6580598e-13f, -3.6922641e-13f, -1.0613157e-12f,
                    -2.1868611e-11f, -5.6613031e-10f, -6.3952948e-10f, -1.7766311e-07f,
                    -0.063256592f, 0.92366534f, -0.063256517f, -1.8504892e-07f, -0f,
                ),
                magnitudesDb = doubleArrayOf(
                    -4.500002, -4.500000, -4.540369, -5.478589, -5.489598, -4.497428,
                    -3.000015, -1.500660, -0.500330, -0.000165, -0.000001,
                ),
            ),
            GoldenCase(
                presetId = "clarity",
                sampleRate = 44_100,
                taps = floatArrayOf(
                    0f, 2.8184673e-13f, 1.1585848e-12f, 2.6375141e-12f, 6.8174607e-12f,
                    5.4265016e-11f, -3.3806977e-10f, -1.6053112e-09f, 6.3614209e-07f,
                    -0.066586405f, 0.91691458f, -0.066586331f, 6.3184132e-07f, 0f,
                ),
                magnitudesDb = doubleArrayOf(
                    -4.500002, -4.500001, -4.537762, -5.481264, -5.490220, -4.497887,
                    -3.000013, -1.500622, -0.500254, -0.000132, -0.000001,
                ),
            ),
            GoldenCase(
                presetId = "bass",
                sampleRate = 48_000,
                taps = floatArrayOf(
                    -0f, -1.2989906e-12f, -5.197539e-12f, -1.1700354e-11f, -3.2552842e-11f,
                    -3.4015937e-10f, -5.2078661e-09f, 2.562097e-08f, -3.9227766e-06f,
                    0.0032728021f, 0.50446069f, 0.0032727981f, -3.9360211e-06f, -0f,
                ),
                magnitudesDb = doubleArrayOf(
                    -0.148446, -1.021496, -2.514628, -4.487721, -5.984088, -6.000001,
                    -6.000001, -6.000001, -6.000001, -6.000001, -6.000001,
                ),
            ),
            GoldenCase(
                presetId = "bass",
                sampleRate = 44_100,
                taps = floatArrayOf(
                    -0f, -2.3374341e-12f, -9.3497831e-12f, -2.1037196e-11f, -5.8438372e-11f,
                    -5.9882355e-10f, -1.000276e-08f, -8.1306446e-08f, -2.4065628e-06f,
                    0.0035640066f, 0.5047521f, 0.0035640025f, -2.4205319e-06f, -0f,
                ),
                magnitudesDb = doubleArrayOf(
                    -0.120308, -1.020668, -2.514293, -4.489305, -5.985070, -6.000001,
                    -6.000001, -6.000001, -6.000001, -6.000001, -6.000001,
                ),
            ),
            GoldenCase(
                presetId = "electronic",
                sampleRate = 48_000,
                taps = floatArrayOf(
                    -0f, -2.2911532e-12f, -9.1483201e-12f, -2.0656147e-11f, -5.8068099e-11f,
                    -5.7920918e-10f, -9.4611927e-09f, 5.0259782e-08f, -3.5554483e-06f,
                    -0.096324176f, 0.87705654f, -0.096324064f, -3.4157795e-06f, -0f,
                ),
                magnitudesDb = doubleArrayOf(
                    -0.148888, -1.131090, -3.908461, -5.019484, -6.947582, -4.021010,
                    -4.994756, -3.997383, -1.001313, -0.000329, -0.000001,
                ),
            ),
            GoldenCase(
                presetId = "electronic",
                sampleRate = 44_100,
                taps = floatArrayOf(
                    -0f, -1.9963907e-12f, -7.8055982e-12f, -1.7234219e-11f, -4.7576231e-11f,
                    -3.814892e-10f, -4.5039825e-09f, -1.6347202e-07f, -6.4622373e-06f,
                    -0.10022188f, 0.86618638f, -0.10022176f, -6.3921111e-06f, -0f,
                ),
                magnitudesDb = doubleArrayOf(
                    -0.120312, -1.120874, -3.915543, -5.017104, -6.950757, -4.017271,
                    -4.995359, -3.997533, -1.001010, -0.000262, -0.000001,
                ),
            ),
        )
    }
}
