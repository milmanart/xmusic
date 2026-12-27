package win.milmanart.xmusic.desktop

import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.personalization.AudioRoute
import win.milmanart.xmusic.personalization.ChargingState
import win.milmanart.xmusic.personalization.DndState
import win.milmanart.xmusic.personalization.HomeRecommendationUi
import win.milmanart.xmusic.personalization.InMemoryPersonalizationStore
import win.milmanart.xmusic.personalization.LightBucket
import win.milmanart.xmusic.personalization.MoodPriorV2
import win.milmanart.xmusic.personalization.MotionClass
import win.milmanart.xmusic.personalization.localCalendarOf
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopMoodScorerTest {
    private fun localToUtcMs(year: Int, month: Int, day: Int, hour: Int, minute: Int, tzOffsetMin: Int): Long =
        LocalDateTime.of(year, month, day, hour, minute).toInstant(ZoneOffset.UTC).toEpochMilli() -
            tzOffsetMin.toLong() * 60_000L

    private val mondayMorningUtc = localToUtcMs(2026, 12, 28, 9, 30, 0)

    @Test
    fun desktopModeBoostsFocusAndDropsMobileCommuteBias() {
        val store = InMemoryPersonalizationStore()
        val desktop = runBlocking {
            DesktopMoodScorer.scoreMoodProbs(
                store = store,
                ownDeviceId = null,
                focusMode = false,
                nowUtcMs = mondayMorningUtc,
                tzOffsetMin = 0,
            )
        }
        assertEquals(MoodPriorV2.MOOD_KEYS, desktop.keys.toList())
        assertTrue(abs(desktop.values.sum() - 1.0) < 1e-9, "mood probabilities must sum to 1")

        val cal = localCalendarOf(mondayMorningUtc, 0)
        assertEquals(9, cal.localHour)
        assertEquals(1, cal.dayOfWeek, "2026-12-28 must be a Monday")
        val mobile = MoodPriorV2.scoreBase(
            localHour = cal.localHour,
            dayOfWeek = cal.dayOfWeek,
            isWeekend = cal.isWeekend,
            month = cal.month,
            deviceKind = "mobile",
            focusMode = false,
        )
        assertTrue(
            desktop.getValue("focus") > mobile.getValue("focus"),
            "desktop workday focus prior must beat mobile: desktop=${desktop["focus"]} mobile=${mobile["focus"]}",
        )
        assertTrue(
            desktop.getValue("commute") < mobile.getValue("commute"),
            "desktop mode must drop the mobile commute bias: desktop=${desktop["commute"]} mobile=${mobile["commute"]}",
        )
    }

    @Test
    fun focusModeAddsExtraFocusProbability() {
        val store = InMemoryPersonalizationStore()
        val normal = runBlocking {
            DesktopMoodScorer.scoreMoodProbs(store, "pc-1", focusMode = false, nowUtcMs = mondayMorningUtc, tzOffsetMin = 0)
        }
        val focused = runBlocking {
            DesktopMoodScorer.scoreMoodProbs(store, "pc-1", focusMode = true, nowUtcMs = mondayMorningUtc, tzOffsetMin = 0)
        }
        assertTrue(
            focused.getValue("focus") > normal.getValue("focus"),
            "focusMode must raise the focus probability: normal=${normal["focus"]} focused=${focused["focus"]}",
        )
        assertTrue(abs(focused.values.sum() - 1.0) < 1e-9)
    }

    @Test
    fun applyToRecommendationUpdatesMoodProbsPreservingOtherFields() {
        val rec = HomeRecommendationUi(
            predictionId = "pred-1",
            reasonText = "Reason",
            dismissed = false,
            ready = true,
            sessionId = "session-1",
            themeProbs = mapOf("CALM" to 0.7, "ENERGY" to 0.3),
            localHour = 9,
            dayOfWeek = 1,
            isWeekend = false,
            motion = MotionClass.STILL,
            lightBucket = LightBucket.BRIGHT,
            audioRoute = AudioRoute.WIRED_HEADSET,
            dnd = DndState.NORMAL,
            charging = ChargingState.DISCHARGING,
            moodCategoryCounts = mapOf("focus" to 2.0),
            moodCategoryCellCounts = mapOf("focus" to 1.0),
            moodProbs = mapOf("sleep" to 1.0),
        )
        val desktopProbs = MoodPriorV2.MOOD_KEYS.associateWith { 0.1 }
        val updated = DesktopMoodScorer.applyToRecommendation(rec, desktopProbs)
        assertEquals(desktopProbs, updated.moodProbs)
        assertEquals(rec.copy(moodProbs = desktopProbs), updated)
        assertEquals(rec, rec.copy(moodProbs = desktopProbs).copy(moodProbs = rec.moodProbs))

        val untouched = DesktopMoodScorer.applyToRecommendation(rec, emptyMap())
        assertEquals(rec, untouched, "empty desktop probabilities must keep the original recommendation")
    }
}
