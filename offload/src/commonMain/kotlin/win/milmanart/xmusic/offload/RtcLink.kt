package win.milmanart.xmusic.offload

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Where the WebRTC link is (docs/ARCHITECTURE.md §7). [OPEN] means both data channels are open. */
enum class LinkState { NEW, CONNECTING, OPEN, FAILED, CLOSED }

/** One ICE candidate as the broker carries it (§6.10). A null candidate in [RtcLink.localIce] means gathering ended. */
data class IceCand(val candidate: String, val sdpMid: String?, val sdpMLineIndex: Int)

/**
 * The offerer half of the offload connection (§7): the phone offers, the PC answers. Two ordered, reliable data
 * channels are created before the offer — `xa` for the binary frames [XaFrame], `xc` for the control JSON — so the
 * control messages never queue behind audio. Never logged: SDP, candidates and addresses.
 */
interface RtcLink {
    /** Creates `xa` and `xc`, starts ICE gathering and returns the offer SDP to send to the host. */
    suspend fun offer(): String

    /** Applies the host's answer (`rtc.answer`). */
    suspend fun answer(sdp: String)

    /** Applies one remote candidate (`rtc.ice`); an empty candidate is the end-of-candidates signal and is ignored. */
    fun addRemoteIce(candidate: String, sdpMid: String?, sdpMLineIndex: Int)

    /** Our own candidates, then null once gathering is over. */
    val localIce: Flow<IceCand?>

    val state: StateFlow<LinkState>

    /** One binary frame on `xa`; false when the channel is not open or its buffer is full. */
    fun sendXa(bytes: ByteArray): Boolean

    /** One control message on `xc`, as text (the desktop host only reads strings there). */
    fun sendXc(text: String): Boolean

    /** Bytes waiting in the `xa` send buffer (§7.1: keep it below 1 MiB). */
    val xaBuffered: Long

    val xaIn: Flow<ByteArray>
    val xcIn: Flow<String>

    fun close()
}

/**
 * The answerer half of the offload connection (spec B3): the account's Focus host answers an offer made by another
 * device of the same account. Its members are those of the host package's `HostLink` plus the offerer side
 * ([accept], [addRemoteIce], [localIce]); the Android wiring adapts it to `HostLink` later. Never logged: SDP,
 * candidates and addresses.
 */
interface RtcAnswerer {
    /** Applies the offer (filtered to `typ host` candidates), creates the answer and returns its SDP. */
    suspend fun accept(offerSdp: String): String

    /** Applies one remote candidate; an empty candidate or a non-host type is ignored. */
    fun addRemoteIce(candidate: String, sdpMid: String?, sdpMLineIndex: Int)

    /** Our own candidates, then null once gathering is over. */
    val localIce: Flow<IceCand?>

    val state: StateFlow<LinkState>

    fun sendXa(bytes: ByteArray): Boolean

    fun sendXc(text: String): Boolean

    val xaBuffered: Long

    val xaIn: Flow<ByteArray>
    val xcIn: Flow<String>

    fun close()
}

/** Android: libwebrtc through `webrtc-kmp`; iOS: a stub until phase M5. */
expect fun createRtcLink(): RtcLink

/** Android: libwebrtc through `webrtc-kmp`; iOS: a stub until phase M5. */
expect fun createRtcAnswerer(): RtcAnswerer
