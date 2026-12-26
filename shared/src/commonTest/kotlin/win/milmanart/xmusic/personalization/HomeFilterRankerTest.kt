package win.milmanart.xmusic.personalization

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HomeFilterRankerTest {
    @Test
    fun podcastsAlwaysPinnedLastBeforeAndAfterPrediction() {
        val en = listOf("Podcasts", "Relax", "Energize", "Party", "Workout")
        val beforeEn = HomeFilterRanker.rank(en, rec = null)
        assertEquals("Podcasts", beforeEn.last().title)
        assertTrue(beforeEn.last().isPodcast)
        assertEquals(0.0, beforeEn.last().probability)
        assertEquals(0f, beforeEn.last().gradient)
        assertEquals(listOf("Relax", "Energize", "Party", "Workout", "Podcasts"), beforeEn.map { it.title })

        val ru = listOf("Отдых", "Подкасты", "Бодрость", "Тренировка")
        val rec = HomeRecommendationUi(
            ready = true,
            sessionId = "s1",
            themeProbs = mapOf(
                ThemeClass.CALM.name to 0.70,
                ThemeClass.ENERGY.name to 0.15,
                ThemeClass.NEUTRAL.name to 0.15,
            ),
            localHour = 23,
            dayOfWeek = 3,
            lightBucket = LightBucket.DARK,
        )
        val afterRu = HomeFilterRanker.rank(ru, rec)
        assertEquals("Подкасты", afterRu.last().title)
        assertTrue(afterRu.last().isPodcast)
        assertEquals(0.0, afterRu.last().probability)
        assertEquals(0f, afterRu.last().gradient)
        assertTrue(afterRu.dropLast(1).none { it.isPodcast })
    }

    @Test
    fun calmNightContextPrioritizesRelaxAndSleepWithMonotonicGradient() {
        val titles = listOf("Podcasts", "Workout", "Energize", "Party", "Relax", "Sleep", "Focus")
        val rec = HomeRecommendationUi(
            ready = true,
            sessionId = "night-1",
            themeProbs = mapOf(
                ThemeClass.CALM.name to 0.72,
                ThemeClass.ENERGY.name to 0.10,
                ThemeClass.NEUTRAL.name to 0.18,
            ),
            localHour = 23,
            dayOfWeek = 2,
            isWeekend = false,
            lightBucket = LightBucket.DARK,
            dnd = DndState.RESTRICTED,
            charging = ChargingState.CHARGING,
        )
        val ranked = HomeFilterRanker.rank(titles, rec)
        assertEquals("Podcasts", ranked.last().title)
        val regular = ranked.dropLast(1)
        assertTrue(regular[0].title in setOf("Relax", "Sleep"))
        assertTrue(regular[1].title in setOf("Relax", "Sleep"))
        assertTrue(regular.indexOfFirst { it.title == "Sleep" } < regular.indexOfFirst { it.title == "Workout" })
        assertTrue(regular.indexOfFirst { it.title == "Relax" } < regular.indexOfFirst { it.title == "Energize" })
        assertTrue(regular.indexOfFirst { it.title == "Relax" } < regular.indexOfFirst { it.title == "Party" })

        val probSum = regular.sumOf { it.probability }
        assertTrue(abs(probSum - 1.0) < 1e-6, "expected sum=1.0, got $probSum")
        for (i in 0 until regular.size - 1) {
            assertTrue(regular[i].probability >= regular[i + 1].probability)
            assertTrue(regular[i].gradient >= regular[i + 1].gradient)
        }
        assertTrue(regular.first().gradient > 0f)
        assertEquals(0f, regular.last().gradient)
    }

    @Test
    fun energyMorningContextPrioritizesEnergizeAndWorkout() {
        val titles = listOf("Podcasts", "Sleep", "Relax", "Focus", "Energize", "Workout", "Party")
        val rec = HomeRecommendationUi(
            ready = true,
            sessionId = "morning-1",
            themeProbs = mapOf(
                ThemeClass.CALM.name to 0.10,
                ThemeClass.ENERGY.name to 0.75,
                ThemeClass.NEUTRAL.name to 0.15,
            ),
            localHour = 8,
            dayOfWeek = 1,
            isWeekend = false,
            motion = MotionClass.MOVING,
            lightBucket = LightBucket.BRIGHT,
            audioRoute = AudioRoute.WIRED_HEADSET,
        )
        val ranked = HomeFilterRanker.rank(titles, rec)
        assertEquals("Podcasts", ranked.last().title)
        val regular = ranked.dropLast(1)
        assertTrue(regular[0].title in setOf("Energize", "Workout"))
        assertTrue(regular[1].title in setOf("Energize", "Workout"))
        assertEquals("Sleep", regular.last().title)
    }

    @Test
    fun russianMoodFiltersRankConsistentlyAndHabitsTransferAcrossLanguages() {
        val store = InMemoryPersonalizationStore()
        val baseMs = 1_765_500_000_000L
        val snap = ContextSnapshot(
            snapshotId = "snap_1",
            capturedUtcMs = baseMs,
            tzOffsetMin = 60,
            localDate = "2026-12-20",
            localHour = 14,
            localMinute = 0,
            dayOfWeek = 2,
            isWeekend = false,
            month = 12,
            season = Season.WINTER,
        )
        store.saveSnapshot(snap)
        for (i in 0 until 6) {
            store.saveChoice(
                ChoiceRecord(
                    choiceId = "ch_w_$i",
                    sessionId = "sess_$i",
                    playbackSessionId = "ps_$i",
                    playbackEpoch = 1L,
                    snapshotId = snap.snapshotId,
                    createdUtcMs = baseMs + i * 60_000L,
                    origin = ChoiceOrigin.PHONE_LOCAL,
                    source = ChoiceSource.HOME_SHELF,
                    trackId = "t_$i",
                    moodCategoryId = "Тренировка",
                    qualificationStatus = QualificationStatus.QUALIFIED,
                    qualifiedUtcMs = baseMs + i * 60_000L + 30_000L,
                    effectiveWeight = 1.0,
                    resolvedTheme = ThemeClass.ENERGY,
                ),
            )
        }
        val habits = store.habitSnapshotBefore(baseMs + 3_600_000L, snap.cellKey)
        assertTrue((habits.moodCategoryCounts["workout"] ?: 0.0) > 5.0)
        assertTrue((habits.moodCategoryCellCounts["workout"] ?: 0.0) > 5.0)

        // Neutral themeProbs so personal habit drives the English "Workout" chip to the top.
        val enTitles = listOf("Relax", "Workout", "Energize", "Podcasts")
        val recEn = HomeRecommendationUi(
            ready = true,
            sessionId = "cross-lang",
            themeProbs = mapOf(
                ThemeClass.CALM.name to 1.0 / 3.0,
                ThemeClass.ENERGY.name to 1.0 / 3.0,
                ThemeClass.NEUTRAL.name to 1.0 / 3.0,
            ),
            localHour = 14,
            dayOfWeek = 2,
            isWeekend = false,
            moodCategoryCounts = habits.moodCategoryCounts,
            moodCategoryCellCounts = habits.moodCategoryCellCounts,
        )
        val rankedEn = HomeFilterRanker.rank(enTitles, recEn)
        assertEquals("Workout", rankedEn.first().title)
        assertEquals("Podcasts", rankedEn.last().title)

        // Verify Russian labels map cleanly and keep Podcasts last.
        val ruTitles = listOf("Подкасты", "Отдых", "Сон", "Бодрость", "Тренировка", "Вечеринка", "Концентрация")
        val rankedRu = HomeFilterRanker.rank(ruTitles, recEn)
        assertEquals("Тренировка", rankedRu.first().title)
        assertEquals("Подкасты", rankedRu.last().title)
        assertEquals(ThemeClass.CALM, CandidateGenerator.moodThemeHint("Концентрация"))
        assertEquals(ThemeClass.ENERGY, CandidateGenerator.moodThemeHint("Хорошее настроение"))
        assertEquals(ThemeClass.ENERGY, CandidateGenerator.moodThemeHint("Позитив"))
    }

    @Test
    fun directPredictionScoresTheWholeRowWithoutPromotingUnknowns() {
        val titles = listOf("Подкасты", "Тренировка", "Новая категория", "Бодрость",
            "Концентрация", "Сон", "Отдых", "Хорошее настроение", "Вечеринка")
        val probs = mapOf("focus" to 0.30, "energize" to 0.18, "feel_good" to 0.16, "relax" to 0.12,
            "workout" to 0.06, "party" to 0.01, "sleep" to 0.002)
        val rec = HomeRecommendationUi(ready = true, moodProbs = probs)
        val ranked = HomeFilterRanker.rank(titles, rec)

        assertEquals(listOf(4, 6, 3, 7, 1, 8, 5, 2, 0), ranked.map { it.index })
        assertTrue(ranked.zipWithNext().all { (a, b) -> a.relevance >= b.relevance && a.gradient >= b.gradient })
        assertTrue(ranked[1].probability < ranked[2].probability)
        assertEquals(0.0, ranked[7].probability)

        val strongerHabit = HomeFilterRanker.rank(titles, rec.copy(moodProbs = probs + ("workout" to 0.26)))
        assertEquals(listOf("focus", "workout", "relax"), strongerHabit.take(3).map { it.canonicalKey })

        val tied = HomeFilterRanker.rank(titles, rec.copy(moodProbs = mapOf(
            "relax" to 0.4, "energize" to 0.4, "sleep" to 0.1, "workout" to 0.1,
        )))
        assertEquals(listOf("energize", "relax", "workout", "sleep"), tied.take(4).map { it.canonicalKey })
    }

    @Test
    fun stableOrderForTiesAndEmptyPredictions() {
        assertTrue(HomeFilterRanker.rank(emptyList(), null).isEmpty())

        val onlyPodcasts = HomeFilterRanker.rank(listOf("Podcasts", "Подкасты"), rec = null)
        assertEquals(listOf("Podcasts", "Подкасты"), onlyPodcasts.map { it.title })
        assertTrue(onlyPodcasts.all { it.isPodcast && it.gradient == 0f && it.probability == 0.0 })

        val unknown = listOf("Alpha", "Beta", "Gamma")
        val tieRec = HomeRecommendationUi(
            ready = true,
            sessionId = "tie",
            themeProbs = mapOf(
                ThemeClass.CALM.name to 1.0 / 3.0,
                ThemeClass.ENERGY.name to 1.0 / 3.0,
                ThemeClass.NEUTRAL.name to 1.0 / 3.0,
            ),
        )
        val rankedTie = HomeFilterRanker.rank(unknown, tieRec)
        assertEquals(unknown, rankedTie.map { it.title })
        assertFalse(rankedTie.any { it.isPodcast })
        assertTrue(rankedTie.all { it.gradient == 0f })
    }
}
