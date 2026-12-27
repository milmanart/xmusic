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
    moduleEnabled: Boolean? = true,
    artifactsChecked: Boolean = true,
    benchmarking: Boolean = false,
    hostFailed: Boolean = false,
    hostServiceReady: Boolean = true,
    hostConnected: Boolean = true,
    hostBusy: Boolean = false,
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
        moduleEnabled = moduleEnabled,
        artifactsChecked = artifactsChecked,
        benchmarking = benchmarking,
        hostFailed = hostFailed,
        hostServiceReady = hostServiceReady,
        hostConnected = hostConnected,
        hostBusy = hostBusy,
    )
}

/** Wraps the single [LocalFocusEngine] instance; no QNN/LiteRT/ORT logic is duplicated here. */
class LocalFocusEngineAdapter(
    private val engine: LocalFocusEngine,
    private val otherHostName: () -> String? = { null },
    private val hostServiceReady: () -> Boolean = { true },
    private val hostConnected: () -> Boolean = { true },
    private val hostBusy: () -> Boolean = { false },
    private val rtcReady: () -> Boolean = { true },
) : AndroidLocalFocusAdapter {
    override fun snapshot(): AndroidFocusSnapshot {
        val rt = engine.runtime.value
        val choice = engine.moduleChoice.value
        return localFocusSnapshot(
            state = engine.state.value,
            npuProbe = engine.npuAvailableFlow.value,
            gpuProbe = null,
            modelInstalled = engine.isFocusModelInstalled,
            rtcReady = rtcReady(),
            hostEnabled = engine.isHostEnabled,
            hostModelReady = engine.hostModelReady,
            hostDevice = rt.device,
            otherHostName = otherHostName(),
            moduleEnabled = when (choice) {
                "1" -> true
                "0" -> false
                else -> null
            },
            artifactsChecked = rt.checked,
            benchmarking = rt.benchmarking,
            hostFailed = rt.hostFailed,
            hostServiceReady = hostServiceReady(),
            hostConnected = hostConnected(),
            hostBusy = hostBusy(),
        )
    }

    override fun probeNpu() = engine.probeNpu()
    override fun answerModelOffer(accept: Boolean) = engine.answerModelOffer(accept)
    override fun recheckModel() = engine.recheckModel()
    // The player/OffloadClient owns engine.setActive with its real cursor provider; the bridge must never replace it.
    override fun setActive(active: Boolean) = Unit
    override fun onSeek() = engine.onSeek()
    override fun onTrackChanged() = engine.onTrackChanged()
}
