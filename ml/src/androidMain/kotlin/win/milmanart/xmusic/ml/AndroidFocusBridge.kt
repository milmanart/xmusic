package win.milmanart.xmusic.ml

import win.milmanart.xmusic.capability.CapabilityRegistry
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode

/**
 * Normalized, platform-independent snapshot of the existing Android `LocalFocusEngine`.
 *
 * The future Android app wrapper builds this snapshot from the real engine state:
 * `LocalFocus.state` (`Idle/Downloading/Loading/Compiling/Active/Unavailable/NeedsConsent`),
 * `npuAvailableFlow`, `FocusPack` installation state, `answerModelOffer`, `probeNpu`,
 * `benchmark`/`recheckModel`, `hostDevice`, `hostModelReady` and placement verification evidence.
 * This module never detects SoCs or calls QNN/LiteRT/ONNX Runtime itself.
 */
data class AndroidFocusSnapshot(
    val modelId: String = "inst_hq_4",
    val state: AndroidFocusEngineState = AndroidFocusEngineState.IDLE,
    /** Active backend label, e.g. "NPU (QNN)", "GPU LiteRT", "CPU (XNNPACK)". */
    val activeBackendLabel: String? = null,
    /** LocalFocusState.Active.npu flag as reported by the engine. */
    val activeNpu: Boolean = false,
    /** Backend / hint text from LocalFocusState.Unavailable. */
    val unavailableReason: String = "",
    val unavailableHint: String = "",
    /** Bytes of the pending Focus pack offer when [state] is NeedsConsent. */
    val consentDownloadBytes: Long = 0L,
    val consentChip: String = "",
    /** True when the Focus pack model + required plugins are installed and verified on disk. */
    val modelInstalled: Boolean = false,
    /** QNN HTP probe result: null = pending/not run, true = available, false = unavailable. */
    val npuProbe: Boolean? = null,
    /** LiteRT GPU accelerator availability: null = unknown/not probed. */
    val gpuProbe: Boolean? = null,
    /** Verified placement report when benchmark/profiler evidence exists; null = no evidence yet. */
    val placement: PlacementReport? = null,
    val slowMode: Boolean = false,
    /** RTC link availability for Focus Host role. */
    val rtcReady: Boolean = false,
    /** True when Focus host sharing is switched on by the user. */
    val hostEnabled: Boolean = false,
    /** LocalFocusEngine.hostModelReady. */
    val hostModelReady: Boolean = false,
    /** LocalFocusEngine.hostDevice label, e.g. "NPU (QNN)" / "CPU (XNNPACK)". */
    val hostDevice: String? = null,
    /** Name of the other account host when connected (FocusHostUi.otherHostName). */
    val otherHostName: String? = null,
) {
    val isActive: Boolean get() = state == AndroidFocusEngineState.ACTIVE
}

/** Mirrors `win.milmanart.xmusic.offload.LocalFocusState` without depending on `:offload`. */
enum class AndroidFocusEngineState { IDLE, DOWNLOADING, LOADING, COMPILING, ACTIVE, UNAVAILABLE, NEEDS_CONSENT }

/**
 * Adapter point implemented inside the future Android app around the ONE existing
 * `LocalFocusEngine` instance (QNN HTP via ORT QNN EP, LiteRT GPU/NPU). The app maps engine
 * concepts onto this narrow handle; no QNN/LiteRT/ORT code is duplicated in `:ml`.
 *
 * Implementations must delegate to the existing engine (`setActive`, `answerModelOffer`,
 * `probeNpu`, benchmark/`recheckModel`, `onSeek`, `onTrackChanged`) and must not start a second
 * engine or download anything before `answerModelOffer(true)`.
 */
interface AndroidLocalFocusAdapter {
    fun snapshot(): AndroidFocusSnapshot
    fun probeNpu()
    fun answerModelOffer(accept: Boolean)
    fun recheckModel()
    fun setActive(active: Boolean)
    fun onSeek()
    fun onTrackChanged()
}

/**
 * Thin, testable bridge between the existing Android Focus engine facts and [CapabilityRegistry] /
 * [SeparatorProvider] contracts. Pure mapping from injected [AndroidFocusSnapshot] data; no Android
 * framework imports and no runtime libraries.
 *
 * Honesty invariant: [FeatureKey.FOCUS_NPU] is reported [FeatureState.Ready] only when the engine
 * is active on NPU **and** a [PlacementReport] with [PlacementStatus.Verified] proves it. Provider
 * availability, SoC detection and a successful load only yield [FeatureState.Degraded] with
 * [ReasonCode.PLACEMENT_UNVERIFIED].
 */
class AndroidFocusBridge(
    private val adapter: AndroidLocalFocusAdapter? = null,
    private val providerId: String = "android-local-focus",
) {
    fun snapshot(): AndroidFocusSnapshot = adapter?.snapshot() ?: AndroidFocusSnapshot()

    /** Pulls a fresh snapshot from the app adapter and publishes the focus capability states. */
    fun publishCapabilities(registry: CapabilityRegistry) {
        registry.setAll(capabilityStates(snapshot()))
    }

    fun probeNpu() {
        adapter?.probeNpu()
    }

    fun answerModelOffer(accept: Boolean) {
        adapter?.answerModelOffer(accept)
    }

    fun recheckModel() {
        adapter?.recheckModel()
    }

    fun setActive(active: Boolean) {
        adapter?.setActive(active)
    }

    fun onSeek() {
        adapter?.onSeek()
    }

    fun onTrackChanged() {
        adapter?.onTrackChanged()
    }

    /** Maps the Focus part of the snapshot to capability states (FOCUS_LOCAL/NPU/GPU/HOST). */
    fun capabilityStates(snapshot: AndroidFocusSnapshot = snapshot()): Map<FeatureKey, FeatureState> {
        val placement = snapshot.placement
        val label = snapshot.activeBackendLabel?.takeIf { it.isNotBlank() }
        return linkedMapOf(
            FeatureKey.FOCUS_LOCAL to focusLocalState(snapshot, label),
            FeatureKey.FOCUS_NPU to focusNpuState(snapshot, placement, label),
            FeatureKey.FOCUS_GPU to focusGpuState(snapshot, placement, label),
            FeatureKey.FOCUS_HOST to focusHostState(snapshot),
        )
    }

    private fun focusLocalState(
        s: AndroidFocusSnapshot,
        label: String?,
    ): FeatureState = when (s.state) {
        AndroidFocusEngineState.DOWNLOADING -> FeatureState.Probing
        AndroidFocusEngineState.LOADING -> FeatureState.Probing
        AndroidFocusEngineState.COMPILING -> FeatureState.Probing
        AndroidFocusEngineState.NEEDS_CONSENT -> FeatureState.NeedsConsent(
            summary = if (s.consentDownloadBytes > 0L) {
                "Download ${formatByteCount(s.consentDownloadBytes)} Focus pack" + if (s.consentChip.isNotBlank()) " (${s.consentChip})" else ""
            } else {
                "Focus model download requires consent" + if (s.consentChip.isNotBlank()) " (${s.consentChip})" else ""
            },
        )
        AndroidFocusEngineState.UNAVAILABLE -> {
            val text = s.unavailableHint.ifBlank { s.unavailableReason }
            val code = when {
                text.contains("declin", ignoreCase = true) || text.contains("consent", ignoreCase = true) -> ReasonCode.DISABLED_BY_USER
                text.contains("model", ignoreCase = true) && !s.modelInstalled -> ReasonCode.MODEL_MISSING
                else -> ReasonCode.PROBE_FAILED
            }
            FeatureState.Unavailable(code, text)
        }
        AndroidFocusEngineState.ACTIVE -> FeatureState.Ready(label ?: "active")
        AndroidFocusEngineState.IDLE -> when {
            label != null -> FeatureState.Ready(label)
            s.modelInstalled -> FeatureState.Ready("idle")
            s.npuProbe == null && s.gpuProbe == null -> FeatureState.Unknown
            else -> FeatureState.Unavailable(
                ReasonCode.MODEL_MISSING,
                "Focus model is not installed; setup requires consent",
            )
        }
    }

    private fun focusNpuState(
        s: AndroidFocusSnapshot,
        placement: PlacementReport?,
        label: String?,
    ): FeatureState {
        val npuPlacementOk = placement?.requested?.accelerator == Accelerator.NPU &&
            placement.status == PlacementStatus.Verified &&
            placement.recomputedStatus() == PlacementStatus.Verified
        return when (s.npuProbe) {
            null -> FeatureState.Probing
            false -> FeatureState.Unavailable(
                ReasonCode.HARDWARE_MISSING,
                "QNN HTP (Hexagon NPU) is not available on this device",
            )
            true -> when {
                s.state == AndroidFocusEngineState.ACTIVE && s.activeNpu && npuPlacementOk -> FeatureState.Ready(label ?: "NPU (QNN)")
                s.state == AndroidFocusEngineState.ACTIVE && s.activeNpu -> FeatureState.Degraded(
                    reasonCode = ReasonCode.PLACEMENT_UNVERIFIED,
                    message = "NPU is selected by the provider, but actual placement is not verified",
                    fallbackDetail = label ?: "NPU (QNN)",
                )
                s.state == AndroidFocusEngineState.ACTIVE -> FeatureState.Degraded(
                    reasonCode = ReasonCode.FALLBACK_ACTIVE,
                    message = "Focus is active without the NPU",
                    fallbackDetail = label ?: "fallback backend",
                )
                else -> FeatureState.Degraded(
                    reasonCode = ReasonCode.PLACEMENT_UNVERIFIED,
                    message = "QNN HTP is available, but NPU placement has not been verified by a benchmark/profile run",
                    fallbackDetail = "QNN HTP",
                )
            }
        }
    }

    private fun focusGpuState(
        s: AndroidFocusSnapshot,
        placement: PlacementReport?,
        label: String?,
    ): FeatureState {
        val gpuActive = s.state == AndroidFocusEngineState.ACTIVE && label != null &&
            (label.contains("gpu", ignoreCase = true))
        val gpuPlacement = placement?.requested?.accelerator == Accelerator.GPU
        val gpuVerified = gpuPlacement && placement?.status == PlacementStatus.Verified &&
            placement?.recomputedStatus() == PlacementStatus.Verified
        val gpuMixed = gpuPlacement && placement?.status == PlacementStatus.Mixed &&
            placement?.recomputedStatus() == PlacementStatus.Mixed
        return when (s.gpuProbe) {
            null -> if (gpuActive) FeatureState.Degraded(
                ReasonCode.PLACEMENT_UNVERIFIED,
                "GPU backend reported active without a probe/placement report",
                label,
            ) else FeatureState.Unknown
            false -> if (gpuActive) {
                FeatureState.Degraded(
                    ReasonCode.PLACEMENT_UNVERIFIED,
                    "GPU backend reported active but the accelerator probe reported unavailable",
                    label,
                )
            } else {
                FeatureState.Unavailable(ReasonCode.HARDWARE_MISSING, "LiteRT GPU accelerator is not available")
            }
            true -> when {
                gpuActive && gpuPlacement && gpuVerified ->
                    FeatureState.Ready(label)
                gpuActive && gpuPlacement && gpuMixed -> FeatureState.Degraded(
                    ReasonCode.PLACEMENT_UNVERIFIED,
                    "GPU is active but part of the graph runs on CPU",
                    label,
                )
                gpuActive -> FeatureState.Degraded(
                    ReasonCode.PLACEMENT_UNVERIFIED,
                    "GPU is active, but actual placement is not verified",
                    label,
                )
                else -> FeatureState.Degraded(
                    ReasonCode.PLACEMENT_UNVERIFIED,
                    "LiteRT GPU accelerator is available; placement is verified only during a benchmark/active run",
                    fallbackDetail = "LiteRT GPU",
                )
            }
        }
    }

    private fun focusHostState(s: AndroidFocusSnapshot): FeatureState = when {
        !s.rtcReady -> FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING, "RTC link is not available on this build")
        !s.hostEnabled -> FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER, "Focus host sharing is turned off")
        !s.hostModelReady -> FeatureState.Unavailable(ReasonCode.MODEL_MISSING, "Focus model is not ready for host mode")
        s.hostDevice != null -> FeatureState.Ready(
            s.hostDevice + if (!s.otherHostName.isNullOrBlank()) " -> ${s.otherHostName}" else ""
        )
        else -> FeatureState.Probing
    }

    /**
     * Describes this provider's device for RTC/job metadata without overstating NPU use: the
     * descriptor carries the real placement report and [SeparatorDeviceDescriptor.verifiedAccelerator].
     */
    fun deviceDescriptor(snapshot: AndroidFocusSnapshot = snapshot()): SeparatorDeviceDescriptor {
        val accel = when {
            snapshot.activeNpu -> Accelerator.NPU
            snapshot.activeBackendLabel?.contains("gpu", ignoreCase = true) == true -> Accelerator.GPU
            snapshot.npuProbe == true -> Accelerator.NPU
            snapshot.gpuProbe == true -> Accelerator.GPU
            else -> Accelerator.CPU
        }
        val backend = when {
            snapshot.activeNpu || snapshot.npuProbe == true -> Backend.ORT_QNN_HTP
            snapshot.activeBackendLabel?.contains("gpu", ignoreCase = true) == true || snapshot.gpuProbe == true -> Backend.LITERT_GPU
            else -> Backend.ORT_XNNPACK
        }
        return SeparatorDeviceDescriptor(
            deviceId = "android:$providerId",
            label = snapshot.activeBackendLabel ?: snapshot.hostDevice ?: accel.name,
            accelerator = accel,
            backend = backend,
            placement = snapshot.placement,
            slowMode = snapshot.slowMode,
        )
    }

    companion object {
        /**
         * The Android adapter module must implement [AndroidLocalFocusAdapter] around the single
         * existing `LocalFocusEngine`; this bridge intentionally ships no engine implementation.
         */
        const val ADAPTER_POINT_NOTE: String =
            "Wrap the app's existing LocalFocusEngine via AndroidLocalFocusAdapter; no QNN/LiteRT/ORT logic lives in :ml"
    }
}
