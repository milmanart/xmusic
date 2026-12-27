package win.milmanart.xmusic.app

import win.milmanart.xmusic.ml.AndroidFocusEngineState
import win.milmanart.xmusic.ml.AndroidFocusSnapshot
import win.milmanart.xmusic.ml.AndroidLocalFocusAdapter
import win.milmanart.xmusic.offload.LocalFocusState

/**
 * Pure mapping from the real [LocalFocusState] and engine facts to the normalized [AndroidFocusSnapshot]
 * consumed by [win.milmanart.xmusic.ml.AndroidFocusBridge]. Kept free of Android imports so unit tests can verify
 * every state transition without a device.
 *
 * Placement evidence is intentionally not fabricated: the Android host does not expose a verified
 * [win.milmanart.xmusic.ml.PlacementReport] yet, so the bridge reports NPU/GPU as `Degraded(PLACEMENT_UNVERIFIED)`
 * instead of claiming a verified accelerator placement.
 */
internal fun localFocusSnapshot(
    state: LocalFocusState,
    npuProbe: Boolean?,
    gpuProbe: Boolean? = null,
    modelInstalled: Boolean,
    rtcReady: Boolean,
    hostEnabled: Boolean,
    hostModelReady: Boolean,
    hostDevice: String?,
    otherHostName: String?,
): AndroidFocusSnapshot {
    val engineState = when (state) {
        LocalFocusState.Idle -> AndroidFocusEngineState.IDLE
        is LocalFocusState.Downloading -> AndroidFocusEngineState.DOWNLOADING
        LocalFocusState.Loading -> AndroidFocusEngineState.LOADING
        LocalFocusState.Compiling -> AndroidFocusEngineState.COMPILING
        is LocalFocusState.Active -> AndroidFocusEngineState.ACTIVE
        is LocalFocusState.Unavailable -> AndroidFocusEngineState.UNAVAILABLE
        is LocalFocusState.NeedsConsent -> AndroidFocusEngineState.NEEDS_CONSENT
    }
    val active = state as? LocalFocusState.Active
    val unavailable = state as? LocalFocusState.Unavailable
    val offer = (state as? LocalFocusState.NeedsConsent)?.offer
    return AndroidFocusSnapshot(
        modelId = "inst_hq_4",
        state = engineState,
        activeBackendLabel = active?.backend,
        activeNpu = active?.npu == true,
        unavailableReason = unavailable?.reason.orEmpty(),
        unavailableHint = unavailable?.hint.orEmpty(),
        consentDownloadBytes = offer?.downloadBytes ?: 0L,
        consentChip = offer?.chip.orEmpty(),
        modelInstalled = modelInstalled,
        npuProbe = npuProbe,
        gpuProbe = gpuProbe,
        placement = null,
        slowMode = false,
        rtcReady = rtcReady,
        hostEnabled = hostEnabled,
        hostModelReady = hostModelReady,
        hostDevice = hostDevice,
        otherHostName = otherHostName,
    )
}

/** Wraps the single [LocalFocusEngine] instance; no QNN/LiteRT/ORT logic is duplicated here. */
class LocalFocusEngineAdapter(
    private val engine: LocalFocusEngine,
    private val otherHostName: () -> String? = { null },
) : AndroidLocalFocusAdapter {
    override fun snapshot(): AndroidFocusSnapshot = localFocusSnapshot(
        state = engine.state.value,
        npuProbe = engine.npuAvailableFlow.value,
        gpuProbe = null,
        modelInstalled = engine.isFocusModelInstalled,
        rtcReady = true,
        hostEnabled = engine.isHostEnabled,
        hostModelReady = engine.hostModelReady,
        hostDevice = engine.hostDevice,
        otherHostName = otherHostName(),
    )

    override fun probeNpu() = engine.probeNpu()
    override fun answerModelOffer(accept: Boolean) = engine.answerModelOffer(accept)
    override fun recheckModel() = engine.recheckModel()
    // The player/OffloadClient owns engine.setActive with its real cursor provider; the bridge must never replace it.
    override fun setActive(active: Boolean) = Unit
    override fun onSeek() = engine.onSeek()
    override fun onTrackChanged() = engine.onTrackChanged()
}
