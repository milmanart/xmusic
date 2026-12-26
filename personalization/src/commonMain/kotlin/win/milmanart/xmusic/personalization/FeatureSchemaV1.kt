package win.milmanart.xmusic.personalization

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Canonical FeatureSchema v1 (66 features) shared with docs/feature_schema_v1.json and Python tests.
 * Zero future leakage: only pre-decision context, point-in-time habits, and static candidate metadata.
 */
interface FeatureSchema {
    val version: String
    val dimension: Int
    val features: List<String>
    val hash: String
    fun extract(
        snapshot: ContextSnapshot,
        habits: HabitSnapshot,
        candidate: RecommendationCandidate,
        priorProb: Double,
    ): FloatArray
}

object FeatureSchemaV1 : FeatureSchema {
    const val VERSION = "v1"
    const val DIMENSION = 66

    val FEATURES: List<String> = listOf(
        // Time (0..11)
        "hour_sin", "hour_cos", "hour_sin2", "hour_cos2",
        "dow_1", "dow_2", "dow_3", "dow_4", "dow_5", "dow_6", "dow_7",
        "is_weekend",
        // Pose (12..20)
        "pose_face_up", "pose_upright", "pose_side_left", "pose_side_right",
        "pose_overhead", "pose_face_down", "pose_unknown",
        "pose_age_norm", "pose_quality",
        // Light (21..27)
        "log_lux_norm", "light_missing",
        "light_dark", "light_dim", "light_normal", "light_bright",
        "light_age_norm",
        // Motion (28..32)
        "motion_still", "motion_moving", "motion_vigorous", "motion_unknown",
        "motion_age_norm",
        // Charging (33..35)
        "charging_yes", "charging_no", "charging_unknown",
        // Audio route (36..41)
        "route_speaker", "route_wired", "route_bt", "route_car", "route_usb", "route_unknown",
        // DND (42..44)
        "dnd_normal", "dnd_restricted", "dnd_unknown",
        // Next alarm (45..46)
        "alarm_hours_norm", "alarm_missing",
        // Brightness proxy (47..49)
        "brightness_norm", "brightness_auto", "brightness_missing",
        // Point-in-time habits (50..60)
        "habit_global_calm", "habit_global_energy", "habit_global_neutral",
        "habit_cell_calm", "habit_cell_energy", "habit_cell_neutral",
        "habit_cell_log_n",
        "last_theme_calm", "last_theme_energy", "last_theme_neutral",
        "last_choice_age_norm",
        // Candidate features (61..65)
        "cand_log_p0", "cand_is_own_playlist", "cand_recent_log_count",
        "cand_static_arousal", "cand_static_coverage",
    )

    val SCHEMA_HASH: String = Sha256.hex(canonicalDescriptor())

    override val version: String get() = VERSION
    override val dimension: Int get() = DIMENSION
    override val features: List<String> get() = FEATURES
    override val hash: String get() = SCHEMA_HASH

    fun canonicalDescriptor(): String = "$VERSION\n" + FEATURES.joinToString("\n")

    /** Extracts a deterministic, finite FloatArray(66) for one (context, habits, candidate, prior) tuple. */
    override fun extract(
        snapshot: ContextSnapshot,
        habits: HabitSnapshot,
        candidate: RecommendationCandidate,
        priorProb: Double,
    ): FloatArray {
        val x = FloatArray(DIMENSION)
        val minuteOfDay = (snapshot.localHour.coerceIn(0, 23) * 60 + snapshot.localMinute.coerceIn(0, 59))
        // Time (0..11)
        x[0] = cyclicSin(minuteOfDay, 1440)
        x[1] = cyclicCos(minuteOfDay, 1440)
        x[2] = cyclicSin(minuteOfDay * 2, 1440)
        x[3] = cyclicCos(minuteOfDay * 2, 1440)
        val dowIdx = (snapshot.dayOfWeek - 1).coerceIn(0, 6)
        x[4 + dowIdx] = 1f
        x[11] = if (snapshot.isWeekend) 1f else 0f

        // Pose (12..20)
        val poseIdx = when (snapshot.pose) {
            PoseClass.FACE_UP_TILT -> 12
            PoseClass.UPRIGHT -> 13
            PoseClass.SIDE_LEFT -> 14
            PoseClass.SIDE_RIGHT -> 15
            PoseClass.FACE_DOWN_OVERHEAD -> 16
            PoseClass.FACE_DOWN -> 17
            PoseClass.UNKNOWN -> 18
        }
        x[poseIdx] = 1f
        x[19] = ageNorm(snapshot.poseAgeMs, snapshot.poseMissing)
        x[20] = if (snapshot.poseMissing) 0f else snapshot.poseQuality.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f

        // Light (21..27)
        val validLux = snapshot.lightLux?.takeIf { !snapshot.lightMissing && it.isFinite() && it >= 0f }
        x[21] = if (validLux != null) (ln(1.0 + validLux.toDouble()) / ln(1.0 + 10_000.0)).toFloat().coerceIn(0f, 1f) else 0f
        x[22] = if (validLux == null) 1f else 0f
        when (snapshot.lightBucket) {
            LightBucket.DARK -> x[23] = 1f
            LightBucket.DIM -> x[24] = 1f
            LightBucket.NORMAL -> x[25] = 1f
            LightBucket.BRIGHT -> x[26] = 1f
            LightBucket.UNKNOWN -> Unit
        }
        x[27] = ageNorm(snapshot.lightAgeMs, snapshot.lightMissing)

        // Motion (28..32)
        val motionIdx = when (snapshot.motion) {
            MotionClass.STILL -> 28
            MotionClass.MOVING -> 29
            MotionClass.VIGOROUS -> 30
            MotionClass.UNKNOWN -> 31
        }
        x[motionIdx] = 1f
        x[32] = ageNorm(snapshot.motionAgeMs, snapshot.motionMissing)

        // Charging (33..35)
        when (snapshot.charging) {
            ChargingState.CHARGING -> x[33] = 1f
            ChargingState.DISCHARGING -> x[34] = 1f
            ChargingState.UNKNOWN -> x[35] = 1f
        }

        // Audio route (36..41)
        val routeIdx = when (snapshot.audioRoute) {
            AudioRoute.SPEAKER -> 36
            AudioRoute.WIRED_HEADSET -> 37
            AudioRoute.BLUETOOTH_A2DP -> 38
            AudioRoute.CAR_AUDIO -> 39
            AudioRoute.USB_AUDIO -> 40
            AudioRoute.UNKNOWN -> 41
        }
        x[routeIdx] = 1f

        // DND (42..44)
        when (snapshot.dnd) {
            DndState.NORMAL -> x[42] = 1f
            DndState.RESTRICTED -> x[43] = 1f
            DndState.UNKNOWN -> x[44] = 1f
        }

        // Next alarm (45..46)
        val alarmMin = snapshot.minutesToNextAlarm?.takeIf { !snapshot.alarmMissing && it >= 0 }
        x[45] = if (alarmMin != null) (alarmMin / 1440.0).toFloat().coerceIn(0f, 1f) else 0f
        x[46] = if (alarmMin == null) 1f else 0f

        // Brightness proxy (47..49)
        val br = snapshot.screenBrightness?.takeIf { !snapshot.brightnessMissing && it.isFinite() }
        x[47] = br?.coerceIn(0f, 1f) ?: 0f
        x[48] = if (br != null && snapshot.autoBrightness) 1f else 0f
        x[49] = if (br == null) 1f else 0f

        // Point-in-time habits (50..60)
        x[50] = shareOf(habits.globalThemeShares, ThemeClass.CALM.name)
        x[51] = shareOf(habits.globalThemeShares, ThemeClass.ENERGY.name)
        x[52] = shareOf(habits.globalThemeShares, ThemeClass.NEUTRAL.name)
        val cellTotal = max(0.0, habits.cellTotalWeight)
        if (cellTotal > 0.0) {
            x[53] = ((habits.cellThemeCounts[ThemeClass.CALM.name] ?: 0.0) / cellTotal).toFloat().coerceIn(0f, 1f)
            x[54] = ((habits.cellThemeCounts[ThemeClass.ENERGY.name] ?: 0.0) / cellTotal).toFloat().coerceIn(0f, 1f)
            x[55] = ((habits.cellThemeCounts[ThemeClass.NEUTRAL.name] ?: 0.0) / cellTotal).toFloat().coerceIn(0f, 1f)
        }
        x[56] = (ln(1.0 + cellTotal) / ln(101.0)).toFloat().coerceIn(0f, 1f)
        when (habits.lastTheme) {
            ThemeClass.CALM -> x[57] = 1f
            ThemeClass.ENERGY -> x[58] = 1f
            ThemeClass.NEUTRAL -> x[59] = 1f
            null -> Unit
        }
        val lastAge = habits.lastChoiceAgeMin
        x[60] = if (lastAge != null && lastAge >= 0) (min(lastAge, 1440) / 1440.0).toFloat() else 1f

        // Candidate static features (61..65)
        x[61] = (safeLog(priorProb) / 4.0).toFloat().coerceIn(-2.5f, 0f)
        x[62] = if (candidate.kind == CandidateKind.OWN_PLAYLIST) 1f else 0f
        val cCount = max(0.0, candidate.recentPlayCount)
        x[63] = (ln(1.0 + cCount) / ln(51.0)).toFloat().coerceIn(0f, 1f)
        val sa = candidate.staticArousal?.takeIf { it.isFinite() }
        x[64] = sa?.coerceIn(0f, 1f) ?: 0.5f
        x[65] = candidate.staticCoverage.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f

        for (i in x.indices) {
            if (!x[i].isFinite()) x[i] = 0f
        }
        return x
    }

    private fun shareOf(map: Map<String, Double>, key: String): Float {
        val v = map[key] ?: return 0f
        return if (v.isFinite()) v.toFloat().coerceIn(0f, 1f) else 0f
    }

    private fun ageNorm(ageMs: Long, missing: Boolean): Float =
        if (missing || ageMs < 0L) 1f else (ageMs.toDouble() / 300_000.0).toFloat().coerceIn(0f, 1f)
}
