package win.milmanart.xmusic.ml

/**
 * Describes the device/placement a separator runs on for diagnostics and RTC host metadata
 * (e.g. "NPU (QNN)", "CPU (XNNPACK)", "GPU (DirectML)"). Never claims an accelerator placement
 * without a corresponding [PlacementReport] status.
 */
data class SeparatorDeviceDescriptor(
    val deviceId: String,
    val label: String,
    val accelerator: Accelerator,
    val backend: Backend,
    val placement: PlacementReport? = null,
    val slowMode: Boolean = false,
) {
    /** True only when the placement report explicitly verifies the accelerator. */
    val verifiedAccelerator: Boolean get() = placement?.status == PlacementStatus.Verified

    companion object {
        fun of(
            device: ComputeDevice,
            label: String = "${device.accelerator} (${device.backend.displayName})",
            placement: PlacementReport? = null,
            slowMode: Boolean = false,
        ): SeparatorDeviceDescriptor = SeparatorDeviceDescriptor(
            deviceId = device.id,
            label = label,
            accelerator = device.accelerator,
            backend = device.backend,
            placement = placement,
            slowMode = slowMode,
        )
    }
}

/** Options for opening a [SeparatorSession]. */
data class SeparatorOpenOptions(
    val initialEpoch: Long = 0L,
    val metadata: Map<String, String> = emptyMap(),
)

/** Outcome of one [SeparatorSession.separate] call. */
sealed interface SeparationResult {
    /** [out] holds [outFrames] useful frames (stereo interleaved samples = outFrames * channels) for [epoch]. */
    data class Separated(val epoch: Long, val outFrames: Int) : SeparationResult

    /**
     * The call was cancelled or its epoch was superseded (seek/track change). [out] must be treated
     * as stale and the caller must NOT automatically start another model for this cancelled request.
     */
    data class Cancelled(val epoch: Long, val reasonCode: String, val message: String = "") : SeparationResult

    /** Separation failed or is unavailable; caller falls back to original audio and surfaces the reason. */
    data class Failed(val reasonCode: String, val message: String = "") : SeparationResult
}

/** Stable reason codes for [SeparationResult.Cancelled] / [SeparationResult.Failed]. */
object SeparationReasons {
    const val STALE_EPOCH = "stale_epoch"
    const val CANCELLED = "cancelled"
    const val SESSION_CLOSED = "session_closed"
    const val INVALID_BUFFER = "invalid_buffer"
    const val NOT_AVAILABLE = "not_available"
    const val BACKEND_FAILED = "backend_failed"
}

/**
 * Stateful separation job bound to one audio stream/track, with epoch and cancellation semantics
 * mirroring [MlSession]. PCM stays stereo interleaved 48 kHz `ShortArray` per [AudioSpec] grid
 * (Focus MDX: CHUNK_48 = 284214 frames in, STEP_48 = 278640 frames out, TRIM_48 = 2787 per side);
 * this contract does not depend on `:player`, `:audio` or `:offload`.
 */
interface SeparatorSession {
    val modelId: String
    val device: SeparatorDeviceDescriptor
    val grid: AudioSpec
    val epoch: Long
    val isClosed: Boolean
    val activeCalls: Int

    /**
     * Separates one window: [window] must hold `grid.windowFrames * grid.channels` interleaved
     * stereo samples; [out] must hold `grid.stepFrames * grid.channels` samples. [ahead] returns
     * how many samples of instrumental the caller already has ahead of its playhead (smaller =
     * higher scheduling priority; may be invoked concurrently). When [epoch] is non-null and does
     * not match the session epoch, returns [SeparationResult.Cancelled] with [SeparationReasons.STALE_EPOCH]
     * without modifying [out]. Cancellation after a seek returns the same code.
     */
    suspend fun separate(
        window: ShortArray,
        out: ShortArray,
        ahead: () -> Long = { Long.MAX_VALUE },
        epoch: Long? = null,
        deadlineMonoMs: Long? = null,
    ): SeparationResult

    /** Advances the epoch (seek/track change); in-flight older-epoch calls fail with STALE_EPOCH. */
    fun advanceEpoch(newEpoch: Long = epoch + 1)

    /** Cancels in-flight calls (they return Cancelled) and waits for them to unwind; session stays usable. */
    suspend fun cancel()

    /** Releases session-scoped resources; idempotent. Later [separate] calls return Failed(SESSION_CLOSED). */
    suspend fun release()
}

/**
 * Provider of the local/remote vocal separator (Focus).
 *
 * Android adapter point: wrap the existing single `LocalFocusEngine` instance (QNN/LiteRT/ORT)
 * with this interface instead of duplicating runtime selection. Windows adapter point: ORT +
 * DirectML bridge (see `WindowsDirectMlBridge`). The provider exposes [modelId], device descriptor,
 * grid and opens [SeparatorSession]s; [separate] is a convenience one-shot over a fresh session.
 */
interface SeparatorProvider {
    val providerId: String
    val modelId: String
    val device: SeparatorDeviceDescriptor
    val grid: AudioSpec

    /** Honest availability flag; when false the app should publish Unavailable/Degraded in CapabilityRegistry. */
    val available: Boolean

    /** Opens a separation session. Throws [MlException] when the provider is unavailable. */
    suspend fun openSession(options: SeparatorOpenOptions = SeparatorOpenOptions()): SeparatorSession

    /** Convenience one-shot: opens a session, separates one window and releases the session. */
    suspend fun separate(window: ShortArray, out: ShortArray, ahead: () -> Long): Boolean {
        val session = openSession()
        return try {
            session.separate(window, out, ahead) is SeparationResult.Separated
        } finally {
            session.release()
        }
    }
}

/** Buffer-size math for [SeparatorSession] windows/outputs on an [AudioSpec] grid. */
object SeparatorGrid {
    fun expectedWindowSamples(spec: AudioSpec): Int = spec.windowFrames * spec.channels
    fun expectedOutputSamples(spec: AudioSpec): Int = spec.stepFrames * spec.channels

    /** Returns a problem description when buffer sizes do not match [spec], or `null` when valid. */
    fun checkBuffers(spec: AudioSpec, window: ShortArray, out: ShortArray): String? {
        val expectedWindow = expectedWindowSamples(spec)
        val expectedOut = expectedOutputSamples(spec)
        if (window.size != expectedWindow) return "window has ${window.size} samples, expected $expectedWindow (${spec.windowFrames} frames x ${spec.channels})"
        if (out.size != expectedOut) return "out has ${out.size} samples, expected $expectedOut (${spec.stepFrames} frames x ${spec.channels})"
        return null
    }

    /** True when [spec] equals the standard Focus MDX 48 kHz grid (CHUNK_48/STEP_48/TRIM_48). */
    fun isStandardMdx48k(spec: AudioSpec): Boolean = spec == AudioSpec.Mdx48k
}
