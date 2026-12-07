package win.milmanart.xmusic.offload.host

/**
 * The 48 kHz grid the host separates on (docs/ARCHITECTURE.md §7.2): segment `k` is the track range
 * `[k·STEP_48, (k+1)·STEP_48)` and its model window is `[k·STEP_48 − TRIM_48, k·STEP_48 + STEP_48 + TRIM_48)`.
 * The numbers are the local NPU's (`MdxNative.STEP_48` / `TRIM_48` / `CHUNK_48`), so the host computes exactly the
 * block the phone computes itself — sample alignment 0 by construction.
 */
object HostGrid {
    const val STEP_48 = 278_640
    const val TRIM_48 = 2_787
    const val CHUNK_48 = STEP_48 + 2 * TRIM_48
}
