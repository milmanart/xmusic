package win.milmanart.xmusic.offload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.platformLocked
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.ClusterInfo
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.Device
import win.milmanart.xmusic.connect.HostInfo
import win.milmanart.xmusic.crashLogger
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.math.min
import kotlin.random.Random

enum class OffloadStatus { IDLE, CONNECTING, ACTIVE, UNAVAILABLE }

/**
 * Failure backoff of the host attempts: the next try waits 20 s, 1 min, then 5 min; a network or host change resets
 * it. [clock] is injectable so unit tests can move time without waiting.
 */
class RetrySchedule(private val clock: () -> Long) {
    var retryAt = 0L
        private set
    var failures = 0
        private set

    fun canTry(): Boolean = clock() >= retryAt

    /** Schedules the next try [delayMs] from now without counting a failure (e.g. "no host yet"). */
    fun postpone(delayMs: Long) {
        retryAt = clock() + delayMs
    }

    /** One failed attempt: returns the delay before the next one and schedules it. */
    fun failed(): Long {
        val delay = OffloadClient.backoffMs(failures)
        failures++
        retryAt = clock() + delay
        return delay
    }

    fun reset() {
        retryAt = 0L
        failures = 0
    }
}

/** What one incoming `rtc.*` / `error` message means for the client link (§7.3). */
sealed interface RtcDecision {
    data class Answer(val sdp: String) : RtcDecision
    data class RemoteIce(val candidate: String, val sdpMid: String?, val mline: Int) : RtcDecision
    data class Fail(val reason: String) : RtcDecision
    data object Ignore : RtcDecision
}

/**
 * Routes one signalling message of the offering client: a broker `error` carrying our sid fails the link at once
 * (no ICE wait), anything else must come from the host with our sid.
 */
fun clientRtcDecision(msg: JsonObject, hostId: String, sid: String): RtcDecision {
    val t = (msg["t"] as? JsonPrimitive)?.contentOrNull
    val s = (msg["sid"] as? JsonPrimitive)?.contentOrNull
    if (t == "error") {
        if (s != sid) return RtcDecision.Ignore
        return RtcDecision.Fail((msg["code"] as? JsonPrimitive)?.contentOrNull ?: "error")
    }
    val from = (msg["from"] as? JsonPrimitive)?.contentOrNull
    if (from == null || from != hostId || s != sid) return RtcDecision.Ignore
    return when (t) {
        "rtc.answer" ->
            (msg["sdp"] as? JsonPrimitive)?.contentOrNull?.let { RtcDecision.Answer(it) } ?: RtcDecision.Ignore
        "rtc.ice" -> RtcDecision.RemoteIce(
            (msg["candidate"] as? JsonPrimitive)?.contentOrNull ?: "",
            (msg["sdp_mid"] as? JsonPrimitive)?.contentOrNull,
            (msg["sdp_mline_index"] as? JsonPrimitive)?.intOrNull ?: 0,
        )
        "rtc.close" -> RtcDecision.Fail("closed by host")
        else -> RtcDecision.Ignore
    }
}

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
    /** WebM/Opus remote host transport is possible for this track (never folder copies / decoded private formats). */
    val transportEligible: Boolean = true,
    /** Local PCM separation is possible for this track (desktop allows AAC / private cached formats). */
    val localFocusEligible: Boolean = true,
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
class OffloadClient(
    private val connect: () -> ConnectClient?,
    private val localFocus: LocalFocus? = null,
) {
    // One thread of execution for all state below: the tick loop, the link's incoming frames, the signalling from
    // Connect and the player's hooks all run here, so nothing needs a lock.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val dispatcher = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher + crashLogger("offload"))
    private val _status = MutableStateFlow(OffloadStatus.IDLE)
    val status: StateFlow<OffloadStatus> = _status.asStateFlow()
    val localState: StateFlow<LocalFocusState> =
        localFocus?.state ?: MutableStateFlow<LocalFocusState>(LocalFocusState.Idle).asStateFlow()

    /** Short badge showing which Focus compute source is active (`Транс с компа`, `НПУ`, `CPU`, etc.). */
    fun focusBadge(): String? {
        if (!enabled) return null
        if (link?.state?.value == LinkState.OPEN && current?.track?.hostInstSelected() == true) {
            return when {
                hostPlatform == "windows" -> tr("Трансляция с ПК", "Streaming from PC")
                else -> tr("Трансляция с телефона", "Streaming from phone")
            }
        }
        val control = localFocus as? DesktopLocalFocusControl
        val backendLabel = control?.backendLabel?.trim().orEmpty()
        return when (val ls = localFocus?.state?.value) {
            is LocalFocusState.Downloading -> control?.transientBadge(ls)
                ?: if (backendLabel.isNotEmpty()) tr("$backendLabel · ${ls.pct}%", "$backendLabel · ${ls.pct}%")
                else tr("Модель · ${ls.pct}%", "Model · ${ls.pct}%")
            LocalFocusState.Loading -> control?.transientBadge(ls)
                ?: if (backendLabel.isNotEmpty()) tr("$backendLabel…", "$backendLabel…")
                else tr("Загрузка модели…", "Loading model…")
            LocalFocusState.Compiling -> control?.transientBadge(ls)
                ?: if (backendLabel.isNotEmpty()) tr("$backendLabel: подготовка…", "$backendLabel: preparing…")
                else tr("Подготовка…", "Preparing…")
            is LocalFocusState.Active -> ls.backend
            is LocalFocusState.NeedsConsent -> tr("Нужна модель", "Model needed")
            is LocalFocusState.Unavailable -> ls.hint ?: tr("Фокус недоступен", "Focus unavailable")
            else -> tr("Поиск хоста…", "Looking for a host…")
        }
    }

    /** Set by the player: the current track, cursor and preload; null while nothing is open. */
    var now: (() -> OffloadNow?)? = null

    /** Set by the player: user-facing messages (one line, like every other toast). */
    var toast: ((String) -> Unit)? = null

    private var enabled = false
    private var link: RtcLink? = null
    private var linkWatchers: Job? = null
    private var hostId = ""
    private var hostPlatform = ""
    private var sid = ""
    private val retry = RetrySchedule { Platform.monoMs() }
    private var toastShown = false
    private var ackLogged = false
    private var lastConnectReady = false
    private var lastHostSig = ""
    private var lastJobAt = 0L
    private var jobSeq = 0
    private var current: OffloadJob? = null
    private val jobs = LinkedHashMap<Long, OffloadJob>()  // by AudioTrack id
    private var seekPending = false
    private var npuFallbackTrack: Long? = null
    private var focusOffGen = 0L
    @Volatile private var closed = false
    private val closeLock = Any()
    private val closeDone = CompletableDeferred<Unit>()
    private val hostEvents = MutableStateFlow<List<String>>(emptyList())

    /**
     * Stops the tick loop, cancels watchers, closes the WebRTC link and turns local Focus off. All state changes
     * run on the serial dispatcher after any in-flight step/link attempt, and concurrent callers wait for the same
     * cleanup; safe to call more than once. Caller cancellation does not skip cleanup.
     */
    suspend fun close() {
        val owner = platformLocked(closeLock) {
            if (closed) false else {
                closed = true
                true
            }
        }
        if (!owner) {
            closeDone.await()
            return
        }
        try {
            withContext(NonCancellable) {
                withContext(dispatcher) {
                    try {
                        linkWatchers?.cancel()
                        linkWatchers = null
                        val l = link
                        link = null
                        val c = connect()
                        if (c != null) c.onRtc = null
                        closeJobs()
                        jobs.clear()
                        current = null
                        if (l != null) runCatching { l.close() }
                        enabled = false
                        retry.reset()
                        runCatching { localFocus?.setActive(false) { now?.invoke() } }
                        setStatus(OffloadStatus.IDLE)
                    } finally {
                        scope.cancel()
                    }
                }
                // Completion means every child coroutine (tick loop, link watchers, signalling) has terminated.
                scope.coroutineContext[Job]?.join()
            }
        } finally {
            closeDone.complete(Unit)
        }
    }

    fun hostDiagnosticsReport(): String = hostEvents.value.joinToString("\n")

    private fun hostEvent(text: String) {
        hostEvents.value = (hostEvents.value + text).takeLast(8)
        xlog("offload: $text")
    }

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
        npuFallbackTrack = null
        toastShown = false
        if (on) {
            focusOffGen++
            retry.reset()
            setStatus(OffloadStatus.CONNECTING)
            xlog("offload: on")
        } else {
            localFocus?.setActive(false) { now?.invoke() }
            // Keep the already rendered instrumental for xcore's 1 s vocal fade-out (no volume dip / abrupt cut).
            // It is cleared only after the fade; if Focus is turned on again before that, the new job owns it.
            val gen = ++focusOffGen
            val fadingTrack = now?.invoke()?.track
            closeJobs()
            scope.launch {
                delay(FOCUS_FADE_TAIL_MS)
                if (!enabled && gen == focusOffGen) {
                    fadingTrack?.let { track ->
                        track.instReset(host = true)
                        track.instReset()
                    }
                }
            }
            setStatus(if (link == null) OffloadStatus.IDLE else status.value)
            xlog("offload: off")
        }
    }

    /** The playhead jumped inside the current track: a new epoch, the host drops what it was computing. */
    fun onSeek() {
        scope.launch {
            if (enabled) {
                seekPending = true
                npuFallbackTrack = null
                if (current == null) now?.invoke()?.track?.instReset(host = true)
                localFocus?.onSeek()
            }
        }
    }

    /** No track is open any more (yield, stop): everything the host was doing for it is stale. */
    fun onTrackClosed() {
        scope.launch {
            current?.let { closeJob(it) }
            localFocus?.onTrackChanged()
        }
    }

    /**
     * The engine moved to another track on its own (the gapless swap into the preloaded one). The old job goes; the
     * job already opened for the new track (the 20 s preload) stays and is promoted on the next tick.
     */
    fun onTrackChanged(newTrackId: Long) {
        scope.launch {
            val cur = current
            if (cur != null && cur.track.id != newTrackId) closeJob(cur)
            localFocus?.onTrackChanged()
        }
    }

    /** Clears cooldown backoff immediately after Wi-Fi/network changes so PC GPU host reconnects right away. */
    fun onNetworkChanged() {
        scope.launch {
            retry.reset()
            toastShown = false
            if (link != null) {
                connect()?.let { dropLink(it) }
                if (enabled && now?.invoke() != null) localFocus?.setActive(true) { now?.invoke() }
            }
        }
    }

    fun hasViableHost(): Boolean {
        val ui = connect()?.ui?.value ?: return false
        return ui.ready && pickBestHost(ui.devices, ui.host, ui.deviceId) != null
    }

    private suspend fun step() {
        if (closed) return
        val c = connect()
        if (!enabled) {
            localFocus?.setActive(false) { now?.invoke() }
            closeJobs()
            idleCloseLink(c)
            return
        }
        val n = now?.invoke()
        if (n == null) {
            localFocus?.setActive(false) { now?.invoke() }
            closeJobs()
            idleCloseLink(c)
            if (link == null) setStatus(OffloadStatus.IDLE)
            return
        }
        val playingTrack = n.track.id
        val remaining = (n.durationSamples - n.cursor).coerceAtLeast(0)
        if (!n.transportEligible) {
            // Local PCM separation is independent of the WebM/Opus-only host transport. A private AAC/cached
            // track stays on local Focus; folder/unsupported media never reach this point as eligible.
            closeJobs()
            if (c != null) idleCloseLink(c)
            val lf = localFocus
            if (n.localFocusEligible && lf != null) {
                lf.setActive(true) { now?.invoke() }
                setStatus(localFocusStatus(lf))
            } else {
                setStatus(OffloadStatus.UNAVAILABLE)
            }
            return
        }
        if (npuFallbackTrack == playingTrack && npuBuffered(n, min(NPU_KEEP_BUFFER_SAMPLES, remaining))) {
            localFocus?.setActive(true) { now?.invoke() }
            setStatus(OffloadStatus.ACTIVE)
            return
        }
        npuFallbackTrack = null
        if (c == null) {
            // Local Focus works without Connect/host at all.
            val lf = localFocus
            if (lf != null) {
                lf.setActive(true) { now?.invoke() }
                setStatus(localFocusStatus(lf))
            } else {
                unavailable("no connect")
            }
            return
        }
        val l = link
        if (l == null) {
            val ui = c.ui.value
            val sig = hostSignature(ui.devices, ui.host, ui.deviceId)
            if ((!lastConnectReady && ui.ready) || (ui.ready && sig.isNotEmpty() && sig != lastHostSig)) {
                retry.reset()
            }
            lastConnectReady = ui.ready
            lastHostSig = sig
            // Lightweight host check from the broker's device list (no extra network traffic):
            // if a viable host is present, connect to it FIRST with the phone NPU kept off.
            val viableHost = ui.ready && pickBestHost(ui.devices, ui.host, ui.deviceId) != null
            if (viableHost) {
                if (retry.canTry()) {
                    localFocus?.setActive(false) { now?.invoke() }
                    connectLink(c)
                } else {
                    // The previous host attempt failed; use the local NPU only during backoff.
                    localFocus?.setActive(true) { now?.invoke() }
                }
                return
            }
            localFocus?.setActive(true) { now?.invoke() }
            if (!retry.canTry()) return
            connectLink(c)
            return
        }
        val ui = c.ui.value
        if (ui.ready && ui.devices.none { it.deviceId == hostId && it.online && it.capFlag("gpu_host") }) {
            failLink(c, "host went offline or stopped sharing")
            return
        }
        when (l.state.value) {
            LinkState.FAILED, LinkState.CLOSED -> failLink(c, "link lost")
            LinkState.OPEN -> {
                sync(n)
                val job = current?.takeIf { it.track.id == n.track.id }
                val hostSelected = job != null && n.track.hostInstSelected()
                val switched = job != null && n.playing && checkHostGap(job, n, hostSelected, remaining)
                val ahead = (job?.track?.instReadyUntil(n.cursor, host = true) ?: n.cursor) - n.cursor
                val backupLead = if (job?.backupActive != false) HOST_BACKUP_RELEASE_SAMPLES else HOST_BACKUP_LEAD_SAMPLES
                // Give the host a short start-up grace before loading the phone NPU as backup.
                val hostStarting = job != null && !job.hadHostAudio &&
                    Platform.monoMs() - job.openedAt < HOST_START_GRACE_MS
                val backup = switched || (hostSelected && ahead < min(backupLead, remaining)) ||
                    (!hostSelected && !hostStarting)
                if (job != null) job.backupActive = backup
                localFocus?.setActive(backup) { now?.invoke() }
                setStatus(if (hostSelected || switched) OffloadStatus.ACTIVE else OffloadStatus.CONNECTING)
                idleCloseLink(c)
            }
            else -> setStatus(OffloadStatus.CONNECTING)
        }
    }

    private fun npuBuffered(n: OffloadNow, lead: Long): Boolean =
        lead > 0 && (localState.value as? LocalFocusState.Active)?.npu == true &&
            n.track.instReadyUntil(n.cursor) - n.cursor >= lead

    private fun checkHostGap(job: OffloadJob, n: OffloadNow, hostSelected: Boolean, remaining: Long): Boolean {
        if (hostSelected) job.hadHostAudio = true
        val ahead = (n.track.instReadyUntil(n.cursor, host = true) - n.cursor).coerceAtLeast(0)
        // The first seconds of a job are the PC model's and Wi-Fi's cold start: a dip there is no reason to give
        // the PC up for the whole track (that left the phone on its NPU, owner's log 08.12.2026 15:34).
        val starved = job.hadHostAudio && !hostSelected && n.cursor >= job.floor + HOST_GAP_GRACE_SAMPLES &&
            ahead < min(HOST_GAP_SAMPLES, remaining)
        val nowMs = Platform.monoMs()
        while (job.gapTimes.firstOrNull()?.let { nowMs - it > HOST_GAP_WINDOW_MS } == true) job.gapTimes.removeFirst()
        if (starved && !job.starved) {
            job.gapTimes.addLast(nowMs)
            val sentAhead = (job.hostSentUntil - n.cursor).coerceAtLeast(0)
            hostEvent("Провал буфера ПК: получено ${ahead / 48} мс, отправлено ${sentAhead / 48} мс, позиция ${n.cursor / 48} мс")
        }
        job.starved = starved
        if (!starved || job.gapTimes.size < 2 || !npuBuffered(n, min(NPU_SWITCH_BUFFER_SAMPLES, remaining))) return false
        npuFallbackTrack = n.track.id
        closeJob(job)
        n.track.instReset(host = true)
        hostEvent("Переключено на НПУ после повторных провалов буфера ПК")
        return true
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
        var lastLowBufferLog = 0L
        var hostSentUntil = 0L
        var hadHostAudio = false
        var starved = false
        var backupActive = true
        var openedAt = Platform.monoMs()
        val gapTimes = ArrayDeque<Long>()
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

    private fun sync(n: OffloadNow) {
        val cur = current
        if (cur == null || cur.track.id != n.track.id) {
            val pre = jobs[n.track.id]
            if (pre != null) {
                // the preloaded next track is playing now: keep the job and follow the playhead
                pre.lastWindowFrom = -1L
                window(pre, n.cursor, force = true)
            } else {
                if (n.durationSamples <= 0L || !n.track.info().headerReady) return
                // The old host's buffered audio is still audible after a reconnect.
                if (n.track.hostInstSelected()) return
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
        val readyAhead = (n.track.instReadyUntil(n.cursor, host = true) - n.cursor).coerceAtLeast(0)
        if (n.playing && n.cursor >= job.floor && readyAhead < OFFLOAD_SR &&
            Platform.monoMs() - job.lastLowBufferLog >= LOW_BUFFER_LOG_INTERVAL_MS) {
            job.lastLowBufferLog = Platform.monoMs()
            xlog("offload: job ${job.id} e${job.epoch} cursor=${n.cursor / 48}ms " +
                "instrumentalAhead=${readyAhead / 48}ms hostSentUntil=${job.hostSentUntil / 48}ms " +
                "sentSource=${job.nextByte}B xaQueued=${link?.xaBuffered ?: 0}B")
        }
        preloadNext(n, readyAhead)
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
        val epoch = track.instReset(host = true)
        val job = OffloadJob(id, track, trackId, itag, durationSamples)
        job.epoch = epoch
        job.from = from
        job.until = until
        job.floor = from
        job.openedAt = Platform.monoMs()
        job.lastWindowFrom = from
        job.lastWindowAt = Platform.monoMs()
        jobs[track.id] = job
        val info = track.info()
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
                put("content_length", info.contentLength)
                put("init_size", track.clusterAt(0)?.offset ?: 0L)
                put("from", from)
                put("until", until)
            },
        )
        xlog("offload: job $id open track=$trackId epoch=$epoch from=$from until=$until")
        return job
    }

    private fun seek(job: OffloadJob, cursor: Long) {
        val epoch = job.track.instReset(host = true)
        job.epoch = epoch
        job.from = leadStart(cursor, job.durationSamples)
        job.floor = job.from
        job.until = windowUntil(job.from, job.durationSamples)
        job.nextByte = 0
        job.cluster = null
        job.endSent = false
        job.openedAt = Platform.monoMs()
        job.lastWindowAt = Platform.monoMs()
        job.lastWindowFrom = job.from
        job.hostSentUntil = 0L
        job.hadHostAudio = false
        job.starved = false
        job.backupActive = true
        job.gapTimes.clear()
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
    private fun preloadNext(n: OffloadNow, readyAhead: Long) {
        val nextTrack = n.next ?: return
        if (jobs.containsKey(nextTrack.id)) return
        if (n.durationSamples <= 0) return
        val left = n.durationSamples - n.cursor
        if (left > PRELOAD_LEAD_SAMPLES || left <= 0) return
        if (readyAhead < min(PRELOAD_BUFFER_SAMPLES, left)) return
        if (!nextTrack.info().headerReady || n.nextDurationSamples <= 0L) return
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
                if (c.endByte >= limit ||
                    (info.contentLength > 0 && c.endByte >= info.contentLength)) break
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
        val contentEnd = info.contentLength
        if (contentEnd > 0L && job.nextByte >= contentEnd && !job.endSent) {
            job.endSent = l.sendXa(
                XaFrame.pack(XaFrame.KIND_SRC_END, XaFrame.FLAG_LAST, job.id, job.epoch, contentEnd, nextSeq(job), ByteArray(0)),
            )
            if (job.endSent) xlog("offload: job ${job.id} source end ($contentEnd B)")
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
        if (closed) return
        val ui = c.ui.value
        if (!ui.ready) {
            unavailable("connect not ready", retryDelayMs = CONNECT_WAIT_RETRY_MS)
            return
        }
        val host = pickBestHost(ui.devices, ui.host, ui.deviceId)
        if (host == null) {
            unavailable("no host")
            return
        }
        hostId = host.deviceId
        hostPlatform = host.platform
        sid = "s_" + Random.nextLong().toULong().toString(16)
        xlog("offload: trying host=${host.name} sameLan=${host.sameLanHint} timeout=${ICE_TIMEOUT_LAN_MS}ms")
        if (closed) return
        val l = createRtcLink()
        link = l
        c.onRtc = { msg -> scope.launch { if (!closed) onRtc(c, msg) } }
        val to = hostId
        val sessionId = sid
        val offerSent = CompletableDeferred<Unit>()
        linkWatchers = scope.launch {
            launch { l.xaIn.collect { onXa(it) } }
            launch { l.xcIn.collect { onXc(c, it) } }
            launch {
                offerSent.await()
                try {
                    l.localIce.collect { cand -> sendIce(c, to, sessionId, cand) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (link === l) failLink(c, "ICE signalling failed")
                }
            }
        }
        if (localFocus == null || localFocus.state.value !is LocalFocusState.Active) {
            setStatus(OffloadStatus.CONNECTING)
        }
        val opened = try {
            withTimeoutOrNull(ICE_TIMEOUT_LAN_MS) {
                val offer = l.offer()
                if (link !== l) return@withTimeoutOrNull LinkState.CLOSED
                c.sendRtc("rtc.offer", to, sessionId, buildJsonObject { put("sdp", offer) })
                offerSent.complete(Unit)
                l.state.first { it == LinkState.OPEN || it == LinkState.FAILED || it == LinkState.CLOSED }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            xlog("offload: offer failed (${e::class.simpleName})")
            null
        }
        if (link !== l) return
        if (!enabled) {
            dropLink(c)
            return
        }
        if (opened != LinkState.OPEN) {
            failLink(c, if (opened == null) "connect timeout" else "connect failed")
            return
        }
        retry.reset()
        ackLogged = false
        toastShown = false
        lastJobAt = Platform.monoMs()
        setStatus(OffloadStatus.CONNECTING)
        xlog("offload: link open with the host")
    }

    private fun onRtc(c: ConnectClient, msg: JsonObject) {
        val l = link ?: return
        when (val decision = clientRtcDecision(msg, hostId, sid)) {
            is RtcDecision.Ignore -> Unit
            is RtcDecision.Fail -> failLink(c, decision.reason)
            is RtcDecision.Answer -> scope.launch {
                try {
                    l.answer(decision.sdp)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (link === l) failLink(c, "bad answer")
                }
            }
            is RtcDecision.RemoteIce -> {
                // Focus is served inside the home network only: server-reflexive/relay candidates are dropped.
                if (!IceFilter.isHostCandidate(decision.candidate)) return
                l.addRemoteIce(decision.candidate, decision.sdpMid, decision.mline)
            }
        }
    }

    private suspend fun sendIce(c: ConnectClient, to: String, sessionId: String, cand: IceCand?) {
        c.sendRtc(
            "rtc.ice",
            to,
            sessionId,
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
        val delay = retry.failed()
        xlog("offload: next host attempt in ${delay / 1000} s ($reason)")
        unavailable(reason, retryDelayMs = delay)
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
            val to = hostId
            val sessionId = sid
            scope.launch {
                try {
                    c.sendRtc("rtc.close", to, sessionId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The Connect socket can already be gone after a network change.
                }
            }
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

    private fun unavailable(reason: String, retryDelayMs: Long = RETRY_MS) {
        retry.postpone(retryDelayMs)
        val lf = localFocus
        if (lf != null) {
            lf.setActive(true) { now?.invoke() }
            val lfs = lf.state.value
            if (lfs is LocalFocusState.Unavailable) {
                setStatus(OffloadStatus.UNAVAILABLE)
                if (!toastShown) {
                    toastShown = true
                    toast?.invoke(lfs.hint ?: tr("Режим фокуса сейчас недоступен", "Focus mode is unavailable right now"))
                    xlog("offload: unavailable ($reason; local=${lfs.reason})")
                }
            } else {
                setStatus(OffloadStatus.ACTIVE)
            }
            return
        }
        setStatus(OffloadStatus.UNAVAILABLE)
        if (!toastShown) {
            toastShown = true
            toast?.invoke(tr("Режим фокуса сейчас недоступен", "Focus mode is unavailable right now"))
            xlog("offload: unavailable ($reason)")
        }
    }

    private fun localFocusStatus(lf: LocalFocus): OffloadStatus =
        if (lf.state.value is LocalFocusState.Unavailable || lf.state.value is LocalFocusState.NeedsConsent) {
            OffloadStatus.UNAVAILABLE
        } else {
            OffloadStatus.ACTIVE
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
        if (!validInstPcmFrame(f)) return
        val job = jobById(f.job) ?: return
        if (job.epoch != f.epoch) return
        applyInstPcm(job.track, f)
    }

    private fun onXc(c: ConnectClient, text: String) {
        val msg = try {
            kotlinx.serialization.json.Json.parseToJsonElement(text) as? JsonObject
        } catch (e: IllegalArgumentException) {
            null
        } ?: return
        val jid = (msg["job"] as? JsonPrimitive)?.intOrNull
        val job = jid?.let { jobById(it) }
        val epoch = (msg["epoch"] as? JsonPrimitive)?.intOrNull
        if (jid != null && job == null) return
        if (job != null && epoch != null && epoch != job.epoch) return
        when ((msg["t"] as? JsonPrimitive)?.contentOrNull) {
            "job.ack" -> if (!ackLogged) {
                ackLogged = true
                val model = (msg["model"] as? JsonPrimitive)?.contentOrNull ?: "?"
                val device = (msg["device"] as? JsonPrimitive)?.contentOrNull ?: "?"
                xlog("offload: host ack $model on $device")
            }
            "job.ready" -> {
                val until = (msg["until"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: return
                if (until < 0L) return
                if (job != null) {
                    val dur = job.track.info().durationSamples
                    val clamped = if (dur > 0L) minOf(until, dur) else until
                    job.hostSentUntil = maxOf(job.hostSentUntil, clamped)
                }
            }
            "job.need" -> {
                if (job == null) return
                val from = (msg["from"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: return
                if (from < 0L) return
                val dur = job.track.info().durationSamples
                if (dur > 0L && from >= dur) return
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
            "host.state" -> {
                val busy = (msg["busy"] as? JsonPrimitive)?.booleanOrNull == true
                val depth = (msg["queue"] as? JsonPrimitive)?.intOrNull ?: 0
                xlog("offload: host.state busy=$busy queue=$depth")
                if (busy && job != null) {
                    job.retryAt = maxOf(job.retryAt, Platform.monoMs() + 1_500L)
                }
            }
        }
    }

    // ---- helpers --------------------------------------------------------------------------------------------------

    private fun Device.capFlag(name: String): Boolean =
        (caps[name] as? JsonPrimitive)?.booleanOrNull == true

    private fun Device.capDouble(name: String): Double =
        (caps[name] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: 0.0

    companion object {
        /**
         * The broker's one Focus host, iff it is online, the device is online too, it offers the role
         * (`gpu_host` + `host_available`), it is inside our network (`same_lan_hint`) and it is not this device.
         * Nothing else is ever tried: Focus only works inside the home network now.
         */
        fun pickBestHost(devices: List<Device>, host: HostInfo?, selfId: String?): Device? {
            if (host == null || !host.online) return null
            if (host.deviceId.isBlank() || host.deviceId == selfId) return null
            val d = devices.firstOrNull { it.deviceId == host.deviceId } ?: return null
            val gpu = (d.caps["gpu_host"] as? JsonPrimitive)?.booleanOrNull == true
            val available = (d.caps["host_available"] as? JsonPrimitive)?.booleanOrNull == true
            return d.takeIf { d.online && gpu && available && d.sameLanHint }
        }

        /** Wait before the next host attempt after [failures] failed ones in a row: 20 s, 1 min, then 5 min. */
        fun backoffMs(failures: Int): Long = BACKOFF_MS[failures.coerceIn(0, BACKOFF_MS.lastIndex)]

        private val BACKOFF_MS = longArrayOf(20_000L, 60_000L, 300_000L)

        /** Validates an incoming INST_PCM binary frame before decoding PCM samples. */
        fun validInstPcmFrame(f: XaFrame): Boolean =
            f.kind == XaFrame.KIND_INST_PCM && f.offset >= 0L && f.payload.isNotEmpty() && f.payload.size % 4 == 0

        fun applyInstPcm(track: AudioTrack, f: XaFrame): Boolean {
            if (!validInstPcmFrame(f)) return false
            var frames = f.payload.size / 4
            if (frames <= 0 || f.offset > Long.MAX_VALUE - frames) return false
            val dur = track.info().durationSamples
            if (dur > 0L) {
                if (f.offset >= dur) return false
                if (f.offset + frames > dur) frames = (dur - f.offset).toInt()
            }
            if (frames <= 0) return false
            val pcm = ShortArray(frames * 2)
            for (i in pcm.indices) {
                val lo = f.payload[2 * i].toInt() and 0xFF
                val hi = f.payload[2 * i + 1].toInt() and 0xFF
                pcm[i] = ((hi shl 8) or lo).toShort()
            }
            return track.instWrite(f.epoch, f.offset, pcm, frames, host = true)
        }

        /**
         * Changes whenever one of [pickBestHost]'s inputs changes, so a host that becomes usable resets the backoff.
         * `""` means there is no host at all.
         */
        fun hostSignature(devices: List<Device>, host: HostInfo?, selfId: String?): String {
            if (host == null) return ""
            val d = devices.firstOrNull { it.deviceId == host.deviceId }
            return listOf(
                host.deviceId,
                host.online,
                host.deviceId.isNotBlank() && host.deviceId != selfId,
                d?.online ?: false,
                (d?.caps?.get("gpu_host") as? JsonPrimitive)?.booleanOrNull == true,
                (d?.caps?.get("host_available") as? JsonPrimitive)?.booleanOrNull == true,
                d?.sameLanHint ?: false,
            ).joinToString("|")
        }

        const val TICK_MS = 100L
        const val IDLE_TICK_MS = 1_000L
        const val FOCUS_FADE_TAIL_MS = 1_300L
        const val WINDOW_MS = 500L
        const val WINDOW_STEP_SAMPLES = 24_000L  // 0.5 s at 48 kHz
        const val PRELOAD_LEAD_SAMPLES = 20L * OFFLOAD_SR
        const val PRELOAD_BUFFER_SAMPLES = 6L * OFFLOAD_SR
        const val HOST_BACKUP_LEAD_SAMPLES = 4L * OFFLOAD_SR
        const val HOST_BACKUP_RELEASE_SAMPLES = 7L * OFFLOAD_SR
        const val HOST_GAP_SAMPLES = 300L * OFFLOAD_SR / 1000L
        const val HOST_GAP_WINDOW_MS = 30_000L
        const val HOST_START_GRACE_MS = 2_500L // try the PC host before loading the phone NPU as backup
        const val HOST_GAP_GRACE_SAMPLES = 15L * OFFLOAD_SR
        const val NPU_SWITCH_BUFFER_SAMPLES = 3L * OFFLOAD_SR
        const val NPU_KEEP_BUFFER_SAMPLES = OFFLOAD_SR.toLong()
        const val LOW_BUFFER_LOG_INTERVAL_MS = 5_000L
        const val START_LEAD_SAMPLES = 48_000L  // 1.0 s
        // Include enough input past the requested window for a complete MDX inference block.
        const val AHEAD_SAMPLES = 6L * OFFLOAD_SR
        const val MAX_CLUSTER_SAMPLES = 120L * OFFLOAD_SR
        const val ICE_TIMEOUT_LAN_MS = 3_500L
        const val RETRY_MS = 8_000L
        const val CONNECT_WAIT_RETRY_MS = 1_000L
        const val MISSING_RETRY_MS = 200L
        const val IDLE_CLOSE_MS = 60_000L
        const val BUFFER_HIGH_WATER = 1024L * 1024L
        const val MAX_PAYLOAD = XaFrame.MAX_PAYLOAD
        const val MAX_FRAMES_PER_TICK = 64
    }
}
