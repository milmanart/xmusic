package win.milmanart.xmusic.app

import kotlinx.serialization.json.JsonObject
import win.milmanart.xmusic.connect.HostInfo

/**
 * Rebinds Focus caps and signalling handlers whenever the Connect client is replaced (A -> B -> A).
 * Stable callback identities let [detach] clear only handlers owned by this slot.
 */
internal class ConnectBindingSlot<T : Any>(
    private val caps: () -> JsonObject,
    private val onRelease: (HostInfo?) -> Unit,
    private val onRtc: (JsonObject) -> Unit,
    private val attach: (T, () -> JsonObject, (HostInfo?) -> Unit, (JsonObject) -> Unit) -> Unit,
    private val detach: (T, () -> JsonObject, (HostInfo?) -> Unit, (JsonObject) -> Unit) -> Unit,
) {
    private val lock = Any()
    private var current: T? = null
    private val capsHandler: () -> JsonObject = { caps() }
    private val releaseHandler: (HostInfo?) -> Unit = { onRelease(it) }
    private val rtcHandler: (JsonObject) -> Unit = { onRtc(it) }

    /** Returns true when [next] became the newly bound client (false for null or the already-bound identity). */
    fun bind(next: T?): Boolean {
        next ?: return false
        synchronized(lock) {
            val old = current
            if (old === next) return false
            current = next
            if (old != null) detach(old, capsHandler, releaseHandler, rtcHandler)
            attach(next, capsHandler, releaseHandler, rtcHandler)
            return true
        }
    }

    fun current(): T? = synchronized(lock) { current }
}
