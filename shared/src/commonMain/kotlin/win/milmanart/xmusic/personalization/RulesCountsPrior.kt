package win.milmanart.xmusic.personalization

import kotlin.math.max

/** Maps cached user playlists and YouTube Moods playlists into a deterministic candidate list. */
object CandidateGenerator {
    const val VERSION = "cand-v3"

    fun canonicalPlaylistId(id: String): String = id.trim().removePrefix("VL")

    fun candidateId(kind: CandidateKind, playlistId: String): String {
        val prefix = when (kind) {
            CandidateKind.OWN_PLAYLIST -> "own"
            CandidateKind.CURATED_MOOD -> "curated"
        }
        return "$prefix:${canonicalPlaylistId(playlistId)}"
    }

    fun moodThemeHint(titleOrCategory: String): ThemeClass {
        val s = titleOrCategory.lowercase()
        return when {
            anyIn(s, "sleep", "chill", "relax", "calm", "сон", "спокой", "отдых", "релакс", "тихо", "концентр") -> ThemeClass.CALM
            anyIn(s, "energ", "workout", "party", "feel good", "трениров", "бодр", "энерг", "вечерин", "спорт", "хорошее настроение", "позитив") -> ThemeClass.ENERGY
            else -> ThemeClass.NEUTRAL
        }
    }

    /** Merges candidate lists by canonical playlistId; an own playlist wins over a curated copy of the same playlist. */
    fun merge(
        existing: List<RecommendationCandidate>,
        incoming: List<RecommendationCandidate>,
        maxCandidates: Int = 40,
    ): List<RecommendationCandidate> {
        val merged = LinkedHashMap<String, RecommendationCandidate>()
        for (c in existing + incoming) {
            val canonical = canonicalPlaylistId(c.playlistId)
            if (canonical.isBlank() || c.title.isBlank()) continue
            val cid = candidateId(c.kind, canonical)
            val normalized = c.copy(candidateId = cid, playlistId = canonical)
            val prev = merged[canonical]
            if (prev == null || (prev.kind == CandidateKind.CURATED_MOOD && c.kind == CandidateKind.OWN_PLAYLIST)) {
                merged[canonical] = normalized
            } else if (prev.thumb.isNullOrBlank() && !c.thumb.isNullOrBlank()) {
                merged[canonical] = prev.copy(thumb = c.thumb, subtitle = prev.subtitle.ifBlank { c.subtitle })
            }
        }
        return merged.values.toList().takeLast(maxCandidates.coerceAtLeast(1))
    }

    fun generate(
        ownPlaylists: List<RecommendationCandidate>,
        curatedPlaylists: List<RecommendationCandidate>,
        habits: HabitSnapshot,
        maxCandidates: Int = 12,
    ): List<RecommendationCandidate> {
        val merged = LinkedHashMap<String, RecommendationCandidate>()
        for (c in ownPlaylists + curatedPlaylists) {
            val canonical = canonicalPlaylistId(c.playlistId)
            if (canonical.isBlank() || c.title.isBlank()) continue
            val cid = candidateId(c.kind, canonical)
            // Canonical playlist ID unifies copies discovered through Home, Library, or Moods.
            val prev = merged[canonical]
            if (prev == null || (prev.kind == CandidateKind.CURATED_MOOD && c.kind == CandidateKind.OWN_PLAYLIST)) {
                merged[canonical] = c.copy(candidateId = cid, playlistId = canonical)
            }
        }
        return merged.values.map { c ->
            val canonical = c.playlistId
            val historical = habits.candidateCounts
                .filterKeys { it == c.candidateId || canonicalPlaylistId(it.substringAfter(':', it)) == canonical }
                .values.maxOrNull() ?: 0.0
            c.copy(recentPlayCount = max(historical, c.recentPlayCount))
        }
            .sortedWith(compareByDescending<RecommendationCandidate> { it.recentPlayCount }.thenBy { it.candidateId })
            .take(maxCandidates)
    }

    private fun anyIn(s: String, vararg tokens: String): Boolean = tokens.any { it in s }
}

data class RulesOutput(
    val themeProbs: Map<String, Double>,
    val candidatePriors: List<Double>,
    val topTheme: ThemeClass,
    val topProb: Double,
    val margin: Double,
    val abstained: Boolean,
    val abstainReason: String?,
    val reasonText: String,
)

/**
 * Rules + decayed Bayesian cell counts prior and abstain policy.
 * NONE is a reject threshold (abstain), never a trained output class.
 */
object RulesCountsPrior {
    const val VERSION = "rules-v3"
    const val MIN_TOP_PROB = 0.45
    const val MIN_MARGIN = 0.15

    fun score(
        snapshot: ContextSnapshot,
        habits: HabitSnapshot,
        candidates: List<RecommendationCandidate>,
        moodProbs: Map<String, Double> = emptyMap(),
    ): RulesOutput {
        // Base weights (NONE reject weight = 2.0 so weak evidence abstains).
        var calm = 1.0
        var energy = 1.0
        val neutralBase = 2.0
        val reasons = mutableListOf<String>()

        val h = snapshot.localHour
        val isNight = h >= 22 || h < 6
        val isLateEvening = h in 20..21
        val isMorning = h in 6..10
        val isDay = h in 11..18
        val isHeadset = snapshot.audioRoute == AudioRoute.WIRED_HEADSET ||
            snapshot.audioRoute == AudioRoute.BLUETOOTH_A2DP ||
            snapshot.audioRoute == AudioRoute.USB_AUDIO

        // Cold-start Energy rules (no motion required).
        if (!snapshot.isWeekend && isMorning) {
            energy += 1.6
            reasons += "weekday_morning"
        }
        if (snapshot.lightBucket == LightBucket.BRIGHT && (isMorning || isDay)) {
            energy += 1.5
            reasons += "bright_day"
        }
        if (isHeadset && (isMorning || isDay)) {
            energy += 1.0
            reasons += "headset_day"
        }
        if (snapshot.motion == MotionClass.MOVING || snapshot.motion == MotionClass.VIGOROUS) {
            energy += 2.0
            reasons += "moving"
        }

        // Calm rules (time, light, DND, next alarm, pose, night charging).
        if (isNight || isLateEvening) {
            calm += if (isNight) 1.8 else 1.0
            reasons += if (isNight) "night" else "evening"
        }
        if (snapshot.lightBucket == LightBucket.DARK || snapshot.lightBucket == LightBucket.DIM) {
            calm += if (snapshot.lightBucket == LightBucket.DARK) 1.5 else 0.7
            reasons += "low_light"
        }
        if (snapshot.dnd == DndState.RESTRICTED) {
            calm += 1.8
            reasons += "dnd"
        }
        val alarmMin = snapshot.minutesToNextAlarm
        if (!snapshot.alarmMissing && alarmMin != null && alarmMin in 1..540 && h >= 21) {
            calm += 1.2
            reasons += "alarm_soon"
        }
        if ((snapshot.pose == PoseClass.FACE_DOWN_OVERHEAD ||
                snapshot.pose == PoseClass.SIDE_LEFT ||
                snapshot.pose == PoseClass.SIDE_RIGHT) &&
            (snapshot.lightBucket == LightBucket.DARK || snapshot.lightBucket == LightBucket.DIM)
        ) {
            calm += 1.1
            reasons += "resting_pose"
        }
        if (snapshot.charging == ChargingState.CHARGING && isNight) {
            calm += 0.8
            reasons += "night_charging"
        }

        // Normalize rule probabilities across CALM / ENERGY / NEUTRAL(reject).
        val rSum = calm + energy + neutralBase
        val rCalm = calm / rSum
        val rEnergy = energy / rSum
        val rNeutral = neutralBase / rSum

        // Bayesian cell counts with backoff to global shares P and w = n / (n + 20).
        val pCalm = habits.globalThemeShares[ThemeClass.CALM.name] ?: (1.0 / 3.0)
        val pEnergy = habits.globalThemeShares[ThemeClass.ENERGY.name] ?: (1.0 / 3.0)
        val pNeutral = habits.globalThemeShares[ThemeClass.NEUTRAL.name] ?: (1.0 / 3.0)
        val n = max(0.0, habits.cellTotalWeight)
        val hCalm = ((habits.cellThemeCounts[ThemeClass.CALM.name] ?: 0.0) + 10.0 * pCalm) / (n + 10.0)
        val hEnergy = ((habits.cellThemeCounts[ThemeClass.ENERGY.name] ?: 0.0) + 10.0 * pEnergy) / (n + 10.0)
        val hNeutral = ((habits.cellThemeCounts[ThemeClass.NEUTRAL.name] ?: 0.0) + 10.0 * pNeutral) / (n + 10.0)
        val w = n / (n + 20.0)

        val bCalm = (1.0 - w) * rCalm + w * hCalm
        val bEnergy = (1.0 - w) * rEnergy + w * hEnergy
        val bNeutral = (1.0 - w) * rNeutral + w * hNeutral
        val bSum = (bCalm + bEnergy + bNeutral).coerceAtLeast(1e-9)
        val themeMap = mapOf(
            ThemeClass.CALM.name to bCalm / bSum,
            ThemeClass.ENERGY.name to bEnergy / bSum,
            ThemeClass.NEUTRAL.name to bNeutral / bSum,
        )

        val ranked = themeMap.entries.sortedByDescending { it.value }
        val topTheme = ThemeClass.valueOf(ranked[0].key)
        val topProb = ranked[0].value
        val secondProb = ranked.getOrNull(1)?.value ?: 0.0
        val margin = topProb - secondProb

        val abstainReason = when {
            candidates.isEmpty() -> "no_candidates"
            topTheme == ThemeClass.NEUTRAL -> "neutral_top"
            topProb < MIN_TOP_PROB -> "low_confidence"
            margin < MIN_MARGIN -> "low_margin"
            else -> null
        }

        // A per-playlist time-of-day share, with backoff to global taste and a nonzero prior.
        val keys = candidates.map { candidateHistoryKey(it.playlistId, it.candidateId) ?: it.candidateId }
        val global = keys.map { max(0.0, habits.candidateCounts[it] ?: 0.0) }
        val cell = keys.map { max(0.0, habits.candidateCellCounts["${snapshot.cellKey}|$it"] ?: 0.0) }
        val globalTotal = global.sum() + candidates.size
        val cellTotal = cell.sum()
        val rawCands = DoubleArray(candidates.size) { i ->
            val candidate = candidates[i]
            val moodKey = candidate.moodCategoryId?.let(HomeFilterRanker::canonicalMoodKey)
                ?: HomeFilterRanker.canonicalMoodKey(candidate.title)
            val tProb = moodKey?.let(moodProbs::get) ?: if (moodProbs.isEmpty()) {
                themeMap[candidate.themeHint.name] ?: (1.0 / 3.0)
            } else {
                val keysForTheme = when (candidate.themeHint) {
                    ThemeClass.CALM -> listOf("relax", "sleep", "focus")
                    ThemeClass.ENERGY -> listOf("energize", "workout", "party", "feel_good")
                    else -> MoodPriorV2.MOOD_KEYS
                }
                keysForTheme.map { moodProbs[it] ?: 0.1 }.average()
            }
            val globalShare = (global[i] + 1.0) / globalTotal
            val cellShare = (cell[i] + 5.0 * globalShare) / (cellTotal + 5.0)
            max(1e-6, tProb * cellShare)
        }
        val cSum = rawCands.sum().coerceAtLeast(1e-9)
        val candPriors = rawCands.map { it / cSum }

        return RulesOutput(
            themeProbs = themeMap,
            candidatePriors = candPriors,
            topTheme = topTheme,
            topProb = topProb,
            margin = margin,
            abstained = abstainReason != null,
            abstainReason = abstainReason,
            reasonText = reasons.joinToString("+").ifBlank { "default" },
        )
    }
}
