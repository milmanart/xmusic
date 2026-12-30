package win.milmanart.xmusic.offload

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal class FakeWorkerProcess(
    private val listener: RtcWorkerListener,
    val role: RtcRole,
) : RtcWorkerProcess {
    val sent = ArrayList<RtcFrame>()
    var closeCount = 0
    var dead = false
    var failSend = false
    var onFrame: ((FakeWorkerProcess, RtcFrame) -> Unit)? = null

    override fun send(frame: RtcFrame): Boolean {
        if (dead || failSend) return false
        sent.add(frame)
        onFrame?.invoke(this, frame)
        return true
    }

    override fun close() {
        closeCount++
        dead = true
    }

    fun emit(frame: RtcFrame) {
        listener.onFrame(frame)
    }

    fun exit() {
        dead = true
        listener.onExit()
    }

    fun protocolError(message: String = "malformed") {
        listener.onProtocolError(message)
    }
}

internal class FakeRtcLauncher(
    var available: Boolean = true,
    var behavior: (FakeWorkerProcess, RtcFrame) -> Unit = ::defaultFakeBehavior,
) : RtcWorkerLauncher {
    val processes = ArrayList<FakeWorkerProcess>()
    var launchCalls = 0
    var onLaunch: ((RtcRole, RtcWorkerConfig, RtcWorkerListener) -> RtcWorkerProcess?)? = null

    override fun isAvailable(): Boolean = available

    override fun launch(
        role: RtcRole,
        config: RtcWorkerConfig,
        listener: RtcWorkerListener,
    ): RtcWorkerProcess? {
        launchCalls++
        onLaunch?.let { return it(role, config, listener) }
        val proc = FakeWorkerProcess(listener, role)
        proc.onFrame = { p, f -> behavior(p, f) }
        processes.add(proc)
        return proc
    }
}

internal fun sdpWithCandidates(tag: String): String = listOf(
    "v=0",
    "o=- 1 2 IN IP4 192.168.1.5",
    "s=$tag",
    "a=candidate:1 1 udp 2130706431 192.168.1.5 50000 typ host",
    "a=candidate:2 1 udp 1686052607 203.0.113.5 50001 typ srflx raddr 192.168.1.5 rport 50000",
    "a=candidate:3 1 udp 41885439 198.51.100.7 50002 typ relay raddr 0.0.0.0 rport 0",
    "a=end-of-candidates",
    "",
).joinToString("\r\n")

internal fun acceptedFrame(
    hello: RtcFrame.Hello,
    nonce: String = hello.nonce,
    features: List<String> = RTC_REQUIRED_FEATURES,
    limits: RtcLimits = RtcLimits(),
): RtcFrame.Accepted = RtcFrame.Accepted(
    major = RTC_PROTOCOL_MAJOR,
    minor = RTC_PROTOCOL_MINOR,
    nonce = nonce,
    features = features,
    limits = limits,
)

internal fun defaultFakeBehavior(proc: FakeWorkerProcess, frame: RtcFrame) {
    when (frame) {
        is RtcFrame.Hello -> proc.emit(acceptedFrame(frame))
        RtcFrame.Offer -> {
            proc.emit(RtcFrame.State(LinkState.CONNECTING))
            proc.emit(RtcFrame.SdpOffer(sdpWithCandidates("offer")))
            proc.emit(RtcFrame.LocalIce("candidate:1 1 udp 2130706431 192.168.1.5 50000 typ host", "0", 0))
            proc.emit(RtcFrame.LocalIce("candidate:2 1 udp 1686052607 203.0.113.5 50001 typ srflx", "0", 0))
            proc.emit(RtcFrame.LocalIceEnd)
        }
        is RtcFrame.AcceptOffer -> {
            proc.emit(RtcFrame.State(LinkState.CONNECTING))
            proc.emit(RtcFrame.SdpAnswer(sdpWithCandidates("answer")))
            proc.emit(RtcFrame.LocalIce("candidate:1 1 udp 2130706431 192.168.1.5 51000 typ host", "0", 0))
            proc.emit(RtcFrame.LocalIce("candidate:3 1 udp 41885439 198.51.100.7 51001 typ relay", "0", 0))
            proc.emit(RtcFrame.LocalIceEnd)
        }
        is RtcFrame.ApplyAnswer -> Unit
        is RtcFrame.AddRemoteIce -> Unit
        is RtcFrame.XaData -> proc.emit(RtcFrame.XaResult(accepted = true, buffered = 0))
        is RtcFrame.XcText -> Unit
        RtcFrame.Close -> proc.emit(RtcFrame.State(LinkState.CLOSED))
        else -> Unit
    }
}

internal class FakeAnswerer : RtcAnswerer {
    override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.NEW)
    override val localIce: kotlinx.coroutines.flow.Flow<IceCand?> = MutableStateFlow<IceCand?>(null)
    override val xaIn: kotlinx.coroutines.flow.Flow<ByteArray> = MutableStateFlow(byteArrayOf(1, 2))
    override val xcIn: kotlinx.coroutines.flow.Flow<String> = MutableStateFlow("ctl")
    override var xaBuffered: Long = 0L
    var closeCalls = 0
    val sentXa = ArrayList<ByteArray>()
    val sentXc = ArrayList<String>()
    val accepted = ArrayList<String>()

    override suspend fun accept(offerSdp: String): String {
        accepted.add(offerSdp)
        return "answer-sdp"
    }

    override fun addRemoteIce(candidate: String, sdpMid: String?, sdpMLineIndex: Int) = Unit
    override fun sendXa(bytes: ByteArray): Boolean {
        sentXa.add(bytes)
        return true
    }

    override fun sendXc(text: String): Boolean {
        sentXc.add(text)
        return true
    }

    override fun close() {
        closeCalls++
    }
}
