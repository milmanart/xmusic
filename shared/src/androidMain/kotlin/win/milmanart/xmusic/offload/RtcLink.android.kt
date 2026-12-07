package win.milmanart.xmusic.offload

import com.shepeliev.webrtckmp.DataChannel
import com.shepeliev.webrtckmp.DataChannelState
import com.shepeliev.webrtckmp.IceCandidate
import com.shepeliev.webrtckmp.IceGatheringState
import com.shepeliev.webrtckmp.OfferAnswerOptions
import com.shepeliev.webrtckmp.PeerConnection
import com.shepeliev.webrtckmp.PeerConnectionState
import com.shepeliev.webrtckmp.RtcConfiguration
import com.shepeliev.webrtckmp.SessionDescription
import com.shepeliev.webrtckmp.SessionDescriptionType
import com.shepeliev.webrtckmp.onConnectionStateChange
import com.shepeliev.webrtckmp.onDataChannel
import com.shepeliev.webrtckmp.onIceCandidate
import com.shepeliev.webrtckmp.onIceGatheringState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import org.webrtc.DataChannel as AndroidDataChannel
import java.nio.ByteBuffer

/**
 * `webrtc-kmp` is a thin Kotlin layer over `io.github.webrtc-sdk:android`; its `DataChannel.send(ByteArray)` always
 * sends a binary message, while the desktop host only accepts text on `xc` (§7.2), so the control channel writes
 * through the underlying channel with the binary flag off. libwebrtc is initialised once per process by the
 * library's own `androidx.startup` initializer (its AAR manifest registers it), so no context is needed here.
 *
 * Focus never leaves the home network: neither side configures an ICE server, only `typ host` candidates are used,
 * and the client filters host candidates out of the answer SDP before applying it.
 */
private class AndroidRtcLink : RtcLink {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(LinkState.NEW)
    override val state: StateFlow<LinkState> = _state.asStateFlow()

    private val ice = Channel<IceCand?>(Channel.UNLIMITED)
    override val localIce: Flow<IceCand?> = ice.receiveAsFlow()
    private val xaBytes = Channel<ByteArray>(Channel.UNLIMITED)
    override val xaIn: Flow<ByteArray> = xaBytes.receiveAsFlow()
    private val xcText = Channel<String>(Channel.UNLIMITED)
    override val xcIn: Flow<String> = xcText.receiveAsFlow()

    private val pc: PeerConnection = PeerConnection(
        RtcConfiguration(iceServers = emptyList()),
    )
    private var xa: DataChannel? = null
    private var xc: DataChannel? = null

    @Volatile private var xaOpen = false
    @Volatile private var xcOpen = false
    @Volatile private var closed = false

    init {
        // Subscribed before the offer so no gathered candidate is missed (the event flow has no replay).
        scope.launch {
            pc.onIceCandidate.collect { c -> ice.trySend(IceCand(c.candidate, c.sdpMid, c.sdpMLineIndex)) }
        }
        scope.launch {
            pc.onIceGatheringState.collect { if (it == IceGatheringState.Complete) ice.trySend(null) }
        }
        scope.launch {
            pc.onConnectionStateChange.collect { st ->
                if (closed) return@collect
                when (st) {
                    PeerConnectionState.Connecting, PeerConnectionState.New ->
                        if (_state.value == LinkState.NEW) _state.value = LinkState.CONNECTING
                    PeerConnectionState.Connected ->
                        if (!(xaOpen && xcOpen)) _state.value = LinkState.CONNECTING
                    PeerConnectionState.Failed -> _state.value = LinkState.FAILED
                    PeerConnectionState.Closed -> _state.value = LinkState.CLOSED
                    PeerConnectionState.Disconnected -> Unit  // ICE may still recover; a real failure arrives as Failed
                }
            }
        }
    }

    override suspend fun offer(): String {
        val a = pc.createDataChannel("xa") ?: error("xa data channel")
        val c = pc.createDataChannel("xc") ?: error("xc data channel")
        xa = a
        xc = c
        watch(a, binary = true)
        watch(c, binary = false)
        _state.value = LinkState.CONNECTING
        val offer = pc.createOffer(OfferAnswerOptions())
        pc.setLocalDescription(offer)
        return pc.localDescription?.sdp ?: offer.sdp
    }

    override suspend fun answer(sdp: String) {
        pc.setRemoteDescription(SessionDescription(SessionDescriptionType.Answer, IceFilter.lanOnlySdp(sdp)))
    }

    override fun addRemoteIce(candidate: String, sdpMid: String?, sdpMLineIndex: Int) {
        if (candidate.isBlank() || closed) return
        if (!IceFilter.isHostCandidate(candidate)) return
        scope.launch {
            runCatching { pc.addIceCandidate(IceCandidate(sdpMid ?: "0", sdpMLineIndex.coerceAtLeast(0), candidate)) }
        }
    }

    override fun sendXa(bytes: ByteArray): Boolean {
        val ch = xa ?: return false
        return runCatching { ch.send(bytes) }.getOrDefault(false)
    }

    override fun sendXc(text: String): Boolean {
        val ch = xc ?: return false
        return runCatching {
            ch.android.send(AndroidDataChannel.Buffer(ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)), false))
        }.getOrDefault(false)
    }

    override val xaBuffered: Long get() = xa?.bufferedAmount ?: 0L

    private fun watch(dc: DataChannel, binary: Boolean) {
        scope.launch {
            dc.onOpen.collect {
                if (binary) xaOpen = true else xcOpen = true
                if (xaOpen && xcOpen && !closed) _state.value = LinkState.OPEN
            }
        }
        scope.launch {
            dc.onMessage.collect { bytes ->
                if (binary) xaBytes.trySend(bytes)
                else xcText.trySend(bytes.toString(Charsets.UTF_8))
            }
        }
        scope.launch {
            dc.onClose.collect {
                if (binary) xaOpen = false else xcOpen = false
                if (!closed && dc.readyState == DataChannelState.Closed) _state.value = LinkState.FAILED
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        _state.value = LinkState.CLOSED
        runCatching { xa?.close() }
        runCatching { xc?.close() }
        runCatching { pc.close() }
        ice.close()
        xaBytes.close()
        xcText.close()
        scope.cancel()
    }
}

/**
 * Answers one offer from another device of the account (spec B3): the `xa`/`xc` channels come from the remote peer
 * (`pc.onDataChannel`), so no channel is created here. Same no-ICE-server, host-candidates-only rules as the client.
 */
private class AndroidRtcAnswerer : RtcAnswerer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(LinkState.NEW)
    override val state: StateFlow<LinkState> = _state.asStateFlow()

    private val ice = Channel<IceCand?>(Channel.UNLIMITED)
    override val localIce: Flow<IceCand?> = ice.receiveAsFlow()
    private val xaBytes = Channel<ByteArray>(Channel.UNLIMITED)
    override val xaIn: Flow<ByteArray> = xaBytes.receiveAsFlow()
    private val xcText = Channel<String>(Channel.UNLIMITED)
    override val xcIn: Flow<String> = xcText.receiveAsFlow()

    private val pc: PeerConnection = PeerConnection(
        RtcConfiguration(iceServers = emptyList()),
    )
    private var xa: DataChannel? = null
    private var xc: DataChannel? = null

    @Volatile private var xaOpen = false
    @Volatile private var xcOpen = false
    @Volatile private var closed = false

    init {
        scope.launch {
            pc.onIceCandidate.collect { c -> ice.trySend(IceCand(c.candidate, c.sdpMid, c.sdpMLineIndex)) }
        }
        scope.launch {
            pc.onIceGatheringState.collect { if (it == IceGatheringState.Complete) ice.trySend(null) }
        }
        scope.launch {
            pc.onConnectionStateChange.collect { st ->
                if (closed) return@collect
                when (st) {
                    PeerConnectionState.Connecting, PeerConnectionState.New ->
                        if (_state.value == LinkState.NEW) _state.value = LinkState.CONNECTING
                    PeerConnectionState.Connected ->
                        if (!(xaOpen && xcOpen)) _state.value = LinkState.CONNECTING
                    PeerConnectionState.Failed -> _state.value = LinkState.FAILED
                    PeerConnectionState.Closed -> _state.value = LinkState.CLOSED
                    PeerConnectionState.Disconnected -> Unit
                }
            }
        }
        // The offerer created the channels before its offer, so they arrive here as soon as it is applied.
        scope.launch {
            pc.onDataChannel.collect { dc ->
                when (dc.label) {
                    "xa" -> { xa = dc; watch(dc, binary = true) }
                    "xc" -> { xc = dc; watch(dc, binary = false) }
                }
            }
        }
    }

    override suspend fun accept(offerSdp: String): String {
        pc.setRemoteDescription(SessionDescription(SessionDescriptionType.Offer, IceFilter.lanOnlySdp(offerSdp)))
        _state.value = LinkState.CONNECTING
        val answer = pc.createAnswer(OfferAnswerOptions())
        pc.setLocalDescription(answer)
        return pc.localDescription?.sdp ?: answer.sdp
    }

    override fun addRemoteIce(candidate: String, sdpMid: String?, sdpMLineIndex: Int) {
        if (candidate.isBlank() || closed) return
        if (!IceFilter.isHostCandidate(candidate)) return
        scope.launch {
            runCatching { pc.addIceCandidate(IceCandidate(sdpMid ?: "0", sdpMLineIndex.coerceAtLeast(0), candidate)) }
        }
    }

    override fun sendXa(bytes: ByteArray): Boolean {
        val ch = xa ?: return false
        return runCatching { ch.send(bytes) }.getOrDefault(false)
    }

    override fun sendXc(text: String): Boolean {
        val ch = xc ?: return false
        return runCatching {
            ch.android.send(AndroidDataChannel.Buffer(ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)), false))
        }.getOrDefault(false)
    }

    override val xaBuffered: Long get() = xa?.bufferedAmount ?: 0L

    private fun watch(dc: DataChannel, binary: Boolean) {
        // A channel the remote side created is usually open already when it is handed to us: no onOpen follows.
        if (dc.readyState == DataChannelState.Open) markOpen(binary)
        scope.launch { dc.onOpen.collect { markOpen(binary) } }
        scope.launch {
            dc.onMessage.collect { bytes ->
                if (binary) xaBytes.trySend(bytes)
                else xcText.trySend(bytes.toString(Charsets.UTF_8))
            }
        }
        scope.launch {
            dc.onClose.collect {
                if (binary) xaOpen = false else xcOpen = false
                if (!closed && dc.readyState == DataChannelState.Closed) _state.value = LinkState.FAILED
            }
        }
    }

    private fun markOpen(binary: Boolean) {
        if (binary) xaOpen = true else xcOpen = true
        if (xaOpen && xcOpen && !closed) _state.value = LinkState.OPEN
    }

    override fun close() {
        if (closed) return
        closed = true
        _state.value = LinkState.CLOSED
        runCatching { xa?.close() }
        runCatching { xc?.close() }
        runCatching { pc.close() }
        ice.close()
        xaBytes.close()
        xcText.close()
        scope.cancel()
    }
}

actual fun createRtcLink(): RtcLink = AndroidRtcLink()

actual fun createRtcAnswerer(): RtcAnswerer = AndroidRtcAnswerer()
