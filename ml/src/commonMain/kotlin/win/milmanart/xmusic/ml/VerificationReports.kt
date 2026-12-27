package win.milmanart.xmusic.ml

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sqrt

/** Outcome of verifying where a loaded model actually executes. */
enum class PlacementStatus {
    /** Strong evidence proves the requested accelerator ran the model (for NPU: profiler or strict no-fallback). */
    Verified,

    /** Part of the graph ran on another provider (typically CPU); hybrid/mixed placement. */
    Mixed,

    /** No trustworthy evidence yet (provider availability, SoC detection or load success alone are NOT proof). */
    Unknown,

    /** Requested placement did not happen (CPU fallback, strict-mode violation, load failure). */
    Failed,
}

/**
 * Kind of placement evidence.
 *
 * Weak evidence ([PROVIDER_AVAILABLE], [SOC_DETECTED], [LOAD_SUCCEEDED]) is never enough to classify
 * an accelerator (GPU/NPU) placement as [PlacementStatus.Verified].
 */
enum class PlacementEvidenceKind {
    PROVIDER_AVAILABLE,
    SOC_DETECTED,
    LOAD_SUCCEEDED,

    /** Explicit profiler node/subgraph assignment report. Strong evidence. */
    PROFILER_NODE_ASSIGNMENT,

    /** Strict run mode with CPU fallback disabled completed successfully. Strong only when requested.strict. */
    STRICT_NO_CPU_FALLBACK,

    /** No evidence available. */
    NONE,
}

/** One piece of placement evidence with a human-readable detail for diagnostics. */
data class PlacementEvidence(
    val kind: PlacementEvidenceKind,
    val detail: String = "",
)

/**
 * Reported execution of one provider/provider partition. [nodeCount]/[nodeFraction] are optional
 * profiler details (fraction in `0.0..1.0`).
 */
data class ProviderAssignment(
    val provider: String,
    val accelerator: Accelerator,
    val nodeCount: Int? = null,
    val nodeFraction: Double? = null,
) {
    init {
        require(nodeCount == null || nodeCount >= 0) { "nodeCount must be >= 0, got $nodeCount" }
        require(nodeFraction == null || (nodeFraction.isFinite() && nodeFraction in 0.0..1.0)) {
            "nodeFraction must be a finite value in 0..1, got $nodeFraction"
        }
    }

    /** Both fields were reported but disagree about whether this provider executed any nodes. */
    val isContradictory: Boolean
        get() = nodeCount != null && nodeFraction != null &&
            ((nodeCount > 0) != (nodeFraction > 0.0))

    /**
     * True when the assignment says nodes actually ran. An explicitly zero count or fraction means
     * no nodes; a contradictory report is treated as active (never silently ignored).
     */
    val isActive: Boolean
        get() = when {
            isContradictory -> true
            nodeCount == 0 && (nodeFraction == null || nodeFraction <= 0.0) -> false
            nodeFraction == 0.0 && (nodeCount == null || nodeCount <= 0) -> false
            else -> true
        }
}

/** What the caller asked for. Kept strictly separate from [ActualPlacement]. */
data class RequestedPlacement(
    val deviceId: String,
    val accelerator: Accelerator,
    val backend: Backend,
    val provider: String = backend.provider,
    /** Strict = CPU fallback is disabled; a CPU assignment makes the placement [PlacementStatus.Failed]. */
    val strict: Boolean = false,
)

/** What the runtime/profiler reports actually happened. */
data class ActualPlacement(
    val assignments: List<ProviderAssignment> = emptyList(),
) {
    /**
     * Assignments that actually executed nodes. Explicitly zero counts/fractions are ignored; a report
     * whose count and fraction contradict each other stays active and flags [contradictory].
     */
    val activeAssignments: List<ProviderAssignment>
        get() = assignments.filter { it.isActive }

    /** True when any assignment reports contradictory node count/fraction evidence. */
    val contradictory: Boolean get() = assignments.any { it.isContradictory }

    val reported: Boolean get() = activeAssignments.isNotEmpty()
    val accelerators: Set<Accelerator> get() = activeAssignments.map { it.accelerator }.toSet()
    val hasCpu: Boolean get() = activeAssignments.any { it.accelerator == Accelerator.CPU }

    fun hasRequested(accelerator: Accelerator): Boolean =
        activeAssignments.any { it.accelerator == accelerator }
}

/** Stable reason-code constants for [PlacementReport.reasonCode]. */
object PlacementReasons {
    const val VERIFIED = "placement_verified"
    const val MIXED_PARTIAL_FALLBACK = "mixed_partial_fallback"
    const val UNKNOWN_NO_EVIDENCE = "unknown_no_evidence"
    const val UNKNOWN_NOT_PROVEN = "unknown_not_proven"
    const val FAILED_CPU_FALLBACK = "failed_cpu_fallback"
    const val FAILED_STRICT_VIOLATION = "failed_strict_violation"
    const val FAILED_LOAD = "failed_load"
}

/**
 * Placement verification report for one loaded session/run.
 *
 * Hard invariant (enforced by [assess]): an NPU (or GPU) placement is NEVER [PlacementStatus.Verified]
 * based only on provider availability, SoC detection or successful load. Verified requires either
 * [PlacementEvidenceKind.PROFILER_NODE_ASSIGNMENT] with all assignments on the requested accelerator,
 * or (only when [RequestedPlacement.strict] is true) [PlacementEvidenceKind.STRICT_NO_CPU_FALLBACK]
 * with no contradicting CPU assignment. Anything weaker is [PlacementStatus.Unknown], or [Mixed]/
 * [Failed] when assignments show fallback.
 */
class PlacementReport private constructor(
    requested: RequestedPlacement,
    actual: ActualPlacement = ActualPlacement(),
    val status: PlacementStatus,
    evidence: List<PlacementEvidence> = emptyList(),
    val reasonCode: String = "",
    val message: String = "",
) {
    /** Defensive snapshots: mutating a caller-owned list after assess() cannot change this report. */
    val requested: RequestedPlacement = requested
    val actual: ActualPlacement = ActualPlacement(actual.assignments.toList())
    val evidence: List<PlacementEvidence> = evidence.toList()

    init {
        // The invariant is enforced at construction, not just by convention: a report cannot claim
        // Verified without valid strong evidence and matching active assignments.
        require(status != PlacementStatus.Verified || verifiedEvidenceValid()) {
            "PlacementReport cannot be Verified without valid placement evidence and assignments"
        }
    }

    private fun verifiedEvidenceValid(): Boolean {
        if (actual.contradictory) return false
        val active = actual.activeAssignments
        val profiler = evidence.any { it.kind == PlacementEvidenceKind.PROFILER_NODE_ASSIGNMENT }
        val strictEvidence = requested.strict &&
            evidence.any { it.kind == PlacementEvidenceKind.STRICT_NO_CPU_FALLBACK }
        if (requested.accelerator == Accelerator.CPU) {
            val nonCpu = active.any { it.accelerator != Accelerator.CPU }
            val cpuAssignmentOk = active.isEmpty() || active.any { it.accelerator == Accelerator.CPU }
            val cpuEvidence = evidence.any {
                it.kind == PlacementEvidenceKind.PROFILER_NODE_ASSIGNMENT ||
                    it.kind == PlacementEvidenceKind.LOAD_SUCCEEDED ||
                    it.kind == PlacementEvidenceKind.STRICT_NO_CPU_FALLBACK
            }
            return !nonCpu && cpuAssignmentOk && cpuEvidence
        }
        if (requested.strict && active.any { it.accelerator == Accelerator.CPU }) return false
        val strong = profiler || strictEvidence
        if (!strong) return false
        if (active.isEmpty()) return strictEvidence
        val hasRequested = active.any { it.accelerator == requested.accelerator }
        val hasCpu = active.any { it.accelerator == Accelerator.CPU }
        val hasOther = active.any { it.accelerator != requested.accelerator && it.accelerator != Accelerator.CPU }
        return hasRequested && !hasCpu && !hasOther
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PlacementReport) return false
        return requested == other.requested && actual == other.actual && status == other.status &&
            evidence == other.evidence && reasonCode == other.reasonCode && message == other.message
    }

    override fun hashCode(): Int {
        var result = requested.hashCode()
        result = 31 * result + actual.hashCode()
        result = 31 * result + status.hashCode()
        result = 31 * result + evidence.hashCode()
        result = 31 * result + reasonCode.hashCode()
        result = 31 * result + message.hashCode()
        return result
    }

    override fun toString(): String =
        "PlacementReport(requested=$requested, actual=$actual, status=$status, evidence=$evidence, " +
            "reasonCode=$reasonCode, message=$message)"

    val isVerified: Boolean get() = status == PlacementStatus.Verified
    val hasStrongEvidence: Boolean
        get() = evidence.any { it.kind == PlacementEvidenceKind.PROFILER_NODE_ASSIGNMENT } ||
            (requested.strict && evidence.any { it.kind == PlacementEvidenceKind.STRICT_NO_CPU_FALLBACK })

    /** Recomputes the status from the stored facts; a consistent report always matches [status]. */
    fun recomputedStatus(): PlacementStatus = assess(requested, actual, evidence).status

    companion object {
        /**
         * Classifies placement from requested placement, actual assignments and evidence, enforcing
         * the NPU/GPU verification invariant. Pure and deterministic.
         */
        fun assess(
            requested: RequestedPlacement,
            actual: ActualPlacement = ActualPlacement(),
            evidence: List<PlacementEvidence> = emptyList(),
        ): PlacementReport {
            val active = actual.activeAssignments
            val contradictory = actual.contradictory
            val profiler = evidence.any { it.kind == PlacementEvidenceKind.PROFILER_NODE_ASSIGNMENT }
            val strictEvidence = requested.strict &&
                evidence.any { it.kind == PlacementEvidenceKind.STRICT_NO_CPU_FALLBACK }
            val strong = profiler || strictEvidence
            val accelLabel = requested.accelerator.name

            // CPU request: nothing stronger to fake, a successful load or CPU assignment confirms it.
            if (requested.accelerator == Accelerator.CPU) {
                val cpuAssignmentOk = active.isEmpty() || active.any { it.accelerator == Accelerator.CPU }
                val nonCpu = active.any { it.accelerator != Accelerator.CPU }
                val cpuEvidence = evidence.any {
                    it.kind == PlacementEvidenceKind.PROFILER_NODE_ASSIGNMENT ||
                        it.kind == PlacementEvidenceKind.LOAD_SUCCEEDED ||
                        it.kind == PlacementEvidenceKind.STRICT_NO_CPU_FALLBACK
                }
                return when {
                    contradictory -> PlacementReport(
                        requested, actual, PlacementStatus.Unknown, evidence,
                        PlacementReasons.UNKNOWN_NOT_PROVEN,
                        "placement assignments contain contradictory node count/fraction evidence",
                    )
                    nonCpu || !cpuAssignmentOk -> PlacementReport(
                        requested, actual, PlacementStatus.Mixed, evidence,
                        PlacementReasons.MIXED_PARTIAL_FALLBACK,
                        "requested CPU but assignments include a non-CPU accelerator: ${active.map { it.accelerator }.distinct()}",
                    )
                    cpuEvidence -> PlacementReport(
                        requested, actual, PlacementStatus.Verified, evidence,
                        PlacementReasons.VERIFIED, "CPU placement confirmed",
                    )
                    else -> PlacementReport(
                        requested, actual, PlacementStatus.Unknown, evidence,
                        PlacementReasons.UNKNOWN_NO_EVIDENCE, "no placement evidence for CPU request",
                    )
                }
            }

            val hasRequested = active.any { it.accelerator == requested.accelerator }
            val hasCpu = active.any { it.accelerator == Accelerator.CPU }
            val hasOther = active.any { it.accelerator != requested.accelerator && it.accelerator != Accelerator.CPU }

            // Strict mode: ANY CPU assignment violates strict placement, even with profiler evidence.
            if (requested.strict && hasCpu) {
                return PlacementReport(
                    requested, actual, PlacementStatus.Failed, evidence,
                    PlacementReasons.FAILED_STRICT_VIOLATION,
                    "strict $accelLabel requested but CPU assignment was reported",
                )
            }

            // Contradictory node count/fraction evidence is never trusted as verified or mixed.
            if (contradictory) {
                return PlacementReport(
                    requested, actual, PlacementStatus.Unknown, evidence,
                    PlacementReasons.UNKNOWN_NOT_PROVEN,
                    "placement assignments contain contradictory node count/fraction evidence",
                )
            }

            if (!strong) {
                return when {
                    active.isEmpty() -> PlacementReport(
                        requested, actual, PlacementStatus.Unknown, evidence,
                        if (requested.accelerator == Accelerator.NPU) PlacementReasons.UNKNOWN_NOT_PROVEN
                        else PlacementReasons.UNKNOWN_NO_EVIDENCE,
                        "$accelLabel placement is not proven: provider availability, SoC detection and load success are not sufficient evidence",
                    )
                    hasCpu && !hasRequested -> PlacementReport(
                        requested, actual, PlacementStatus.Failed, evidence,
                        PlacementReasons.FAILED_CPU_FALLBACK,
                        "requested $accelLabel but only CPU execution was reported",
                    )
                    hasCpu -> PlacementReport(
                        requested, actual, PlacementStatus.Mixed, evidence,
                        PlacementReasons.MIXED_PARTIAL_FALLBACK,
                        "requested $accelLabel partially fell back to CPU (self-reported, unverified)",
                    )
                    hasOther -> PlacementReport(
                        requested, actual, PlacementStatus.Failed, evidence,
                        PlacementReasons.FAILED_CPU_FALLBACK,
                        "requested $accelLabel but assignments used ${active.map { it.accelerator }.distinct()}",
                    )
                    else -> PlacementReport(
                        requested, actual, PlacementStatus.Unknown, evidence,
                        PlacementReasons.UNKNOWN_NOT_PROVEN,
                        "self-reported $accelLabel execution without profiler or strict evidence is not verified",
                    )
                }
            }

            // Strong evidence present from here on.
            if (active.isEmpty()) {
                return if (strictEvidence) {
                    PlacementReport(
                        requested, actual, PlacementStatus.Verified, evidence,
                        PlacementReasons.VERIFIED,
                        "strict $accelLabel run completed with CPU fallback disabled",
                    )
                } else {
                    PlacementReport(
                        requested, actual, PlacementStatus.Unknown, evidence,
                        PlacementReasons.UNKNOWN_NO_EVIDENCE,
                        "profiler evidence carries no node assignments",
                    )
                }
            }
            if (hasCpu && !hasRequested) {
                return PlacementReport(
                    requested, actual, PlacementStatus.Failed, evidence,
                    PlacementReasons.FAILED_CPU_FALLBACK,
                    "requested $accelLabel but only CPU assignment was reported",
                )
            }
            if (hasCpu) {
                return PlacementReport(
                    requested, actual, PlacementStatus.Mixed, evidence,
                    PlacementReasons.MIXED_PARTIAL_FALLBACK,
                    "requested $accelLabel but part of the graph ran on CPU",
                )
            }
            if (hasOther) {
                return PlacementReport(
                    requested, actual, PlacementStatus.Failed, evidence,
                    PlacementReasons.FAILED_CPU_FALLBACK,
                    "requested $accelLabel but assignments used ${active.map { it.accelerator }.distinct()}",
                )
            }
            if (!hasRequested) {
                return PlacementReport(
                    requested, actual, PlacementStatus.Unknown, evidence,
                    PlacementReasons.UNKNOWN_NOT_PROVEN,
                    "no assignment for requested $accelLabel in profiler report",
                )
            }
            if (contradictory) {
                return PlacementReport(
                    requested, actual, PlacementStatus.Unknown, evidence,
                    PlacementReasons.UNKNOWN_NOT_PROVEN,
                    "placement assignments contain contradictory node count/fraction evidence",
                )
            }
            return PlacementReport(
                requested, actual, PlacementStatus.Verified, evidence,
                PlacementReasons.VERIFIED,
                "$accelLabel placement confirmed by ${if (profiler) "profiler node assignments" else "strict no-fallback evidence"}",
            )
        }

        /** Explicit failed placement (e.g. runtime load/run error). */
        fun failed(
            requested: RequestedPlacement,
            reasonCode: String = PlacementReasons.FAILED_LOAD,
            message: String = "placement failed",
            evidence: List<PlacementEvidence> = emptyList(),
            actual: ActualPlacement = ActualPlacement(),
        ): PlacementReport = PlacementReport(requested, actual, PlacementStatus.Failed, evidence, reasonCode, message)

        /** Explicit unknown placement (no trustworthy evidence yet). */
        fun unknown(
            requested: RequestedPlacement,
            reasonCode: String = PlacementReasons.UNKNOWN_NO_EVIDENCE,
            message: String = "placement not verified",
            evidence: List<PlacementEvidence> = emptyList(),
            actual: ActualPlacement = ActualPlacement(),
        ): PlacementReport = PlacementReport(requested, actual, PlacementStatus.Unknown, evidence, reasonCode, message)
    }
}

/**
 * Raw benchmark measurement of one model/device candidate.
 *
 * Times are milliseconds on a monotonic clock. [audioMs] is the useful audio duration produced per
 * sample (for Focus MDX STEP_48 = 278640 frames at 48 kHz = 5805 ms). [sampleMs] are warm measured
 * runs; [warmupMs] are discarded warmup runs; [coldCompileMs] is the first-load/compile cost
 * (LiteRT/QNN compile, ORT session init). [realtimeFactor] = p50 / audioMs; [speedRatio] = audioMs / p50.
 * Focus guideline: speedRatio >= 1.15 (p50 <= ~5048 ms for a 5805 ms step).
 */
data class BenchmarkResult(
    val modelId: String = "",
    val modelVersion: String = "",
    val deviceId: String = "",
    val backend: Backend = Backend.UNKNOWN,
    val coldCompileMs: Long? = null,
    val warmupMs: List<Long> = emptyList(),
    val sampleMs: List<Long> = emptyList(),
    val audioMs: Double = 0.0,
    val memoryBytes: Long? = null,
    val errors: List<String> = emptyList(),
    val measuredAtEpochMs: Long = 0L,
) {
    val sampleCount: Int get() = sampleMs.size
    val hasErrors: Boolean get() = errors.isNotEmpty()

    /** Nearest-rank percentile in milliseconds (deterministic for any sample count). */
    fun percentileMs(q: Double): Double? {
        if (sampleMs.isEmpty()) return null
        require(q > 0.0 && q <= 1.0) { "percentile must be in (0, 1], got $q" }
        val sorted = sampleMs.sorted()
        val rank = ceil(q * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1].toDouble()
    }

    val p50Ms: Double? get() = percentileMs(0.50)
    val p95Ms: Double? get() = percentileMs(0.95)
    val medianMs: Double? get() = p50Ms

    /** Realtime factor = median processing time / useful audio duration. Lower is better; < 1 is realtime. */
    val realtimeFactor: Double?
        get() {
            if (audioMs <= 0.0) return null
            val p = p50Ms ?: return null
            return p / audioMs
        }

    /** Speed ratio = useful audio duration / median processing time. Focus guideline: >= 1.15. */
    val speedRatio: Double?
        get() {
            if (audioMs <= 0.0) return null
            val p = p50Ms ?: return null
            if (p <= 0.0) return null
            return audioMs / p
        }

    /** p95 realtime factor (tail latency); null when no samples/audio duration. */
    val p95RealtimeFactor: Double?
        get() {
            if (audioMs <= 0.0) return null
            val p = p95Ms ?: return null
            return p / audioMs
        }
}

/** Performance thresholds derived from the Focus guideline (`STEP_48` = 5805 ms, speed >= 1.15x). */
data class PerformanceBudget(
    val minSpeedRatio: Double = 1.15,
    val maxRealtimeFactor: Double = 1.0 / 1.15,
    val maxP95RealtimeFactor: Double = 1.0,
)

/** Stable codes in [BenchmarkVerdict.reasons]. */
object BenchmarkReasons {
    const val NO_SAMPLES = "no_samples"
    const val INVALID_AUDIO_DURATION = "invalid_audio_duration"
    const val RUNTIME_ERRORS = "runtime_errors"
    const val MEDIAN_RTF_EXCEEDED = "median_realtime_factor_exceeded"
    const val P95_RTF_EXCEEDED = "p95_realtime_factor_exceeded"
    const val SPEED_RATIO_BELOW_MIN = "speed_ratio_below_min"
}

/** Result of [BenchmarkEvaluator.evaluate]: whether a candidate is fast enough and whether it is a slow mode. */
data class BenchmarkVerdict(
    val withinBudget: Boolean,
    val slowMode: Boolean,
    val reasons: List<String>,
    val realtimeFactor: Double?,
    val p95RealtimeFactor: Double?,
    val speedRatio: Double?,
)

/** Evaluates [BenchmarkResult]s against a [PerformanceBudget]; never guesses missing measurements. */
object BenchmarkEvaluator {
    fun evaluate(result: BenchmarkResult, budget: PerformanceBudget = PerformanceBudget()): BenchmarkVerdict {
        val reasons = ArrayList<String>()
        if (result.sampleMs.isEmpty()) reasons.add(BenchmarkReasons.NO_SAMPLES)
        if (result.audioMs <= 0.0) reasons.add(BenchmarkReasons.INVALID_AUDIO_DURATION)
        if (result.errors.isNotEmpty()) reasons.add(BenchmarkReasons.RUNTIME_ERRORS)
        val rtf = result.realtimeFactor
        val p95 = result.p95RealtimeFactor
        val speed = result.speedRatio
        if (result.sampleMs.isNotEmpty() && result.audioMs > 0.0) {
            if (rtf == null || rtf > budget.maxRealtimeFactor) reasons.add(BenchmarkReasons.MEDIAN_RTF_EXCEEDED)
            if (p95 == null || p95 > budget.maxP95RealtimeFactor) reasons.add(BenchmarkReasons.P95_RTF_EXCEEDED)
            if (speed == null || speed < budget.minSpeedRatio) reasons.add(BenchmarkReasons.SPEED_RATIO_BELOW_MIN)
        }
        val slow = (rtf != null && rtf > budget.maxRealtimeFactor) ||
            (p95 != null && p95 > budget.maxP95RealtimeFactor)
        return BenchmarkVerdict(
            withinBudget = reasons.isEmpty(),
            slowMode = slow,
            reasons = reasons,
            realtimeFactor = rtf,
            p95RealtimeFactor = p95,
            speedRatio = speed,
        )
    }
}

/** Tolerances for comparing model output against a reference tensor/PCM (store per model & precision). */
data class FidelityTolerance(
    val maxAbsError: Double = 1e-3,
    val maxRmsError: Double = 1e-4,
    val maxMeanOffset: Double = 1e-3,
    val minCorrelation: Double = 0.999,
    val maxLengthDelta: Int = 0,
)

/** Stable failure codes in [FidelityReport.failureCodes]. */
object FidelityFailures {
    const val NON_FINITE = "non_finite_values"
    const val LENGTH_MISMATCH = "length_mismatch"
    const val EMPTY = "empty_reference"
    const val MAX_ABS_EXCEEDED = "max_abs_error_exceeded"
    const val RMS_EXCEEDED = "rms_error_exceeded"
    const val OFFSET_EXCEEDED = "mean_offset_exceeded"
    const val CORRELATION_LOW = "correlation_below_min"
}

/**
 * Numerical fidelity report of an output tensor against a reference.
 *
 * Checks finiteness (NaN/Inf), length, mean offset (DC bias = mean(actual - reference)), max absolute
 * error, RMS error and Pearson correlation against [tolerance]. [passed] is true only when there
 * are no failure codes. A non-finite output always fails and skips metric comparison.
 */
data class FidelityReport(
    val modelId: String = "",
    val precision: Precision = Precision.UNKNOWN,
    val expectedLength: Int = 0,
    val actualLength: Int = 0,
    val comparedSamples: Int = 0,
    val nonFiniteCount: Int = 0,
    val maxAbsError: Double = Double.POSITIVE_INFINITY,
    val rmsError: Double = Double.POSITIVE_INFINITY,
    val meanOffset: Double = Double.POSITIVE_INFINITY,
    val correlation: Double = Double.NaN,
    val tolerance: FidelityTolerance = FidelityTolerance(),
    val failureCodes: List<String> = emptyList(),
) {
    val passed: Boolean get() = failureCodes.isEmpty()
    val failure: String? get() = failureCodes.firstOrNull()
    val finite: Boolean get() = nonFiniteCount == 0
    val lengthMatches: Boolean get() = expectedLength == actualLength
}

/** Computes [FidelityReport]s from reference and actual float buffers. Pure and deterministic. */
object FidelityEvaluator {
    fun evaluate(
        reference: FloatArray,
        actual: FloatArray,
        tolerance: FidelityTolerance = FidelityTolerance(),
        modelId: String = "",
        precision: Precision = Precision.UNKNOWN,
    ): FidelityReport {
        val failures = ArrayList<String>()
        val expectedLen = reference.size
        val actualLen = actual.size
        if (expectedLen != actualLen && abs(expectedLen - actualLen) > tolerance.maxLengthDelta) {
            failures.add(FidelityFailures.LENGTH_MISMATCH)
        }
        if (expectedLen == 0 || actualLen == 0) {
            failures.add(FidelityFailures.EMPTY)
            return FidelityReport(
                modelId = modelId, precision = precision,
                expectedLength = expectedLen, actualLength = actualLen,
                nonFiniteCount = countNonFinite(reference) + countNonFinite(actual),
                tolerance = tolerance, failureCodes = failures,
            )
        }
        val nonFinite = countNonFinite(reference) + countNonFinite(actual)
        if (nonFinite > 0) {
            failures.add(0, FidelityFailures.NON_FINITE)
            return FidelityReport(
                modelId = modelId, precision = precision,
                expectedLength = expectedLen, actualLength = actualLen,
                comparedSamples = 0, nonFiniteCount = nonFinite,
                tolerance = tolerance, failureCodes = failures,
            )
        }
        val n = minOf(expectedLen, actualLen)
        var maxAbs = 0.0
        var sumSq = 0.0
        var sumDiff = 0.0
        var sumRef = 0.0
        var sumAct = 0.0
        for (i in 0 until n) {
            val r = reference[i].toDouble()
            val a = actual[i].toDouble()
            val d = a - r
            if (d < 0) {
                if (-d > maxAbs) maxAbs = -d
            } else if (d > maxAbs) {
                maxAbs = d
            }
            sumSq += d * d
            sumDiff += d
            sumRef += r
            sumAct += a
        }
        val meanDiff = sumDiff / n
        val rms = sqrt(sumSq / n)
        val meanRef = sumRef / n
        val meanAct = sumAct / n
        var cov = 0.0
        var varRef = 0.0
        var varAct = 0.0
        for (i in 0 until n) {
            val dr = reference[i].toDouble() - meanRef
            val da = actual[i].toDouble() - meanAct
            cov += dr * da
            varRef += dr * dr
            varAct += da * da
        }
        val correlation = when {
            varRef <= 1e-30 && varAct <= 1e-30 -> if (maxAbs == 0.0) 1.0 else 0.0
            varRef <= 1e-30 || varAct <= 1e-30 -> 0.0
            else -> cov / sqrt(varRef * varAct)
        }.coerceIn(-1.0, 1.0)

        if (maxAbs > tolerance.maxAbsError) failures.add(FidelityFailures.MAX_ABS_EXCEEDED)
        if (rms > tolerance.maxRmsError) failures.add(FidelityFailures.RMS_EXCEEDED)
        if (abs(meanDiff) > tolerance.maxMeanOffset) failures.add(FidelityFailures.OFFSET_EXCEEDED)
        if (correlation < tolerance.minCorrelation) failures.add(FidelityFailures.CORRELATION_LOW)

        return FidelityReport(
            modelId = modelId,
            precision = precision,
            expectedLength = expectedLen,
            actualLength = actualLen,
            comparedSamples = n,
            nonFiniteCount = 0,
            maxAbsError = maxAbs,
            rmsError = rms,
            meanOffset = meanDiff,
            correlation = correlation,
            tolerance = tolerance,
            failureCodes = failures,
        )
    }

    private fun countNonFinite(data: FloatArray): Int {
        var count = 0
        for (v in data) if (!v.isFinite()) count++
        return count
    }
}
