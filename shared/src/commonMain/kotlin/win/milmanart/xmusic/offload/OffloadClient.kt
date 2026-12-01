package win.milmanart.xmusic.offload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.ClusterInfo
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.Device
import win.milmanart.xmusic.xlog
import kotlin.math.abs
import kotlin.math.min
import kotlin.random.Random

enum class OffloadStatus { IDLE, CONNECTING, ACTIVE, UNAVAILABLE }

/** What the player is doing right now; [OffloadClient] reads it a few times a second. */
class OffloadNow(
    val track: AudioTrack,
    val trackId: String,
    val itag: String,
    val durationSamples: Long,
    val cursor: Long,
    val playing: Boolean,
    /** The preloaded next track, when the player already has its header (§3: resolved 20 s before the end). */
    val next: AudioTrack? = null,
    val nextTrackId: String = "",
    val nextItag: String = "",
    val nextDurationSamples: Long = 0,
)

/**
 * Vocal removal offloaded to the desktop host over WebRTC (docs/ARCHITECTURE.md §5, §7, task M3).
 *
 * One per app. The player hands it what is playing ([now]); this class owns the link: it picks the host, signals
 * through Connect, streams the compressed source it already has in RAM and feeds the instrumental back into the
 * engine of the very same [AudioTrack]. Everything received stays in RAM — no audio ever touches the disk.
 *
 * Never logs SDP, ICE candidates, addresses or tokens.
 */
class OffloadClient(private val connect: () -> ConnectClient?) {
    // One thread of execution for all state below: the tick loop, the link's incoming frames, the signalling from
    // Connect and the player's hooks all run here, so nothing needs a lock.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val _status = MutableStateFlow(OffloadStatus.IDLE)
    val status: StateFlow<OffloadStatus> = _status.asStateFlow()

    /** Set by the player: the current track, cursor and preload; null while nothing is open. */
    var now: (() -> OffloadNow?)? = null

    /** Set by the player: user-facing messages (one line, like every other toast). */
    var toast: ((String) -> Unit)? = null

    private var enabled = false
    private var link: RtcLink? = null
    private var linkWatchers: Job? = null
    private var hostId = ""
    private var sid = ""
    private var retryAt = 0L
    private var toastShown = false
    private var ackLogged = false
    private var lastJobAt = 0L
    private var jobSeq = 0
    private var current: OffloadJob? = null
    private val jobs = LinkedHashMap<Long, OffloadJob>()  // by AudioTrack id
    private var seekPending = false

    init {
        scope.launch {
            while (isActive) {
                try {
                    step()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    xlog("offload: ${e::class.simpleName}: ${e.message ?: ""}")
                }
                delay(if (enabled || link != null) TICK_MS else IDLE_TICK_MS)
            }
        }
    }

    // ---- player hooks ------------------------------------------------------------------------------------------

    /** The vocal-removal mode went on or off (it is a mode: it stays on across tracks, as on the PC). */
    fun setEnabled(on: Boolean) {
        scope.launch { applyEnabled(on) }
    }

    private fun applyEnabled(on: Boolean) {
        if (on == enabled) return
        enabled = on
        seekPending = false
        toastShown = false
        if (on) {
            retryAt = 0L
            setStatus(OffloadStatus.CONNECTING)
            xlog("offload: on")
        } else {
            // Drop the instrumental the engine still holds: turned on again later, the mode must wait for fresh audio
            // of the new job instead of jumping onto the old one and back when the new job resets it.
            for (j in jobs.values) j.track.instReset()
            closeJobs()
            setStatus(if (link == null) OffloadStatus.IDLE else status.value)
            xlog("offload: off")
        }
    }

    /** The playhead jumped inside the current track: a new epoch, the host drops what it was computing. */
    fun onSeek() {
        scope.launch { if (enabled) seekPending = true }
    }

    /** No track is open any more (yield, stop): everything the host was doing for it is stale. */
    fun onTrackClosed() {
        scope.launch { current?.let { closeJob(it) } }
    }

    /**
     * The engine moved to another track on its own (the gapless swap into the preloaded one). The old job goes; the
     * job already opened for the new track (the 20 s preload) stays and is promoted on the next tick.
     */
    fun onTrackChanged(newTrackId: Long) {
        scope.launch {
            val cur = current ?: return@launch
            if (cur.track.id != newTrackId) closeJob(cur)
        }
    }

    private suspend fun step() {
        val c = connect()
        if (!enabled) {
            closeJobs()
            idleCloseLink(c)
            return
        }
        if (c == null) {
            unavailable("no connect")
            return
        }
        val n = now?.invoke()
        if (n == null) {
            closeJobs()
            idleCloseLink(c)
            if (link == null) setStatus(OffloadStatus.IDLE)
            return
        }
        val l = link
        if (l == null) {
            if (Platform.monoMs() < retryAt) return
            connectLink(c)
            return
        }
        when (l.state.value) {
            LinkState.FAILED, LinkState.CLOSED -> failLink(c, "link lost")
            LinkState.OPEN -> {
                setStatus(OffloadStatus.ACTIVE)
                sync(c, n)
                idleCloseLink(c)
            }
            else -> setStatus(OffloadStatus.CONNECTING)
        }
    }

    // ---- jobs (§7.2) ---------------------------------------------------------------------------------------------

    /**
     * One task of the host. Ids count up per link; [epoch] grows on every open and seek, so the host can drop the
     * old one at once. [nextByte]/[cluster] remember how far the source of this epoch has been sent.
     */
    private class OffloadJob(
        val id: Int,
        val track: AudioTrack,
        val trackId: String,
        val itag: String,
        val durationSamples: Long,
    ) {
        var epoch = 0
        var from = 0L
        var until = 0L
        var seq = 0
        var initDone = false
        var initSent = 0L
        var nextByte = 0L
        var cluster: ClusterInfo? = null
        var endSent = false
        var retryAt = 0L
        var lastWindowAt = 0L
        var lastWindowFrom = -1L
        /** The host starts here ([START_LEAD_SAMPLES] past the playhead at open/seek); the window never goes back. */
        var floor = 0L
        var closed = false
    }

    /** [jobs] is keyed by the engine's track id; frames and control messages name the protocol job id. */
    private fun jobById(id: Int): OffloadJob? = jobs.values.firstOrNull { it.id == id }

    private fun nextSeq(job: OffloadJob): Int {
        val s = job.seq
        job.seq++
        return s
    }

    private fun sync(c: ConnectClient, n: OffloadNow) {
        val cur = current
        if (cur == null || cur.track.id != n.track.id) {
            val pre = jobs[n.track.id]
            if (pre != null) {
                // the preloaded next track is playing now: keep the job and follow the playhead
                pre.lastWindowFrom = -1L
                window(pre, n.cursor, force = true)
            } else {
                val start = leadStart(n.cursor, n.durationSamples)
                openJob(n.track, n.trackId, n.itag, n.durationSamples, start, windowUntil(start, n.durationSamples))
            }
            cur?.let { closeJob(it) }
            current = jobs[n.track.id]
            seekPending = false
        }
        val job = current ?: return
        if (seekPending) {
            seekPending = false
            seek(job, n.cursor)
        }
        window(job, n.cursor, force = false)
        preloadNext(n)
        for (j in jobs.values.toList()) {
            if (j !== current && j.track.id != n.next?.id) closeJob(j)
        }
        for (j in jobs.values.toList()) pump(j)
        if (jobs.isNotEmpty()) lastJobAt = Platform.monoMs()
    }

    private fun openJob(
        track: AudioTrack,
        trackId: String,
        itag: String,
        durationSamples: Long,
        from: Long,
        until: Long,
    ): OffloadJob? {
        val id = ++jobSeq
        val epoch = track.instReset()
        val job = OffloadJob(id, track, trackId, itag, durationSamples)
        job.epoch = epoch
        job.from = from
        job.until = until
        job.floor = from
        job.lastWindowFrom = from
        job.lastWindowAt = Platform.monoMs()
        jobs[track.id] = job
        sendCtrl(
            buildJsonObject {
                put("t", "job.open")
                put("job", id)
                put("epoch", epoch)
                put("track_id", trackId)
                put("itag", itag)
                put("codec", "opus")
                put("container", "webm")
                put("sr", OFFLOAD_SR)
                put("channels", 2)
                put("duration_samples", durationSamples)
                put("from", from)
                put("until", until)
            },
        )
        xlog("offload: job $id open track=$trackId epoch=$epoch from=$from until=$until")
        return job
    }

    private fun seek(job: OffloadJob, cursor: Long) {
        val epoch = job.track.instReset()
        job.epoch = epoch
        job.from = leadStart(cursor, job.durationSamples)
        job.floor = job.from
        job.until = windowUntil(job.from, job.durationSamples)
        job.nextByte = 0
        job.cluster = null
        job.endSent = false
        job.lastWindowAt = Platform.monoMs()
        job.lastWindowFrom = job.from
        sendCtrl(
            buildJsonObject {
                put("t", "job.seek")
                put("job", job.id)
                put("epoch", epoch)
                put("from", job.from)
                put("until", job.until)
            },
        )
        xlog("offload: job ${job.id} seek epoch=$epoch from=$cursor")
    }

    private fun window(job: OffloadJob, cursor: Long, force: Boolean) {
        if (job.closed) return
        val nowMs = Platform.monoMs()
        if (!force) {
            if (nowMs - job.lastWindowAt < WINDOW_MS) return
            if (abs(cursor - job.lastWindowFrom) < WINDOW_STEP_SAMPLES) return
        }
        job.from = maxOf(cursor.coerceAtLeast(0), job.floor)
        job.until = windowUntil(job.from, job.durationSamples)
        job.lastWindowAt = nowMs
        job.lastWindowFrom = job.from
        sendCtrl(
            buildJsonObject {
                put("t", "job.window")
                put("job", job.id)
                put("epoch", job.epoch)
                put("from", job.from)
                put("until", job.until)
            },
        )
    }

    /** 20 s before the end of the current track the first 6 s of the next one are computed (§4.4, §7.2). */
    private fun preloadNext(n: OffloadNow) {
        val nextTrack = n.next ?: return
        if (jobs.containsKey(nextTrack.id)) return
        if (n.durationSamples <= 0) return
        val left = n.durationSamples - n.cursor
        if (left > PRELOAD_LEAD_SAMPLES || left <= 0) return
        if (!nextTrack.info().headerReady) return
        val until = min(6L * OFFLOAD_SR, if (n.nextDurationSamples > 0) n.nextDurationSamples else 6L * OFFLOAD_SR)
        openJob(nextTrack, n.nextTrackId, n.nextItag, n.nextDurationSamples, 0, until)
    }

    /**
     * Where the host starts after an open or a seek: the first instrumental takes ~2 s to arrive, and the engine switches
     * only with ≥ 1 s ready ahead of the cursor (§4.4). Starting at the playhead itself would spend that first segment
     * on audio already played; starting [START_LEAD_SAMPLES] ahead makes the first finished segment count.
     */
    private fun leadStart(cursor: Long, durationSamples: Long): Long {
        val s = cursor.coerceAtLeast(0) + START_LEAD_SAMPLES
        return if (durationSamples > 0) min(s, durationSamples) else s
    }

    private fun closeJob(job: OffloadJob) {
        if (job.closed) return
        job.closed = true
        if (jobs[job.track.id] === job) jobs.remove(job.track.id)
        if (current === job) current = null
        sendCtrl(buildJsonObject { put("t", "job.close"); put("job", job.id) })
        xlog("offload: job ${job.id} closed")
    }

    private fun closeJobs() {
        for (j in jobs.values.toList()) closeJob(j)
        current = null
        seekPending = false
    }

    // ---- source (§7.1) -------------------------------------------------------------------------------------------

    private fun pump(job: OffloadJob) {
        val l = link ?: return
        if (job.closed || l.state.value != LinkState.OPEN) return
        if (Platform.monoMs() < job.retryAt) return
        val track = job.track
        val info = track.info()
        if (!info.headerReady) return
        if (!job.initDone) {
            sendInit(job, l)
            if (!job.initDone) return
        }
        val stop = track.clusterAt(job.until + AHEAD_SAMPLES) ?: return
        val limit = stop.endByte
        if (job.cluster == null) {
            val c = track.clusterAt(sourceStart(job.from)) ?: return
            job.cluster = c
            job.nextByte = if (job.nextByte <= 0) c.offset else job.nextByte.coerceAtLeast(c.offset)
        }
        var guard = 0
        while (job.nextByte < limit && guard++ < MAX_FRAMES_PER_TICK) {
            if (l.xaBuffered >= BUFFER_HIGH_WATER) return
            val c = job.cluster ?: return
            if (job.nextByte >= c.endByte) {
                // the fragment is fully sent: the file ends here, or the next one starts
                val contentEnd = if (info.contentLength > 0) info.contentLength else c.endByte
                if (c.endByte >= contentEnd) {
                    if (!job.endSent) {
                        job.endSent = true
                        l.sendXa(
                            XaFrame.pack(XaFrame.KIND_SRC_END, XaFrame.FLAG_LAST, job.id, job.epoch, contentEnd, nextSeq(job), ByteArray(0)),
                        )
                        xlog("offload: job ${job.id} source end ($contentEnd B)")
                    }
                    return
                }
                if (c.endByte >= limit) return
                job.cluster = nextCluster(track, c, job.durationSamples) ?: return
                continue
            }
            val len = min(MAX_PAYLOAD.toLong(), min(c.endByte, limit) - job.nextByte).toInt()
            val buf = ByteArray(len)
            val got = track.readBytes(job.nextByte, buf, len)
            if (got <= 0) {  // the loader has not brought it yet: look again in 200 ms
                job.retryAt = Platform.monoMs() + MISSING_RETRY_MS
                return
            }
            val last = job.nextByte + got >= c.endByte
            val flags = if (last) XaFrame.FLAG_LAST else 0
            val payload = if (got == len) buf else buf.copyOf(got)
            if (!l.sendXa(XaFrame.pack(XaFrame.KIND_SRC_DATA, flags, job.id, job.epoch, job.nextByte, nextSeq(job), payload))) return
            job.nextByte += got
        }
    }

    private fun sendInit(job: OffloadJob, l: RtcLink) {
        val track = job.track
        val initSize = track.clusterAt(0)?.offset ?: return
        if (initSize <= 0) {
            job.initDone = true
            return
        }
        while (job.initSent < initSize) {
            if (l.xaBuffered >= BUFFER_HIGH_WATER) return
            val len = min(MAX_PAYLOAD.toLong(), initSize - job.initSent).toInt()
            val buf = ByteArray(len)
            val got = track.readBytes(job.initSent, buf, len)
            if (got <= 0) {
                job.retryAt = Platform.monoMs() + MISSING_RETRY_MS
                return
            }
            val last = job.initSent + got >= initSize
            val flags = if (last) XaFrame.FLAG_LAST else 0
            val payload = if (got == len) buf else buf.copyOf(got)
            if (!l.sendXa(XaFrame.pack(XaFrame.KIND_SRC_INIT, flags, job.id, job.epoch, job.initSent, nextSeq(job), payload))) return
            job.initSent += got
        }
        job.initDone = true
    }

    /**
     * The fragment after [c]. The engine's index answers "which fragment holds this sample", so the first sample of
     * the next fragment is found by bisection over the rest of the track (≈20 cheap calls; fragments are seconds
     * long, so a linear scan would be no better).
     */
    private fun nextCluster(track: AudioTrack, c: ClusterInfo, durationSamples: Long): ClusterInfo? {
        val hiCap = if (durationSamples > 0) durationSamples else c.firstSample + MAX_CLUSTER_SAMPLES
        if (hiCap <= c.firstSample + 1) return null
        val tail = track.clusterAt(hiCap) ?: return null
        if (tail.offset == c.offset) return null
        var lo = c.firstSample + 1
        var hi = hiCap
        while (hi - lo > 1) {
            val mid = lo + (hi - lo) / 2
            val m = track.clusterAt(mid) ?: return null
            if (m.offset == c.offset) lo = mid else hi = mid
        }
        return track.clusterAt(hi)
    }

    // ---- the link ------------------------------------------------------------------------------------------------

    private suspend fun connectLink(c: ConnectClient) {
        val ui = c.ui.value
        val host = ui.devices
            .asSequence()
            .filter { it.online && it.deviceId.isNotBlank() && it.deviceId != ui.deviceId }
            .filter { it.capFlag("gpu_host") && it.capFlag("host_available") && it.sameLanHint }
            .minByOrNull { it.capDouble("host_load") }
        if (host == null) {
            unavailable("no host")
            return
        }
        hostId = host.deviceId
        sid = "s_" + Random.nextLong().toULong().toString(16)
        val l = createRtcLink(emptyList())  // §5: LAN, host candidates only
        link = l
        c.onRtc = { msg -> scope.launch { onRtc(c, msg) } }
        linkWatchers = scope.launch {
            launch { l.xaIn.collect { onXa(it) } }
            launch { l.xcIn.collect { onXc(c, it) } }
            launch { l.localIce.collect { cand -> sendIce(c, cand) } }
        }
        setStatus(OffloadStatus.CONNECTING)
        val opened = try {
            withTimeoutOrNull(ICE_TIMEOUT_MS) {
                val offer = l.offer()
                c.sendRtc("rtc.offer", hostId, sid, buildJsonObject { put("sdp", offer) })
                l.state.first { it == LinkState.OPEN || it == LinkState.FAILED || it == LinkState.CLOSED }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        }
        if (opened != LinkState.OPEN) {
            failLink(c, if (opened == null) "connect timeout" else "connect failed")
            return
        }
        ackLogged = false
        toastShown = false
        lastJobAt = Platform.monoMs()
        setStatus(OffloadStatus.ACTIVE)
        xlog("offload: link open with the host")
    }

    private fun onRtc(c: ConnectClient, msg: JsonObject) {
        val from = (msg["from"] as? JsonPrimitive)?.contentOrNull
        val s = (msg["sid"] as? JsonPrimitive)?.contentOrNull
        if (from == null || from != hostId || s != sid) return
        val l = link ?: return
        when ((msg["t"] as? JsonPrimitive)?.contentOrNull) {
            "rtc.answer" -> {
                val sdp = (msg["sdp"] as? JsonPrimitive)?.contentOrNull ?: return
                scope.launch {
                    try {
                        l.answer(sdp)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        failLink(c, "bad answer")
                    }
                }
            }
            "rtc.ice" -> {
                val cand = (msg["candidate"] as? JsonPrimitive)?.contentOrNull ?: ""
                val mid = (msg["sdp_mid"] as? JsonPrimitive)?.contentOrNull
                val idx = (msg["sdp_mline_index"] as? JsonPrimitive)?.intOrNull ?: 0
                l.addRemoteIce(cand, mid, idx)
            }
            "rtc.close" -> failLink(c, "closed by host")
        }
    }

    private fun sendIce(c: ConnectClient, cand: IceCand?) {
        if (link == null) return
        c.sendRtc(
            "rtc.ice",
            hostId,
            sid,
            buildJsonObject {
                put("candidate", cand?.candidate ?: "")
                put("sdp_mid", cand?.sdpMid ?: "0")
                put("sdp_mline_index", cand?.sdpMLineIndex ?: 0)
            },
        )
    }

    private fun sendCtrl(obj: JsonObject) {
        val l = link ?: return
        if (l.state.value != LinkState.OPEN) return
        l.sendXc(obj.toString())
    }

    private fun failLink(c: ConnectClient, reason: String) {
        if (link == null) return
        dropLink(c)
        unavailable(reason)
    }

    private fun dropLink(c: ConnectClient) {
        val l = link
        link = null
        linkWatchers?.cancel()
        linkWatchers = null
        closeJobs()
        jobs.clear()
        c.onRtc = null
        if (l != null) {
            runCatching { l.close() }
            runCatching { c.sendRtc("rtc.close", hostId, sid, JsonObject(emptyMap())) }
            xlog("offload: link closed")
        }
        hostId = ""
        sid = ""
        ackLogged = false
    }

    private fun idleCloseLink(c: ConnectClient?) {
        val l = link ?: return
        if (jobs.isNotEmpty()) return
        if (Platform.monoMs() - lastJobAt < IDLE_CLOSE_MS) return
        if (c != null) dropLink(c)
        setStatus(OffloadStatus.IDLE)
    }

    private fun unavailable(reason: String) {
        retryAt = Platform.monoMs() + RETRY_MS
        setStatus(OffloadStatus.UNAVAILABLE)
        if (!toastShown) {
            toastShown = true
            toast?.invoke("Режим фокуса сейчас недоступен")
            xlog("offload: unavailable ($reason)")
        }
    }

    private fun setStatus(s: OffloadStatus) {
        if (_status.value != s) _status.value = s
    }

    // ---- frames in ------------------------------------------------------------------------------------------------

    private fun onXa(bytes: ByteArray) {
        val f = try {
            XaFrame.unpack(bytes)
        } catch (e: IllegalArgumentException) {
            return
        }
        if (f.kind != XaFrame.KIND_INST_PCM) return
        val job = jobById(f.job) ?: return
        if (job.epoch != f.epoch) return
        val frames = f.payload.size / 4
        if (frames <= 0) return
        val pcm = ShortArray(frames * 2)
        for (i in pcm.indices) {
            val lo = f.payload[2 * i].toInt() and 0xFF
            val hi = f.payload[2 * i + 1].toInt() and 0xFF
            pcm[i] = ((hi shl 8) or lo).toShort()
        }
        job.track.instWrite(f.epoch, f.offset, pcm, frames)
    }

    private fun onXc(c: ConnectClient, text: String) {
        val msg = try {
            kotlinx.serialization.json.Json.parseToJsonElement(text) as? JsonObject
        } catch (e: IllegalArgumentException) {
            null
        } ?: return
        val jid = (msg["job"] as? JsonPrimitive)?.intOrNull
        val job = jid?.let { jobById(it) }
        when ((msg["t"] as? JsonPrimitive)?.contentOrNull) {
            "job.ack" -> if (!ackLogged) {
                ackLogged = true
                val model = (msg["model"] as? JsonPrimitive)?.contentOrNull ?: "?"
                val device = (msg["device"] as? JsonPrimitive)?.contentOrNull ?: "?"
                xlog("offload: host ack $model on $device")
            }
            "job.need" -> {
                if (job == null) return
                val from = (msg["from"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: return
                val c0 = job.track.clusterAt(from) ?: return
                if (c0.offset < job.nextByte) {
                    job.cluster = c0
                    job.nextByte = c0.offset
                    xlog("offload: job ${job.id} need from sample $from (byte ${c0.offset})")
                }
            }
            "job.error" -> {
                val code = (msg["code"] as? JsonPrimitive)?.contentOrNull ?: "error"
                xlog("offload: job error ($code)")
                failLink(c, "job error")
            }
        }
    }

    // ---- helpers --------------------------------------------------------------------------------------------------

    private fun Device.capFlag(name: String): Boolean =
        (caps[name] as? JsonPrimitive)?.booleanOrNull == true

    private fun Device.capDouble(name: String): Double =
        (caps[name] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: 0.0

    private companion object {
        const val TICK_MS = 100L
        const val IDLE_TICK_MS = 1_000L
        const val WINDOW_MS = 500L
        const val WINDOW_STEP_SAMPLES = 24_000L  // 0.5 s at 48 kHz
        const val PRELOAD_LEAD_SAMPLES = 20L * OFFLOAD_SR
        const val START_LEAD_SAMPLES = 3L * OFFLOAD_SR / 2  // 1.5 s
        const val AHEAD_SAMPLES = 2L * OFFLOAD_SR
        const val MAX_CLUSTER_SAMPLES = 120L * OFFLOAD_SR
        const val ICE_TIMEOUT_MS = 3_000L
        const val RETRY_MS = 10_000L
        const val MISSING_RETRY_MS = 200L
        const val IDLE_CLOSE_MS = 60_000L
        const val BUFFER_HIGH_WATER = 1024L * 1024L
        const val MAX_PAYLOAD = XaFrame.MAX_PAYLOAD
        const val MAX_FRAMES_PER_TICK = 64
    }
}
