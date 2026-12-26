package win.milmanart.xmusic.audio.dsp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EqGainsTest {
    private val zeros = List(10) { 0.0 }

    @Test
    fun parseValidString() {
        val gains = parseGains("0,3,-2,1.5,-1.5,12,-12,0.25,0.35,0.45")
        assertEquals(
            listOf(0.0, 3.0, -2.0, 1.5, -1.5, 12.0, -12.0, 0.2, 0.3, 0.5),
            gains,
        )
        assertEquals(listOf(1.0, 2.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), parseGains("1,2"))
        assertEquals(
            listOf(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0, 10.0),
            parseGains("1,2,3,4,5,6,7,8,9,10,11,12,13"), // extra entries ignored
        )
        // Whitespace, plus sign, exponent and negative zero are accepted like Python float().
        assertEquals(listOf(3.0, -4.5, 2.0, 10.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), parseGains(" 3 , -4.5 , +2, 1e1"))
    }

    @Test
    fun parseMalformedEmptyAndMissingEntriesBecomeZero() {
        assertEquals(zeros, parseGains(""))
        assertEquals(zeros, parseGains(null))
        assertEquals(zeros, parseGains("   "))
        assertEquals(zeros, parseGains(",,,"))
        assertEquals(zeros, parseGains("abc,def"))
        assertEquals(
            listOf(0.0, 2.0, 0.0, 0.0, 10.0, 0.0, 0.0, 0.0, 0.0, 0.0),
            parseGains("abc, 2, , oops, 1e1"),
        )
        // Missing trailing bands are zero; extra list entries are ignored.
        assertEquals(listOf(4.0, -5.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), parseGains("4,-5"))
        assertEquals(listOf(4.0, -5.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), parseGains(listOf(4.0, -5.0)))
        assertEquals(zeros, parseGains(emptyList()))
        assertEquals(listOf(1.0, 2.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), parseGains(doubleArrayOf(1.0, 2.0)))
        assertEquals(zeros, parseGains(DoubleArray(0)))
    }

    @Test
    fun parseClampsAndRoundsLikePython() {
        // Expected values were produced with Python `round(clamp(v, -12, 12), 1)`.
        val cases = listOf(
            "12.34" to 12.0,
            "-12.36" to -12.0,
            "12.04" to 12.0,
            "-12.04" to -12.0,
            "100" to 12.0,
            "-100" to -12.0,
            "0.04999999" to 0.0,
            "0.05" to 0.1,
            "0.15" to 0.1,
            "0.25" to 0.2,
            "0.35" to 0.3,
            "0.45" to 0.5,
            "0.55" to 0.6,
            "0.65" to 0.7,
            "0.75" to 0.8,
            "0.85" to 0.8,
            "0.95" to 0.9,
            "-0.05" to -0.1,
            "-0.15" to -0.1,
            "-0.25" to -0.2,
            "-0.35" to -0.3,
            "-0.45" to -0.5,
            "-0.55" to -0.6,
            "-0.65" to -0.7,
            "-0.75" to -0.8,
            "-0.85" to -0.8,
            "-0.95" to -0.9,
            "1.25" to 1.2,
            "1.35" to 1.4,
            "2.675" to 2.7,
            "1.26" to 1.3,
            "-1.26" to -1.3,
            "3" to 3.0,
            "1e1" to 10.0,
            "-0.0" to 0.0,
        )
        for ((text, expected) in cases) {
            val actual = parseGains(text).first()
            assertEquals(expected, actual, 0.0, "parseGains(\"$text\")[0]")
        }
        // Python's round(-0.04, 1) yields -0.0; the sign is kept and formats as "-0".
        val negZero = parseGains("-0.04").first()
        assertTrue(negZero == 0.0)
        assertTrue(1.0 / negZero < 0.0, "expected negative zero")
        assertTrue(formatGains(parseGains("-0.04")).startsWith("-0,"))
    }

    @Test
    fun parseListClampsRoundsAndIgnoresNonFinite() {
        val gains = parseGains(
            listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 20.0, -20.0, 1.26, -1.26, 0.25, 0.35, 7.0),
        )
        assertEquals(listOf(0.0, 0.0, 0.0, 12.0, -12.0, 1.3, -1.3, 0.2, 0.3, 7.0), gains)
        assertEquals(
            listOf(0.0, 0.0, 0.0, 12.0, -12.0, 1.3, -1.3, 0.2, 0.3, 7.0),
            parseGains(doubleArrayOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 20.0, -20.0, 1.26, -1.26, 0.25, 0.35, 7.0)),
        )
        assertEquals(0.0, normalizeGainDb(Double.NaN))
        assertEquals(0.0, normalizeGainDb(Double.POSITIVE_INFINITY))
        assertEquals(0.0, normalizeGainDb(Double.NEGATIVE_INFINITY))
        assertEquals(12.0, normalizeGainDb(99.0))
        assertEquals(-12.0, normalizeGainDb(-99.0))
        assertEquals(2.7, normalizeGainDb(2.675))
    }

    @Test
    fun parseNonFiniteTokensBecomeZero() {
        // Deliberate deviation from Python (which clamps "nan"/"inf" to ±12 via min/max).
        assertEquals(
            listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 3.0),
            parseGains("nan,inf,-inf,+inf,NaN,Infinity,-Infinity,abc,,3"),
        )
        for (i in 0 until 9) {
            assertTrue(parseGains("nan,inf,-inf,+inf,NaN,Infinity,-Infinity,abc,,")[i] == 0.0)
        }
    }

    @Test
    fun formatMatchesPythonGFormatting() {
        assertEquals("0,0,0,0,0,0,0,0,0,0", formatGains(EqPresets.flat.gains))
        assertEquals("0,0,0,-1,-1,0,1.5,3,4,4.5", formatGains(EqPresets.clarity.gains))
        assertEquals("6,5,3.5,1.5,0,0,0,0,0,0", formatGains(EqPresets.bass.gains))
        assertEquals("-2,-2,-1,0,2,3,3,2,0,-1", formatGains(EqPresets.vocal.gains))
        assertEquals("0,3,-2,0,0,0,0,0,0,0", formatGains(listOf(0.0, 3.0, -2.0)))
        assertEquals("0,0,0,0,0,0,0,0,0,0", formatGains(emptyList()))
        assertEquals(
            "1,2,3,4,5,6,7,8,9,10",
            formatGains(listOf(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0, 10.0, 11.0)),
        )
        assertEquals("12,-12,0.2,0.3,0.5,0,0,0,0,0", formatGains(doubleArrayOf(12.0, -12.34, 0.25, 0.35, 0.45, Double.NaN)))
        assertEquals("-0,0,0,0,0,0,0,0,0,0", formatGains(listOf(-0.04)))
    }

    @Test
    fun formatParseRoundTripIsStable() {
        val curves = listOf(
            EqPresets.flat.gains,
            EqPresets.clarity.gains,
            EqPresets.bass.gains,
            EqPresets.loud.gains,
            EqPresets.vocal.gains,
            EqPresets.acoustic.gains,
            EqPresets.electronic.gains,
            listOf(0.0, 3.0, -2.0, 1.5, -1.5, 12.0, -12.0, 0.1, -0.3, 4.5),
        )
        for (curve in curves) {
            val text = formatGains(curve)
            assertEquals(10, text.split(",").size)
            assertEquals(curve, parseGains(text))
            assertEquals(text, formatGains(parseGains(text)))
        }
    }
}
