package win.milmanart.xmusic.audio.dsp

import kotlin.math.floor

internal fun flatGains(): List<Double> = List(EqBands.COUNT) { 0.0 }

/**
 * Parses a gains string such as `"0,3,-2,…"` into exactly ten gains in dB.
 *
 * Missing, empty and malformed entries count as 0.0 (extra entries are ignored), values are
 * clamped to ±12 dB and rounded to 0.1 dB with [normalizeGainDb]. Non-finite input (`nan`, `inf`,
 * `Infinity`, case-insensitive) becomes 0.0 so it can never poison the curve.
 *
 * Deliberate deviation from Python `parse_gains`: Python's `min(12.0, nan)` happens to clamp
 * `"nan"`/`"inf"` to +12 and `"-inf"` to -12; here every non-finite token becomes 0.0.
 */
fun parseGains(text: String?): List<Double> {
    if (text.isNullOrEmpty()) return flatGains()
    val parts = text.split(",")
    return List(EqBands.COUNT) { i -> normalizeGainDb(parseGainToken(parts.getOrNull(i))) }
}

/** List variant of [parseGains]: missing entries count as 0.0, extra entries are ignored. */
fun parseGains(values: List<Double>): List<Double> =
    List(EqBands.COUNT) { i -> normalizeGainDb(values.getOrNull(i) ?: 0.0) }

/** Array variant of [parseGains]. */
fun parseGains(values: DoubleArray): List<Double> =
    List(EqBands.COUNT) { i -> normalizeGainDb(values.getOrNull(i) ?: 0.0) }

/**
 * Formats the curve exactly like Python's `",".join(f"{g:g}" for g in parse_gains(...))`:
 * ten comma-separated values, integral values without a trailing `.0`, one decimal otherwise,
 * and `"-0"` for negative zero (e.g. `"0,3,-2,1.5,-1.5,…"`).
 */
fun formatGains(gains: Iterable<Double>): String =
    parseGains(gains.toList()).joinToString(",") { formatGain(it) }

/** Array variant of [formatGains]. */
fun formatGains(gains: DoubleArray): String = formatGains(gains.toList())

internal fun formatGain(gain: Double): String {
    val text = gain.toString()
    return if (text.endsWith(".0")) text.dropLast(2) else text
}

/**
 * Clamps [value] to ±12 dB, maps NaN/±Infinity to 0.0, and rounds to one decimal place using
 * the same tie-breaking as Python's `round(x, 1)` (round-half-to-even on the exact binary value
 * of the double, so `"0.25" -> 0.2`, `"0.35" -> 0.3`, `"0.45" -> 0.5`).
 */
fun normalizeGainDb(value: Double): Double {
    if (!value.isFinite()) return 0.0
    return roundTenthExact(value.coerceIn(-EqBands.MAX_DB, EqBands.MAX_DB))
}

private fun parseGainToken(token: String?): Double {
    if (token == null) return 0.0
    val trimmed = token.trim()
    if (trimmed.isEmpty()) return 0.0
    when (trimmed.lowercase()) {
        "nan", "+nan", "-nan" -> return Double.NaN
        "inf", "+inf", "infinity", "+infinity" -> return Double.POSITIVE_INFINITY
        "-inf", "-infinity" -> return Double.NEGATIVE_INFINITY
    }
    return trimmed.toDoubleOrNull() ?: 0.0
}

private const val DEKKER_SPLITTER = 134217729.0 // 2^27 + 1

/**
 * Python-compatible `round(x, 1)` for |x| <= 12.
 *
 * `x * 10` is computed exactly as `hi + lo` (Dekker TwoProduct) so the midpoint decision uses the
 * true binary value of [x], not a rounded product: 0.35 is stored slightly below 0.35 and must
 * round down to 0.3, while 0.45 is stored slightly above 0.45 and rounds up to 0.5.
 */
internal fun roundTenthExact(x: Double): Double {
    val p = x * 10.0
    val c = DEKKER_SPLITTER * x
    val aHi = c - (c - x)
    val aLo = x - aHi
    val cb = DEKKER_SPLITTER * 10.0
    val bHi = cb - (cb - 10.0)
    val bLo = 10.0 - bHi
    val lo = ((aHi * bHi - p) + aHi * bLo + aLo * bHi) + aLo * bLo
    val hi = p

    var k = floor(hi)
    val frac = hi - k
    when {
        frac > 0.5 -> k += 1.0
        frac == 0.5 -> when {
            lo > 0.0 -> k += 1.0
            lo < 0.0 -> Unit // exact value is just below the midpoint
            k % 2.0 != 0.0 -> k += 1.0 // exact tie: round to even
        }
    }
    val rounded = k / 10.0
    // Python's round(-0.04, 1) yields -0.0; keep the sign so formatting matches "-0".
    return if (k == 0.0 && isNegative(x)) -0.0 else rounded
}

private fun isNegative(x: Double): Boolean = x < 0.0 || (x == 0.0 && 1.0 / x < 0.0)
