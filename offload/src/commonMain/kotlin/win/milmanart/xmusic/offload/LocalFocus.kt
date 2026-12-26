package win.milmanart.xmusic.offload

import kotlinx.coroutines.flow.StateFlow

/** Which compute path a missing model of [FocusModelOffer] would run on. */
enum class FocusOfferKind { NPU, GPU, CPU, CPU_AFTER_NPU_FAIL }

/** A model the on-device Focus wants to download; the app asks the user before anything is fetched. */
data class FocusModelOffer(
    val downloadBytes: Long,   // bytes to download (approximate, for the text)
    val kind: FocusOfferKind,
    val chip: String,          // human label of the SoC, e.g. "Snapdragon SM8550", "" if unknown
    val weakCpu: Boolean,      // only meaningful for the CPU kinds
)

/**
 * State of the on-device neural vocal remover (M4 fallback when no PC GPU host is reachable).
 */
sealed interface LocalFocusState {
    data object Idle : LocalFocusState
    data class Downloading(val pct: Int, val downloadedBytes: Long, val totalBytes: Long) : LocalFocusState
    data object Loading : LocalFocusState

    /** The first start on this phone (or after a firmware update): the NPU compiles the model, up to ~2 min. */
    data object Compiling : LocalFocusState
    data class Active(val backend: String, val npu: Boolean = false) : LocalFocusState
    /** [reason] is for logs; [hint] (already translated) is what the user sees instead of «Фокус недоступен». */
    data class Unavailable(val reason: String, val hint: String? = null) : LocalFocusState

    /** A model is missing: the engine waits for [LocalFocus.answerModelOffer] and downloads nothing before it. */
    data class NeedsConsent(val offer: FocusModelOffer) : LocalFocusState
}

/**
 * Platform-supplied on-device vocal remover (Android ONNX Runtime NNAPI FP16 + XNNPACK fallback).
 * Controlled by [OffloadClient]: active while Focus is enabled and the host needs a local backup.
 */
interface LocalFocus {
    val state: StateFlow<LocalFocusState>

    /** Turns on-device inference on or off; [now] returns the active player track & cursor. */
    fun setActive(active: Boolean, now: () -> OffloadNow?)

    /** Drops queued chunks / resets epoch after a user seek. */
    fun onSeek()

    /** Releases per-track buffers when the current track changes or closes. */
    fun onTrackChanged()

    /**
     * The user's answer to a [LocalFocusState.NeedsConsent] offer: [accept] lets the engine download the model,
     * otherwise it stays unavailable until Focus is switched off and on again. The default does nothing.
     */
    fun answerModelOffer(accept: Boolean) {}
}
