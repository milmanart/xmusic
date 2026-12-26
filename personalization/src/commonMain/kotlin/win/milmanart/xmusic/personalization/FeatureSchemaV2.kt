package win.milmanart.xmusic.personalization

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * FeatureSchema v2 (79 features) = v1 context/candidate block + per-candidate behavioural features.
 * Adds playlist recency, confirmed-choice shares in the current 2-hour cell for weekdays and weekends
 * (shrunk toward the playlist's global share), observation count, difference from the global share,
 * theme indicators and explicit masked interactions late×calm / motion×energy.
 *
 * Still zero future leakage: all per-candidate values come from [HabitSnapshot] strictly before the decision.
 */
object FeatureSchemaV2 : FeatureSchema {
    const val VERSION = "v2"
    const val EXTRA_DIMENSION = 13
    const val DIMENSION = FeatureSchemaV1.DIMENSION + EXTRA_DIMENSION
    const val HABITS_SCHEMA_VERSION = "v2"
    private const val SMOOTHING_M = 5.0

    val FEATURES: List<String> = FeatureSchemaV1.FEATURES + listOf(
        "cand_theme_calm", "cand_theme_energy", "cand_theme_neutral",
        "cand_last_age_norm", "cand_last_age_missing",
        "cand_cell_share_wd", "cand_cell_share_we",
        "cand_obs_log", "cand_share_minus_global",
        "interaction_late_calm", "interaction_motion_energy",
        "mask_late_known", "mask_motion_known",
    )

    val SCHEMA_HASH: String = Sha256.hex(canonicalDescriptor())

    override val version: String get() = VERSION
    override val dimension: Int get() = DIMENSION
    override val features: List<String> get() = FEATURES
    override val hash: String get() = SCHEMA_HASH

    fun canonicalDescriptor(): String = "$VERSION\n" + FEATURES.joinToString("\n")

    override fun extract(
        snapshot: ContextSnapshot,
        habits: HabitSnapshot,
        candidate: RecommendationCandidate,
        priorProb: Double,
    ): FloatArray {
        val base = FeatureSchemaV1.extract(snapshot, habits, candidate, priorProb)
        // Per-playlist maps are keyed by canonical playlist id (own:/curated: prefixes and VL prefixes removed).
        val x = FloatArray(DIMENSION)
        base.copyInto(x, 0)
        var i = FeatureSchemaV1.DIMENSION
        val cid = candidateHistoryKey(candidate.playlistId, candidate.candidateId) ?: candidate.candidateId
        val theme = candidate.themeHint

        // Theme indicators (15..).
        x[i++] = if (theme == ThemeClass.CALM) 1f else 0f
        x[i++] = if (theme == ThemeClass.ENERGY) 1f else 0f
        x[i++] = if (theme == ThemeClass.NEUTRAL) 1f else 0f

        // Per-playlist recency.
        val ageMin = habits.candidateLastChoiceAgeMin[cid]?.takeIf { it >= 0 }
        x[i++] = if (ageMin != null) (min(ageMin, 30 * 1440) / (30.0 * 1440.0)).toFloat().coerceIn(0f, 1f) else 0f
        x[i++] = if (ageMin == null) 1f else 0f

        // Confirmed-choice share in the current 2-hour cell, weekday and weekend separately.
        val globalTotal = habits.candidateTotalWeight
        val globalShare = if (globalTotal > 1e-9) {
            ((habits.candidateCounts[cid] ?: 0.0) / globalTotal).coerceIn(0.0, 1.0)
        } else 0.0
        val bucket = snapshot.localHour.coerceIn(0, 23) / 2
        val shareWd = smoothedCellShare(habits, "${bucket}_wd", cid, globalShare)
        val shareWe = smoothedCellShare(habits, "${bucket}_we", cid, globalShare)
        x[i++] = shareWd
        x[i++] = shareWe

        val obs = habits.candidateObservationCounts[cid] ?: 0
        x[i++] = (ln(1.0 + max(0, obs)) / ln(51.0)).toFloat().coerceIn(0f, 1f)
        val currentShare = if (snapshot.isWeekend) shareWe else shareWd
        x[i++] = (currentShare - globalShare).toFloat().coerceIn(-1f, 1f)

        // Explicit interactions with missing masks.
        val late = snapshot.localHour >= 20 || snapshot.localHour < 6
        val lateKnown = 1f // local time is always available from the system clock
        val motionKnown = snapshot.motion != MotionClass.UNKNOWN && !snapshot.motionMissing
        val activeMotion = motionKnown && (snapshot.motion == MotionClass.MOVING || snapshot.motion == MotionClass.VIGOROUS)
        x[i++] = if (late && theme == ThemeClass.CALM) 1f else 0f
        x[i++] = if (activeMotion && theme == ThemeClass.ENERGY) 1f else 0f
        x[i++] = lateKnown
        x[i++] = if (motionKnown) 1f else 0f

        for (j in x.indices) if (!x[j].isFinite()) x[j] = 0f
        return x
    }

    private fun smoothedCellShare(
        habits: HabitSnapshot,
        cellKey: String,
        candidateId: String,
        globalShare: Double,
    ): Float {
        val count = habits.candidateCellCounts["$cellKey|$candidateId"] ?: 0.0
        val total = habits.candidateCellTotals[cellKey] ?: 0.0
        val share = (count + SMOOTHING_M * globalShare) / (total + SMOOTHING_M)
        return share.coerceIn(0.0, 1.0).toFloat()
    }
}

/** Resolves a feature schema by version or canonical hash (for model artifacts and comparison runs). */
object FeatureSchemas {
    val ALL: List<FeatureSchema> = listOf(FeatureSchemaV1, FeatureSchemaV2)

    fun byVersion(version: String): FeatureSchema? = ALL.firstOrNull { it.version == version }
    fun byHash(hash: String): FeatureSchema? = ALL.firstOrNull { it.hash == hash }
    fun isKnown(hash: String): Boolean = hash in ALL.map { it.hash }
}
