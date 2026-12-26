package win.milmanart.xmusic.ml

import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode

/**
 * Status of the native Windows ONNX Runtime + DirectML adapter.
 * [wired] is false until a verified ORT build with DmlExecutionProvider is actually loadable and
 * probed; mere presence of a JVM ORT dependency would NOT be proof of DirectML support.
 */
data class DirectMlAdapterStatus(
    val wired: Boolean,
    val ortAvailable: Boolean,
    val directMlProviderAvailable: Boolean,
    val runtimeVersion: String = "",
    val driverVersion: String = "",
    val deviceName: String = "",
    val reasonCode: ReasonCode? = null,
    val message: String = "",
) {
    val ready: Boolean get() = wired && ortAvailable && directMlProviderAvailable
}

/**
 * Contract for the Windows DirectML ML bridge (ORT + DirectML via a verified native/JNI shim).
 *
 * The reference workflow to preserve when wiring this adapter: instantiate the ORT session with
 * the DirectML EP, disable memory-pattern optimization and use sequential execution for DML
 * (mirrors `xmusic/separation/mdx.py`), expose the discovered GPU as a [ComputeDevice] with
 * [Backend.ORT_DML], and only report [PlacementStatus.Verified] after profiler or strict-run
 * evidence. STFT/iSTFT and 48 kHz grid conversion stay in the audio adapter (xcore), not here.
 */
interface WindowsDirectMlBridge : MlRuntime {
    /** Current adapter status (never throws; unwired stub returns wired=false). */
    suspend fun adapterStatus(): DirectMlAdapterStatus

    /** Devices discovered by a wired bridge; empty while unwired. */
    suspend fun devices(): List<ComputeDevice>

    /** Capability states this adapter can honestly publish for Focus on the current desktop host. */
    fun capabilityStates(): Map<FeatureKey, FeatureState>
}

/**
 * Default desktop implementation: an honest stub. It bundles no ONNX Runtime / DirectML native
 * dependency, performs no probing of GPU drivers, and reports every DirectML-dependent Focus
 * capability as Unavailable until a real bridge is wired (separate adapter task).
 */
object UnwiredWindowsDirectMlBridge : WindowsDirectMlBridge {
    override val id: String = "windows-directml-unwired"
    override val version: String = "0.0.0-stub"

    override suspend fun adapterStatus(): DirectMlAdapterStatus = DirectMlAdapterStatus(
        wired = false,
        ortAvailable = false,
        directMlProviderAvailable = false,
        reasonCode = ReasonCode.ADAPTER_NOT_WIRED,
        message = MESSAGE,
    )

    override suspend fun devices(): List<ComputeDevice> = emptyList()

    override suspend fun probe(): RuntimeProbe = RuntimeProbe(
        runtimeId = id,
        runtimeVersion = version,
        available = false,
        devices = emptyList(),
        detail = "DirectML bridge stub",
        unavailableReason = MESSAGE,
    )

    override fun supports(model: ModelDescriptor, device: ComputeDevice): RuntimeSupport =
        RuntimeSupport.Unsupported("adapter_not_wired", MESSAGE)

    override suspend fun load(model: VerifiedModel, device: ComputeDevice, options: LoadOptions): MlSession {
        throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, MESSAGE)
    }

    override fun capabilityStates(): Map<FeatureKey, FeatureState> {
        val isWindows = Platform.name.lowercase().let { it.contains("windows") || it.contains("win") }
        val gpuState = if (isWindows) {
            FeatureState.Unavailable(
                ReasonCode.ADAPTER_NOT_WIRED,
                "Windows DirectML bridge is not wired yet: no verified ORT + DirectML provider is available",
            )
        } else {
            FeatureState.Unavailable(
                ReasonCode.PLATFORM_UNSUPPORTED,
                "DirectML is a Windows technology; this desktop host has no DirectML bridge",
            )
        }
        return linkedMapOf(
            FeatureKey.FOCUS_LOCAL to FeatureState.Unavailable(
                ReasonCode.ADAPTER_NOT_WIRED,
                "Local Focus on desktop needs the wired ORT + DirectML bridge (or a reachable Focus host)",
            ),
            FeatureKey.FOCUS_GPU to gpuState,
            FeatureKey.FOCUS_NPU to FeatureState.Unavailable(
                ReasonCode.PLATFORM_UNSUPPORTED,
                "NPU acceleration is not part of the Windows DirectML adapter",
            ),
        )
    }

    const val MESSAGE: String = "ORT + DirectML bridge is not wired yet"
}
