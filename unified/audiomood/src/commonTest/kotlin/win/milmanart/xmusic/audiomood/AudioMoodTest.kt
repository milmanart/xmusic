package win.milmanart.xmusic.audiomood

import win.milmanart.xmusic.personalization.MoodSource
import win.milmanart.xmusic.personalization.ThemeClass
import win.milmanart.xmusic.personalization.TrackCuratedLabel
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AudioMoodTest {
    @Test
    fun kotlinFrontendAndDspMatchPythonReferenceVectors() {
        val sr = 16_000
        val n = sr
        val wave = FloatArray(n) { i ->
            val t = i.toDouble() / sr
            (0.25 * sin(2.0 * PI * 440.0 * t) + 0.10 * sin(2.0 * PI * 1000.0 * t)).toFloat()
        }
        val (nFrames, mel) = MelFrontend96.logMelSpectrogram(wave)
        assertEquals(61, nFrames)

        // Exact reference values from docs/audiomood_reference_vectors.json
        val refFrame0 = floatArrayOf(0.07689f, 0.11587f, 0.165214f, 0.22499f, 0.298613f, 0.391203f, 0.509422f, 0.662072f)
        for (i in refFrame0.indices) {
            assertTrue(abs(mel[i] - refFrame0[i]) < 2e-3f, "mel[0,$i] got=${mel[i]} ref=${refFrame0[i]}")
        }
        val refFrame10Mid = floatArrayOf(0.009516f, 0.009032f, 0.007259f, 0.006789f, 0.006143f, 0.005195f, 0.004654f, 0.004169f)
        for (i in refFrame10Mid.indices) {
            val got = mel[10 * 96 + 44 + i]
            assertTrue(abs(got - refFrame10Mid[i]) < 2e-3f, "mel[10,${44 + i}] got=$got ref=${refFrame10Mid[i]}")
        }
        val melMean = mel.average().toFloat()
        assertTrue(abs(melMean - 0.439904f) < 5e-3f, "melMean got=$melMean ref=0.439904")

        val dsp = AudioDsp.extractDsp48(wave)
        assertEquals(48, dsp.size)
        assertTrue(dsp.all { it.isFinite() })
        assertTrue(abs(dsp[0] - 0.190401f) < 2e-3f, "rms mean got=${dsp[0]}")
        assertTrue(abs(dsp[7] - 0.074705f) < 3e-3f, "centroid got=${dsp[7]}")
        assertTrue(abs(AudioDsp.heuristicArousal(dsp) - 0.402394f) < 1e-2f, "arousal got=${AudioDsp.heuristicArousal(dsp)}")
    }

    @Test
    fun streamingAggregatorDedupsOverlapsAndRespectsPrecedence() {
        val agg = StreamingMoodAggregator(totalDurationMs = 10_000L)
        agg.addWindow(0L, 3_000L, 0.25f, 0.4f)
        agg.addWindow(1_500L, 4_500L, 0.30f, 0.4f)
        // Duplicate window after backward seek must not double-count coverage.
        agg.addWindow(0L, 3_000L, 0.90f, 0.9f)
        assertEquals(4_500L, agg.uniqueCoveredMs())

        val rec = agg.buildRecord("t1", "mel96-v1", "bb", "hd", "cal", 1_000L)
        assertTrue(abs(rec.coverage - 0.45f) < 1e-4f)
        assertEquals(ThemeClass.CALM, rec.theme)
        assertEquals(MoodSource.AUDIO, rec.source)

        // Short track below minimum coverage -> UNKNOWN.
        val low = StreamingMoodAggregator(totalDurationMs = 30_000L).apply {
            addWindow(0L, 2_000L, 0.9f)
        }.buildRecord("t2", "mel96-v1", "bb", "hd", "cal", 1_000L)
        assertEquals(MoodSource.UNKNOWN, low.source)

        // Precedence: CORRECTION > CURATED > AUDIO.
        val curated = listOf(TrackCuratedLabel(trackId = "t1", moodCategoryId = "Sleep", playlistId = "PL", theme = ThemeClass.CALM, firstSeenUtcMs = 0L, lastSeenUtcMs = 0L))
        assertEquals(ThemeClass.ENERGY to MoodSource.CORRECTION, StreamingMoodAggregator.resolveEffectiveTheme(ThemeClass.ENERGY, curated, rec))
        assertEquals(ThemeClass.CALM to MoodSource.CURATED, StreamingMoodAggregator.resolveEffectiveTheme(null, curated, rec))
        assertEquals(ThemeClass.CALM to MoodSource.AUDIO, StreamingMoodAggregator.resolveEffectiveTheme(null, emptyList(), rec))
    }
}
