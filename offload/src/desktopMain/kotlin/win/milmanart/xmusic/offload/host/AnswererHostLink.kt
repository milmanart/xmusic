package win.milmanart.xmusic.offload.host

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import win.milmanart.xmusic.offload.LinkState
import win.milmanart.xmusic.offload.RtcAnswerer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Desktop counterpart of the Android [AnswererHostLink]: adapts the answered WebRTC session ([RtcAnswerer]) to the
 * host core's [HostLink] (spec B4). The core sees only the two data-channel flows, state and the send side; SDP and
 * ICE stay inside the answerer. Closing the link closes the peer connection exactly once, even when FocusHostCore
 * and the session owner both close it.
 */
class AnswererHostLink(private val answerer: RtcAnswerer) : HostLink {
    private val closed = AtomicBoolean(false)

    override val xaIn: Flow<ByteArray> get() = answerer.xaIn
    override val xcIn: Flow<String> get() = answerer.xcIn
    override val state: StateFlow<LinkState> get() = answerer.state
    override val xaBuffered: Long get() = answerer.xaBuffered

    override fun sendXa(bytes: ByteArray): Boolean = answerer.sendXa(bytes)
    override fun sendXc(text: String): Boolean = answerer.sendXc(text)

    override fun close() {
        if (closed.compareAndSet(false, true)) answerer.close()
    }
}
