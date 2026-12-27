package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.personalization.HomeRecommendationUi
import win.milmanart.xmusic.personalization.MoodPriorV2
import win.milmanart.xmusic.personalization.PersonalizationStore
import win.milmanart.xmusic.personalization.localCalendarOf
import java.util.TimeZone

/** Local timezone offset in minutes for the desktop JVM (not exposed by the shared `Platform` expect object). */
private fun Platform.tzOffsetMinutes(): Int =
    TimeZone.getDefault().getOffset(Platform.nowMs()) / 60_000

/**
 * Desktop (PC) mood scoring without touching the shared copy-mode `MoodPriorV2`/`HomeSessionCoordinator` files:
 * scores the ten mood classes with `deviceKind = "desktop"` (no mobile commute bias, stronger workday focus prior)
 * and the live Focus mode boost, then injects the result into [HomeRecommendationUi.moodProbs] for
 * `HomeFilterRanker`.
 */
object DesktopMoodScorer {
    suspend fun scoreMoodProbs(
        store: PersonalizationStore,
        ownDeviceId: String?,
        focusMode: Boolean,
        nowUtcMs: Long = Platform.nowMs(),
        tzOffsetMin: Int = Platform.tzOffsetMinutes(),
    ): Map<String, Double> {
        val ownId = ownDeviceId?.takeIf { it.isNotBlank() } ?: "local-desktop"
        val buckets = try {
            store.mergedPreferenceBuckets(nowUtcMs, ownId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyMap()
        }
        val merged = MoodPriorV2.mergeAccountBuckets(buckets, ownId, nowUtcMs)
        val cal = localCalendarOf(nowUtcMs, tzOffsetMin)
        return MoodPriorV2.scoreBase(
            localHour = cal.localHour,
            dayOfWeek = cal.dayOfWeek,
            isWeekend = cal.isWeekend,
            month = cal.month,
            deviceKind = "desktop",
            focusMode = focusMode,
            cGlobal = merged.cGlobal,
            cHours = merged.cHours,
            cMonths = merged.cMonths,
            cImpressions = merged.cImpressions,
        )
    }

    /** Replaces `moodProbs` with [desktopProbs] when non-empty, preserving every other recommendation field. */
    fun applyToRecommendation(rec: HomeRecommendationUi, desktopProbs: Map<String, Double>): HomeRecommendationUi =
        if (desktopProbs.isEmpty()) rec else rec.copy(moodProbs = desktopProbs)
}
