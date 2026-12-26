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
import com.shepeliev.webrtckmp.onIceCandidate
import com.shepeliev.webrtckmp.onIceGatheringState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import win.milmanart.xmusic.crashLogger
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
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
private const val ICE_CAP = 64
private const val XA_CAP = 256
private const val XC_CAP = 64
private const val MAX_XA_WIRE = XaFrame.HEADER_SIZE + XaFrame.MAX_PAYLOAD
private const val MAX_XC_WIRE = 8 * 1024

private class AndroidRtcLink : RtcLink {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + crashLogger("rtc"))
    private val _state = MutableStateFlow(LinkState.NEW)
    override val state: StateFlow<LinkState> = _state.asStateFlow()

    private val ice = Channel<IceCand?>(ICE_CAP, BufferOverflow.DROP_OLDEST)
    override val localIce: Flow<IceCand?> = ice.receiveAsFlow()
    private val xaBytes = Channel<ByteArray>(XA_CAP)
    override val xaIn: Flow<ByteArray> = xaBytes.receiveAsFlow()
    private val xcText = Channel<String>(XC_CAP)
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
        pc.setRemoteDescription(SessionDescription(SessionDescriptionType.Answer, IceFilter.lanOnlySdp(sdp, localLanAddresses())))
    }

    override fun addRemoteIce(candidate: String, sdpMid: String?, sdpMLineIndex: Int) {
        if (candidate.isBlank() || closed) return
        if (!IceFilter.isHostCandidate(candidate, localLanAddresses())) return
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
                if (binary && bytes.size > MAX_XA_WIRE) {
                    failOverload()
                    return@collect
                }
                if (!binary && bytes.size > MAX_XC_WIRE) {
                    failOverload()
                    return@collect
                }
                val ok = if (binary) {
                    xaBytes.trySend(bytes).isSuccess
                } else {
                    xcText.trySend(bytes.toString(Charsets.UTF_8)).isSuccess
                }
                if (!ok && !closed) failOverload()
            }
        }
        scope.launch {
            dc.onClose.collect {
                if (binary) xaOpen = false else xcOpen = false
                if (!closed && dc.readyState == DataChannelState.Closed) _state.value = LinkState.FAILED
            }
        }
    }

    override fun close() = closeWithState(LinkState.CLOSED)

    private fun failOverload() = closeWithState(LinkState.FAILED)

    @Synchronized
    private fun closeWithState(finalState: LinkState) {
        if (closed) return
        closed = true
        _state.value = finalState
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
 * Answers one offer from another device of the account (spec B3), on the raw `org.webrtc` API.
 *
 * Why not webrtc-kmp here: its wrapper of a remote-created channel is built in a coroutine and immediately takes the
 * channel's messages into a SharedFlow without replay, so whatever arrives before our collectors subscribe is dropped
 * (seen on the emulator: the client's first `job.open` vanished). libwebrtc itself queues incoming messages until an
 * observer is registered, and `onDataChannel` runs before any message can be delivered, so registering our own
 * observer right inside that callback loses nothing. Same rules as the client: no ICE server, `typ host` only.
 */
private class AndroidRtcAnswerer : RtcAnswerer {
    private val _state = MutableStateFlow(LinkState.NEW)
    override val state: StateFlow<LinkState> = _state.asStateFlow()

    private val ice = Channel<IceCand?>(ICE_CAP, BufferOverflow.DROP_OLDEST)
    override val localIce: Flow<IceCand?> = ice.receiveAsFlow()
    private val xaBytes = Channel<ByteArray>(XA_CAP)
    override val xaIn: Flow<ByteArray> = xaBytes.receiveAsFlow()
    private val xcText = Channel<String>(XC_CAP)
    override val xcIn: Flow<String> = xcText.receiveAsFlow()

    @Volatile private var xa: org.webrtc.DataChannel? = null
    @Volatile private var xc: org.webrtc.DataChannel? = null
    @Volatile private var xaOpen = false
    @Volatile private var xcOpen = false
    @Volatile private var closed = false

    private val observer = object : org.webrtc.PeerConnection.Observer {
        override fun onIceCandidate(c: org.webrtc.IceCandidate) {
            ice.trySend(IceCand(c.sdp, c.sdpMid, c.sdpMLineIndex))
        }

        override fun onIceGatheringChange(s: org.webrtc.PeerConnection.IceGatheringState) {
            if (s == org.webrtc.PeerConnection.IceGatheringState.COMPLETE) ice.trySend(null)
        }

        override fun onConnectionChange(s: org.webrtc.PeerConnection.PeerConnectionState) {
            if (closed) return
            when (s) {
                org.webrtc.PeerConnection.PeerConnectionState.NEW,
                org.webrtc.PeerConnection.PeerConnectionState.CONNECTING ->
                    if (_state.value == LinkState.NEW) _state.value = LinkState.CONNECTING
                org.webrtc.PeerConnection.PeerConnectionState.CONNECTED -> Unit  // OPEN comes from the channels
                org.webrtc.PeerConnection.PeerConnectionState.FAILED -> _state.value = LinkState.FAILED
                org.webrtc.PeerConnection.PeerConnectionState.CLOSED -> _state.value = LinkState.CLOSED
                org.webrtc.PeerConnection.PeerConnectionState.DISCONNECTED -> Unit  // may recover; FAILED follows if not
            }
        }

        override fun onDataChannel(dc: org.webrtc.DataChannel) {
            val binary = when (dc.label()) {
                "xa" -> true
                "xc" -> false
                else -> {
                    dc.dispose()
                    return
                }
            }
            if ((binary && xa != null) || (!binary && xc != null)) {
                runCatching { dc.close() }
                runCatching { dc.dispose() }
                return
            }
            if (binary) xa = dc else xc = dc
            // Registered synchronously, before libwebrtc delivers anything: queued messages come to us.
            dc.registerObserver(ChannelObserver(dc, binary))
            if (dc.state() == org.webrtc.DataChannel.State.OPEN) markOpen(binary)
        }

        override fun onSignalingChange(s: org.webrtc.PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(s: org.webrtc.PeerConnection.IceConnectionState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out org.webrtc.IceCandidate>) = Unit
        override fun onAddStream(stream: org.webrtc.MediaStream) = Unit
        override fun onRemoveStream(stream: org.webrtc.MediaStream) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    private inner class ChannelObserver(private val dc: org.webrtc.DataChannel, private val binary: Boolean) :
        org.webrtc.DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) = Unit

        override fun onStateChange() {
            when (dc.state()) {
                org.webrtc.DataChannel.State.OPEN -> markOpen(binary)
                org.webrtc.DataChannel.State.CLOSED -> {
                    if (binary) xaOpen = false else xcOpen = false
                    if (!closed) _state.value = LinkState.FAILED
                }
                else -> Unit
            }
        }

        override fun onMessage(buffer: org.webrtc.DataChannel.Buffer) {
            val data = buffer.data
            val rem = data.remaining()
            if (binary) {
                if (!buffer.binary || rem <= 0 || rem > MAX_XA_WIRE) {
                    failOverload()
                    return
                }
            } else {
                if (buffer.binary || rem <= 0 || rem > MAX_XC_WIRE) {
                    failOverload()
                    return
                }
            }
            val bytes = ByteArray(rem).also { data.get(it) }
            val ok = if (binary) {
                xaBytes.trySend(bytes).isSuccess
            } else {
                xcText.trySend(bytes.toString(Charsets.UTF_8)).isSuccess
            }
            if (!ok && !closed) failOverload()
        }
    }

    private val pc: org.webrtc.PeerConnection = answererFactory.createPeerConnection(
        org.webrtc.PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = org.webrtc.PeerConnection.SdpSemantics.UNIFIED_PLAN
        },
        observer,
    ) ?: error("peer connection")

    private fun markOpen(binary: Boolean) {
        if (binary) xaOpen = true else xcOpen = true
        if (xaOpen && xcOpen && !closed) _state.value = LinkState.OPEN
    }

    override suspend fun accept(offerSdp: String): String {
        val offer = org.webrtc.SessionDescription(org.webrtc.SessionDescription.Type.OFFER, IceFilter.lanOnlySdp(offerSdp, localLanAddresses()))
        sdpCall { pc.setRemoteDescription(it, offer) }
        if (_state.value == LinkState.NEW) _state.value = LinkState.CONNECTING
        val answer = sdpCreate { pc.createAnswer(it, org.webrtc.MediaConstraints()) }
        sdpCall { pc.setLocalDescription(it, answer) }
        return pc.localDescription?.description ?: answer.description
    }

    override fun addRemoteIce(candidate: String, sdpMid: String?, sdpMLineIndex: Int) {
        if (candidate.isBlank() || closed) return
        if (!IceFilter.isHostCandidate(candidate, localLanAddresses())) return
        runCatching { pc.addIceCandidate(org.webrtc.IceCandidate(sdpMid ?: "0", sdpMLineIndex.coerceAtLeast(0), candidate)) }
    }

    override fun sendXa(bytes: ByteArray): Boolean {
        val ch = xa ?: return false
        return runCatching { ch.send(org.webrtc.DataChannel.Buffer(ByteBuffer.wrap(bytes), true)) }.getOrDefault(false)
    }

    override fun sendXc(text: String): Boolean {
        val ch = xc ?: return false
        return runCatching {
            ch.send(org.webrtc.DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)), false))
        }.getOrDefault(false)
    }

    override val xaBuffered: Long get() = runCatching { xa?.bufferedAmount() ?: 0L }.getOrDefault(0L)

    override fun close() = closeWithState(LinkState.CLOSED)

    private fun failOverload() = closeWithState(LinkState.FAILED)

    @Synchronized
    private fun closeWithState(finalState: LinkState) {
        if (closed) return
        closed = true
        _state.value = finalState
        for (dc in listOfNotNull(xa, xc)) {
            runCatching { dc.unregisterObserver() }
            runCatching { dc.close() }
            runCatching { dc.dispose() }
        }
        xa = null
        xc = null
        runCatching { pc.close() }
        runCatching { pc.dispose() }
        ice.close()
        xaBytes.close()
        xcText.close()
    }

    private suspend fun sdpCall(call: (org.webrtc.SdpObserver) -> Unit) = suspendCancellableCoroutine<Unit> { cont ->
        call(object : org.webrtc.SdpObserver {
            override fun onCreateSuccess(sdp: org.webrtc.SessionDescription?) = Unit
            override fun onSetSuccess() { if (cont.isActive) cont.resume(Unit) }
            override fun onCreateFailure(error: String?) = Unit
            override fun onSetFailure(error: String?) {
                if (cont.isActive) cont.resumeWithException(IllegalStateException("sdp: ${error ?: "set failed"}"))
            }
        })
    }

    private suspend fun sdpCreate(call: (org.webrtc.SdpObserver) -> Unit) =
        suspendCancellableCoroutine<org.webrtc.SessionDescription> { cont ->
            call(object : org.webrtc.SdpObserver {
                override fun onCreateSuccess(sdp: org.webrtc.SessionDescription?) {
                    if (!cont.isActive) return
                    if (sdp != null) cont.resume(sdp) else cont.resumeWithException(IllegalStateException("sdp: empty"))
                }
                override fun onSetSuccess() = Unit
                override fun onCreateFailure(error: String?) {
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("sdp: ${error ?: "create failed"}"))
                }
                override fun onSetFailure(error: String?) = Unit
            })
        }

    private companion object {
        /** One factory for every answered session (webrtc-kmp's builder also initialises libwebrtc once). */
        val answererFactory: org.webrtc.PeerConnectionFactory by lazy {
            com.shepeliev.webrtckmp.WebRtc.createPeerConnectionFactoryBuilder().createPeerConnectionFactory()
        }
    }
}

private fun localLanAddresses(): List<String>? {
    val out = ArrayList<String>()
    runCatching {
        val ifaces = java.net.NetworkInterface.getNetworkInterfaces() ?: return@runCatching
        while (ifaces.hasMoreElements()) {
            val iface = ifaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isMulticastAddress) continue
                addr.hostAddress?.substringBefore('%')?.let(out::add)
            }
        }
    }
    return out.ifEmpty { null }
}

actual fun createRtcLink(): RtcLink = AndroidRtcLink()

actual fun createRtcAnswerer(): RtcAnswerer = AndroidRtcAnswerer()
