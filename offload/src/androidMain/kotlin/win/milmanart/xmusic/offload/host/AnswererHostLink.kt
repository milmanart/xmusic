package win.milmanart.xmusic.offload.host

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import win.milmanart.xmusic.offload.LinkState
import win.milmanart.xmusic.offload.RtcAnswerer

/**
 * Adapts the answered WebRTC session ([RtcAnswerer]) to the host core's [HostLink] (spec B4): the core only sees the
 * two data-channel flows and the send side, while SDP and ICE stay inside the answerer. Closing the link closes the
 * peer connection once.
 */
class AnswererHostLink(private val answerer: RtcAnswerer) : HostLink {
    override val xaIn: Flow<ByteArray> get() = answerer.xaIn
    override val xcIn: Flow<String> get() = answerer.xcIn
    override val state: StateFlow<LinkState> get() = answerer.state
    override val xaBuffered: Long get() = answerer.xaBuffered

    override fun sendXa(bytes: ByteArray): Boolean = answerer.sendXa(bytes)
    override fun sendXc(text: String): Boolean = answerer.sendXc(text)

    override fun close() {
        answerer.close()
    }
}
