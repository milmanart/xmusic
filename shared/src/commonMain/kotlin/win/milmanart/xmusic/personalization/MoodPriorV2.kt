package win.milmanart.xmusic.personalization

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

@Serializable
data class DevicePreferenceBucket(
    @SerialName("schema_version") val schemaVersion: Int = 1,
    val seq: Long = 0L,
    @SerialName("erase_epoch") val eraseEpoch: Long = 0L,
    @SerialName("device_kind") val deviceKind: String = "mobile",
    @SerialName("ref_utc_ms") val refUtcMs: Long = 1L,
    val global: Map<String, Double> = emptyMap(),
    val hours: Map<String, Map<String, Double>> = emptyMap(),
    val months: Map<String, Map<String, Double>> = emptyMap(),
    val impressions: Map<String, Double> = emptyMap(),
)

@Serializable
data class AccountPreferenceState(
    @SerialName("schema_version") val schemaVersion: Int = 1,
    @SerialName("erase_epoch") val eraseEpoch: Long = 0L,
    @SerialName("state_rev") val stateRev: Long = 0L,
    val devices: Map<String, DevicePreferenceBucket> = emptyMap(),
)

data class MergedMoodCounts(
    val cGlobal: Map<String, Double>,
    val cHours: Map<String, Map<String, Double>>,
    val cMonths: Map<String, Map<String, Double>>,
    val cImpressions: Map<String, Double>,
)

/**
 * Exact Kotlin port of Python `xmusic.personalization.MoodPriorV2`.
 * Verified against `docs/mood_prior_v2_vectors.json` within 1e-9 tolerance.
 */
object MoodPriorV2 {
    val MOOD_KEYS: List<String> = listOf(
        "relax",
        "energize",
        "sad",
        "sleep",
        "romance",
        "party",
        "commute",
        "feel_good",
        "workout",
        "focus",
    )
    private val MOOD_KEY_SET: Set<String> = MOOD_KEYS.toSet()

    const val HALF_LIFE_GLOBAL_DAYS = 90.0
    const val HALF_LIFE_HOUR_DAYS = 49.0
    const val HALF_LIFE_MONTH_DAYS = 540.0
    const val HALF_LIFE_IMPRESSION_DAYS = 90.0
    const val MAX_BUCKET_AGE_DAYS = 540.0
    const val MS_PER_DAY = 86_400_000.0

    fun slotOfHour(hour: Int): String {
        val h = ((hour % 24) + 24) % 24
        return when {
            h >= 22 || h < 6 -> "night"
            h <= 11 -> "morning"
            h <= 17 -> "day"
            else -> "evening"
        }
    }

    fun slotHours(slot: String): List<Int> = when (slot) {
        "night" -> listOf(22, 23, 0, 1, 2, 3, 4, 5)
        "morning" -> listOf(6, 7, 8, 9, 10, 11)
        "day" -> listOf(12, 13, 14, 15, 16, 17)
        else -> listOf(18, 19, 20, 21)
    }

    fun decay(ageMs: Double, halfLifeDays: Double): Double {
        if (ageMs <= 0.0) return 1.0
        val days = ageMs / MS_PER_DAY
        return 2.0.pow(-days / halfLifeDays)
    }

    private fun clamp(v: Double, lo: Double, hi: Double): Double = max(lo, min(hi, v))

    private fun normalize(weights: Map<String, Double>): Map<String, Double> {
        var total = 0.0
        for (k in MOOD_KEYS) total += weights[k] ?: 0.0
        if (total <= 0.0 || !total.isFinite()) {
            val uni = 1.0 / MOOD_KEYS.size
            return MOOD_KEYS.associateWith { uni }
        }
        val out = LinkedHashMap<String, Double>(MOOD_KEYS.size)
        for (k in MOOD_KEYS) out[k] = (weights[k] ?: 0.0) / total
        return out
    }

    fun rulePriors(
        localHour: Int,
        dayOfWeek: Int,
        isWeekend: Boolean,
        deviceKind: String = "mobile",
        focusMode: Boolean = false,
    ): Map<String, Double> {
        val h = ((localHour % 24) + 24) % 24
        val isMobile = deviceKind == "mobile"
        val w = LinkedHashMap<String, Double>(MOOD_KEYS.size)
        for (k in MOOD_KEYS) w[k] = 1.0

        when {
            h >= 22 || h < 6 -> {
                w["sleep"] = w["sleep"]!! + 2.2
                w["relax"] = w["relax"]!! + 1.6
                w["sad"] = w["sad"]!! + 0.6
                w["romance"] = w["romance"]!! + 0.5
                w["workout"] = w["workout"]!! - 0.5
                w["commute"] = w["commute"]!! - 0.5
            }
            h in 6..11 -> {
                w["energize"] = w["energize"]!! + 1.5
                w["feel_good"] = w["feel_good"]!! + 1.0
                w["sleep"] = w["sleep"]!! - 0.7
                w["party"] = w["party"]!! - 0.5
                if (!isWeekend) {
                    w["focus"] = w["focus"]!! + if (isMobile) 0.9 else 1.2
                    if (isMobile) w["commute"] = w["commute"]!! + 1.1
                }
            }
            h in 12..17 -> {
                w["feel_good"] = w["feel_good"]!! + 0.8
                w["energize"] = w["energize"]!! + 0.8
                w["sleep"] = w["sleep"]!! - 0.7
                if (!isWeekend) {
                    w["focus"] = w["focus"]!! + if (isMobile) 1.4 else 1.8
                    w["workout"] = w["workout"]!! + 0.5
                } else {
                    w["feel_good"] = w["feel_good"]!! + 0.7
                    w["relax"] = w["relax"]!! + 0.5
                }
            }
            else -> {
                w["relax"] = w["relax"]!! + 1.2
                w["feel_good"] = w["feel_good"]!! + 0.7
                w["romance"] = w["romance"]!! + 0.6
                w["sad"] = w["sad"]!! + 0.4
                if (dayOfWeek == 5 || dayOfWeek == 6) {
                    w["party"] = w["party"]!! + 1.8
                    w["energize"] = w["energize"]!! + 0.7
                }
                if (!isWeekend && h in 17..19 && isMobile) {
                    w["commute"] = w["commute"]!! + 1.1
                }
            }
        }

        if (focusMode) {
            w["focus"] = w["focus"]!! + 1.4
            w["relax"] = w["relax"]!! + 0.4
        }

        val clamped = LinkedHashMap<String, Double>(MOOD_KEYS.size)
        for (k in MOOD_KEYS) clamped[k] = max(0.1, w[k] ?: 0.1)
        return normalize(clamped)
    }

    fun mergeAccountBuckets(
        buckets: Map<String, DevicePreferenceBucket>,
        ownDeviceId: String?,
        nowUtcMs: Long,
    ): MergedMoodCounts {
        val cGlobal = LinkedHashMap<String, Double>(MOOD_KEYS.size).apply { MOOD_KEYS.forEach { put(it, 0.0) } }
        val cHours = LinkedHashMap<String, MutableMap<String, Double>>()
        val cMonths = LinkedHashMap<String, MutableMap<String, Double>>()
        val cImpressions = LinkedHashMap<String, Double>(MOOD_KEYS.size).apply { MOOD_KEYS.forEach { put(it, 0.0) } }

        for ((did, bucket) in buckets) {
            if (bucket.refUtcMs <= 0L) continue
            val ageMs = max(0.0, (nowUtcMs - bucket.refUtcMs).toDouble())
            if (ageMs > MAX_BUCKET_AGE_DAYS * MS_PER_DAY) continue
            val isOwn = !ownDeviceId.isNullOrBlank() && did == ownDeviceId
            val slotMul = if (isOwn) 1.0 else 0.6
            val impMul = 1.0

            val dGlobal = decay(ageMs, HALF_LIFE_GLOBAL_DAYS)
            val dHour = decay(ageMs, HALF_LIFE_HOUR_DAYS)
            val dMonth = decay(ageMs, HALF_LIFE_MONTH_DAYS)
            val dImp = decay(ageMs, HALF_LIFE_IMPRESSION_DAYS)

            for ((k, v) in bucket.global) {
                if (k in MOOD_KEY_SET && v.isFinite() && v > 0.0) {
                    cGlobal[k] = (cGlobal[k] ?: 0.0) + v * dGlobal
                }
            }
            for ((hkey, sub) in bucket.hours) {
                val dst = cHours.getOrPut(hkey) { LinkedHashMap() }
                for ((k, v) in sub) {
                    if (k in MOOD_KEY_SET && v.isFinite() && v > 0.0) {
                        dst[k] = (dst[k] ?: 0.0) + v * dHour * slotMul
                    }
                }
            }
            for ((mkey, sub) in bucket.months) {
                val dst = cMonths.getOrPut(mkey) { LinkedHashMap() }
                for ((k, v) in sub) {
                    if (k in MOOD_KEY_SET && v.isFinite() && v > 0.0) {
                        dst[k] = (dst[k] ?: 0.0) + v * dMonth
                    }
                }
            }
            for ((k, v) in bucket.impressions) {
                if (k in MOOD_KEY_SET && v.isFinite() && v > 0.0) {
                    cImpressions[k] = (cImpressions[k] ?: 0.0) + v * dImp * impMul
                }
            }
        }
        return MergedMoodCounts(cGlobal, cHours, cMonths, cImpressions)
    }

    fun scoreBase(
        localHour: Int,
        dayOfWeek: Int,
        isWeekend: Boolean,
        month: Int,
        deviceKind: String = "mobile",
        focusMode: Boolean = false,
        cGlobal: Map<String, Double> = emptyMap(),
        cHours: Map<String, Map<String, Double>> = emptyMap(),
        cMonths: Map<String, Map<String, Double>> = emptyMap(),
        cImpressions: Map<String, Double> = emptyMap(),
    ): Map<String, Double> {
        val pRules = rulePriors(localHour, dayOfWeek, isWeekend, deviceKind, focusMode)

        var nGlobal = 0.0
        for (k in MOOD_KEYS) nGlobal += max(0.0, cGlobal[k] ?: 0.0)
        val pGlobal = LinkedHashMap<String, Double>(MOOD_KEYS.size)
        for (k in MOOD_KEYS) {
            pGlobal[k] = (max(0.0, cGlobal[k] ?: 0.0) + 10.0 * (pRules[k] ?: 0.1)) / (nGlobal + 10.0)
        }

        val dayPrefix = if (isWeekend) "we" else "wd"
        val slot = slotOfHour(localHour)
        val cSlot = LinkedHashMap<String, Double>(MOOD_KEYS.size).apply { MOOD_KEYS.forEach { put(it, 0.0) } }
        for (hr in slotHours(slot)) {
            val sub = cHours["$dayPrefix:$hr"] ?: continue
            for (k in MOOD_KEYS) {
                cSlot[k] = (cSlot[k] ?: 0.0) + max(0.0, sub[k] ?: 0.0)
            }
        }
        var nSlot = 0.0
        for (k in MOOD_KEYS) nSlot += cSlot[k] ?: 0.0
        val pSlot = LinkedHashMap<String, Double>(MOOD_KEYS.size)
        for (k in MOOD_KEYS) {
            pSlot[k] = ((cSlot[k] ?: 0.0) + 8.0 * (pGlobal[k] ?: 0.1)) / (nSlot + 8.0)
        }

        val m = month.coerceIn(1, 12)
        val mPrev = if (m == 1) 12 else m - 1
        val mNext = if (m == 12) 1 else m + 1
        var activeMonths = 0
        for (mi in 1..12) {
            val sub = cMonths[mi.toString()] ?: continue
            var mt = 0.0
            for (k in MOOD_KEYS) mt += max(0.0, sub[k] ?: 0.0)
            if (mt >= 1.0) activeMonths++
        }

        val pMonth = if (activeMonths >= 2) {
            val curM = cMonths[m.toString()].orEmpty()
            val prvM = cMonths[mPrev.toString()].orEmpty()
            val nxtM = cMonths[mNext.toString()].orEmpty()
            val cMs = LinkedHashMap<String, Double>(MOOD_KEYS.size)
            var nMs = 0.0
            for (k in MOOD_KEYS) {
                val v = max(0.0, curM[k] ?: 0.0) +
                    0.35 * max(0.0, prvM[k] ?: 0.0) +
                    0.35 * max(0.0, nxtM[k] ?: 0.0)
                cMs[k] = v
                nMs += v
            }
            LinkedHashMap<String, Double>(MOOD_KEYS.size).apply {
                for (k in MOOD_KEYS) {
                    put(k, ((cMs[k] ?: 0.0) + 12.0 * (pGlobal[k] ?: 0.1)) / (nMs + 12.0))
                }
            }
        } else {
            pGlobal
        }

        val rawHier = LinkedHashMap<String, Double>(MOOD_KEYS.size)
        for (k in MOOD_KEYS) {
            rawHier[k] = exp(
                0.60 * ln(max(pSlot[k] ?: 1e-6, 1e-6)) +
                    0.25 * ln(max(pMonth[k] ?: 1e-6, 1e-6)) +
                    0.15 * ln(max(pGlobal[k] ?: 1e-6, 1e-6)),
            )
        }
        val pHier = normalize(rawHier)

        val rawBase = LinkedHashMap<String, Double>(MOOD_KEYS.size)
        for (k in MOOD_KEYS) {
            val clicks = max(0.0, cGlobal[k] ?: 0.0)
            val imps = max(0.0, cImpressions[k] ?: 0.0)
            val ignored = max(0.0, imps - clicks)
            val ctr = (clicks + 1.0) / (clicks + ignored + 10.0)
            val mCtr = clamp(ctr / 0.10, 0.35, 1.5)
            rawBase[k] = max((pHier[k] ?: 1e-4) * mCtr, 1e-4)
        }
        return normalize(rawBase)
    }

    /** Zero-centered mobile sensor residual over all 10 categories (strictly zero sum, bounded [-0.8, 0.8]). */
    fun sensorMoodResiduals(snapshot: ContextSnapshot): Map<String, Double> {
        val raw = DoubleArray(MOOD_KEYS.size)
        fun add(key: String, delta: Double) {
            val idx = MOOD_KEYS.indexOf(key)
            if (idx >= 0) raw[idx] += delta
        }
        val h = snapshot.localHour
        val isNight = h >= 22 || h < 6
        val isDay = h in 8..18
        if (snapshot.lightBucket == LightBucket.DARK || snapshot.lightBucket == LightBucket.DIM) {
            val d = if (snapshot.lightBucket == LightBucket.DARK) 0.45 else 0.22
            add("sleep", d)
            add("relax", d * 0.7)
            add("sad", d * 0.35)
            add("workout", -d * 0.5)
        } else if (snapshot.lightBucket == LightBucket.BRIGHT && isDay) {
            add("energize", 0.30)
            add("feel_good", 0.25)
            add("sleep", -0.35)
        }
        if (snapshot.motion == MotionClass.MOVING || snapshot.motion == MotionClass.VIGOROUS) {
            val m = if (snapshot.motion == MotionClass.VIGOROUS) 0.65 else 0.35
            add("workout", m)
            add("commute", if (snapshot.motion == MotionClass.MOVING) 0.40 else 0.15)
            add("energize", m * 0.45)
            add("sleep", -m * 0.7)
            add("focus", -m * 0.3)
        }
        if ((snapshot.pose == PoseClass.FACE_DOWN_OVERHEAD ||
                snapshot.pose == PoseClass.SIDE_LEFT ||
                snapshot.pose == PoseClass.SIDE_RIGHT) &&
            (snapshot.lightBucket == LightBucket.DARK || snapshot.lightBucket == LightBucket.DIM)
        ) {
            add("sleep", 0.35)
            add("relax", 0.25)
        }
        if (snapshot.dnd == DndState.RESTRICTED) {
            add("focus", 0.35)
            add("relax", 0.25)
            add("sleep", if (isNight) 0.35 else 0.0)
            add("party", -0.35)
        }
        val alarmMin = snapshot.minutesToNextAlarm
        if (!snapshot.alarmMissing && alarmMin != null && alarmMin in 1..540 && h >= 21) {
            add("sleep", 0.45)
            add("relax", 0.20)
        }
        if (snapshot.charging == ChargingState.CHARGING && isNight) {
            add("sleep", 0.25)
            add("relax", 0.15)
        }
        if (snapshot.audioRoute == AudioRoute.CAR_AUDIO) {
            add("commute", 0.55)
            add("energize", 0.20)
            add("sleep", -0.40)
        } else if (isDay && (snapshot.audioRoute == AudioRoute.WIRED_HEADSET ||
                snapshot.audioRoute == AudioRoute.BLUETOOTH_A2DP ||
                snapshot.audioRoute == AudioRoute.USB_AUDIO)
        ) {
            add("focus", 0.18)
            add("commute", 0.15)
        }

        // Project simultaneously onto {sum = 0} ∩ [-0.8, 0.8]^10.
        val projected = DoubleArray(MOOD_KEYS.size) { raw[it] }
        repeat(4) {
            val mean = projected.average()
            for (i in projected.indices) {
                projected[i] = clamp(projected[i] - mean, -0.8, 0.8)
            }
        }
        // Distribute any remaining sum across entries with headroom so bounds stay exact.
        repeat(8) {
            val residualSum = projected.sum()
            if (abs(residualSum) < 1e-12) return@repeat
            val slack = projected.indices.filter { i ->
                if (residualSum > 0.0) projected[i] > -0.8 + 1e-12 else projected[i] < 0.8 - 1e-12
            }
            if (slack.isEmpty()) return@repeat
            val share = residualSum / slack.size
            for (i in slack) {
                projected[i] = clamp(projected[i] - share, -0.8, 0.8)
            }
        }
        val out = LinkedHashMap<String, Double>(MOOD_KEYS.size)
        for (i in MOOD_KEYS.indices) {
            out[MOOD_KEYS[i]] = projected[i]
        }
        return out
    }

    /** Combines base 10-mood probabilities with zero-centered mobile residuals in log space. */
    fun scoreMobile(
        snapshot: ContextSnapshot,
        merged: MergedMoodCounts,
        linearResidual: Map<String, Double> = emptyMap(),
        alpha: Double = 0.0,
    ): Map<String, Double> {
        val base = scoreBase(
            localHour = snapshot.localHour,
            dayOfWeek = snapshot.dayOfWeek,
            isWeekend = snapshot.isWeekend,
            month = snapshot.month,
            deviceKind = "mobile",
            focusMode = false,
            cGlobal = merged.cGlobal,
            cHours = merged.cHours,
            cMonths = merged.cMonths,
            cImpressions = merged.cImpressions,
        )
        val sensorRes = sensorMoodResiduals(snapshot)
        val a = clamp(alpha, 0.0, 0.5)
        val linRaw = DoubleArray(MOOD_KEYS.size) { i -> linearResidual[MOOD_KEYS[i]] ?: 0.0 }
        val linMean = linRaw.average()
        val logits = DoubleArray(MOOD_KEYS.size) { i ->
            val k = MOOD_KEYS[i]
            val logBase = ln(max(base[k] ?: 1e-4, 1e-4))
            val rSensor = sensorRes[k] ?: 0.0
            val rLin = clamp(linRaw[i] - linMean, -1.5, 1.5)
            logBase + rSensor + a * rLin
        }
        val probs = softmax(logits)
        return LinkedHashMap<String, Double>(MOOD_KEYS.size).apply {
            for (i in MOOD_KEYS.indices) put(MOOD_KEYS[i], probs[i])
        }
    }
}

/**
 * Compact 10-class L2-regularized multinomial logistic residual model trained ONLY on mobile sensor contexts.
 * Produces zero-centered logits added on top of log(p_base) via gated alpha (starts at 0.0).
 */
class MoodResidualLinear(
    private val weights: DoubleArray = DoubleArray(NUM_CLASSES * NUM_FEATURES),
    private val biases: DoubleArray = DoubleArray(NUM_CLASSES),
) {
    fun residual(snapshot: ContextSnapshot): Map<String, Double> {
        val x = encode(snapshot)
        val raw = DoubleArray(NUM_CLASSES) { c ->
            var sum = biases[c]
            val off = c * NUM_FEATURES
            for (f in 0 until NUM_FEATURES) sum += weights[off + f] * x[f]
            sum
        }
        val mean = raw.average()
        val out = LinkedHashMap<String, Double>(NUM_CLASSES).apply {
            for (c in 0 until NUM_CLASSES) {
                put(MoodPriorV2.MOOD_KEYS[c], (raw[c] - mean).coerceIn(-1.5, 1.5))
            }
        }
        val mean2 = out.values.average()
        for (k in MoodPriorV2.MOOD_KEYS) out[k] = (out[k] ?: 0.0) - mean2
        return out
    }

    fun train(
        samples: List<Triple<ContextSnapshot, String, Double>>,
        lr: Double = 0.08,
        l2: Double = 0.12,
        epochs: Int = 25,
    ) {
        if (samples.isEmpty()) return
        for (ep in 0 until epochs) {
            for ((snap, key, weight) in samples) {
                val target = MoodPriorV2.MOOD_KEYS.indexOf(key)
                if (target < 0 || weight <= 0.0 || !weight.isFinite()) continue
                val x = encode(snap)
                val logits = DoubleArray(NUM_CLASSES) { c ->
                    var s = biases[c]
                    val off = c * NUM_FEATURES
                    for (f in 0 until NUM_FEATURES) s += weights[off + f] * x[f]
                    s
                }
                val probs = softmax(logits)
                for (c in 0 until NUM_CLASSES) {
                    val y = if (c == target) 1.0 else 0.0
                    val grad = (probs[c] - y) * weight
                    val off = c * NUM_FEATURES
                    biases[c] -= lr * (grad + l2 * biases[c])
                    for (f in 0 until NUM_FEATURES) {
                        weights[off + f] -= lr * (grad * x[f] + l2 * weights[off + f])
                    }
                }
            }
        }
        // Keep weights bounded for numerical stability on small datasets.
        for (i in weights.indices) {
            if (!weights[i].isFinite() || abs(weights[i]) > 3.0) {
                weights[i] = weights[i].takeIf { it.isFinite() }?.coerceIn(-3.0, 3.0) ?: 0.0
            }
        }
    }

    companion object {
        const val NUM_CLASSES = 10
        const val NUM_FEATURES = 10

        fun encode(s: ContextSnapshot): DoubleArray = doubleArrayOf(
            if (s.lightBucket == LightBucket.DARK || s.lightBucket == LightBucket.DIM) 1.0 else 0.0,
            if (s.lightBucket == LightBucket.BRIGHT) 1.0 else 0.0,
            if (s.motion == MotionClass.MOVING || s.motion == MotionClass.VIGOROUS) 1.0 else 0.0,
            if (s.pose == PoseClass.FACE_DOWN_OVERHEAD || s.pose == PoseClass.SIDE_LEFT || s.pose == PoseClass.SIDE_RIGHT) 1.0 else 0.0,
            if (s.dnd == DndState.RESTRICTED) 1.0 else 0.0,
            if (s.charging == ChargingState.CHARGING) 1.0 else 0.0,
            if (s.audioRoute == AudioRoute.CAR_AUDIO) 1.0 else 0.0,
            if (s.audioRoute == AudioRoute.WIRED_HEADSET || s.audioRoute == AudioRoute.BLUETOOTH_A2DP || s.audioRoute == AudioRoute.USB_AUDIO) 1.0 else 0.0,
            if (!s.alarmMissing && s.minutesToNextAlarm != null && s.minutesToNextAlarm in 1..540) 1.0 else 0.0,
            if (s.isWeekend) 1.0 else 0.0,
        )
    }
}
