package win.milmanart.xmusic.ml

import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode

/**
 * Status of the Apple Core ML / Metal / Neural Engine adapter.
 *
 * NOT VERIFIED ON WINDOWS: this is a source-level contract declaration. It can only be validated on
 * macOS/iOS with a converted `.mlmodel`/`.mlpackage`, a real Core ML runtime and on-device placement
 * measurements (Core ML does not guarantee whole-model Neural Engine execution for every op set).
 */
data class AppleCoreMlStatus(
    val wired: Boolean = false,
    val coreMlAvailable: Boolean = false,
    val neuralEngineAvailable: Boolean = false,
    val metalAvailable: Boolean = false,
    val osVersion: String = "",
    val reasonCode: ReasonCode? = ReasonCode.ADAPTER_NOT_WIRED,
    val message: String = "Core ML bridge is declared but not wired or verified yet",
) {
    val ready: Boolean get() = wired && coreMlAvailable
}

/**
 * Bridge contract for Apple platforms: CPU / GPU (Metal) / Neural Engine variants of a converted
 * Core ML model. Implementations belong in the iOS app (Kotlin/Native interop) or the macOS JVM
 * adapter (native library); `:ml` only declares the contract.
 *
 * Required behavior once wired: probe available compute units, load with an explicit
 * `MLComputeUnits` mapping to [Backend.COREML_NEURAL_ENGINE] / [Backend.COREML_GPU] /
 * [Backend.COREML_CPU], and classify placement with [PlacementReport.assess] using profiler or
 * strict evidence — never mark Neural Engine [PlacementStatus.Verified] from availability alone.
 */
interface AppleCoreMlBridge : MlRuntime {
    suspend fun adapterStatus(): AppleCoreMlStatus
    suspend fun devices(): List<ComputeDevice>
    fun capabilityStates(): Map<FeatureKey, FeatureState>
}

/** Default Apple stub: reports Unavailable with [ReasonCode.ADAPTER_NOT_WIRED]; performs no I/O. */
object UnwiredAppleCoreMlBridge : AppleCoreMlBridge {
    override val id: String = "apple-coreml-unwired"
    override val version: String = "0.0.0-stub"

    override suspend fun adapterStatus(): AppleCoreMlStatus = AppleCoreMlStatus()

    override suspend fun devices(): List<ComputeDevice> = emptyList()

    override suspend fun probe(): RuntimeProbe = RuntimeProbe(
        runtimeId = id,
        runtimeVersion = version,
        available = false,
        devices = emptyList(),
        detail = "Core ML bridge stub (unverified)",
        unavailableReason = MESSAGE,
    )

    override fun supports(model: ModelDescriptor, device: ComputeDevice): RuntimeSupport =
        RuntimeSupport.Unsupported("adapter_not_wired", MESSAGE)

    override suspend fun load(model: VerifiedModel, device: ComputeDevice, options: LoadOptions): MlSession {
        throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, MESSAGE)
    }

    override fun capabilityStates(): Map<FeatureKey, FeatureState> = linkedMapOf(
        FeatureKey.FOCUS_LOCAL to FeatureState.Unavailable(
            ReasonCode.ADAPTER_NOT_WIRED,
            "Apple Core ML bridge is declared but not wired/verified yet",
        ),
        FeatureKey.FOCUS_NPU to FeatureState.Unavailable(
            ReasonCode.ADAPTER_NOT_WIRED,
            "Core ML Neural Engine is not wired/verified yet",
        ),
        FeatureKey.FOCUS_GPU to FeatureState.Unavailable(
            ReasonCode.ADAPTER_NOT_WIRED,
            "Core ML GPU/Metal is not wired/verified yet",
        ),
    )

    const val MESSAGE: String = "Apple Core ML bridge is not wired or verified yet"
}
