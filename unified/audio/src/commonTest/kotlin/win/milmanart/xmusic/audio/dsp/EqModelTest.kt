package win.milmanart.xmusic.audio.dsp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class EqModelTest {
    @Test
    fun bandsMirrorPythonConstants() {
        assertEquals(10, EqBands.COUNT)
        assertEquals(12.0, EqBands.MAX_DB)
        assertEquals(0.05, EqBands.FLAT_THRESHOLD_DB)
        assertEquals(listOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000), EqBands.frequencies)
        assertEquals(
            listOf("31", "62", "125", "250", "500", "1к", "2к", "4к", "8к", "16к"),
            EqBands.labelsRu,
        )
        assertEquals(
            listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k"),
            EqBands.labelsEn,
        )
        assertEquals(10, EqBands.bands.size)
        for (i in 0 until EqBands.COUNT) {
            val band = EqBands.bands[i]
            assertEquals(i, band.index)
            assertEquals(EqBands.frequencies[i], band.frequencyHz)
            assertEquals(EqBands.labelsRu[i], band.labelRu)
            assertEquals(EqBands.labelsEn[i], band.labelEn)
            assertEquals(EqBands.labelsRu[i], band.label)
            assertEquals(EqBands.labelsRu[i], EqBands.label(i))
            assertEquals(EqBands.labelsEn[i], EqBands.label(i, russian = false))
        }
        assertEquals("1к", EqBands.bands[5].labelRu)
        assertEquals("1k", EqBands.bands[5].labelEn)
        assertFailsWith<IllegalArgumentException> { EqBands.label(-1) }
        assertFailsWith<IllegalArgumentException> { EqBands.label(10) }
    }

    @Test
    fun presetsMatchPythonRegistryExactly() {
        val expected = linkedMapOf(
            "flat" to listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0),
            "clarity" to listOf(0.0, 0.0, 0.0, -1.0, -1.0, 0.0, 1.5, 3.0, 4.0, 4.5),
            "bass" to listOf(6.0, 5.0, 3.5, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0),
            "loud" to listOf(5.0, 4.0, 2.0, 0.0, -1.0, -1.0, 0.0, 2.0, 4.0, 5.0),
            "vocal" to listOf(-2.0, -2.0, -1.0, 0.0, 2.0, 3.0, 3.0, 2.0, 0.0, -1.0),
            "acoustic" to listOf(3.0, 3.0, 2.0, 1.0, 1.0, 1.0, 2.0, 3.0, 3.0, 2.0),
            "electronic" to listOf(5.0, 4.0, 1.0, 0.0, -2.0, 1.0, 0.0, 1.0, 4.0, 5.0),
        )
        assertEquals(expected.keys.toList(), EqPresets.ids)
        assertEquals(expected.keys.toList(), EqPresets.all.map { it.id })
        for ((id, gains) in expected) {
            val preset = EqPresets.find(id)
            assertEquals(id, preset?.id)
            assertEquals(gains, preset?.gains)
            assertEquals(gains, preset?.gainsDb)
            assertEquals(gains, EqPresets[id]?.gains)
            assertEquals(gains, EqPresets.gainsOf(id))
            assertEquals(10, preset?.gains?.size)
        }
    }

    @Test
    fun presetTitlesAreBilingual() {
        val titles = mapOf(
            "flat" to ("Выкл" to "Off"),
            "clarity" to ("Чёткость" to "Clarity"),
            "bass" to ("Басы" to "Bass"),
            "loud" to ("Громко" to "Loud"),
            "vocal" to ("Вокал" to "Vocal"),
            "acoustic" to ("Акустика" to "Acoustic"),
            "electronic" to ("Электроника" to "Electronic"),
        )
        for ((id, pair) in titles) {
            val preset = EqPresets.find(id)!!
            assertEquals(pair.first, preset.titleRu)
            assertEquals(pair.second, preset.titleEn)
            assertEquals(pair.first, preset.title())
            assertEquals(pair.second, preset.title(russian = false))
        }
    }

    @Test
    fun presetLookupAndNormalisationFallBackToFlat() {
        assertNull(EqPresets.find("nope"))
        assertNull(EqPresets.find("custom"))
        assertNull(EqPresets.find(null))
        assertNull(EqPresets["custom"])
        assertEquals("clarity", EqPresets.find("  clarity  ")?.id)
        assertEquals(EqPresets.CUSTOM, EqPresets.normalizeId("custom"))
        assertEquals("bass", EqPresets.normalizeId(" bass "))
        assertEquals("flat", EqPresets.normalizeId("bogus"))
        assertEquals("flat", EqPresets.normalizeId(null))
        assertEquals("flat", EqPresets.normalizeId(""))
        assertEquals(listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), EqPresets.gainsOf("unknown"))
        assertEquals(EqPresets.flat.gains, EqPresets.gainsOf("custom"))
    }

    @Test
    fun preampIsNegatedLargestBoost() {
        assertEquals(0.0, EqBands.preampDb(EqPresets.flat.gains))
        assertEquals(-4.5, EqBands.preampDb(EqPresets.clarity.gains))
        assertEquals(-6.0, EqBands.preampDb(EqPresets.bass.gains))
        assertEquals(-5.0, EqBands.preampDb(EqPresets.loud.gains))
        assertEquals(-3.0, EqBands.preampDb(EqPresets.vocal.gains))
        assertEquals(-3.0, EqBands.preampDb(EqPresets.acoustic.gains))
        assertEquals(-5.0, EqBands.preampDb(EqPresets.electronic.gains))
        assertEquals(-5.0, EqBands.preampDb(EqPresets.electronic.gains.toDoubleArray()))
        // Only cuts (or silence) => no preamp needed.
        assertEquals(0.0, EqBands.preampDb(listOf(-1.0, -3.0, 0.0, -0.5, 0.0, 0.0, -2.0, -4.0, -6.0, -12.0)))
        // Gains are clamped to ±12 before choosing the preamp.
        assertEquals(-12.0, EqBands.preampDb(listOf(20.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)))
        assertEquals(-12.0, EqBands.preampDb(listOf(20.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0).toDoubleArray()))
        // Non-finite entries are ignored rather than poisoning the preamp.
        assertEquals(-3.0, EqBands.preampDb(listOf(Double.NaN, Double.POSITIVE_INFINITY, 3.0, Double.NEGATIVE_INFINITY)))
        assertEquals(0.0, EqBands.preampDb(emptyList()))
    }

    @Test
    fun flatDetectionUsesPointZeroFiveThreshold() {
        assertEquals(true, EqBands.isFlat(EqPresets.flat.gains))
        assertEquals(true, EqBands.isFlat(List(10) { 0.05 }))
        assertEquals(true, EqBands.isFlat(List(10) { -0.05 }))
        assertEquals(true, EqBands.isFlat(List(10) { if (it % 2 == 0) 0.04 else -0.04 }))
        assertEquals(false, EqBands.isFlat(EqPresets.clarity.gains))
        assertEquals(false, EqBands.isFlat(listOf(0.050000001, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)))
        assertEquals(false, EqBands.isFlat(listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, -0.06)))
        assertEquals(false, EqBands.isFlat(listOf(20.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0).toDoubleArray()))
        assertEquals(true, EqBands.isFlat(listOf(0.05, -0.05, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0).toDoubleArray()))
        assertEquals(true, EqBands.isFlat(emptyList()))
        // Non-finite entries count as 0.0 => still flat.
        assertEquals(true, EqBands.isFlat(listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)))
    }

    @Test
    fun clampMapsNonFiniteToZeroAndClampsRange() {
        assertEquals(12.0, EqBands.clampDb(100.0))
        assertEquals(12.0, EqBands.clampDb(12.0))
        assertEquals(-12.0, EqBands.clampDb(-100.0))
        assertEquals(-12.0, EqBands.clampDb(-12.0))
        assertEquals(3.75, EqBands.clampDb(3.75))
        assertEquals(0.0, EqBands.clampDb(Double.NaN))
        assertEquals(0.0, EqBands.clampDb(Double.POSITIVE_INFINITY))
        assertEquals(0.0, EqBands.clampDb(Double.NEGATIVE_INFINITY))
    }
}
