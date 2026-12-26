package win.milmanart.xmusic.personalization

import kotlin.math.ln
import kotlin.math.max

data class RankedFilterEntry(
    val index: Int,
    val title: String,
    val canonicalKey: String?,
    val probability: Double,
    val gradient: Float,
    val isPodcast: Boolean,
    val theme: ThemeClass,
    val relevance: Double = 0.0,
)

/**
 * Ranks native YouTube Music Home filter chips right after "All":
 * - Podcasts are always pinned to the very end (plain muted style, probability 0).
 * - The highest-probability moods lead. Remaining moods combine predicted probability and affinity to the leaders.
 * - Produces a normalized monochrome [RankedFilterEntry.gradient] (0..1) reflecting separation.
 */
object HomeFilterRanker {
    // Shared with the desktop ranker in personalization.py.
    private val closeMoodGroups = listOf(
        setOf("relax", "sleep"),
        setOf("relax", "focus"),
        setOf("relax", "sad", "romance"),
        setOf("energize", "workout"),
        setOf("energize", "party", "feel_good"),
        setOf("energize", "commute", "feel_good"),
    )
    private val relatedMoodGroups = listOf(
        setOf("sleep", "sad"),
        setOf("focus", "commute"),
        setOf("romance", "feel_good"),
        setOf("workout", "party", "commute"),
    )

    private fun moodAffinityWeight(key: String?, leaders: Set<String>): Double = when {
        key == null -> 0.5
        key in leaders || closeMoodGroups.any { key in it && it.any(leaders::contains) } -> 1.0
        relatedMoodGroups.any { key in it && it.any(leaders::contains) } -> 0.75
        else -> 0.5
    }

    fun isPodcast(title: String): Boolean {
        val s = title.lowercase()
        return "podcast" in s || "подкаст" in s
    }

    /** Language-independent canonical mood key so EN/RU habits share the same signal. */
    fun canonicalMoodKey(title: String): String? {
        val s = title.trim().lowercase()
        if (s in MoodPriorV2.MOOD_KEYS || s == "podcasts") return s
        return when {
            anyIn(s, "podcast", "подкаст") -> "podcasts"
            anyIn(s, "sleep", "сон", "тихо") -> "sleep"
            anyIn(s, "relax", "отдых", "спокой", "calm", "chill", "релакс") -> "relax"
            anyIn(s, "focus", "концентр", "фокус", "учёб", "учеб") -> "focus"
            anyIn(s, "workout", "трениров", "спорт") -> "workout"
            anyIn(s, "party", "вечерин") -> "party"
            anyIn(s, "feel good", "хорошее настроение", "позитив") -> "feel_good"
            anyIn(s, "energ", "энерг", "бодр") -> "energize"
            anyIn(s, "commute", "дорог", "поездк") -> "commute"
            anyIn(s, "romanc", "романт") -> "romance"
            anyIn(s, "sad", "груст") -> "sad"
            else -> null
        }
    }

    fun rank(titles: List<String>, rec: HomeRecommendationUi?): List<RankedFilterEntry> {
        if (titles.isEmpty()) return emptyList()
        val regular = ArrayList<IndexedValue<String>>()
        val podcasts = ArrayList<RankedFilterEntry>()
        for ((idx, title) in titles.withIndex()) {
            if (isPodcast(title)) {
                podcasts += RankedFilterEntry(
                    index = idx,
                    title = title,
                    canonicalKey = "podcasts",
                    probability = 0.0,
                    gradient = 0f,
                    isPodcast = true,
                    theme = ThemeClass.NEUTRAL,
                )
            } else {
                regular += IndexedValue(idx, title)
            }
        }
        if (regular.isEmpty()) return podcasts

        if (rec == null || !rec.ready || (rec.themeProbs.isEmpty() && rec.moodProbs.isEmpty())) {
            val uniform = 1.0 / regular.size
            val entries = regular.map { (idx, title) ->
                RankedFilterEntry(
                    index = idx,
                    title = title,
                    canonicalKey = canonicalMoodKey(title),
                    probability = uniform,
                    gradient = 0f,
                    isPodcast = false,
                    theme = CandidateGenerator.moodThemeHint(title),
                )
            }
            return entries + podcasts
        }

        if (rec.moodProbs.isNotEmpty()) {
            data class Mood(val index: Int, val title: String, val key: String?, val probability: Double)
            val moods = regular.map { (idx, title) ->
                val key = canonicalMoodKey(title)
                val p = key?.let(rec.moodProbs::get)?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
                Mood(idx, title, key, p)
            }
            val total = moods.sumOf { it.probability }.takeIf { it > 0.0 } ?: 1.0
            val top = moods.maxOf { it.probability }
            val leaders = moods.filter { it.probability > 0.0 && it.probability == top }
                .mapNotNull { it.key }.toSet()
            val ranked = moods
                .map { it to (it.probability / total * moodAffinityWeight(it.key, leaders)) }
                .sortedWith(compareByDescending<Pair<Mood, Double>> { it.second }
                    .thenByDescending { it.first.probability }.thenBy { it.first.index })
            val topScore = ranked.first().second
            val bottomScore = ranked.lastOrNull { it.second > 0.0 }?.second ?: 0.0
            return ranked.map { (mood, score) ->
                val gradient = if (score > 0.0 && topScore > 0.0) (score - bottomScore) / topScore else 0.0
                RankedFilterEntry(
                    index = mood.index,
                    title = mood.title,
                    canonicalKey = mood.key,
                    probability = mood.probability / total,
                    gradient = gradient.toFloat(),
                    isPodcast = false,
                    theme = CandidateGenerator.moodThemeHint(mood.title),
                    relevance = score,
                )
            } + podcasts
        }

        val rawCalm = (rec.themeProbs[ThemeClass.CALM.name] ?: (1.0 / 3.0)).coerceAtLeast(0.0)
        val rawEnergy = (rec.themeProbs[ThemeClass.ENERGY.name] ?: (1.0 / 3.0)).coerceAtLeast(0.0)
        val rawNeutral = (rec.themeProbs[ThemeClass.NEUTRAL.name] ?: (1.0 / 3.0)).coerceAtLeast(0.0)
        val tSum = (rawCalm + rawEnergy + rawNeutral).coerceAtLeast(1e-9)
        val pCalm = rawCalm / tSum
        val pEnergy = rawEnergy / tSum
        val pNeutral = rawNeutral / tSum

        val hour = rec.localHour
        val dow = rec.dayOfWeek
        val isNight = hour != null && (hour >= 22 || hour < 6)
        val isEvening = hour != null && hour in 19..23
        val isDay = hour != null && hour in 9..18
        val isMorning = hour != null && hour in 6..11
        val isLowLight = rec.lightBucket == LightBucket.DARK || rec.lightBucket == LightBucket.DIM
        val isMoving = rec.motion == MotionClass.MOVING || rec.motion == MotionClass.VIGOROUS
        val isHeadset = rec.audioRoute == AudioRoute.WIRED_HEADSET ||
            rec.audioRoute == AudioRoute.BLUETOOTH_A2DP ||
            rec.audioRoute == AudioRoute.USB_AUDIO

        data class Scored(
            val index: Int,
            val title: String,
            val key: String?,
            val score: Double,
            val theme: ThemeClass,
        )

        val scored = regular.map { (idx, title) ->
            val key = canonicalMoodKey(title)
            val theme = CandidateGenerator.moodThemeHint(title)
            val (base, ctxMul) = when (key) {
                "relax" -> (1.00 * pCalm + 0.15 * pNeutral) to
                    if (isEvening || isNight || isLowLight) 1.12 else 1.0
                "sleep" -> (0.95 * pCalm) to when {
                    isNight && (isLowLight || rec.dnd == DndState.RESTRICTED || rec.charging == ChargingState.CHARGING) -> 1.30
                    isNight -> 1.12
                    hour != null && hour in 8..19 -> 0.55
                    else -> 0.90
                }
                "focus" -> (0.62 * pCalm + 0.38 * pNeutral) to when {
                    !rec.isWeekend && isDay -> 1.18
                    isNight -> 0.78
                    else -> 1.0
                }
                "energize" -> (1.00 * pEnergy + 0.15 * pNeutral) to
                    if (isMorning || isDay) 1.10 else 1.0
                "workout" -> (0.92 * pEnergy) to when {
                    isMoving -> 1.30
                    (isMorning || isDay) && isHeadset -> 1.12
                    isNight -> 0.65
                    else -> 0.95
                }
                "party" -> (0.85 * pEnergy + 0.10 * pNeutral) to when {
                    (dow == 5 || dow == 6) && hour != null && hour >= 18 -> 1.35
                    !rec.isWeekend && isMorning -> 0.65
                    else -> 0.92
                }
                "feel_good" -> (0.68 * pEnergy + 0.32 * pNeutral) to 1.0
                "commute" -> (0.45 * pEnergy + 0.55 * pNeutral) to when {
                    rec.audioRoute == AudioRoute.CAR_AUDIO || isMoving -> 1.28
                    !rec.isWeekend && hour != null && (hour in 7..9 || hour in 17..19) -> 1.22
                    else -> 0.92
                }
                "romance" -> (0.55 * pCalm + 0.45 * pNeutral) to
                    if (isEvening) 1.12 else 0.95
                "sad" -> (0.55 * pCalm + 0.45 * pNeutral) to
                    if (isEvening || isNight) 1.08 else 0.92
                else -> when (theme) {
                    ThemeClass.CALM -> 0.85 * pCalm + 0.10 * pNeutral
                    ThemeClass.ENERGY -> 0.85 * pEnergy + 0.10 * pNeutral
                    ThemeClass.NEUTRAL -> 0.75 * pNeutral
                } to 1.0
            }
            val habitBoost = if (key != null) {
                val cellW = rec.moodCategoryCellCounts[key] ?: 0.0
                val globalW = rec.moodCategoryCounts[key] ?: 0.0
                1.0 + 0.35 * ln(1.0 + max(0.0, cellW)) + 0.15 * ln(1.0 + max(0.0, globalW))
            } else 1.0
            Scored(
                index = idx,
                title = title,
                key = key,
                score = max(1e-4, base * ctxMul * habitBoost),
                theme = theme,
            )
        }

        val scoreSum = scored.sumOf { it.score }.coerceAtLeast(1e-9)
        val normalized = scored
            .map { it to (it.score / scoreSum) }
            .sortedWith(compareByDescending<Pair<Scored, Double>> { it.second }.thenBy { it.first.index })

        val maxP = normalized.first().second
        val minP = normalized.last().second
        val diff = maxP - minP
        val rankedRegular = normalized.map { (item, prob) ->
            val gradient = if (normalized.size <= 1 || diff <= 1e-6) {
                0f
            } else {
                val rel = ((prob - minP) / diff).toFloat().coerceIn(0f, 1f)
                val spread = (diff / max(maxP, 1e-6)).coerceIn(0.35, 1.0).toFloat()
                (rel * spread).coerceIn(0f, 1f)
            }
            RankedFilterEntry(
                index = item.index,
                title = item.title,
                canonicalKey = item.key,
                probability = prob,
                gradient = gradient,
                isPodcast = false,
                theme = item.theme,
            )
        }
        return rankedRegular + podcasts
    }

    private fun anyIn(s: String, vararg tokens: String): Boolean = tokens.any { it in s }
}
