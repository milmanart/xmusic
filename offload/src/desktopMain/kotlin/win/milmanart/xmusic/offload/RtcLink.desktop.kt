package win.milmanart.xmusic.offload

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow

/** Desktop: no WebRTC offload is implemented yet — the mode stays on and plays the original. */
private class UnsupportedRtcLink : RtcLink {
    private val _state = MutableStateFlow(LinkState.FAILED)
    override val state: StateFlow<LinkState> = _state.asStateFlow()
    override val localIce: Flow<IceCand?> = emptyFlow()
    override val xaIn: Flow<ByteArray> = emptyFlow()
    override val xcIn: Flow<String> = emptyFlow()

    override suspend fun offer(): String =
        throw UnsupportedOperationException("WebRTC offload is not implemented on desktop yet")
    override suspend fun answer(sdp: String) = Unit
    override fun addRemoteIce(candidate: String, sdpMid: String?, sdpMLineIndex: Int) = Unit
    override fun sendXa(bytes: ByteArray): Boolean = false
    override fun sendXc(text: String): Boolean = false
    override val xaBuffered: Long get() = 0L
    override fun close() = Unit
}

/** Desktop is not the account's Focus host yet: WebRTC answering is not implemented. */
private class UnsupportedRtcAnswerer : RtcAnswerer {
    private val _state = MutableStateFlow(LinkState.FAILED)
    override val state: StateFlow<LinkState> = _state.asStateFlow()
    override val localIce: Flow<IceCand?> = emptyFlow()
    override val xaIn: Flow<ByteArray> = emptyFlow()
    override val xcIn: Flow<String> = emptyFlow()

    override suspend fun accept(offerSdp: String): String =
        throw UnsupportedOperationException("Focus host is not implemented on desktop yet")
    override fun addRemoteIce(candidate: String, sdpMid: String?, sdpMLineIndex: Int) = Unit
    override fun sendXa(bytes: ByteArray): Boolean = false
    override fun sendXc(text: String): Boolean = false
    override val xaBuffered: Long get() = 0L
    override fun close() = Unit
}

actual fun createRtcLink(): RtcLink = UnsupportedRtcLink()

actual fun createRtcAnswerer(): RtcAnswerer = UnsupportedRtcAnswerer()
