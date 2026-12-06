package win.milmanart.xmusic.offload

import kotlinx.coroutines.flow.StateFlow

/**
 * State of the on-device neural vocal remover (M4 fallback when no PC GPU host is reachable).
 */
sealed interface LocalFocusState {
    data object Idle : LocalFocusState
    data class Downloading(val pct: Int, val downloadedBytes: Long, val totalBytes: Long) : LocalFocusState
    data object Loading : LocalFocusState
    data class Active(val backend: String, val npu: Boolean = false) : LocalFocusState
    data class Unavailable(val reason: String) : LocalFocusState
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
}
