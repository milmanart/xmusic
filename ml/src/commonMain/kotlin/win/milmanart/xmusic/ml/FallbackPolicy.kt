package win.milmanart.xmusic.ml

import win.milmanart.xmusic.platformLocked
import kotlin.math.max
import kotlin.math.min

/** Consent state of a candidate model. Policy never selects a candidate that is not [GRANTED]. */
enum class ConsentDecision { NOT_ASKED, GRANTED, DENIED }

/** Power source for fallback/power policy. */
enum class PowerSource { AC, BATTERY }

/** Coarse thermal pressure level; [SERIOUS] and [CRITICAL] restrict fallback work. */
enum class ThermalLevel { NOMINAL, FAIR, SERIOUS, CRITICAL }

/** Runtime conditions considered by [FallbackPolicy]. */
data class DeviceConditions(
    val powerSource: PowerSource = PowerSource.AC,
    val thermal: ThermalLevel = ThermalLevel.NOMINAL,
    /** Currently available memory for a new model session; null = use device memory limit if known. */
    val availableMemoryBytes: Long? = null,
)

/**
 * One candidate execution setup (model descriptor + device + execution mode) with quality,
 * benchmark, placement and consent facts gathered before selection. Callers pass candidates in
 * platform preference order (e.g. strict NPU, hybrid NPU, CPU); the policy preserves that order and
 * returns the first candidate that passes every gate.
 */
data class ModelCandidate(
    val descriptor: ModelDescriptor,
    val device: ComputeDevice,
    val mode: ExecutionMode = ExecutionMode.HYBRID,
    /** Quality score 0..1 (higher better); below policy minimum the candidate is rejected. */
    val qualityScore: Double = 1.0,
    /** Measured speed; null = not benchmarked yet. */
    val benchmark: BenchmarkResult? = null,
    /** Placement verification report; null = not probed yet. */
    val placement: PlacementReport? = null,
    val consent: ConsentDecision = ConsentDecision.GRANTED,
    /** Estimated working memory; checked against device limit/available memory and policy cap. */
    val estimatedMemoryBytes: Long? = null,
    /** True when this candidate is an explicit CPU fallback step. */
    val isCpuFallback: Boolean = false,
    val label: String = "",
) {
    val isCpu: Boolean
        get() = isCpuFallback || device.accelerator == Accelerator.CPU || mode == ExecutionMode.CPU_ONLY

    val realtimeFactor: Double? get() = benchmark?.realtimeFactor
}

/** Policy thresholds; defaults follow the Focus guideline (speed >= 1.15x, i.e. RTF <= 1/1.15). */
data class FallbackPolicyConfig(
    val minQualityScore: Double = 0.0,
    val normalBudget: PerformanceBudget = PerformanceBudget(),
    /** On battery, a candidate must be at least this fast (RTF <= value). */
    val batteryMaxRealtimeFactor: Double = 0.6,
    /** If true, candidates exceeding the speed budget may be selected with slowMode = true. */
    val allowSlowMode: Boolean = false,
    /** Allow CPU fallback candidates while on battery (still subject to batteryMaxRealtimeFactor). */
    val allowCpuOnBattery: Boolean = false,
    /** Allow CPU fallback candidates at SERIOUS thermal level (CRITICAL is always rejected). */
    val allowCpuUnderThermalPressure: Boolean = false,
    /** Allow selecting candidates without a benchmark (only for fakes/pre-probe ranking). */
    val allowUnbenchmarkedCandidates: Boolean = false,
    /** Optional hard cap on estimated working memory for any candidate. */
    val maxMemoryBytes: Long? = null,
)

/** Stable rejection reason codes attached to fallback chains. */
object RejectionReasons {
    const val CANCELLED = "cancelled"
    const val INCOMPATIBLE = "incompatible"
    const val CONSENT_NOT_ASKED = "consent_not_asked"
    const val CONSENT_DENIED = "consent_denied"
    const val QUALITY_TOO_LOW = "quality_too_low"
    const val MEMORY_INSUFFICIENT = "memory_insufficient"
    const val PLACEMENT_FAILED = "placement_failed"
    const val PLACEMENT_NOT_VERIFIED = "placement_not_verified"
    const val BENCHMARK_MISSING = "benchmark_missing"
    const val BENCHMARK_ERRORS = "benchmark_errors"
    const val TOO_SLOW = "too_slow"
    const val BATTERY_POLICY = "battery_policy"
    const val THERMAL_POLICY = "thermal_policy"
    const val NO_CANDIDATES = "no_candidates"
}

/** Why a candidate was skipped; forms the explicit fallback chain in selection outcomes. */
data class CandidateRejection(
    val candidate: ModelCandidate,
    val reasonCode: String,
    val message: String,
)

/** A selected candidate with its evidence, explicit fallback chain and slow-mode flag. */
data class SelectedModel(
    val candidate: ModelCandidate,
    val placement: PlacementReport,
    val verdict: BenchmarkVerdict?,
    val slowMode: Boolean,
    val fallbackChain: List<CandidateRejection>,
) {
    val realtimeFactor: Double? get() = verdict?.realtimeFactor
    val placementStatus: PlacementStatus get() = placement.status
}

/** Outcome of [FallbackPolicy.select]. */
sealed interface FallbackDecision {
    data class Selected(val selection: SelectedModel) : FallbackDecision

    /** No candidate can start without user consent; [offerSummary]/[requiredBytes] describe the download. */
    data class NeedsConsent(
        val candidate: ModelCandidate,
        val requiredBytes: Long,
        val offerSummary: String,
        val rejections: List<CandidateRejection>,
    ) : FallbackDecision

    /** No candidate is usable; callers fall back to the original (unprocessed) signal and surface a reason. */
    data class Unavailable(
        val reasonCode: String,
        val message: String,
        val rejections: List<CandidateRejection>,
    ) : FallbackDecision

    /** Cancellation was signalled (seek/track change): no candidate may be auto-started. */
    data class Cancelled(
        val rejections: List<CandidateRejection> = emptyList(),
    ) : FallbackDecision
}

/**
 * Pure, deterministic candidate selection policy for Focus and future ML tasks.
 *
 * Gates evaluated per candidate in order:
 * 1. compatibility with device (no I/O);
 * 2. thermal safety (CRITICAL rejects everything);
 * 3. quality floor;
 * 4. memory limit (available memory / device limit / policy cap);
 * 5. power/thermal policy for CPU fallback candidates;
 * 6. consent (never selects or asks to auto-download uncontested models; NOT_ASKED yields NeedsConsent if nothing is selectable);
 * 7. placement: STRICT requires [PlacementStatus.Verified]; HYBRID requires Verified or Mixed
 *    (strong evidence), rejects Failed/Unknown. NPU is never treated as verified from weak evidence;
 * 8. benchmark: errors, missing benchmark, RTF/p95/speed budget; slow candidates are rejected unless
 *    [FallbackPolicyConfig.allowSlowMode] is set, in which case they are returned with `slowMode = true`.
 *
 * The property `cancelled = true` short-circuits to [FallbackDecision.Cancelled] so that no new
 * model is ever started after a cancellation (e.g. seek/track change).
 */
class FallbackPolicy(val config: FallbackPolicyConfig = FallbackPolicyConfig()) {

    fun select(
        candidates: List<ModelCandidate>,
        conditions: DeviceConditions = DeviceConditions(),
        cancelled: Boolean = false,
    ): FallbackDecision {
        if (cancelled) return FallbackDecision.Cancelled()
        if (candidates.isEmpty()) {
            return FallbackDecision.Unavailable(RejectionReasons.NO_CANDIDATES, "no model candidates configured", emptyList())
        }
        val rejections = ArrayList<CandidateRejection>()
        var consentCandidate: ModelCandidate? = null
        for (candidate in candidates) {
            when (val result = evaluate(candidate, conditions)) {
                is CandidateEvaluation.Accepted -> {
                    return FallbackDecision.Selected(
                        SelectedModel(
                            candidate = candidate,
                            placement = result.placement,
                            verdict = result.verdict,
                            slowMode = result.slowMode,
                            fallbackChain = rejections.toList(),
                        )
                    )
                }
                is CandidateEvaluation.Rejected -> {
                    rejections.add(CandidateRejection(candidate, result.reasonCode, result.message))
                    if (result.reasonCode == RejectionReasons.CONSENT_NOT_ASKED && consentCandidate == null) {
                        consentCandidate = candidate
                    }
                }
            }
        }
        val consent = consentCandidate
        if (consent != null) {
            val required = consent.descriptor.effectiveFiles().filter { it.required }.sumOf { it.sizeBytes }
            return FallbackDecision.NeedsConsent(
                candidate = consent,
                requiredBytes = required,
                offerSummary = "Download ${formatByteCount(required)} (${consent.descriptor.id} ${consent.descriptor.version})",
                rejections = rejections,
            )
        }
        val first = rejections.firstOrNull()
        return FallbackDecision.Unavailable(
            reasonCode = first?.reasonCode ?: RejectionReasons.NO_CANDIDATES,
            message = first?.message ?: "no candidate passed fallback policy",
            rejections = rejections,
        )
    }

    private sealed interface CandidateEvaluation {
        data class Accepted(
            val placement: PlacementReport,
            val verdict: BenchmarkVerdict?,
            val slowMode: Boolean,
        ) : CandidateEvaluation

        data class Rejected(val reasonCode: String, val message: String) : CandidateEvaluation
    }

    private fun evaluate(candidate: ModelCandidate, conditions: DeviceConditions): CandidateEvaluation {
        val descriptor = candidate.descriptor
        val compat = MlCompatibility.check(descriptor, candidate.device)
        if (!compat.compatible) {
            return CandidateEvaluation.Rejected(RejectionReasons.INCOMPATIBLE, compat.summary())
        }
        if (conditions.thermal == ThermalLevel.CRITICAL) {
            return CandidateEvaluation.Rejected(RejectionReasons.THERMAL_POLICY, "thermal level CRITICAL: ML work is not allowed")
        }
        if (!(candidate.qualityScore >= config.minQualityScore)) {
            return CandidateEvaluation.Rejected(
                RejectionReasons.QUALITY_TOO_LOW,
                "quality score ${candidate.qualityScore} is below minimum ${config.minQualityScore}",
            )
        }
        val estimated = candidate.estimatedMemoryBytes
        if (estimated != null) {
            if (config.maxMemoryBytes != null && estimated > config.maxMemoryBytes) {
                return CandidateEvaluation.Rejected(
                    RejectionReasons.MEMORY_INSUFFICIENT,
                    "estimated ${formatByteCount(estimated)} exceeds policy cap ${formatByteCount(config.maxMemoryBytes)}",
                )
            }
            val available = conditions.availableMemoryBytes ?: candidate.device.memoryLimitBytes
            if (available != null && estimated > available) {
                return CandidateEvaluation.Rejected(
                    RejectionReasons.MEMORY_INSUFFICIENT,
                    "estimated ${formatByteCount(estimated)} exceeds available ${formatByteCount(available)}",
                )
            }
        }
        if (candidate.isCpu) {
            if (conditions.powerSource == PowerSource.BATTERY && !config.allowCpuOnBattery) {
                return CandidateEvaluation.Rejected(
                    RejectionReasons.BATTERY_POLICY,
                    "CPU fallback is disabled on battery by policy",
                )
            }
            if (conditions.thermal == ThermalLevel.SERIOUS && !config.allowCpuUnderThermalPressure) {
                return CandidateEvaluation.Rejected(
                    RejectionReasons.THERMAL_POLICY,
                    "CPU fallback is disabled under SERIOUS thermal pressure by policy",
                )
            }
        }
        when (candidate.consent) {
            ConsentDecision.DENIED -> return CandidateEvaluation.Rejected(RejectionReasons.CONSENT_DENIED, "user denied model download")
            ConsentDecision.NOT_ASKED -> return CandidateEvaluation.Rejected(RejectionReasons.CONSENT_NOT_ASKED, "model requires explicit user consent before download")
            ConsentDecision.GRANTED -> Unit
        }

        val placement = effectivePlacement(candidate)
        val expectedRequested = expectedRequestedPlacement(candidate)
        if (placement.requested != expectedRequested) {
            return CandidateEvaluation.Rejected(
                RejectionReasons.PLACEMENT_FAILED,
                "placement report does not match candidate device/backend/mode " +
                    "(report=${placement.requested.deviceId}/${placement.requested.accelerator}/${placement.requested.backend} strict=${placement.requested.strict})",
            )
        }
        if (placement.actual.contradictory) {
            return CandidateEvaluation.Rejected(
                RejectionReasons.PLACEMENT_NOT_VERIFIED,
                "placement report contains contradictory node count/fraction evidence",
            )
        }
        val strict = candidate.mode == ExecutionMode.STRICT_ACCELERATOR
        when (placement.status) {
            PlacementStatus.Failed -> return CandidateEvaluation.Rejected(
                RejectionReasons.PLACEMENT_FAILED,
                placement.message.ifBlank { "placement failed (${placement.reasonCode})" },
            )
            PlacementStatus.Unknown -> return CandidateEvaluation.Rejected(
                RejectionReasons.PLACEMENT_NOT_VERIFIED,
                placement.message.ifBlank { "placement is not verified (${placement.reasonCode})" },
            )
            PlacementStatus.Mixed -> {
                if (strict) {
                    return CandidateEvaluation.Rejected(
                        RejectionReasons.PLACEMENT_FAILED,
                        "strict ${candidate.device.accelerator} placement required, but placement is mixed",
                    )
                }
                if (!candidate.isCpu && !placement.hasStrongEvidence) {
                    return CandidateEvaluation.Rejected(
                        RejectionReasons.PLACEMENT_NOT_VERIFIED,
                        "mixed placement has no strong profiler/strict evidence",
                    )
                }
            }
            PlacementStatus.Verified -> {
                if (placement.recomputedStatus() != PlacementStatus.Verified) {
                    return CandidateEvaluation.Rejected(
                        RejectionReasons.PLACEMENT_NOT_VERIFIED,
                        "placement report failed verification recomputation",
                    )
                }
            }
        }

        var verdict: BenchmarkVerdict? = null
        var slowMode = false
        val benchmark = candidate.benchmark
        if (benchmark == null) {
            if (!config.allowUnbenchmarkedCandidates) {
                return CandidateEvaluation.Rejected(RejectionReasons.BENCHMARK_MISSING, "candidate has no benchmark measurement")
            }
        } else {
            if (benchmark.hasErrors) {
                return CandidateEvaluation.Rejected(
                    RejectionReasons.BENCHMARK_ERRORS,
                    "benchmark recorded errors: ${benchmark.errors.joinToString("; ")}",
                )
            }
            val budget = budgetFor(conditions)
            val evaluated = BenchmarkEvaluator.evaluate(benchmark, budget)
            verdict = evaluated
            if (!evaluated.withinBudget) {
                val missing = BenchmarkReasons.NO_SAMPLES in evaluated.reasons ||
                    BenchmarkReasons.INVALID_AUDIO_DURATION in evaluated.reasons ||
                    BenchmarkReasons.RUNTIME_ERRORS in evaluated.reasons
                if (missing) {
                    return CandidateEvaluation.Rejected(
                        RejectionReasons.BENCHMARK_ERRORS,
                        "benchmark is incomplete: ${evaluated.reasons.joinToString(", ")}",
                    )
                }
                if (!(evaluated.slowMode && config.allowSlowMode)) {
                    return CandidateEvaluation.Rejected(
                        RejectionReasons.TOO_SLOW,
                        "candidate exceeds speed budget: ${evaluated.reasons.joinToString(", ")}" +
                            (evaluated.realtimeFactor?.let { " (rtf=${formatFactor(it)})" } ?: ""),
                    )
                }
                slowMode = true
            }
        }
        return CandidateEvaluation.Accepted(placement, verdict, slowMode)
    }

    private fun budgetFor(conditions: DeviceConditions): PerformanceBudget {
        val normal = config.normalBudget
        if (conditions.powerSource != PowerSource.BATTERY) return normal
        val rtfCap = min(normal.maxRealtimeFactor, config.batteryMaxRealtimeFactor)
        return PerformanceBudget(
            minSpeedRatio = max(normal.minSpeedRatio, if (rtfCap > 0.0) 1.0 / rtfCap else Double.MAX_VALUE),
            maxRealtimeFactor = rtfCap,
            maxP95RealtimeFactor = normal.maxP95RealtimeFactor,
        )
    }

    /** Requested placement derived explicitly from the candidate device/accelerator and its execution mode. */
    private fun expectedRequestedPlacement(candidate: ModelCandidate): RequestedPlacement {
        val accelerator = if (candidate.mode == ExecutionMode.CPU_ONLY) {
            Accelerator.CPU
        } else {
            candidate.device.accelerator
        }
        val strict = candidate.mode == ExecutionMode.STRICT_ACCELERATOR && accelerator != Accelerator.CPU
        return candidate.device.requestedPlacement(
            backend = candidate.device.backend,
            strict = strict,
            acceleratorOverride = accelerator,
        )
    }

    private fun effectivePlacement(candidate: ModelCandidate): PlacementReport {
        candidate.placement?.let { return it }
        val requested = expectedRequestedPlacement(candidate)
        val evidence = if (candidate.benchmark != null) {
            listOf(PlacementEvidence(PlacementEvidenceKind.LOAD_SUCCEEDED, "candidate was benchmarked"))
        } else {
            emptyList()
        }
        return PlacementReport.assess(requested, ActualPlacement(), evidence)
    }
}

/**
 * Fingerprint binding a placement/benchmark pin (and derived caches) to everything that can change
 * measured behavior: model id/version/SHA-256 + full bundle fingerprint (files, plugins, roles),
 * preprocessing version, format, precision, device id/arch/OS/driver/runtime/fingerprint, backend,
 * accelerator, execution mode and thread count.
 */
data class PlacementPinKey(
    val modelId: String,
    val modelVersion: String,
    val modelSha256: String,
    val bundleFingerprint: String,
    val preprocessingVersion: String,
    val format: ModelFormat,
    val precision: Precision,
    val deviceId: String,
    val arch: String,
    val os: String,
    val deviceFingerprint: String,
    val driverVersion: String,
    val runtimeVersion: String,
    val backend: Backend,
    val accelerator: Accelerator,
    val executionMode: ExecutionMode,
    val threadCount: Int?,
) {
    /** Fields that differ between this key and [other] (empty when identical). */
    fun diff(other: PlacementPinKey): List<String> {
        val changed = ArrayList<String>()
        if (modelId != other.modelId) changed.add("modelId")
        if (modelVersion != other.modelVersion) changed.add("modelVersion")
        if (modelSha256 != other.modelSha256) changed.add("modelSha256")
        if (bundleFingerprint != other.bundleFingerprint) changed.add("bundleFingerprint")
        if (preprocessingVersion != other.preprocessingVersion) changed.add("preprocessingVersion")
        if (format != other.format) changed.add("format")
        if (precision != other.precision) changed.add("precision")
        if (deviceId != other.deviceId) changed.add("deviceId")
        if (arch != other.arch) changed.add("arch")
        if (os != other.os) changed.add("os")
        if (deviceFingerprint != other.deviceFingerprint) changed.add("deviceFingerprint")
        if (driverVersion != other.driverVersion) changed.add("driverVersion")
        if (runtimeVersion != other.runtimeVersion) changed.add("runtimeVersion")
        if (backend != other.backend) changed.add("backend")
        if (accelerator != other.accelerator) changed.add("accelerator")
        if (executionMode != other.executionMode) changed.add("executionMode")
        if (threadCount != other.threadCount) changed.add("threadCount")
        return changed
    }

    companion object {
        fun of(descriptor: ModelDescriptor, device: ComputeDevice, options: LoadOptions = LoadOptions()): PlacementPinKey {
            val backend = options.backend ?: device.backend
            val requested = options.requestedPlacement(device)
            val bundle = buildString {
                append(descriptor.id).append('@').append(descriptor.version).append('|')
                val files = descriptor.effectiveFiles().sortedBy { it.name }
                for (f in files) {
                    append(f.name).append(':').append(f.role.name).append(':')
                        .append(f.sizeBytes).append(':').append(f.sha256).append('|')
                }
                for (dep in descriptor.dependencies.sorted()) append(dep).append('|')
                append(descriptor.task.name).append('|').append(descriptor.audio?.toString().orEmpty())
            }
            val devFp = if (device.fingerprint.isNotBlank()) {
                device.fingerprint
            } else {
                "${device.vendor}:${device.socModel}:${device.arch}"
            }
            return PlacementPinKey(
                modelId = descriptor.id,
                modelVersion = descriptor.version,
                modelSha256 = descriptor.sha256,
                bundleFingerprint = Sha256.hex(bundle.encodeToByteArray()),
                preprocessingVersion = descriptor.preprocessingVersion,
                format = descriptor.format,
                precision = descriptor.precision,
                deviceId = device.id,
                arch = device.arch,
                os = device.os,
                deviceFingerprint = devFp,
                driverVersion = device.driverVersion,
                runtimeVersion = device.runtimeVersion,
                backend = backend,
                accelerator = requested.accelerator,
                executionMode = options.executionMode,
                threadCount = options.threadCount,
            )
        }
    }
}

/** Pinned selection evidence for one model+device slot. */
data class PlacementPin(
    val key: PlacementPinKey,
    val placement: PlacementReport,
    val benchmark: BenchmarkResult? = null,
    val slowMode: Boolean = false,
    val pinnedAtEpochMs: Long = 0L,
)

/** Result of [PlacementPinCache.lookup]. */
sealed interface PinLookup {
    /** Fingerprint still matches; the stored evidence may be reused without re-benchmarking. */
    data class Valid(val pin: PlacementPin) : PinLookup

    /** A pin existed but the fingerprint changed; it was invalidated and removed. */
    data class Invalidated(val previous: PlacementPin, val changedFields: List<String>) : PinLookup

    data object Missing : PinLookup
}

/**
 * In-memory pin/cache for selected placement + benchmark evidence, keyed by model+device slot and
 * validated against a full [PlacementPinKey]. Any change to model hash/bundle, preprocessing,
 * precision, device fingerprint, OS, driver, runtime version, backend, accelerator, execution mode
 * or thread count invalidates the pin on lookup. [manualRecheck] removes a pin so the next
 * evaluation re-probes/re-benchmarks on explicit user request.
 */
class PlacementPinCache {
    private val lock = Any()
    private val pins = LinkedHashMap<String, PlacementPin>()

    private fun slot(modelId: String, deviceId: String): String = "$modelId|$deviceId"

    fun lookup(descriptor: ModelDescriptor, device: ComputeDevice, options: LoadOptions = LoadOptions()): PinLookup {
        val key = PlacementPinKey.of(descriptor, device, options)
        return platformLocked(lock) {
            val existing = pins[slot(descriptor.id, device.id)]
            when {
                existing == null -> PinLookup.Missing
                existing.key == key -> PinLookup.Valid(existing)
                else -> {
                    pins.remove(slot(descriptor.id, device.id))
                    PinLookup.Invalidated(existing, existing.key.diff(key))
                }
            }
        }
    }

    /** Stores/replaces a pin for the slot derived from [key]. */
    fun pin(
        key: PlacementPinKey,
        placement: PlacementReport,
        benchmark: BenchmarkResult? = null,
        slowMode: Boolean = false,
        pinnedAtEpochMs: Long = 0L,
    ): PlacementPin {
        val pin = PlacementPin(key, placement, benchmark, slowMode, pinnedAtEpochMs)
        platformLocked(lock) { pins[slot(key.modelId, key.deviceId)] = pin }
        return pin
    }

    /** Explicit user "recheck": drops the pin for this model+device; returns true if one existed. */
    fun manualRecheck(descriptor: ModelDescriptor, device: ComputeDevice): Boolean =
        platformLocked(lock) { pins.remove(slot(descriptor.id, device.id)) != null }

    fun invalidate(modelId: String, deviceId: String): Boolean =
        platformLocked(lock) { pins.remove(slot(modelId, deviceId)) != null }

    fun clear() {
        platformLocked(lock) { pins.clear() }
    }

    fun size(): Int = platformLocked(lock) { pins.size }

    fun all(): List<PlacementPin> = platformLocked(lock) { pins.values.toList() }
}

private fun formatFactor(value: Double): String {
    val scaled = kotlin.math.round(value * 1000.0) / 1000.0
    return scaled.toString()
}
