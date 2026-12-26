package win.milmanart.xmusic.audio.dsp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EqProfileTest {
    @Test
    fun defaultProfileIsFlat() {
        val profile = EqProfile()
        assertEquals("flat", profile.presetId)
        assertEquals("flat", profile.effectivePresetId)
        assertFalse(profile.isCustom)
        assertEquals(EqPresets.flat, profile.preset)
        assertEquals(EqPresets.flat.gains, profile.gains())
        assertEquals(EqPresets.flat.gains, profile.gainsDb)
        assertEquals(0.0, profile.preampDb)
        assertTrue(profile.isFlat)
        assertEquals("flat|0,0,0,0,0,0,0,0,0,0", profile.serialize())
        assertEquals("0,0,0,0,0,0,0,0,0,0", profile.serializeGains())
    }

    @Test
    fun presetProfilesUseExactPresetGains() {
        for (preset in EqPresets.all) {
            val profile = EqProfile.preset(preset.id)
            assertEquals(preset.id, profile.effectivePresetId)
            assertEquals(preset, profile.preset)
            assertFalse(profile.isCustom)
            assertEquals(preset.gains, profile.gains())
            val expectedPreamp = if (preset.gains.max() > 0.0) -preset.gains.max() else 0.0
            assertEquals(expectedPreamp, profile.preampDb)
            assertEquals(EqBands.preampDb(preset.gains), profile.preampDb)
            assertEquals(preset.id == "flat", profile.isFlat)
            assertEquals("${preset.id}|0,0,0,0,0,0,0,0,0,0", profile.serialize())
            assertEquals(formatGains(preset.gains), profile.serializeGains())
        }
        val clarity = EqProfile.preset("clarity")
        assertEquals(-4.5, clarity.preampDb)
        assertFalse(clarity.isFlat)
    }

    @Test
    fun unknownPresetResolvesToFlat() {
        val profile = EqProfile(presetId = "bogus", customGains = listOf(0.0, 3.0))
        assertEquals("bogus", profile.presetId)
        assertEquals("flat", profile.effectivePresetId)
        assertEquals(EqPresets.flat, profile.preset)
        assertNull(EqPresets.find("bogus"))
        assertFalse(profile.isCustom)
        assertEquals(EqPresets.flat.gains, profile.gains())
        assertEquals(0.0, profile.preampDb)
        assertTrue(profile.isFlat)
        assertEquals("flat|0,3,0,0,0,0,0,0,0,0", profile.serialize())

        assertEquals("flat", EqProfile.preset("bogus").effectivePresetId)
    }

    @Test
    fun customProfileNormalisesCurveLazily() {
        val profile = EqProfile(presetId = "custom", customGains = listOf(20.0, Double.NaN, -20.0, 0.25, 0.35))
        assertTrue(profile.isCustom)
        assertNull(profile.preset)
        assertEquals(
            listOf(12.0, 0.0, -12.0, 0.2, 0.3, 0.0, 0.0, 0.0, 0.0, 0.0),
            profile.gains(),
        )
        assertEquals(-12.0, profile.preampDb)
        assertFalse(profile.isFlat)
        assertEquals("custom|12,0,-12,0.2,0.3,0,0,0,0,0", profile.serialize())
        assertEquals("12,0,-12,0.2,0.3,0,0,0,0,0", profile.serializeGains())
    }

    @Test
    fun customZeroCurveIsFlat() {
        val profile = EqProfile.custom(List(10) { 0.0 })
        assertTrue(profile.isCustom)
        assertTrue(profile.isFlat)
        assertEquals(0.0, profile.preampDb)
        assertEquals("custom|0,0,0,0,0,0,0,0,0,0", profile.serialize())
        val tiny = EqProfile.custom(List(10) { if (it % 2 == 0) 0.04 else -0.04 })
        assertTrue(tiny.isFlat)
        assertEquals(0.0, tiny.preampDb)
    }

    @Test
    fun presetAndCustomGainsAreRememberedSeparately() {
        val profile = EqProfile(presetId = "clarity", customGains = listOf(0.0, 3.0, -2.0))
        assertEquals(EqPresets.clarity.gains, profile.gains())
        assertEquals("clarity|0,3,-2,0,0,0,0,0,0,0", profile.serialize())

        val custom = profile.withPreset("custom")
        assertTrue(custom.isCustom)
        assertEquals(listOf(0.0, 3.0, -2.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), custom.gains())
        assertEquals(-3.0, custom.preampDb)
        assertEquals("custom|0,3,-2,0,0,0,0,0,0,0", custom.serialize())

        val flat = custom.withPreset("flat")
        assertTrue(flat.isFlat)
        assertEquals("flat|0,3,-2,0,0,0,0,0,0,0", flat.serialize())
        assertTrue(flat.withPreset("custom").gains() == custom.gains())
        assertEquals("flat", custom.withPreset("unknown").effectivePresetId)
    }

    @Test
    fun withBandGainStartsFromEffectiveCurveAndSwitchesToCustom() {
        val profile = EqProfile.preset("clarity").withBandGain(0, 2.0)
        assertTrue(profile.isCustom)
        assertEquals(listOf(2.0, 0.0, 0.0, -1.0, -1.0, 0.0, 1.5, 3.0, 4.0, 4.5), profile.gains())
        assertEquals(-4.5, profile.preampDb)
        assertEquals("custom|2,0,0,-1,-1,0,1.5,3,4,4.5", profile.serialize())

        val clamped = EqProfile.preset("flat").withBandGain(9, 99.0).withBandGain(1, -0.04)
        assertEquals(12.0, clamped.gains()[9])
        assertTrue(clamped.gains()[1] == 0.0)
        assertEquals(-12.0, clamped.preampDb)
        // -0.04 rounds to negative zero, which is kept as "-0" like Python's f"{-0.0:g}".
        assertEquals("custom|0,-0,0,0,0,0,0,0,0,12", clamped.serialize())

        assertFailsWith<IllegalArgumentException> { EqProfile().withBandGain(-1, 1.0) }
        assertFailsWith<IllegalArgumentException> { EqProfile().withBandGain(10, 1.0) }
    }

    @Test
    fun withCustomGainsClampsRoundsAndSwitchesToCustom() {
        val profile = EqProfile.preset("bass").withCustomGains(listOf(0.25, 0.35, 0.45, Double.NaN))
        assertTrue(profile.isCustom)
        assertEquals(listOf(0.2, 0.3, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), profile.gains())
        assertEquals(-0.5, profile.preampDb)
        assertEquals("custom|0.2,0.3,0.5,0,0,0,0,0,0,0", profile.serialize())
    }

    @Test
    fun serializeParseRoundTrip() {
        val profiles = EqPresets.all.map { EqProfile.preset(it.id) } + listOf(
            EqProfile.custom(listOf(0.0, 3.0, -2.0, 1.5, -1.5, 12.0, -12.0, 0.1, -0.3, 4.5)),
            EqProfile(presetId = "clarity", customGains = parseGains("0,3,-2")),
            EqProfile.custom(listOf(0.0, 0.04, -0.05, 0.05000001, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)),
        )
        for (profile in profiles) {
            val text = profile.serialize()
            val parsed = EqProfile.parse(text)
            assertEquals(profile, parsed, "roundtrip of $text")
            assertEquals(profile.gains(), parsed.gains())
            assertEquals(profile.preampDb, parsed.preampDb)
            assertEquals(profile.isFlat, parsed.isFlat)
            assertEquals(text, parsed.serialize())
        }
    }

    @Test
    fun parseAcceptsBareIdsCsvAndLegacyTwoFieldSettings() {
        assertEquals(EqProfile.preset("clarity"), EqProfile.parse("clarity"))
        assertEquals(EqProfile.preset("clarity"), EqProfile.parse("  clarity  "))
        assertEquals(EqProfile(presetId = "custom", customGains = EqPresets.flat.gains), EqProfile.parse("custom"))
        assertEquals(EqProfile(), EqProfile.parse(null))
        assertEquals(EqProfile(), EqProfile.parse(""))
        assertEquals(EqProfile(), EqProfile.parse("not a preset"))
        assertEquals(EqProfile(), EqProfile.parse("|"))

        val fromCsv = EqProfile.parse("0,3,-2")
        val expectedCustom = EqProfile.custom(listOf(0.0, 3.0, -2.0))
        assertEquals(expectedCustom, fromCsv)
        assertEquals("custom|0,3,-2,0,0,0,0,0,0,0", fromCsv.serialize())
        assertEquals(-3.0, fromCsv.preampDb)
        assertFalse(fromCsv.isFlat)

        // Legacy Python settings pair: (eq_preset, eq_custom).
        assertEquals(expectedCustom, EqProfile.parse("custom", "0,3,-2"))
        val clarityWithCustom = EqProfile.parse("clarity", "0,3,-2")
        assertEquals("clarity", clarityWithCustom.effectivePresetId)
        assertEquals(EqPresets.clarity.gains, clarityWithCustom.gains())
        assertEquals("clarity|0,3,-2,0,0,0,0,0,0,0", clarityWithCustom.serialize())
        assertEquals(EqProfile(), EqProfile.parse("unknown", "garbage"))

        // Pipe form normalises unknown preset ids to flat and still keeps the custom curve.
        val parsedUnknownPipe = EqProfile.parse("bogus|0,3")
        assertEquals("flat", parsedUnknownPipe.effectivePresetId)
        assertEquals("flat|0,3,0,0,0,0,0,0,0,0", parsedUnknownPipe.serialize())
        assertEquals(EqPreset("bass", "Басы", "Bass", EqPresets.bass.gains), EqPresets.bass)
    }
}
