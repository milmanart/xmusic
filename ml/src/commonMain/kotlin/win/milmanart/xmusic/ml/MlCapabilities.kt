package win.milmanart.xmusic.ml

import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode

/**
 * Honest mapping from ML placement/fallback results to [win.milmanart.xmusic.capability.CapabilityRegistry]
 * states. UI and platform bootstrap workers can publish the returned map directly.
 *
 * The NPU invariant is preserved end-to-end: [FeatureKey.FOCUS_NPU] becomes [FeatureState.Ready]
 * only when the [PlacementReport] is [PlacementStatus.Verified]; [PlacementStatus.Mixed]/[Unknown]
 * yield [FeatureState.Degraded] with [ReasonCode.PLACEMENT_UNVERIFIED], and [PlacementStatus.Failed]
 * yields [FeatureState.Unavailable].
 */
object MlCapabilityStates {

    /** Maps one placement report to a capability state for the requested accelerator. */
    fun forPlacement(placement: PlacementReport, detail: String = ""): FeatureState {
        val label = detail.ifBlank {
            "${placement.requested.accelerator} (${placement.requested.backend.displayName})"
        }
        // Defensive: never publish Ready for a Verified/Mixed claim unless the evidence recomputes to it.
        val effectiveStatus = when (placement.status) {
            PlacementStatus.Verified ->
                if (placement.recomputedStatus() == PlacementStatus.Verified) PlacementStatus.Verified
                else PlacementStatus.Unknown
            PlacementStatus.Mixed ->
                if (placement.recomputedStatus() == PlacementStatus.Mixed && placement.hasStrongEvidence) PlacementStatus.Mixed
                else PlacementStatus.Unknown
            else -> placement.status
        }
        return when (effectiveStatus) {
            PlacementStatus.Verified -> FeatureState.Ready(detail = label)
            PlacementStatus.Mixed -> FeatureState.Degraded(
                reasonCode = ReasonCode.PLACEMENT_UNVERIFIED,
                message = placement.message.ifBlank { "placement is mixed (partial CPU fallback)" },
                fallbackDetail = label,
            )
            PlacementStatus.Unknown -> FeatureState.Degraded(
                reasonCode = ReasonCode.PLACEMENT_UNVERIFIED,
                message = placement.message.ifBlank { "placement is not verified" },
                fallbackDetail = label,
            )
            PlacementStatus.Failed -> FeatureState.Unavailable(
                reasonCode = reasonCodeFor(placement.reasonCode),
                message = placement.message.ifBlank { "placement failed" },
            )
        }
    }

    /**
     * Maps a [FallbackDecision] to Focus capability states:
     * - [FallbackDecision.Selected]: `FOCUS_LOCAL = Ready`, plus `FOCUS_NPU`/`FOCUS_GPU` for the
     *   selected candidate's requested accelerator according to [forPlacement] (never Ready unless verified);
     * - [FallbackDecision.NeedsConsent]: `FOCUS_LOCAL = NeedsConsent(summary)`;
     * - [FallbackDecision.Unavailable]: `FOCUS_LOCAL = Unavailable(...)`;
     * - [FallbackDecision.Cancelled]: empty map (cancellation must not publish a new Ready state).
     */
    fun forDecision(decision: FallbackDecision, detail: String = ""): Map<FeatureKey, FeatureState> = when (decision) {
        is FallbackDecision.Selected -> {
            val selection = decision.selection
            val placement = selection.placement
            val label = detail.ifBlank {
                selection.candidate.label.ifBlank {
                    "${placement.requested.accelerator} (${placement.requested.backend.displayName})"
                }
            }
            val states = LinkedHashMap<FeatureKey, FeatureState>()
            val localState = if (selection.slowMode) {
                FeatureState.Degraded(
                    reasonCode = ReasonCode.SLOW_DEVICE,
                    message = "Focus is running in slow mode",
                    fallbackDetail = label,
                )
            } else {
                FeatureState.Ready(detail = label)
            }
            states[FeatureKey.FOCUS_LOCAL] = localState
            when (placement.requested.accelerator) {
                Accelerator.NPU -> states[FeatureKey.FOCUS_NPU] = forPlacement(placement, label)
                Accelerator.GPU -> states[FeatureKey.FOCUS_GPU] = forPlacement(placement, label)
                Accelerator.CPU -> Unit
            }
            states
        }
        is FallbackDecision.NeedsConsent -> linkedMapOf(
            FeatureKey.FOCUS_LOCAL to FeatureState.NeedsConsent(decision.offerSummary)
        )
        is FallbackDecision.Unavailable -> linkedMapOf(
            FeatureKey.FOCUS_LOCAL to FeatureState.Unavailable(
                reasonCode = reasonCodeFor(decision.reasonCode),
                message = decision.message,
            )
        )
        is FallbackDecision.Cancelled -> emptyMap()
    }

    /** Maps fallback/placement reason strings to stable capability [ReasonCode]s. */
    fun reasonCodeFor(reason: String): ReasonCode = when (reason) {
        RejectionReasons.CANCELLED, SeparationReasons.CANCELLED -> ReasonCode.DISABLED_BY_USER
        RejectionReasons.CONSENT_NOT_ASKED, RejectionReasons.CONSENT_DENIED -> ReasonCode.CONSENT_REQUIRED
        RejectionReasons.TOO_SLOW -> ReasonCode.SLOW_DEVICE
        RejectionReasons.BENCHMARK_MISSING, RejectionReasons.BENCHMARK_ERRORS -> ReasonCode.BENCHMARK_PENDING
        RejectionReasons.MEMORY_INSUFFICIENT -> ReasonCode.HARDWARE_MISSING
        RejectionReasons.BATTERY_POLICY, RejectionReasons.THERMAL_POLICY -> ReasonCode.SLOW_DEVICE
        RejectionReasons.INCOMPATIBLE -> ReasonCode.ABI_INCOMPATIBLE
        RejectionReasons.PLACEMENT_FAILED -> ReasonCode.FALLBACK_ACTIVE
        RejectionReasons.PLACEMENT_NOT_VERIFIED, PlacementReasons.UNKNOWN_NOT_PROVEN,
        PlacementReasons.UNKNOWN_NO_EVIDENCE, PlacementReasons.MIXED_PARTIAL_FALLBACK -> ReasonCode.PLACEMENT_UNVERIFIED
        PlacementReasons.FAILED_CPU_FALLBACK, PlacementReasons.FAILED_LOAD -> ReasonCode.FALLBACK_ACTIVE
        PlacementReasons.FAILED_STRICT_VIOLATION -> ReasonCode.HARDWARE_MISSING
        else -> ReasonCode.PROBE_FAILED
    }
}
