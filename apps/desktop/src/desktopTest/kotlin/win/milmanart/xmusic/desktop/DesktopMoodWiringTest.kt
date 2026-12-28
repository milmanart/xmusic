package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.personalization.HomeFilterRanker
import win.milmanart.xmusic.personalization.HomeRecommendationUi
import win.milmanart.xmusic.personalization.MoodPriorV2
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopMoodWiringTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-mood-wiring-test-")
    private fun delete(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 4_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            delay(15)
        }
        return condition()
    }

    private suspend fun withService(
        dir: Path,
        block: suspend (DesktopPersonalizationService) -> Unit,
    ) {
        val prefs = FilePrefs(dir.resolve("prefs.json"))
        val svc = DesktopPersonalizationService(profileDir = dir, prefs = prefs, connectProvider = { null })
        svc.start()
        try {
            block(svc)
        } finally {
            svc.closeAndDrain()
        }
    }

    @Test
    fun localDesktopIdAndFocusReachRanker() = runBlocking {
        val prevLang = Lang.current
        Lang.set("en")
        val dir = tempDir()
        try {
            withService(dir) { svc ->
                svc.onHomeForeground()
                svc.awaitIdle()
                assertTrue(awaitTrue { svc.home.value.ui.value.predictionId != null })
                val home = svc.home.value
                val generation = svc.status.value.generation
                val rec = home.ui.value
                val normal = svc.desktopMood(home, generation, focusMode = false)
                val focused = svc.desktopMood(home, generation, focusMode = true)
                assertNotNull(normal)
                assertNotNull(focused)
                assertEquals(MoodPriorV2.MOOD_KEYS, normal.keys.toList())
                assertEquals(MoodPriorV2.MOOD_KEYS, focused.keys.toList())
                assertTrue(abs(normal.values.sum() - 1.0) < 1e-9)
                assertTrue(abs(focused.values.sum() - 1.0) < 1e-9)
                // The service uses local-desktop + the live Focus flag, not the mobile fallback.
                val expectedNormal = DesktopMoodScorer.scoreMoodProbs(svc.store, "local-desktop", focusMode = false)
                assertEquals(expectedNormal.keys, normal.keys)
                assertTrue(focused.getValue("focus") > normal.getValue("focus"), "Focus flag must reach the scorer")
                assertEquals(
                    normal.getValue("commute"),
                    DesktopMoodScorer.scoreMoodProbs(svc.store, "local-desktop", focusMode = false).getValue("commute"),
                    "desktop scoring keeps the PC commute prior",
                )

                // Enrichment changes only moodProbs: same predictionId, themeProbs, candidate and fields.
                val enriched = DesktopMoodScorer.applyToRecommendation(rec, focused)
                assertEquals(rec.predictionId, enriched.predictionId)
                assertEquals(rec.copy(moodProbs = focused), enriched)
                assertFalse(rec.themeProbs != enriched.themeProbs)
                // The ranker consumes the replaced mood map while keeping the same predictionId.
                val knownProbs = MoodPriorV2.MOOD_KEYS.associateWith { 0.01 } + mapOf("focus" to 0.9)
                val direct = DesktopMoodScorer.applyToRecommendation(rec, knownProbs)
                assertEquals(rec.predictionId, direct.predictionId)
                val ranked = HomeFilterRanker.rank(listOf("Focus", "Sleep", "Workout", "Party", "Podcasts"), direct)
                assertEquals("Focus", ranked.first().title, "enriched desktop mood drives the Home filter ranker")
                assertEquals("Podcasts", ranked.last().title, "podcasts stay pinned last")
                val baseOrder = HomeFilterRanker.rank(listOf("Focus", "Sleep", "Workout", "Party", "Podcasts"), rec.copy(moodProbs = mapOf("sleep" to 1.0)))
                assertEquals("Sleep", baseOrder.first().title)
                assertEquals(direct.predictionId, rec.predictionId)
                val actualRanked = HomeFilterRanker.rank(listOf("Focus", "Sleep", "Workout", "Party"), enriched)
                assertEquals(4, actualRanked.size)
            }
        } finally {
            Lang.set(prevLang)
            delete(dir)
        }
    }

    @Test
    fun lateResultDroppedAfterEraseToggleOrRebind() = runBlocking {
        val dir = tempDir()
        try {
            withService(dir) { svc ->
                svc.onHomeForeground()
                svc.awaitIdle()
                assertTrue(awaitTrue { svc.home.value.ui.value.predictionId != null })
                val oldHome = svc.home.value
                val oldGen = svc.status.value.generation
                assertNotNull(svc.desktopMood(oldHome, oldGen, false))

                // Erase rotates the boundary and generation: a request captured for the old boundary is dropped.
                val newGen = svc.requestErase().await().getOrThrow()
                svc.awaitIdle()
                assertTrue(newGen != oldGen)
                assertNull(svc.desktopMood(oldHome, oldGen, false), "old home/generation after erase must be dropped")
                assertNull(svc.desktopMood(oldHome, newGen, false), "old home reference after erase must be dropped")
                val afterErase = svc.home.value
                val genAfterErase = svc.status.value.generation

                // Toggling history rotates the boundary again: the previous coordinator is rejected.
                svc.requestHistory(false).await().getOrThrow()
                svc.awaitIdle()
                assertNull(svc.desktopMood(afterErase, genAfterErase, false), "toggle off rotates boundary")
                val disabledHome = svc.home.value
                val genDisabled = svc.status.value.generation
                assertNull(svc.desktopMood(disabledHome, genDisabled, false), "disabled history never reads mood")
                svc.requestHistory(true).await().getOrThrow()
                svc.awaitIdle()
                svc.onHomeForeground()
                svc.awaitIdle()
                assertNull(svc.desktopMood(disabledHome, genDisabled, false), "toggle on rotates boundary again")
                assertTrue(awaitTrue { svc.home.value.ui.value.predictionId != null })
                val rebornHome = svc.home.value
                val rebornGen = svc.status.value.generation
                assertNotNull(svc.desktopMood(rebornHome, rebornGen, false), "fresh boundary is readable again")
                // A wrong generation for the live home is rejected.
                assertNull(svc.desktopMood(rebornHome, rebornGen + 99L, false))
            }
        } finally {
            delete(dir)
        }
    }

    @Test
    fun readerCompletesBeforeSqliteClose() = runBlocking {
        val dir = tempDir()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            val svc = DesktopPersonalizationService(profileDir = dir, prefs = prefs, connectProvider = { null })
            svc.start()
            try {
                svc.onHomeForeground()
                svc.awaitIdle()
                assertTrue(awaitTrue { svc.home.value.ui.value.predictionId != null })
                val home = svc.home.value
                val gen = svc.status.value.generation
                // Hold the FIFO writer so desktopMood stays in flight with a registered reader lease.
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                svc.launch {
                    entered.complete(Unit)
                    release.await()
                }
                withTimeout(3_000) { entered.await() }
                val mood = async(Dispatchers.Default) { svc.desktopMood(home, gen, false) }
                delay(80)
                val closing = async(Dispatchers.Default) { svc.closeAndDrain() }
                delay(80)
                assertFalse(closing.isCompleted, "close must wait for the in-flight reader lease")
                release.complete(Unit)
                val moodResult = withTimeout(3_000) { mood.await() }
                assertNull(moodResult, "reader crossing the closing gate returns null")
                val closedResult = withTimeout(5_000) { closing.await() }
                assertTrue(closedResult, "close completes after the reader releases its lease")
                assertFalse(svc.isPersistent)
                // No store access after the close/drain boundary.
                assertNull(svc.desktopMood(home, gen, false))
            } finally {
                svc.closeAndDrain()
            }
        } finally {
            delete(dir)
        }
    }

    @Test
    fun disabledHistorySkipsMoodRead() = runBlocking {
        val dir = tempDir()
        try {
            withService(dir) { svc ->
                svc.onHomeForeground()
                svc.awaitIdle()
                svc.requestHistory(false).await().getOrThrow()
                svc.awaitIdle()
                assertFalse(svc.historyEnabled())
                val home = svc.home.value
                val gen = svc.status.value.generation
                assertNull(svc.desktopMood(home, gen, false), "disabled history must skip the mood read")
                // Re-enabling and opening a fresh session restores the read path.
                svc.requestHistory(true).await().getOrThrow()
                svc.awaitIdle()
                svc.onHomeForeground()
                svc.awaitIdle()
                assertTrue(awaitTrue { svc.home.value.ui.value.predictionId != null })
                assertNotNull(svc.desktopMood(svc.home.value, svc.status.value.generation, false))
            }
        } finally {
            delete(dir)
        }
    }
}
