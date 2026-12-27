package win.milmanart.xmusic.offload.host

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import win.milmanart.xmusic.offload.LinkState
import win.milmanart.xmusic.offload.XaFrame
import kotlin.concurrent.Volatile

/**
 * Fake [HostSource] for the protocol tests: the PCM of sample `i` is a deterministic function of `i` and the bytes
 * only gate which samples may be decoded, so a test can prove exactly what the host computed and from where.
 */
class HostTestSource(
    override val durationSamples: Long,
    private val contentLength: Long,
    private val bytesPerSample: Int = 1,
) : HostSource {
    override var headerReady = true

    val fed = MutableStateFlow(0L)          // bytes fed contiguously from 0
    val closed = MutableStateFlow(false)
    val evicts = MutableStateFlow<List<LongRange>>(emptyList())
    private val decoded = ArrayList<LongRange>()

    /** Samples that can never be decoded: the client's bytes for them never arrive. */
    private val gapFlow = MutableStateFlow<LongRange?>(null)
    var gap: LongRange?
        get() = gapFlow.value
        set(value) {
            gapFlow.value = value
        }

    override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Boolean {
        if (offset < 0 || len < 0 || off < 0 || off + len > data.size) return false
        if (offset + len > contentLength) return false
        if (offset <= fed.value) fed.value = maxOf(fed.value, offset + len)
        return true
    }

    override fun decode(from: Long, to: Long): Long {
        val end = if (durationSamples > 0) minOf(to, durationSamples) else to
        val a = from.coerceAtLeast(0)
        if (a >= end) return to
        val blocked = gap
        if (blocked != null && blocked.first >= a && blocked.first < end) {
            mark(a, blocked.first)
            return blocked.first
        }
        val available = fed.value / bytesPerSample
        val limit = minOf(end, available)
        mark(a, limit)
        return if (limit < end) limit else to
    }

    override fun read(first: Long, dst: ShortArray, frames: Int): Boolean {
        var ok = true
        for (i in 0 until frames) {
            val index = first + i
            if (index < 0 || (durationSamples > 0 && index >= durationSamples)) {
                dst[2 * i] = 0
                dst[2 * i + 1] = 0
                continue
            }
            if (!isDecoded(index)) ok = false
            val value = pcmAt(index)
            dst[2 * i] = value
            dst[2 * i + 1] = value
        }
        return ok
    }

    override fun evict(keepFrom: Long, keepTo: Long) {
        evicts.value = evicts.value + listOf(keepFrom until maxOf(keepFrom, keepTo))
    }

    override fun close() {
        closed.value = true
    }

    private fun mark(from: Long, to: Long) {
        if (to > from) decoded.add(from until to)
    }

    private fun isDecoded(index: Long): Boolean = decoded.any { index in it }

    companion object {
        /** Deterministic stereo source (§4.1 timeline): −10000 … 9999, a steady slope so a sample lag shows. */
        fun pcmAt(index: Long): Short = (((index * 37) % 20_000) - 10_000).toShort()
    }
}

/** Fake [HostLink]: records every frame and control message the core sends; the test pushes the ones it receives. */
class HostTestLink : HostLink {
    private val xaFlow = MutableSharedFlow<ByteArray>(extraBufferCapacity = 8192)
    private val xcFlow = MutableSharedFlow<String>(extraBufferCapacity = 8192)

    override val xaIn = xaFlow
    override val xcIn = xcFlow
    override val state = MutableStateFlow(LinkState.OPEN)

    val frames = MutableStateFlow<List<XaFrame>>(emptyList())
    val ctrl = MutableStateFlow<List<JsonObject>>(emptyList())
    val closed = MutableStateFlow(false)
    private val buffered = MutableStateFlow(0L)

    /**
     * Optional test clock: when set, every control message is stamped at the moment the host actually sends it.
     * Timing tests must not use the polling loop's observation time, which drifts under CPU load.
     */
    @Volatile
    var stampClock: (() -> Long)? = null

    /** Control messages with their real send timestamps (populated only when [stampClock] is set). */
    val stampedCtrl = MutableStateFlow<List<Pair<Long, JsonObject>>>(emptyList())

    override val xaBuffered: Long get() = buffered.value

    fun setBuffered(bytes: Long) {
        buffered.value = bytes
    }

    override fun sendXa(bytes: ByteArray): Boolean {
        if (closed.value) return false
        frames.value = frames.value + XaFrame.unpack(bytes)
        return true
    }

    override fun sendXc(text: String): Boolean {
        if (closed.value) return false
        val obj = Json.parseToJsonElement(text) as? JsonObject ?: return false
        stampClock?.let { clock -> stampedCtrl.value = stampedCtrl.value + (clock() to obj) }
        ctrl.value = ctrl.value + obj
        return true
    }

    override fun close() {
        closed.value = true
        state.value = LinkState.CLOSED
    }

    fun push(frame: XaFrame) {
        xaFlow.tryEmit(frame.pack())
    }

    fun pushRaw(bytes: ByteArray) {
        xaFlow.tryEmit(bytes)
    }

    fun pushCtrl(message: JsonObject) {
        xcFlow.tryEmit(message.toString())
    }

    fun pushText(text: String) {
        xcFlow.tryEmit(text)
    }
}

/**
 * Mock separator (§7.2): every STEP_48 output frame is half of the window's centre frame, so the instrumental is
 * exactly 0.5 × the source on the track timeline. Optional gate for the seek test; `healthy = false` fails.
 */
class HostTestSeparator(
    override val model: String = "inst_hq_4",
    override val device: String = "Mock",
) : HostSeparator {
    val calls = MutableStateFlow(0)
    val ahead = MutableStateFlow<List<Long>>(emptyList())
    var healthy = true

    /** When set, the separator suspends on the [gate] once [calls] reaches this number. */
    var gateAfterCalls = -1
    private val gate = CompletableDeferred<Unit>()
    private var gated = false
    val blocked = MutableStateFlow(false)

    fun release() {
        gate.complete(Unit)
    }

    override suspend fun separate(window: ShortArray, out: ShortArray, ahead: () -> Long): Boolean {
        this.ahead.value = this.ahead.value + ahead()
        val n = calls.value + 1
        calls.value = n
        if (gateAfterCalls > 0 && n >= gateAfterCalls && !gated) {
            gated = true
            blocked.value = true
            gate.await()
            blocked.value = false
        }
        if (!healthy) return false
        for (j in 0 until HostGrid.STEP_48) {
            val value = (window[2 * (HostGrid.TRIM_48 + j)].toInt() / 2).toShort()
            out[2 * j] = value
            out[2 * j + 1] = value
        }
        return true
    }
}
