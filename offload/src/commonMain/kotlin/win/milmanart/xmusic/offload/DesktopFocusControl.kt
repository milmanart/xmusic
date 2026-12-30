package win.milmanart.xmusic.offload

/**
 * Optional desktop extension of [LocalFocus] exposing truthful backend labels for transient local states
 * (downloading, loading, preparing). The shared [LocalFocusState] contract is not modified (it is an
 * upstream copy file); desktop implementations add this interface so [OffloadClient.focusBadge] never
 * hardcodes "NPU" on a GPU/CPU desktop host.
 */
interface DesktopLocalFocusControl : LocalFocus {
    /** Human-readable compute backend label, e.g. "GPU (DirectML)" or "CPU (ONNX Runtime)". */
    val backendLabel: String

    /**
     * Optional truthful label override for a transient local state. Returning null lets [OffloadClient] use
     * a neutral, device-agnostic label instead of guessing an accelerator.
     */
    fun transientBadge(state: LocalFocusState): String? = null
}
