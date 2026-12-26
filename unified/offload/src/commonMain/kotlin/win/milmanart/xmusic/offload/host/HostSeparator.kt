package win.milmanart.xmusic.offload.host

/** The one NPU: runs a CHUNK_48 window and returns its STEP_48 instrumental. Shared with local playback. */
interface HostSeparator {
    /** `ahead` = samples of instrumental the client already has ahead of its playhead (scheduling priority:
     *  smaller first). Returns false if separation is unavailable/failed. Cancellation-cooperative. */
    suspend fun separate(window: ShortArray, out: ShortArray, ahead: () -> Long): Boolean
    val model: String      // "inst_hq_4"
    val device: String     // e.g. "NPU (QNN)" / "CPU (XNNPACK)" / "Mock"
}
