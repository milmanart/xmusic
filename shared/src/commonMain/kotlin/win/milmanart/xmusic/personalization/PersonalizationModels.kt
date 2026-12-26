package win.milmanart.xmusic.personalization

import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// ---- Taxonomy & attribution enums ----

@Serializable
enum class ChoiceSource {
    HOME_CHIP, HOME_SHELF, SEARCH, LIBRARY, PLAYLIST, ALBUM, ARTIST, RADIO, HISTORY, AUTOPLAY, REMOTE_PC, UNKNOWN
}

@Serializable
enum class ChoiceOrigin { PHONE_LOCAL, PHONE_TO_PC, PC_REMOTE }

@Serializable
enum class QualificationStatus { PENDING, QUALIFIED, EARLY_SKIP, UNVERIFIED_REMOTE, INELIGIBLE }

@Serializable
enum class ThemeClass { CALM, ENERGY, NEUTRAL }

@Serializable
enum class PoseClass { FACE_UP_TILT, UPRIGHT, SIDE_LEFT, SIDE_RIGHT, FACE_DOWN_OVERHEAD, FACE_DOWN, UNKNOWN }

@Serializable
enum class LightBucket { DARK, DIM, NORMAL, BRIGHT, UNKNOWN }

@Serializable
enum class MotionClass { STILL, MOVING, VIGOROUS, UNKNOWN }

@Serializable
enum class ChargingState { CHARGING, DISCHARGING, UNKNOWN }

@Serializable
enum class AudioRoute { SPEAKER, WIRED_HEADSET, BLUETOOTH_A2DP, CAR_AUDIO, USB_AUDIO, UNKNOWN }

@Serializable
enum class DndState { NORMAL, RESTRICTED, UNKNOWN }

@Serializable
enum class Season { WINTER, SPRING, SUMMER, AUTUMN }

@Serializable
enum class CandidateKind { OWN_PLAYLIST, CURATED_MOOD }

@Serializable
enum class MoodSource { CORRECTION, CURATED, AUDIO, UNKNOWN }

@Serializable
enum class PlaylistMoodState { KNOWN, MIXED, UNKNOWN }

/** Carries explicit UI source & optional recommendation link into Player without altering Connect wire format. */
@Serializable
data class SelectionMeta(
    val source: ChoiceSource = ChoiceSource.UNKNOWN,
    val playlistId: String? = null,
    val playlistTitle: String? = null,
    val shelfTitle: String? = null,
    val moodCategoryId: String? = null,
    val predictionId: String? = null,
    val candidateId: String? = null,
    val prompted: Boolean = false,
)

@Serializable
data class Vec3(val x: Float, val y: Float, val z: Float)

@Serializable
data class PoseResult(
    val pose: PoseClass,
    val quality: Float,
    val meanMagnitude: Float = 0f,
    val rmsDeviation: Float = 0f,
    val reason: String = "ok",
)

/**
 * Classifies phone orientation from a quick burst of accelerometer/gravity samples (>=8 samples).
 * Coordinates: portrait body +X right, +Y up, +Z out of screen. Landscape-native devices rotate once.
 */
fun classifyQuickPose(samples: List<Vec3>, isLandscapeNative: Boolean = false): PoseResult {
    if (samples.size < 8) return PoseResult(PoseClass.UNKNOWN, 0f, reason = "too_few_samples")
    var sx = 0.0; var sy = 0.0; var sz = 0.0
    for (s in samples) {
        if (!s.x.isFinite() || !s.y.isFinite() || !s.z.isFinite()) {
            return PoseResult(PoseClass.UNKNOWN, 0f, reason = "non_finite")
        }
        val px = if (isLandscapeNative) -s.y else s.x
        val py = if (isLandscapeNative) s.x else s.y
        sx += px; sy += py; sz += s.z
    }
    val n = samples.size.toDouble()
    val mx = sx / n; val my = sy / n; val mz = sz / n
    val mag = sqrt(mx * mx + my * my + mz * mz).toFloat()
    var sq = 0.0
    for (s in samples) {
        val px = (if (isLandscapeNative) -s.y else s.x) - mx
        val py = (if (isLandscapeNative) s.x else s.y) - my
        val pz = s.z - mz
        sq += px * px + py * py + pz * pz
    }
    val rms = sqrt(sq / n).toFloat()
    // Values may come in m/s^2 (~9.81) or g (~1.0); normalize to g units automatically.
    val scale = if (mag > 4f) 9.80665f else 1f
    val magG = mag / scale
    val rmsG = rms / scale
    if (magG !in 0.90f..1.10f) {
        return PoseResult(PoseClass.UNKNOWN, 0f, magG, rmsG, reason = "magnitude_out_of_range")
    }
    if (rmsG > 0.06f) {
        return PoseResult(PoseClass.UNKNOWN, 0f, magG, rmsG, reason = "unstable_rms")
    }
    val nx = (mx / mag).toFloat(); val ny = (my / mag).toFloat(); val nz = (mz / mag).toFloat()
    val targets = listOf(
        PoseClass.FACE_UP_TILT to Vec3(0f, 0f, 1f),
        PoseClass.FACE_DOWN_OVERHEAD to Vec3(0f, 0f, -1f),
        PoseClass.SIDE_LEFT to Vec3(1f, 0f, 0f),
        PoseClass.SIDE_RIGHT to Vec3(-1f, 0f, 0f),
        PoseClass.UPRIGHT to Vec3(0f, 1f, 0f),
    )
    var bestPose = PoseClass.UNKNOWN
    var bestCos = -1f
    for ((p, v) in targets) {
        val c = nx * v.x + ny * v.y + nz * v.z
        if (c > bestCos) {
            bestCos = c
            bestPose = p
        }
    }
    // cos(25 deg) ~= 0.9063
    return if (bestCos >= 0.906f) {
        PoseResult(bestPose, ((bestCos - 0.906f) / (1f - 0.906f)).coerceIn(0f, 1f), magG, rmsG)
    } else {
        PoseResult(PoseClass.UNKNOWN, 0f, magG, rmsG, reason = "angle_exceeded")
    }
}

/**
 * Short-window motion estimate from raw accelerometer samples (m/s² or g; magnitude is orientation invariant).
 * Too few samples / non-finite input means UNKNOWN, never STILL: a missing signal is not immobility.
 */
fun classifyQuickMotion(samples: List<Vec3>): MotionClass {
    if (samples.size < 8) return MotionClass.UNKNOWN
    val mags = DoubleArray(samples.size)
    for (i in samples.indices) {
        val s = samples[i]
        if (!s.x.isFinite() || !s.y.isFinite() || !s.z.isFinite()) return MotionClass.UNKNOWN
        mags[i] = sqrt((s.x * s.x + s.y * s.y + s.z * s.z).toDouble())
    }
    val rawMean = mags.average()
    if (!rawMean.isFinite() || rawMean < 0.2) return MotionClass.UNKNOWN // impossible free-fall/zero sensor reading
    val scale = if (rawMean > 4.0) 9.80665 else 1.0
    val normalized = DoubleArray(mags.size) { mags[it] / scale }
    val mean = normalized.average()
    if (mean !in 0.5..2.5) return MotionClass.UNKNOWN
    var variance = 0.0
    for (v in normalized) {
        val d = v - mean
        variance += d * d
    }
    val std = sqrt(variance / normalized.size)
    return when {
        std < 0.08 -> MotionClass.STILL
        std < 0.45 -> MotionClass.MOVING
        else -> MotionClass.VIGOROUS
    }
}

fun lightBucketOf(lux: Float?): LightBucket = when {
    lux == null || !lux.isFinite() || lux < 0f -> LightBucket.UNKNOWN
    lux < 10f -> LightBucket.DARK
    lux < 80f -> LightBucket.DIM
    lux <= 500f -> LightBucket.NORMAL
    else -> LightBucket.BRIGHT
}

fun seasonOfMonth(month: Int): Season = when (month) {
    12, 1, 2 -> Season.WINTER
    3, 4, 5 -> Season.SPRING
    6, 7, 8 -> Season.SUMMER
    else -> Season.AUTUMN
}

/**
 * Pure calendar computation from UTC epoch ms + offset minutes (safe under DST/midnight/timezone changes).
 * Civil-from-days algorithm (Howard Hinnant).
 */
data class LocalCalendar(
    val localDate: String,
    val localHour: Int,
    val localMinute: Int,
    val dayOfWeek: Int, // 1=Mon..7=Sun
    val isWeekend: Boolean,
    val month: Int,     // 1..12
    val season: Season,
)

fun localCalendarOf(utcMs: Long, tzOffsetMin: Int): LocalCalendar {
    val localMs = utcMs + tzOffsetMin.toLong() * 60_000L
    val days = floorDiv(localMs, 86_400_000L)
    val msOfDay = floorMod(localMs, 86_400_000L)
    val hour = (msOfDay / 3_600_000L).toInt()
    val minute = ((msOfDay % 3_600_000L) / 60_000L).toInt()
    // 1970-01-01 was Thursday (4).
    val dow = (floorMod(days + 3L, 7L) + 1L).toInt()
    val z = days + 719_468L
    val era = (if (z >= 0) z else z - 146_096L) / 146_097L
    val doe = z - era * 146_097L
    val yoe = (doe - doe / 1460L + doe / 36524L - doe / 146_096L) / 365L
    var y = yoe + era * 400L
    val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
    val mp = (5L * doy + 2L) / 153L
    val d = (doy - (153L * mp + 2L) / 5L + 1L).toInt()
    val m = (mp + if (mp < 10L) 3L else -9L).toInt()
    if (m <= 2) y += 1L
    val date = "${y.toString().padStart(4, '0')}-${m.toString().padStart(2, '0')}-${d.toString().padStart(2, '0')}"
    return LocalCalendar(date, hour, minute, dow, dow >= 6, m, seasonOfMonth(m))
}

private fun floorDiv(a: Long, b: Long): Long {
    var r = a / b
    if ((a xor b) < 0L && r * b != a) r--
    return r
}

private fun floorMod(a: Long, b: Long): Long = a - floorDiv(a, b) * b

fun cellBucketOf(cellKey: String): String = cellKey.substringBefore('_')

/** Canonical playlist key shared by candidate IDs ("own:X"/"curated:X"), library/Home tiles ("VLX") and habit maps. */
fun candidateHistoryKey(playlistId: String?, candidateId: String?): String? {
    val raw = playlistId?.takeIf { it.isNotBlank() }
        ?: candidateId?.takeIf { it.isNotBlank() }?.substringAfter(':', candidateId)
    return raw?.let { CandidateGenerator.canonicalPlaylistId(it) }?.takeIf { it.isNotBlank() }
}

// ---- Qualification & weighting contract ----

/** 30 s for regular tracks; half duration for 10–59 s tracks; min(5 s, dur) for ultra-short tracks. */
fun qualificationThresholdMs(durationMs: Long): Long = when {
    durationMs in 10_000L..59_999L -> durationMs / 2L
    durationMs in 1L..9_999L -> minOf(5_000L, durationMs)
    else -> 30_000L
}

/**
 * Multiplies policy coefficients explicitly:
 * - PC-originated and autoplay choices always get 0.0.
 * - Unverified phone->PC choices get 0.0 until remote telemetry confirms qualification.
 * - Prompted/chip tap gets 0.5; confirmed phone->PC gets 0.5; both together = 0.25.
 */
fun computeEffectiveWeight(
    origin: ChoiceOrigin,
    source: ChoiceSource,
    prompted: Boolean,
    remoteConfirmed: Boolean,
): Double {
    if (origin == ChoiceOrigin.PC_REMOTE || source == ChoiceSource.AUTOPLAY) return 0.0
    if (origin == ChoiceOrigin.PHONE_TO_PC && !remoteConfirmed) return 0.0
    var w = 1.0
    if (prompted || source == ChoiceSource.HOME_CHIP) w *= 0.5
    if (origin == ChoiceOrigin.PHONE_TO_PC) w *= 0.5
    return w
}

// ---- Core persisted records ----

@Serializable
data class ContextSnapshot(
    val snapshotId: String,
    val capturedUtcMs: Long,
    val tzOffsetMin: Int,
    val localDate: String,
    val localHour: Int,
    val localMinute: Int,
    val dayOfWeek: Int,
    val isWeekend: Boolean,
    val month: Int,
    val season: Season,
    val pose: PoseClass = PoseClass.UNKNOWN,
    val poseAgeMs: Long = 0L,
    val poseQuality: Float = 0f,
    val poseMissing: Boolean = true,
    val lightLux: Float? = null,
    val lightBucket: LightBucket = LightBucket.UNKNOWN,
    val lightAgeMs: Long = 0L,
    val lightMissing: Boolean = true,
    val motion: MotionClass = MotionClass.UNKNOWN,
    val motionAgeMs: Long = 0L,
    val motionMissing: Boolean = true,
    val charging: ChargingState = ChargingState.UNKNOWN,
    val audioRoute: AudioRoute = AudioRoute.UNKNOWN,
    val dnd: DndState = DndState.UNKNOWN,
    val minutesToNextAlarm: Int? = null,
    val alarmMissing: Boolean = true,
    val screenBrightness: Float? = null,
    val autoBrightness: Boolean = false,
    val brightnessMissing: Boolean = true,
    val featureVersion: String = FeatureSchemaV1.VERSION,
) {
    val cellKey: String get() = "${localHour / 2}_${if (isWeekend) "we" else "wd"}"
}

@Serializable
data class RecommendationCandidate(
    val candidateId: String,
    val kind: CandidateKind,
    val playlistId: String,
    val title: String,
    val subtitle: String = "",
    val thumb: String? = null,
    val themeHint: ThemeClass = ThemeClass.NEUTRAL,
    val moodCategoryId: String? = null,
    val staticArousal: Float? = null,
    val staticCoverage: Float = 0f,
    val priorProb: Double = 0.0,
    val recentPlayCount: Double = 0.0,
)

@Serializable
data class PredictionRecord(
    val predictionId: String,
    val sessionId: String,
    val snapshotId: String,
    val createdUtcMs: Long,
    val generatorVersion: String,
    val rulesVersion: String,
    val schemaHash: String,
    val modelVersion: String? = null,
    /** Version of the linear correction artifact active when this prediction was scored; null = no linear model. */
    val linearModelVersion: String? = null,
    /** Version of the MLP artifact active when this prediction was scored; null = no MLP model. */
    val nnModelVersion: String? = null,
    /** Immutable prediction-time context/habits used to score p0 and model features. */
    val contextSnapshot: ContextSnapshot? = null,
    val habitSnapshot: HabitSnapshot? = null,
    val alpha: Double = 0.0,
    val candidates: List<RecommendationCandidate>,
    val rulesProbs: List<Double>,
    val linearProbs: List<Double> = emptyList(),
    val nnProbs: List<Double> = emptyList(),
    val servedProbs: List<Double>,
    val themeProbs: Map<String, Double> = emptyMap(),
    val moodProbs: Map<String, Double> = emptyMap(),
    val recommendedCandidateId: String? = null,
    val recommendedTheme: ThemeClass? = null,
    val abstained: Boolean = true,
    val abstainReason: String? = null,
    val confidence: Double = 0.0,
    val margin: Double = 0.0,
    val impressionLogged: Boolean = false,
    val dismissed: Boolean = false,
    val dataGeneration: Long = 0L,
)

@Serializable
data class ChoiceRecord(
    val choiceId: String,
    val sessionId: String,
    val playbackSessionId: String,
    val playbackEpoch: Long,
    val snapshotId: String? = null,
    val predictionId: String? = null,
    val createdUtcMs: Long,
    val origin: ChoiceOrigin,
    val source: ChoiceSource,
    val prompted: Boolean = false,
    val trackId: String,
    val trackTitle: String = "",
    val playlistId: String? = null,
    val playlistTitle: String? = null,
    val shelfTitle: String? = null,
    val moodCategoryId: String? = null,
    val candidateId: String? = null,
    val trackDurationMs: Long = 0L,
    val thresholdMs: Long = 30_000L,
    val audibleMs: Long = 0L,
    val qualificationStatus: QualificationStatus = QualificationStatus.PENDING,
    val qualifiedUtcMs: Long? = null,
    val remoteConfirmed: Boolean = false,
    val effectiveWeight: Double = 0.0,
    val resolvedTheme: ThemeClass = ThemeClass.NEUTRAL,
    val moodSource: MoodSource = MoodSource.UNKNOWN,
    val outcome: String = "pending", // hit | miss | abstain | unmapped | unshown | pending
    /** Immutable decision-time context and habits; never recomputed later from newer history. */
    val decisionSnapshot: ContextSnapshot? = null,
    val decisionHabits: HabitSnapshot? = null,
    val predictionShown: Boolean = false,
    /** explicit | session_latest | none */
    val predictionAttribution: String = "none",
    val dataGeneration: Long = 0L,
)

@Serializable
data class AnalyticsEvent(
    val eventId: String,
    val sessionId: String,
    val choiceId: String? = null,
    val predictionId: String? = null,
    val createdUtcMs: Long,
    val type: String, // impression | chip_tap | choice | qualified | skip | dismiss | prediction_created | prediction_outcome | ...
    val source: String = "",
    val audibleDeltaMs: Long = 0L,
    val label: String? = null,
    val payloadJson: String? = null,
    val dataGeneration: Long = 0L,
    val schemaVersion: Int = 1,
)

@Serializable
data class TrainingExample(
    val exampleId: String,
    val choiceId: String,
    val createdUtcMs: Long,
    val tzOffsetMin: Int,
    val schemaVersion: String,
    val schemaHash: String,
    val generatorVersion: String,
    val modelVersionAtChoice: String? = null,
    val predictionId: String? = null,
    val sessionId: String? = null,
    val snapshot: ContextSnapshot,
    val habits: HabitSnapshot,
    val candidates: List<RecommendationCandidate>,
    val targetCandidateId: String? = null,
    val candidateCovered: Boolean = false,
    val priorProbs: List<Double>,
    val effectiveWeight: Double,
    val prompted: Boolean,
    val origin: ChoiceOrigin,
    val predictionShown: Boolean = false,
    val earlySkip: Boolean = false,
    val habitsSchemaVersion: String = "v1",
    val dataGeneration: Long = 0L,
)

/** Point-in-time habits strictly before a decision (no future leakage). */
@Serializable
data class HabitSnapshot(
    val globalThemeShares: Map<String, Double> = emptyMap(),
    val cellThemeCounts: Map<String, Double> = emptyMap(),
    val cellTotalWeight: Double = 0.0,
    val lastTheme: ThemeClass? = null,
    val lastChoiceAgeMin: Int? = null,
    val candidateCounts: Map<String, Double> = emptyMap(),
    /** Per-candidate decayed weight in each 2-hour/day-type cell, key `"<hourBucket>_<wd|we>|<candidateId>"`. */
    val candidateCellCounts: Map<String, Double> = emptyMap(),
    val candidateCellTotals: Map<String, Double> = emptyMap(),
    val candidateLastChoiceAgeMin: Map<String, Int> = emptyMap(),
    val candidateObservationCounts: Map<String, Int> = emptyMap(),
    val candidateTotalWeight: Double = 0.0,
    val moodCategoryCounts: Map<String, Double> = emptyMap(),
    val moodCategoryCellCounts: Map<String, Double> = emptyMap(),
)

@Serializable
data class TrackCuratedLabel(
    val provider: String = "ytmusic",
    val trackId: String,
    val moodCategoryId: String,
    val playlistId: String,
    val taxonomyVersion: String = "ytm-moods-v1",
    val theme: ThemeClass,
    val confidence: Double = 0.8,
    val firstSeenUtcMs: Long,
    val lastSeenUtcMs: Long,
)

@Serializable
data class TrackAudioFeatureRecord(
    val featureId: String,
    val provider: String = "ytmusic",
    val trackId: String,
    val contentRevision: String = "",
    val extractorVersion: String,
    val windowPolicyVersion: String,
    val intervalsJson: String,
    val validDurationMs: Long,
    val representationKind: String, // "dsp48" | "musicnn_emb"
    val dimension: Int,
    val quality: Float,
    val features: List<Float>,
    val computedAtUtcMs: Long,
)

@Serializable
data class TrackMoodRecord(
    val provider: String = "ytmusic",
    val trackId: String,
    val contentRevision: String = "",
    val frontendVersion: String,
    val backboneVersion: String,
    val headVersion: String,
    val calibrationVersion: String,
    val arousal: Float? = null,
    val valence: Float? = null,
    val arousalStd: Float = 0f,
    val coverage: Float = 0f,
    val validDurationMs: Long = 0L,
    val theme: ThemeClass = ThemeClass.NEUTRAL,
    val bins5: List<Float> = emptyList(),
    val source: MoodSource = MoodSource.AUDIO,
    val computedAtUtcMs: Long,
)

@Serializable
data class TrackCorrectionRecord(
    val correctionId: String,
    val provider: String = "ytmusic",
    val trackId: String,
    val theme: ThemeClass,
    val createdAtUtcMs: Long,
    val supersededId: String? = null,
)

@Serializable
data class TrackMoodInput(
    val trackId: String,
    val arousal: Float? = null,
    val quality: Float = 0f,
    val weight: Float = 1f,
)

/**
 * Aggregates track arousal into a playlist profile with coverage gate BEFORE shrinkage.
 * Half Calm + half Energy yields MIXED, never a confident Neutral.
 */
@Serializable
data class PlaylistMoodProfile(
    val state: PlaylistMoodState,
    val coverage: Float,
    val meanArousal: Float?,
    val stdArousal: Float,
    val bins5: List<Float>,
    val knownCount: Int,
    val totalCount: Int,
) {
    companion object {
        fun aggregate(tracks: List<TrackMoodInput>, minCoverage: Float = 0.30f): PlaylistMoodProfile {
            if (tracks.isEmpty()) {
                return PlaylistMoodProfile(PlaylistMoodState.UNKNOWN, 0f, null, 0f, List(5) { 0f }, 0, 0)
            }
            var totalMass = 0.0
            var knownMass = 0.0
            var sumA = 0.0
            var knownCount = 0
            val bins = DoubleArray(5)
            for (t in tracks) {
                val w = t.weight.toDouble().coerceAtLeast(0.0)
                totalMass += w
                val a = t.arousal
                val r = t.quality.toDouble().coerceIn(0.0, 1.0)
                if (a != null && a.isFinite() && r > 0.0) {
                    val wr = w * r
                    val ca = a.toDouble().coerceIn(0.0, 1.0)
                    knownMass += wr
                    sumA += wr * ca
                    knownCount++
                    val bin = (ca * 5.0).toInt().coerceIn(0, 4)
                    bins[bin] += wr
                }
            }
            val coverage = if (totalMass > 0.0) (knownMass / totalMass).toFloat().coerceIn(0f, 1f) else 0f
            if (knownCount == 0 || knownMass <= 0.0 || coverage < minCoverage) {
                return PlaylistMoodProfile(PlaylistMoodState.UNKNOWN, coverage, null, 0f, List(5) { 0f }, knownCount, tracks.size)
            }
            val rawMean = sumA / knownMass
            var varSum = 0.0
            for (t in tracks) {
                val a = t.arousal
                val r = t.quality.toDouble().coerceIn(0.0, 1.0)
                if (a != null && a.isFinite() && r > 0.0) {
                    val d = a.toDouble().coerceIn(0.0, 1.0) - rawMean
                    varSum += t.weight.toDouble().coerceAtLeast(0.0) * r * d * d
                }
            }
            val std = sqrt(varSum / knownMass).toFloat()
            val binNorm = bins.map { (it / knownMass).toFloat() }
            val lowMass = binNorm[0] + binNorm[1]
            val highMass = binNorm[3] + binNorm[4]
            val state = if (std > 0.20f && lowMass >= 0.25f && highMass >= 0.25f) {
                PlaylistMoodState.MIXED
            } else {
                PlaylistMoodState.KNOWN
            }
            val m0 = 2.0
            val shrunkMean = ((knownMass * rawMean + m0 * 0.5) / (knownMass + m0)).toFloat()
            return PlaylistMoodProfile(state, coverage, shrunkMean, std, binNorm, knownCount, tracks.size)
        }
    }
}

@Serializable
data class MoodImpressionRecord(
    val impId: String,
    val categoryId: String,
    val weight: Double,
    val tsUtcMs: Long,
)

@Serializable
data class AnalyticsSnapshot(
    val formatVersion: Int = 1,
    val exportedAtUtcMs: Long,
    val schemaHash: String,
    val dataGeneration: Long,
    val snapshots: List<ContextSnapshot> = emptyList(),
    val predictions: List<PredictionRecord> = emptyList(),
    val choices: List<ChoiceRecord> = emptyList(),
    val events: List<AnalyticsEvent> = emptyList(),
    val trainingExamples: List<TrainingExample> = emptyList(),
    val curatedLabels: List<TrackCuratedLabel> = emptyList(),
    val audioFeatures: List<TrackAudioFeatureRecord> = emptyList(),
    val trackMoods: List<TrackMoodRecord> = emptyList(),
    val corrections: List<TrackCorrectionRecord> = emptyList(),
    val moodImpressions: List<MoodImpressionRecord> = emptyList(),
)

@Serializable
data class ImportResult(val added: Int, val skippedDuplicates: Int)

@Serializable
data class HomeRecommendationUi(
    val predictionId: String? = null,
    val candidate: RecommendationCandidate? = null,
    val theme: ThemeClass? = null,
    val reasonText: String = "",
    val dismissed: Boolean = false,
    val ready: Boolean = false,
    val sessionId: String? = null,
    val themeProbs: Map<String, Double> = emptyMap(),
    val localHour: Int? = null,
    val dayOfWeek: Int? = null,
    val isWeekend: Boolean = false,
    val motion: MotionClass = MotionClass.UNKNOWN,
    val lightBucket: LightBucket = LightBucket.UNKNOWN,
    val audioRoute: AudioRoute = AudioRoute.UNKNOWN,
    val dnd: DndState = DndState.UNKNOWN,
    val charging: ChargingState = ChargingState.UNKNOWN,
    val moodCategoryCounts: Map<String, Double> = emptyMap(),
    val moodCategoryCellCounts: Map<String, Double> = emptyMap(),
    val moodProbs: Map<String, Double> = emptyMap(),
)

@Serializable
data class ShadowMetrics(
    val totalChoices: Int = 0,
    val qualifiedChoices: Int = 0,
    /** Weight of comparable, covered prediction-choice pairs used for model gates. */
    val effectiveN: Double = 0.0,
    val spanDays: Double = 0.0,
    val candidateCoverage: Double = 0.0,
    val rulesLogLoss: Double = 0.0,
    val linearLogLoss: Double = 0.0,
    val nnLogLoss: Double = 0.0,
    val rulesHitAt1: Double = 0.0,
    val linearHitAt1: Double = 0.0,
    val nnHitAt1: Double = 0.0,
    val abstainRate: Double = 0.0,
    val ece: Double = 0.0,
    val organicEffectiveN: Double = 0.0,
    val promptedEffectiveN: Double = 0.0,
    /** Gated recommendation only; the coordinator never applies it automatically. */
    val recommendedAlpha: Double = 0.0,
    /** Alpha actually applied to served probabilities (kept at 0.0 until gates are met manually). */
    val appliedAlpha: Double = 0.0,
    val gateReason: String = "insufficient_data",
    val rollbackTriggered: Boolean = false,
    /** All qualified history weight, including choices without a comparable prediction. */
    val historyEffectiveN: Double = 0.0,
    val historySpanDays: Double = 0.0,
    /** Qualified weight not represented by a comparable prediction-choice pair. */
    val unmatchedEffectiveN: Double = 0.0,
    val trainingExamples: Int = 0,
    val examplesEffectiveN: Double = 0.0,
    val coveredExamplesEffectiveN: Double = 0.0,
    val preferredModel: String = "rules",
    val rulesEce: Double = 0.0,
    val window1Improvement: Double = 0.0,
    val window2Improvement: Double = 0.0,
    /** Null when fewer than two sessions make a clustered confidence interval meaningful. */
    val ciLower: Double? = null,
    val servedLogLoss: Double = 0.0,
    val servedHitAt1: Double = 0.0,
    val coverageWindow1: Double = 0.0,
    val coverageWindow2: Double = 0.0,
    val nonAbstainedPredictions: Int = 0,
    val impressionRate: Double = 0.0,
)

@Serializable
data class ModelArtifact(
    val version: String,
    val kind: String, // "residual_linear" | "residual_mlp"
    val schemaVersion: String,
    val schemaHash: String,
    val generatorVersion: String,
    val createdUtcMs: Long,
    val trainingCutoffUtcMs: Long,
    val dataGeneration: Long,
    val observedThroughUtcMs: Long = 0L,
    val alpha: Double = 0.0,
    val seed: Long = 42L,
    val sampleCount: Int = 0,
    val effectiveN: Double = 0.0,
    val valLogLoss: Double = 0.0,
    val rulesValLogLoss: Double = 0.0,
    val weights: List<Double>,
    val biases: List<Double> = emptyList(),
    val hiddenSize: Int = 0,
    val consecutiveWins: Int = 0,
)

internal fun clampFinite(v: Double, lo: Double = -10.0, hi: Double = 10.0): Double =
    if (v.isFinite()) max(lo, min(hi, v)) else 0.0

internal fun safeLog(p: Double): Double = ln(max(p.takeIf { it.isFinite() } ?: 1e-4, 1e-4))

internal fun softmax(logits: DoubleArray): DoubleArray {
    if (logits.isEmpty()) return DoubleArray(0)
    var m = Double.NEGATIVE_INFINITY
    for (v in logits) if (v > m) m = v
    val out = DoubleArray(logits.size)
    var sum = 0.0
    for (i in logits.indices) {
        val e = kotlin.math.exp((logits[i] - m).coerceIn(-40.0, 40.0))
        out[i] = e
        sum += e
    }
    if (sum <= 0.0 || !sum.isFinite()) return DoubleArray(logits.size) { 1.0 / logits.size }
    for (i in out.indices) out[i] /= sum
    return out
}

internal fun cyclicSin(value: Int, period: Int): Float = sin2Pi(value.toDouble() / period.toDouble())
internal fun cyclicCos(value: Int, period: Int): Float = cos(2.0 * PI * value.toDouble() / period.toDouble()).toFloat()
private fun sin2Pi(x: Double): Float = kotlin.math.sin(2.0 * PI * x).toFloat()
