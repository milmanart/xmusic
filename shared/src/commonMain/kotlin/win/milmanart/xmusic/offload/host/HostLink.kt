package win.milmanart.xmusic.offload.host

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import win.milmanart.xmusic.offload.LinkState

/**
 * One answered WebRTC session as seen by the host core (docs/ARCHITECTURE.md §7): the two data channels the client
 * opens (`xa` binary frames, `xc` control JSON) and their send side. The Android implementation wraps libwebrtc; the
 * core itself never touches SDP, ICE or a peer connection.
 *
 * Nothing here is ever logged: SDP, candidates and addresses stay inside the implementation.
 */
interface HostLink {
    val xaIn: Flow<ByteArray>
    val xcIn: Flow<String>
    val state: StateFlow<LinkState>

    /** One binary frame on `xa`; false when the channel is not open or its buffer is full. */
    fun sendXa(bytes: ByteArray): Boolean

    /** One control message on `xc`, as text. */
    fun sendXc(text: String): Boolean

    /** Bytes waiting in the `xa` send buffer (§7.1: the core keeps it below 1 MiB). */
    val xaBuffered: Long

    fun close()
}
