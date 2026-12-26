package win.milmanart.xmusic.audio.dsp

import kotlin.math.abs

/**
 * One band of the 10-band graphic equalizer.
 *
 * @property index 0-based band index (0 = 31 Hz, 9 = 16 kHz).
 * @property frequencyHz centre frequency in Hz.
 * @property labelRu localised Russian short label ("1к" for 1 kHz, matching the desktop app).
 * @property labelEn localised English short label ("1k").
 */
data class EqBand(
    val index: Int,
    val frequencyHz: Int,
    val labelRu: String,
    val labelEn: String,
) {
    /** Short Russian label; alias for callers that do not localise yet. */
    val label: String get() = labelRu
}

/** Static description of the 10-band equalizer: band frequencies, labels and gain limits. */
object EqBands {
    const val COUNT: Int = 10
    const val MAX_DB: Double = 12.0

    /** Curves whose every band is within this many dB of 0 are treated as flat (bypass). */
    const val FLAT_THRESHOLD_DB: Double = 0.05

    /** Band centre frequencies in Hz, ascending; mirrors `eq.BANDS`. */
    val frequencies: List<Int> = listOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)

    /** Russian short labels; mirrors `eq.LABELS` ("к" is Cyrillic). */
    val labelsRu: List<String> = listOf("31", "62", "125", "250", "500", "1к", "2к", "4к", "8к", "16к")

    /** English short labels. */
    val labelsEn: List<String> = listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")

    val bands: List<EqBand> = frequencies.indices.map { i ->
        EqBand(i, frequencies[i], labelsRu[i], labelsEn[i])
    }

    /** Short label for [index] in Russian (default) or English. */
    fun label(index: Int, russian: Boolean = true): String {
        require(index in 0 until COUNT) { "band index $index out of range 0..${COUNT - 1}" }
        return if (russian) labelsRu[index] else labelsEn[index]
    }

    /**
     * Clamps a band gain to ±[MAX_DB]. Non-finite values (NaN, ±Infinity) become 0.0
     * instead of poisoning the curve.
     */
    fun clampDb(value: Double): Double = when {
        !value.isFinite() -> 0.0
        value > MAX_DB -> MAX_DB
        value < -MAX_DB -> -MAX_DB
        else -> value
    }

    /**
     * Preamp in dB: the negated largest positive (clamped) gain, or 0.0 when no band boosts.
     * Mirrors `-max(0.0, clip(gains, -12, 12).max())` from the Python implementation.
     */
    fun preampDb(gains: Iterable<Double>): Double {
        var max = 0.0
        for (raw in gains) {
            val g = clampDb(raw)
            if (g > max) max = g
        }
        return if (max == 0.0) 0.0 else -max
    }

    fun preampDb(gains: DoubleArray): Double {
        var max = 0.0
        for (raw in gains) {
            val g = clampDb(raw)
            if (g > max) max = g
        }
        return if (max == 0.0) 0.0 else -max
    }

    /**
     * True when every (clamped) band gain satisfies `abs(g) <= 0.05`; a flat curve bypasses the EQ.
     * Non-finite entries count as 0.0 and therefore do not make the curve non-flat.
     */
    fun isFlat(gains: Iterable<Double>): Boolean {
        for (raw in gains) {
            if (abs(clampDb(raw)) > FLAT_THRESHOLD_DB) return false
        }
        return true
    }

    fun isFlat(gains: DoubleArray): Boolean {
        for (raw in gains) {
            if (abs(clampDb(raw)) > FLAT_THRESHOLD_DB) return false
        }
        return true
    }
}
