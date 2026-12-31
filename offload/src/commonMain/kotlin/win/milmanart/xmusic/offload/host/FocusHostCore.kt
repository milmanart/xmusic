package win.milmanart.xmusic.offload.host

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.offload.LinkState
import win.milmanart.xmusic.offload.OFFLOAD_SR
import win.milmanart.xmusic.offload.XaFrame
import kotlin.math.min

/**
 * Wall-clock budgets of the host protocol (§7.2). The defaults are the protocol's own numbers; the unit tests shrink
 * them so a suite stays fast without changing the production behaviour.
 */
class HostTiming(
    /** How long a job waits for a poke (new bytes, a new window, a seek) before looking at its window again. */
    val jobWaitMs: Long = 600L,
    /** Poll of the `xa` send buffer while it is above 1 MiB. */
    val bufferPollMs: Long = 10L,
    /** No source byte for this long means the window really waits for the client: `job.need`. */
    val needIdleMs: Long = 500L,
    /** At most one `job.need` per this interval for the same first missing sample. */
    val needRepeatMs: Long = 1_000L,
    /** Source frames that beat their `job.open` are held this long (§7: `xa` and `xc` are separate SCTP streams). */
    val earlyHoldMs: Long = 10_000L,
    /** … and never more than this many bytes per peer. */
    val earlyMaxBytes: Int = 16 * 1024 * 1024,
    /** A peer with no job and no traffic is closed after this long. */
    val idleCloseMs: Long = 60_000L,
    /** How often the idle sweep runs. */
    val idleGcMs: Long = 5_000L,
    /** An open job that makes no progress for this long times out so it cannot pin resources forever. */
    val jobStallMs: Long = 90_000L,
    /** Max time spent waiting on WebRTC send backpressure before closing a stalled session. */
    val sendBackpressureMs: Long = 15_000L,
    /** Upper bound on queued early frames per peer before `job.open`. */
    val earlyMaxFramesPerPeer: Int = 512,
)

/**
 * The host half of Focus (docs/ARCHITECTURE.md §7.2) for one account's phone: it takes the answered sessions of the
 * broker, reads the compressed source the clients already have in RAM, runs the one NPU over the fixed 48 kHz grid and
 * sends the instrumental back on the very same sample timeline (§4.1). No Android API is used here, so the whole
 * protocol is unit-testable; [androidMain] wires it to xcore and the NPU.
 *
 * Every mutable field of the core and of its peers and jobs lives on one lane ([dispatcher], a
 * `limitedParallelism(1)` view of the default pool): the link flows, the control messages, the workers and the send
 * path all run there, so nothing needs a lock. The separator is awaited (it runs on its own context) and only the pure
 * `ahead` probe is read from it. Never logs SDP, ICE, addresses or audio bytes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FocusHostCore(
    scope: CoroutineScope,
    private val sourceFactory: HostSourceFactory,
    private val separator: HostSeparator,
    private val clock: () -> Long = Platform::monoMs,
    private val log: (String) -> Unit = {},
    private val timing: HostTiming = HostTiming(),
    /** The one lane every mutable field lives on. Only tests pass something else ([Dispatchers.Unconfined]). */
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
) {
    private val children = SupervisorJob(scope.coroutineContext[Job])
    private val loop = CoroutineScope(scope.coroutineContext + children + dispatcher)

    private val _jobsActive = MutableStateFlow(0)
    /** How many jobs the host is computing right now, over all peers (drives the wake/Wi-Fi locks). */
    val jobsActive: StateFlow<Int> = _jobsActive.asStateFlow()

    private val peerCount = MutableStateFlow(0)
    /** Answered sessions the host currently serves. */
    val peers: Int get() = peerCount.value

    private val peersBySid = LinkedHashMap<String, HostPeer>()
    private var available = true
    private val loadShare = MutableStateFlow(0.0)

    // Busy spans of the separator inside the last LOAD_WINDOW_MS, flattened (start, end, start, end, …).
    private val busySpans = ArrayDeque<Long>()

    init {
        loop.launch {
            while (true) {
                delay(timing.idleGcMs)
                guard { sweepIdleLocked() }
            }
        }
    }

    /** 0..1 share of the last 10 s the separator was busy with host jobs (the broker cap `host_load`). */
    fun load(): Double = loadShare.value

    /** The model became usable or unusable: every peer hears `host.state`. */
    fun setAvailable(value: Boolean) = post {
        if (available == value) return@post
        available = value
        for (peer in peersBySid.values.toList()) {
            if (peer.authorized()) sendStateLocked(peer) else closePeerLocked(peer)
        }
    }

    fun attach(
        peerId: String,
        sid: String,
        link: HostLink,
        isAuthorized: () -> Boolean = { true },
    ) = post { attachLocked(peerId, sid, link, isAuthorized) }

    fun detach(sid: String) = post { peersBySid[sid]?.let { closePeerLocked(it) } }

    fun closeAll() = post {
        for (peer in peersBySid.values.toList()) closePeerLocked(peer)
    }

    // ---- the single lane -----------------------------------------------------------------------------------------

    private fun post(block: () -> Unit) {
        if (children.isCancelled) return
        loop.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                log("focus host: ${t::class.simpleName}: ${t.message ?: ""}")
            }
        }
    }

    private inline fun guard(block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log("focus host: ${t::class.simpleName}: ${t.message ?: ""}")
        }
    }

    /** Runs [block] on the core's lane, so a caller outside the core can look at its state in a consistent moment. */
    suspend fun <T> onLoop(block: () -> T): T = withContext(dispatcher) { block() }

    // ---- peers ---------------------------------------------------------------------------------------------------

    private inner class HostPeer(
        val peerId: String,
        val sid: String,
        val link: HostLink,
        private val isAuthorized: () -> Boolean,
    ) {
        val jobs = LinkedHashMap<Int, HostJob>()
        val early = LinkedHashMap<Int, MutableList<XaFrame>>()
        val earlySince = HashMap<Int, Long>()
        var earlyBytes = 0
        var lastActivity = 0L
        var closed = false
        private val lane = SupervisorJob(loop.coroutineContext[Job])
        private val scope = CoroutineScope(loop.coroutineContext + lane)

        fun launch(block: suspend CoroutineScope.() -> Unit): Job = scope.launch { block() }

        fun authorized(): Boolean = runCatching { isAuthorized() }.getOrDefault(false)

        fun cancel() {
            lane.cancel()
        }
    }

    private fun attachLocked(peerId: String, sid: String, link: HostLink, isAuthorized: () -> Boolean) {
        if (sid.isEmpty()) return
        if (!runCatching { isAuthorized() }.getOrDefault(false)) return
        peersBySid.remove(sid)?.let { closePeerLocked(it) }
        val peer = HostPeer(peerId, sid, link, isAuthorized)
        peer.lastActivity = clock()
        peersBySid[sid] = peer
        peerCount.value = peersBySid.size
        peer.launch { link.xaIn.collect { bytes -> guard { onXaLocked(peer, bytes) } } }
        peer.launch { link.xcIn.collect { text -> guard { onXcLocked(peer, text) } } }
        peer.launch {
            link.state.collect { state ->
                when (state) {
                    // The channels are usable only now: a host.state sent at attach time had nowhere to go.
                    LinkState.OPEN -> guard {
                        if (peer.authorized()) sendStateLocked(peer) else closePeerLocked(peer)
                    }
                    LinkState.FAILED, LinkState.CLOSED -> closePeerLocked(peer)
                    else -> Unit
                }
            }
        }
        if (peer.authorized()) sendStateLocked(peer) else closePeerLocked(peer)
    }

    private fun closePeerLocked(peer: HostPeer) {
        if (peer.closed) return
        peer.closed = true
        for (job in peer.jobs.values.toList()) job.closeLocked()
        peer.jobs.clear()
        peer.early.clear()
        peer.earlySince.clear()
        peer.earlyBytes = 0
        peer.cancel()
        runCatching { peer.link.close() }
        if (peersBySid[peer.sid] === peer) peersBySid.remove(peer.sid)
        peerCount.value = peersBySid.size
        updateJobsLocked()
    }

    private fun sendStateLocked(peer: HostPeer) {
        if (peer.closed || !peer.authorized()) return
        peer.link.sendXc(
            buildJsonObject {
                put("t", "host.state")
                put("available", available)
                put("load", load())
            }.toString(),
        )
    }

    private fun sweepIdleLocked() {
        val now = clock()
        for (peer in peersBySid.values.toList()) {
            if (!peer.authorized()) {
                closePeerLocked(peer)
                continue
            }
            pruneEarlyLocked(peer, now)
            for (job in peer.jobs.values.toList()) {
                if (now - job.lastProgressAt >= timing.jobStallMs) {
                    log("focus host: job ${job.id} stalled on ${peer.peerId}")
                    sendErrorLocked(peer, job.id, null, "timeout", "job stalled")
                    job.closeLocked()
                }
            }
            if (peer.jobs.isNotEmpty()) continue
            if (now - peer.lastActivity >= timing.idleCloseMs) {
                log("focus host: peer ${peer.peerId} idle")
                closePeerLocked(peer)
            }
        }
        refreshLoadLocked(now)
    }

    private fun updateJobsLocked() {
        _jobsActive.value = peersBySid.values.sumOf { it.jobs.size }
    }

    // ---- frames in (§7.1) ----------------------------------------------------------------------------------------

    private fun onXaLocked(peer: HostPeer, bytes: ByteArray) {
        if (peer.closed) return
        if (!peer.authorized()) {
            closePeerLocked(peer)
            return
        }
        peer.lastActivity = clock()
        val frame = try {
            XaFrame.unpack(bytes)
        } catch (_: IllegalArgumentException) {
            return  // short, foreign magic/version or an oversized payload
        }
        if (frame.kind != XaFrame.KIND_SRC_INIT && frame.kind != XaFrame.KIND_SRC_DATA &&
            frame.kind != XaFrame.KIND_SRC_END
        ) {
            return  // a client never sends anything else
        }
        val job = peer.jobs[frame.job]
        if (job == null) {
            holdEarlyLocked(peer, frame)
            return
        }
        job.feedLocked(frame)
    }

    private fun pruneEarlyLocked(peer: HostPeer, now: Long) {
        for (jid in peer.earlySince.keys.toList()) {
            val since = peer.earlySince[jid] ?: continue
            if (now - since >= timing.earlyHoldMs) {
                peer.earlyBytes -= peer.early.remove(jid)?.sumOf { it.payload.size } ?: 0
                peer.earlySince.remove(jid)
            }
        }
    }

    private fun holdEarlyLocked(peer: HostPeer, frame: XaFrame) {
        val now = clock()
        pruneEarlyLocked(peer, now)
        val totalEarlyBytes = peersBySid.values.sumOf { it.earlyBytes }
        val peerFrames = peer.early.values.sumOf { it.size }
        if (peerFrames >= timing.earlyMaxFramesPerPeer) return
        if (peer.earlyBytes + frame.payload.size > timing.earlyMaxBytes) return
        if (totalEarlyBytes + frame.payload.size > timing.earlyMaxBytes) return
        peer.early.getOrPut(frame.job) { mutableListOf() }.add(frame)
        peer.earlySince.getOrPut(frame.job) { now }
        peer.earlyBytes += frame.payload.size
    }

    // ---- control messages (§7.2) ---------------------------------------------------------------------------------

    private fun onXcLocked(peer: HostPeer, text: String) {
        if (peer.closed) return
        if (!peer.authorized()) {
            closePeerLocked(peer)
            return
        }
        peer.lastActivity = clock()
        if (text.encodeToByteArray().size > MAX_CONTROL_BYTES) return
        val msg = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return
        val jobId = msg.longOf("job")?.toInt()
        when (msg.strOf("t")) {
            "job.open" -> openJobLocked(peer, msg, jobId)
            "job.window", "job.seek" -> {
                val job = jobId?.let { peer.jobs[it] } ?: return
                job.updateWindowLocked(msg, isSeek = msg.strOf("t") == "job.seek")
            }
            "job.close" -> {
                if (jobId == null) return
                peer.jobs.remove(jobId)?.closeLocked()
            }
        }
    }

    private fun openJobLocked(peer: HostPeer, msg: JsonObject, jobId: Int?) {
        val id = jobId ?: 0
        val spec = validateLocked(msg)
        if (spec is JobSpec.Invalid) {
            sendErrorLocked(peer, id, null, "bad_job", spec.message)
            return
        }
        val ok = spec as JobSpec.Ok
        // A job that could never fit the host-wide budget would only take memory from every other client.
        val cost = ok.contentLength + JOB_PCM_BYTES
        if (cost > HOST_BUDGET_BYTES) {
            sendErrorLocked(peer, id, null, "too_large", "content_length exceeds the host budget")
            return
        }
        peer.jobs.remove(id)?.closeLocked()
        while (peer.jobs.size >= MAX_JOBS) {
            val oldest = peer.jobs.keys.firstOrNull() ?: break
            peer.jobs.remove(oldest)?.closeLocked()
        }
        // The budget spans all peers: the oldest job anywhere (never this one) makes room first.
        while (evictOldestForBudgetLocked(cost)) {
            // each call closes one job; the loop ends as soon as the new one fits
        }
        val source = try {
            sourceFactory.create(ok.contentLength, ok.initSize)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            sendErrorLocked(peer, id, null, "internal", (t.message ?: t::class.simpleName ?: "create failed").take(200))
            return
        }
        val job = HostJob(id, ok, source, peer)
        log("job $id open: from=${ok.from} until=${ok.until} duration=${ok.duration} bytes=${ok.contentLength}")
        peer.jobs[id] = job
        updateJobsLocked()
        val early = peer.early.remove(id)
        peer.earlySince.remove(id)
        peer.earlyBytes -= early?.sumOf { it.payload.size } ?: 0
        if (early != null) for (frame in early) job.feedLocked(frame)
        job.startLocked()
    }

    /** Closes the oldest open job of any peer so [cost] more bytes fit the host budget; false once it fits. */
    private fun evictOldestForBudgetLocked(cost: Long): Boolean {
        val total = peersBySid.values.sumOf { peer -> peer.jobs.values.sumOf { it.cost() } }
        if (total + cost <= HOST_BUDGET_BYTES) return false
        val oldest = peersBySid.values
            .flatMap { peer -> peer.jobs.values.map { peer to it } }
            .minByOrNull { it.second.openedAt } ?: return false
        log("focus host: budget full, closing job ${oldest.second.id} of ${oldest.first.peerId}")
        // The evicted client must learn it at once (it falls back to its own Focus), not wait for a timeout.
        sendErrorLocked(oldest.first, oldest.second.id, null, "busy", "host memory budget")
        oldest.second.closeLocked()
        return true
    }

    private sealed interface JobSpec {
        class Ok(
            val contentLength: Long,
            val initSize: Long,
            val duration: Long,
            val from: Long,
            val until: Long,
            val epoch: Int,
        ) : JobSpec

        class Invalid(val message: String) : JobSpec
    }

    /** Everything the client says about a track (§7.2). Only the documented Android limits are accepted. */
    private fun validateLocked(msg: JsonObject): JobSpec {
        if (msg.strOf("codec") != "opus") return JobSpec.Invalid("codec must be opus")
        if (msg.strOf("container") != "webm") return JobSpec.Invalid("container must be webm")
        if (msg.longOf("sr") != OFFLOAD_SR.toLong()) return JobSpec.Invalid("sr must be 48000")
        if (msg.longOf("channels") != 2L) return JobSpec.Invalid("channels must be 2")
        val contentLength = msg.longOf("content_length") ?: return JobSpec.Invalid("content_length missing")
        if (contentLength <= 0) return JobSpec.Invalid("content_length must be positive")
        if (contentLength > MAX_CONTENT) return JobSpec.Invalid("content_length too large")
        val initSize = msg.longOf("init_size") ?: 0L
        if (initSize < 0 || initSize > contentLength) return JobSpec.Invalid("init_size out of range")
        val duration = msg.longOf("duration_samples") ?: 0L
        if (duration < 0 || duration > MAX_DURATION) return JobSpec.Invalid("duration_samples out of range")
        val from = (msg.longOf("from") ?: 0L).coerceAtLeast(0L)
        var until = (msg.longOf("until") ?: 0L).coerceAtLeast(from)
        if (until - from > MAX_WINDOW) until = from + MAX_WINDOW
        val epoch = (msg.longOf("epoch") ?: 1L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        return JobSpec.Ok(contentLength, initSize, duration, from, until, epoch)
    }

    private fun sendErrorLocked(peer: HostPeer, job: Int, epoch: Int?, code: String, message: String) {
        peer.link.sendXc(
            buildJsonObject {
                put("t", "job.error")
                put("job", job)
                if (epoch != null) put("epoch", epoch)
                put("code", code)
                put("message", message.take(200))
            }.toString(),
        )
    }

    // ---- load ----------------------------------------------------------------------------------------------------

    private fun noteBusyLocked(start: Long) {
        val now = clock()
        busySpans.addLast(start)
        busySpans.addLast(now)
        refreshLoadLocked(now)
    }

    private fun refreshLoadLocked(now: Long) {
        val low = now - LOAD_WINDOW_MS
        while (busySpans.size >= 2 && busySpans.first() < low) {
            busySpans.removeFirst()
            busySpans.removeFirst()
        }
        var busy = 0L
        var i = 0
        val spans = busySpans.toList()
        while (i + 1 < spans.size) {
            val s = maxOf(spans[i], low)
            val e = spans[i + 1]
            if (e > s) busy += e - s
            i += 2
        }
        loadShare.value = (busy.toDouble() / LOAD_WINDOW_MS).coerceIn(0.0, 1.0)
    }

    // ---- one job -------------------------------------------------------------------------------------------------

    private inner class HostJob(
        val id: Int,
        spec: JobSpec.Ok,
        private val source: HostSource,
        private val peer: HostPeer,
    ) : AutoCloseable {
        private var epoch: Int = spec.epoch
        private val winFrom = MutableStateFlow(spec.from)
        private var winUntil: Long = spec.until
        private val msgDuration: Long = spec.duration
        private val contentLength: Long = spec.contentLength
        /** Open time on the host clock: the budget closes the oldest job of any peer first. */
        val openedAt: Long = clock()

        private val stored = HashMap<Int, ShortArray>()  // segment -> s16 stereo from its own start
        private var emitAt: Long = spec.from
        private var ackedEpoch = -1
        private var seq = 0
        private var lastSrcAt = clock()
        var lastProgressAt = clock()
            private set
        private var lastNeedM = -1L
        private var lastNeedAt = 0L
        private var failures = 0
        private var closed = false
        private var worker: Job? = null
        private val poke = Channel<Unit>(Channel.CONFLATED)

        fun startLocked() {
            worker = peer.launch { runWorker() }
        }

        /** What the job holds while it is open: the source bytes plus the PCM one separator pass works on. */
        fun cost(): Long = contentLength + JOB_PCM_BYTES

        fun feedLocked(frame: XaFrame) {
            if (closed) return
            if (frame.epoch != epoch) return  // reject stale or mismatched future-epoch bytes
            lastSrcAt = clock()
            lastProgressAt = lastSrcAt
            when (frame.kind) {
                XaFrame.KIND_SRC_INIT, XaFrame.KIND_SRC_DATA -> {
                    if (frame.offset < 0) return
                    if (frame.offset > contentLength || frame.offset + frame.payload.size > contentLength) return
                    if (frame.payload.isNotEmpty()) {
                        try {
                            if (!source.feed(frame.offset, frame.payload, 0, frame.payload.size)) return
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            return
                        }
                    }
                    pokeNow()
                }
                XaFrame.KIND_SRC_END -> pokeNow()
            }
        }

        private fun pokeNow() {
            if (!closed) poke.trySend(Unit)
        }

        /**
         * `job.window` and `job.seek` (§7.2). A newer epoch drops what the old one computed and stops its send loop at
         * the next frame boundary; the source bytes are kept.
         */
        fun updateWindowLocked(msg: JsonObject, isSeek: Boolean) {
            if (closed) return
            val ep = (msg.longOf("epoch") ?: epoch.toLong()).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
            if (ep < epoch) return  // late message of an epoch we already left
            var from = (msg.longOf("from") ?: 0L).coerceAtLeast(0L)
            var until = (msg.longOf("until") ?: 0L).coerceAtLeast(from)
            if (until - from > MAX_WINDOW) until = from + MAX_WINDOW
            if (isSeek || ep > epoch) {
                epoch = ep
                stored.clear()
                emitAt = from
                ackedEpoch = -1
                failures = 0
                lastNeedM = -1L
            } else if (from > emitAt + OFFLOAD_SR) {
                // The client moved on past what we sent: start sending again at its playhead.
                emitAt = from
                for (k in stored.keys.toList()) {
                    if ((k + 1).toLong() * HostGrid.STEP_48 <= emitAt) stored.remove(k)
                }
            }
            winFrom.value = from
            winUntil = until
            lastProgressAt = clock()
            pokeNow()
        }

        fun closeLocked() {
            if (closed) return
            closed = true
            poke.trySend(Unit)
            worker?.cancel()
            worker = null
            runCatching { source.close() }
            stored.clear()
            peer.jobs.remove(id)
            updateJobsLocked()
        }

        override fun close() = closeLocked()

        // ---- the worker ------------------------------------------------------------------------------------------

        private suspend fun runWorker() {
            try {
                while (!closed) {
                    if (!peer.authorized()) {
                        closePeerLocked(peer)
                        return
                    }
                    stepEpoch(epoch)
                    yield()  // one lane for every peer: let control messages in between two segments
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (!closed) {
                    log("focus host: job $id failed: ${t::class.simpleName}")
                    sendErrorLocked(peer, id, epoch, "internal", (t.message ?: "internal").take(200))
                }
                closeLocked()
            }
        }

        private suspend fun stepEpoch(myEpoch: Int) {
            val from = winFrom.value
            val until = winUntil
            if (until <= from) {
                waitPoke()
                return
            }
            val k = nextSegmentLocked(from) ?: run {
                waitPoke()
                return
            }
            val segStart = k.toLong() * HostGrid.STEP_48
            val end = trackEndLocked()
            val windowStart = segStart - HostGrid.TRIM_48
            val b = segStart + HostGrid.STEP_48 + HostGrid.TRIM_48
            val bEff = if (end > 0) min(b, end) else b
            val aEff = windowStart.coerceAtLeast(0)
            val missing = if (aEff >= bEff) bEff else source.decode(aEff, bEff)
            if (missing < bEff) {
                maybeNeedLocked(myEpoch, missing)
                waitPoke()
                return
            }
            val input = ShortArray(HostGrid.CHUNK_48 * 2)
            val ready = try {
                source.read(windowStart, input, HostGrid.CHUNK_48)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
            if (!ready) {
                maybeNeedLocked(myEpoch, aEff.coerceAtMost(bEff))
                waitPoke()
                return
            }
            val output = ShortArray(HostGrid.CHUNK_48 * 2)
            val startedMs = clock()
            val separated = try {
                separator.separate(input, output) { (segStart - winFrom.value).coerceAtLeast(0) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            } finally {
                noteBusyLocked(startedMs)
            }
            if (closed || epoch != myEpoch) return  // a seek landed while the model ran: throw the result away
            if (!peer.authorized()) {
                closePeerLocked(peer)
                return
            }
            if (!separated) {
                failures++
                if (failures >= MAX_SEPARATION_FAILURES) {
                    sendErrorLocked(peer, id, myEpoch, "model", "separation failed")
                    closeLocked()
                    return
                }
                waitPoke()
                return
            }
            failures = 0
            storeSegmentLocked(k, output, end)
            emitLocked(myEpoch)
        }

        /** The first segment of the window that still needs the model, from the client's `from` onwards. */
        private fun nextSegmentLocked(from: Long): Int? {
            val end = trackEndLocked()
            val until = winUntil
            val limit = if (end > 0) min(until, end) else until
            if (limit <= 0) return null
            val first = (from.coerceAtLeast(0) / HostGrid.STEP_48).toInt()
            val last = ((limit - 1).coerceAtLeast(0) / HostGrid.STEP_48).toInt()
            var k = first
            while (k <= last) {
                // The last segment ends with the track: unclipped, a track that is not a whole number of segments
                // would hand its last segment out again and again after it was sent (a busy loop on the lane).
                val fullEnd = (k + 1).toLong() * HostGrid.STEP_48
                val segEnd = if (end > 0) min(fullEnd, end) else fullEnd
                if (segEnd > emitAt && !stored.containsKey(k)) return k
                k++
            }
            return null
        }

        private fun storeSegmentLocked(k: Int, output: ShortArray, end: Long) {
            val segStart = k.toLong() * HostGrid.STEP_48
            val segEnd = if (end > 0) min(segStart + HostGrid.STEP_48, end) else segStart + HostGrid.STEP_48
            val frames = (segEnd - segStart).toInt()
            if (frames <= 0) return
            val data = ShortArray(frames * 2)
            // The separator returns STEP_48 frames of the instrumental starting at the segment itself.
            output.copyInto(data, 0, 0, frames * 2)
            stored[k] = data
            lastProgressAt = clock()
        }

        /**
         * Sends everything the current epoch has finished, starting at the window's own start and never twice
         * (§7.2). `job.ack` once per epoch; `job.ready` after each segment with the contiguous end.
         */
        private suspend fun emitLocked(myEpoch: Int) {
            while (!closed && epoch == myEpoch) {
                if (!peer.authorized()) {
                    closePeerLocked(peer)
                    return
                }
                val start = emitAt
                val k = (start / HostGrid.STEP_48).toInt()
                val data = stored[k] ?: return
                val segStart = k.toLong() * HostGrid.STEP_48
                val segEnd = segStart + data.size / 2
                if (segEnd <= start) {
                    stored.remove(k)
                    emitAt = segEnd
                    continue
                }
                if (ackedEpoch != myEpoch) {
                    ackedEpoch = myEpoch
                    log("job $id e$myEpoch: first instrumental at $start")
                    sendControlLocked(
                        buildJsonObject {
                            put("t", "job.ack")
                            put("job", id)
                            put("epoch", myEpoch)
                            put("model", separator.model)
                            put("device", separator.device)
                        },
                    )
                }
                val frames = (segEnd - start).toInt()
                var pos = 0
                var sendWaitStart = 0L
                while (pos < frames) {
                    if (closed || epoch != myEpoch) return
                    if (!peer.authorized()) {
                        closePeerLocked(peer)
                        return
                    }
                    while (peer.link.xaBuffered > BUFFER_HIGH_WATER) {
                        if (sendWaitStart == 0L) sendWaitStart = clock()
                        if (clock() - sendWaitStart >= timing.sendBackpressureMs) {
                            log("focus host: job $id send buffer stalled")
                            sendErrorLocked(peer, id, myEpoch, "timeout", "send backpressure")
                            closeLocked()
                            return
                        }
                        delay(timing.bufferPollMs)
                        if (closed || epoch != myEpoch) return
                        if (!peer.authorized()) {
                            closePeerLocked(peer)
                            return
                        }
                    }
                    val n = min(frames - pos, MAX_PCM_FRAMES)
                    val first = (start + pos - segStart).toInt()
                    val payload = ByteArray(n * 4)
                    for (i in 0 until n * 2) {
                        val v = data[first * 2 + i].toInt()
                        payload[2 * i] = v.toByte()
                        payload[2 * i + 1] = (v ushr 8).toByte()
                    }
                    val last = pos + n >= frames
                    val frame = XaFrame.pack(
                        XaFrame.KIND_INST_PCM,
                        if (last) XaFrame.FLAG_LAST else 0,
                        id,
                        myEpoch,
                        start + pos,
                        seq++,
                        payload,
                    )
                    if (!peer.link.sendXa(frame)) {
                        if (sendWaitStart == 0L) sendWaitStart = clock()
                        if (clock() - sendWaitStart >= timing.sendBackpressureMs) {
                            log("focus host: job $id sendXa stalled")
                            sendErrorLocked(peer, id, myEpoch, "timeout", "send backpressure")
                            closeLocked()
                            return
                        }
                        delay(timing.bufferPollMs)
                        continue
                    }
                    sendWaitStart = 0L
                    lastProgressAt = clock()
                    pos += n
                }
                stored.remove(k)
                emitAt = segEnd
                sendControlLocked(
                    buildJsonObject {
                        put("t", "job.ready")
                        put("job", id)
                        put("epoch", myEpoch)
                        put("until", emitAt)
                    },
                )
                val evictFrom = (winFrom.value - 10L * OFFLOAD_SR).coerceAtLeast(0L)
                val evictTo = winUntil + 40L * OFFLOAD_SR
                try {
                    source.evict(evictFrom, evictTo)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // eviction is best effort
                }
            }
        }

        /** §7.2: the window waits for source audio that has not arrived — tell the client from which sample. */
        private fun maybeNeedLocked(myEpoch: Int, firstMissing: Long) {
            if (firstMissing < 0) return
            val now = clock()
            if (now - lastSrcAt < timing.needIdleMs) return
            if (lastNeedM == firstMissing && now - lastNeedAt < timing.needRepeatMs) return
            lastNeedM = firstMissing
            lastNeedAt = now
            val from = (firstMissing - HostGrid.TRIM_48 - NEED_LEAD).coerceAtLeast(0L)
            log("job $id e$myEpoch: needs source from $from (header=${source.headerReady})")
            sendControlLocked(
                buildJsonObject {
                    put("t", "job.need")
                    put("job", id)
                    put("epoch", myEpoch)
                    put("from", from)
                },
            )
        }

        private suspend fun waitPoke() {
            withTimeoutOrNull(timing.jobWaitMs) { poke.receive() }
        }

        private fun sendControlLocked(message: JsonObject) {
            peer.link.sendXc(message.toString())
        }

        private fun trackEndLocked(): Long = if (msgDuration > 0) msgDuration else source.durationSamples
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    private fun JsonObject.strOf(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.longOf(name: String): Long? =
        (this[name] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

    private companion object {
        const val MAX_JOBS = 2
        const val MAX_CONTENT = 48L * 1024 * 1024  // a song is a few MB; a phone must not hold more per job
        const val MAX_DURATION = 6L * 3600 * OFFLOAD_SR
        const val MAX_WINDOW = 60L * OFFLOAD_SR
        /** The PCM buffers of one job: 60 s of 48 kHz s16 stereo plus slack for a window edge. */
        const val JOB_PCM_BYTES = MAX_WINDOW * 4 + 2L * 1024 * 1024
        /** RAM the host may hold for all jobs of all peers together: the source bytes and their PCM. */
        const val HOST_BUDGET_BYTES = 64L * 1024 * 1024
        const val NEED_LEAD = 3_840L
        const val BUFFER_HIGH_WATER = 1024L * 1024
        const val MAX_PCM_FRAMES = XaFrame.MAX_PAYLOAD / 4
        const val MAX_CONTROL_BYTES = 8 * 1024
        const val MAX_SEPARATION_FAILURES = 3
        const val LOAD_WINDOW_MS = 10_000L
    }
}
