package win.milmanart.xmusic.app

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.HostInfo
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.offload.IceCand
import win.milmanart.xmusic.offload.IceFilter
import win.milmanart.xmusic.offload.LinkState
import win.milmanart.xmusic.offload.RtcAnswerer
import win.milmanart.xmusic.offload.createRtcAnswerer
import win.milmanart.xmusic.offload.host.AnswererHostLink
import win.milmanart.xmusic.offload.host.FocusHostCore
import win.milmanart.xmusic.offload.host.HostSeparator
import win.milmanart.xmusic.offload.host.XcoreHostSourceFactory
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.ui.FocusHostUi
import win.milmanart.xmusic.xlog
import kotlin.math.round

/**
 * The pure parts of the host caps (spec B4/B4-5): kept free of Android types so `:androidApp:testDebugUnitTest` can
 * pin them down.
 */
internal object FocusHostCaps {
    /** `host_load` as the broker wants it: 0..1 rounded to 0.05. */
    fun roundLoad(load: Double): Double = round(load.coerceIn(0.0, 1.0) * 20.0) / 20.0

    /** The host can take work only while switched on, with a model (or the QA mock) and without being saturated. */
    fun available(enabled: Boolean, modelReady: Boolean, mock: Boolean, load: Double): Boolean =
        enabled && (modelReady || mock) && load < 0.9
}

/** Live host readiness facts published to the capability mapping (service foreground, RTC wiring, saturation). */
internal data class HostReadiness(
    val serviceReady: Boolean = false,
    val rtcReady: Boolean = false,
    val busy: Boolean = false,
)

/**
 * The phone as the account's one Focus host (spec B4): owns the host core, the answering sessions, the broker caps
 * and the role transitions. One per app; [start] is idempotent and is called when the activity first appears.
 *
 * Never logs SDP, ICE candidates or audio bytes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FocusHostController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val connectProvider: () -> ConnectClient?,
    private val playerProvider: () -> Player?,
    private val prefs: Prefs,
    private val localFocus: LocalFocusEngine,
) {
    /** Every mutable controller field (above all the answerer map) lives on this one lane. */
    private val lane = CoroutineScope(scope.coroutineContext + Dispatchers.Default.limitedParallelism(1))

    private val core = FocusHostCore(
        scope = scope,
        sourceFactory = XcoreHostSourceFactory,
        separator = LocalFocusSeparator(localFocus),
        clock = { Platform.monoMs() },
        log = { xlog("focusHost: $it") },
    )

    /** Drives the wake/Wi-Fi locks of [FocusHostService]. */
    val jobsActive: StateFlow<Int> = core.jobsActive

    private val _enabled = MutableStateFlow(prefs.get(PREF) == "1")
    private val _ui = MutableStateFlow(FocusHostUi(enabled = prefs.get(PREF) == "1"))
    /** What the settings card shows. */
    val ui: StateFlow<FocusHostUi> = _ui.asStateFlow()

    // Android always wires createRtcAnswerer(); a real creation failure flips this off until an explicit enable.
    private val _readiness = MutableStateFlow(HostReadiness(serviceReady = false, rtcReady = true, busy = false))
    internal val readiness: StateFlow<HostReadiness> = _readiness.asStateFlow()

    private val answerers = LinkedHashMap<String, Peer>()
    /** Remote candidates that arrive while their offer is still being answered (applied right after). */
    private val pendingIce = HashMap<String, MutableList<PendingIce>>()

    private data class PendingIce(
        val from: String,
        val candidate: String,
        val mid: String?,
        val index: Int,
    )
    private val pendingFrom = HashMap<String, String>()
    private val offerGens = HashMap<String, Long>()
    private var controllerGen = 0L
    private var started = false
    private var capsJob: Job? = null
    private val bindLock = Any()
    private var uiCollector: Job? = null
    private val signalling = ConnectBindingSlot<ConnectClient>(
        caps = { capsJson() },
        onRelease = { host -> lane.launch { onHostRelease(host) } },
        onRtc = { msg -> lane.launch { onRtcHost(msg) } },
        attach = { client, caps, release, rtc ->
            client.capsProvider = caps
            client.onHostRelease = release
            client.onRtcHost = rtc
        },
        detach = { client, caps, release, rtc ->
            runCatching { if (client.onHostRelease === release) client.onHostRelease = null }
            runCatching { if (client.onRtcHost === rtc) client.onRtcHost = null }
            runCatching { if (client.capsProvider === caps) client.capsProvider = { buildJsonObject { } } }
        },
    )

    @Volatile private var servicePending = false
    @Volatile private var lastCapsSignature = ""
    @Volatile private var lastPlaybackOk: Boolean? = null

    private class Peer(
        val sid: String,
        val from: String,
        val answerer: RtcAnswerer,
        val iceJob: Job,
        val stateJob: Job,
    )

    /**
     * Rebind caps and RTC signalling handlers whenever the Connect client is replaced (A -> B -> A). Safe to call
     * before [start] (installs the caps provider before the new client greets the broker) and after it.
     */
    internal fun rebindConnect(client: ConnectClient? = connectProvider()) {
        val c = client ?: return
        val changed = signalling.bind(c)
        var previousCollector: Job? = null
        if (!changed) {
            synchronized(bindLock) {
                previousCollector = null
                if (started && uiCollector == null) {
                    uiCollector = lane.launch { c.ui.collect { refreshUi() } }
                }
            }
        } else {
            synchronized(bindLock) {
                previousCollector = uiCollector
                uiCollector = null
                lastCapsSignature = ""
                if (started) uiCollector = lane.launch { c.ui.collect { refreshUi() } }
            }
        }
        previousCollector?.cancel()
        if (changed && started) {
            lane.launch {
                refreshUi()
                updateAvailabilityAndCaps()
                // A replacement client connected while already enabled needs its caps refreshed on the new link.
                if (_enabled.value) c.updateCaps(hostTakeover = false)
            }
        }
    }

    /** Idempotent app start: install the caps, route signalling and (with the pref on) re-claim without a takeover. */
    fun start() {
        if (started) {
            rebindConnect(connectProvider())
            return
        }
        started = true
        localFocus.probeNpu()
        rebindConnect(connectProvider())
        lane.launch { localFocus.npuAvailableFlow.collect { refreshUi(); updateAvailabilityAndCaps() } }
        lane.launch {
            localFocus.runtime.collect {
                refreshUi()
                updateBusy()
                updateAvailabilityAndCaps()
            }
        }
        lane.launch { localFocus.moduleChoice.collect { refreshUi(); updateAvailabilityAndCaps() } }
        playerProvider()?.let { p ->
            lane.launch {
                p.ui.map { it.audioDeviceError }.distinctUntilChanged().collect { error ->
                    val ok = error == null
                    val prev = lastPlaybackOk
                    lastPlaybackOk = ok
                    if ((prev == null && !ok) || (prev != null && prev != ok)) {
                        val connect = connectProvider() ?: return@collect
                        lastCapsSignature = capsJson().toString()
                        connect.updateCaps(hostTakeover = false)
                    }
                }
            }
        }
        capsJob = lane.launch {
            while (isActive) {
                delay(CAPS_REFRESH_MS)
                refreshCaps()
            }
        }
        refreshUi()
        updateBusy()
        if (prefs.get(PREF) == "1") {
            // A stale setting must not steal the role: gpu_host=true without host_takeover (the broker releases us).
            applyEnable(byUser = false)
        }
    }

    /** The user flipped the switch on (or `focus_host=1` in a debug intent): ask the broker for the role. */
    fun enable(byUser: Boolean) = lane.launch { applyEnable(byUser) }

    private fun applyEnable(byUser: Boolean) {
        prefs.put(PREF, "1")
        _enabled.value = true
        if (byUser) updateReadiness { it.copy(rtcReady = true) }
        servicePending = false
        updateReadiness { it.copy(serviceReady = false, busy = core.load() >= BUSY_LOAD) }
        localFocus.setHostEnabled(true)
        updateAvailability()
        startService()
        connectProvider()?.updateCaps(hostTakeover = byUser)
        lastCapsSignature = capsJson().toString()
        refreshUi()
        xlog("focusHost: enabled (${if (byUser) "takeover" else "start"})")
    }

    /** User off, notification button, or the broker moved the role elsewhere. */
    fun disable(byUser: Boolean) = lane.launch { applyDisable(byUser) }

    private fun applyDisable(byUser: Boolean) {
        val wasEnabled = _enabled.value
        controllerGen++
        prefs.put(PREF, null)
        _enabled.value = false
        servicePending = false
        updateReadiness { it.copy(serviceReady = false) }
        localFocus.setHostEnabled(false)
        core.closeAll()
        closeAnswerers()
        stopService()
        updateAvailability()
        if (wasEnabled || byUser) {
            connectProvider()?.updateCaps(hostTakeover = false)
            lastCapsSignature = capsJson().toString()
        }
        refreshUi()
        xlog("focusHost: disabled")
    }

    /** Whether hosting is switched on (the service stops itself after a sticky restart when it is not). */
    val isEnabled: Boolean get() = _enabled.value

    /** MainActivity.onResume: a foreground start refused in the background gets its second chance here. */
    fun onForeground() {
        if (_enabled.value && servicePending) {
            servicePending = false
            updateReadiness { it.copy(serviceReady = false) }
            startService()
            lane.launch { updateAvailabilityAndCaps() }
        }
    }

    /** Called by [FocusHostService] on successful startForeground and on destruction. */
    internal fun markForeground(active: Boolean) {
        if (active) servicePending = false
        updateReadiness { it.copy(serviceReady = active) }
        lane.launch {
            updateAvailabilityAndCaps()
            refreshUi()
        }
    }

    private fun updateReadiness(transform: (HostReadiness) -> HostReadiness) {
        val prev = _readiness.value
        val next = transform(prev)
        if (next != prev) _readiness.value = next
    }

    private fun updateBusy(load: Double = core.load()) {
        val busy = load >= BUSY_LOAD
        updateReadiness { it.copy(busy = busy) }
    }

    private fun hostAvailable(): Boolean {
        val r = _readiness.value
        val mock = localFocus.focusHostMock
        val moduleUsable = localFocus.moduleEnabledForHost || mock
        return FocusHostCaps.available(
            enabled = _enabled.value && r.serviceReady && r.rtcReady && moduleUsable,
            modelReady = localFocus.hostModelReady,
            mock = mock,
            load = core.load(),
        )
    }

    private fun updateAvailability() {
        core.setAvailable(hostAvailable())
    }

    private fun updateAvailabilityAndCaps() {
        updateAvailability()
        if (!_enabled.value) return
        val connect = connectProvider() ?: return
        val signature = capsJson().toString()
        if (signature != lastCapsSignature) {
            lastCapsSignature = signature
            connect.updateCaps(hostTakeover = false)
        }
    }

    /** Called by [FocusHostService] when the notification's «Выключить» action is tapped. */
    fun disableFromNotification() = disable(byUser = true)

    // ---- role and caps -------------------------------------------------------------------------------------------

    private fun onHostRelease(host: HostInfo?) {
        if (!_enabled.value) return
        applyDisable(byUser = false)
        val name = host?.name?.takeIf { it.isNotBlank() } ?: tr("другое устройство", "another device")
        playerProvider()?.showToast(
            tr("Хост Фокуса теперь «$name», здесь он выключен", "The Focus host is now \"$name\"; it is off here"),
        )
        xlog("focusHost: role moved to another device")
    }

    private fun capsJson(): JsonObject {
        val enabled = _enabled.value
        val load = core.load()
        return buildJsonObject {
            put("playback", playerProvider()?.ui?.value?.audioDeviceError == null)
            put("gpu_host", enabled)
            put("host_available", hostAvailable())
            put("host_load", FocusHostCaps.roundLoad(load))
            put("npu", localFocus.npuAvailable)
        }
    }

    /** Every 5 s while enabled: a fresh `device.update` only when something the broker sees actually changed. */
    private fun refreshCaps() {
        updateBusy()
        if (!_enabled.value) {
            updateAvailability()
            return
        }
        updateAvailability()
        val c = connectProvider() ?: return
        val signature = capsJson().toString()
        if (signature != lastCapsSignature) {
            lastCapsSignature = signature
            c.updateCaps(hostTakeover = false)
        }
    }

    private fun refreshUi() {
        val c = connectProvider()?.ui?.value
        val self = c?.deviceId
        val other = c?.host
            ?.takeIf { it.deviceId.isNotBlank() && it.deviceId != self }
            ?.name
            ?.takeIf { it.isNotBlank() }
        _ui.value = FocusHostUi(
            supported = localFocus.npuAvailable,
            enabled = _enabled.value,
            otherHostName = other,
        )
    }

    // ---- answering sessions ---------------------------------------------------------------------------------------

    private suspend fun onRtcHost(msg: JsonObject) {
        if (!_enabled.value) return
        val t = msg.str("t") ?: return
        val sid = msg.str("sid") ?: return
        when (t) {
            "rtc.offer" -> {
                val from = msg.str("from") ?: return
                val sdp = msg.str("sdp") ?: return
                answerOffer(from, sid, sdp)
            }
            "rtc.ice" -> {
                val candidate = msg.str("candidate") ?: ""
                // The end-of-candidates marker and anything but a `typ host` candidate never reaches libwebrtc.
                if (candidate.isBlank() || !IceFilter.isHostCandidate(candidate)) return
                val mid = msg.str("sdp_mid")
                val index = msg.str("sdp_mline_index")?.toIntOrNull() ?: 0
                val sender = msg.str("from") ?: return
                val peer = answerers[sid]
                if (peer == null) {
                    // The client trickles right after its offer; the answer may still be in the making.
                    if (pendingFrom[sid] != sender) return
                    val queue = pendingIce[sid] ?: return
                    if (queue.size < MAX_PENDING_ICE) queue.add(PendingIce(sender, candidate, mid, index))
                    return
                }
                if (peer.from != sender) return
                peer.answerer.addRemoteIce(candidate, mid, index)
            }
            "rtc.close" -> {
                // Only the client that owns the session may close it.
                val sender = msg.str("from") ?: return
                if (pendingFrom[sid] == sender) {
                    offerGens.remove(sid)
                    pendingFrom.remove(sid)
                    pendingIce.remove(sid)
                }
                if (answerers[sid]?.from == sender) detach(sid)
            }
            "error" -> {
                // Errors come from the broker itself; a peer cannot send t=error (and must not close others' peers).
                if (msg.str("from") == null && answerers.containsKey(sid)) detach(sid)
            }
        }
    }

    private suspend fun answerOffer(from: String, sid: String, sdp: String) {
        // The same sid is a retry: replace it. At most MAX_PEERS sessions (active + pending); the oldest makes room.
        val existingPending = pendingFrom[sid]
        if (existingPending != null && existingPending != from) {
            xlog("focusHost: ignoring offer for pending sid ${sid.take(12)} from different peer")
            return
        }
        detach(sid)
        while (answerers.size + pendingFrom.size >= MAX_PEERS) {
            val oldest = answerers.keys.firstOrNull() ?: break
            detach(oldest)
        }
        if (answerers.size + pendingFrom.size >= MAX_PEERS) {
            xlog("focusHost: peer limit reached")
            return
        }
        val myGen = ++controllerGen
        offerGens[sid] = myGen
        pendingFrom[sid] = from
        pendingIce[sid] = mutableListOf()
        val answerer = try {
            createRtcAnswerer()
        } catch (e: CancellationException) {
            pendingFrom.remove(sid)
            pendingIce.remove(sid)
            offerGens.remove(sid)
            throw e
        } catch (t: Throwable) {
            pendingFrom.remove(sid)
            pendingIce.remove(sid)
            offerGens.remove(sid)
            updateReadiness { it.copy(rtcReady = false) }
            lane.launch { updateAvailabilityAndCaps() }
            xlog("focusHost: answerer unavailable (${t::class.simpleName})")
            return
        }
        val answer = try {
            answerer.accept(sdp)
        } catch (e: CancellationException) {
            pendingFrom.remove(sid)
            pendingIce.remove(sid)
            offerGens.remove(sid)
            answerer.close()
            throw e
        } catch (t: Throwable) {
            pendingFrom.remove(sid)
            pendingIce.remove(sid)
            offerGens.remove(sid)
            answerer.close()
            xlog("focusHost: offer failed (${t::class.simpleName})")
            return
        }
        pendingFrom.remove(sid)
        if (offerGens[sid] != myGen || !_enabled.value) {
            pendingIce.remove(sid)
            answerer.close()
            return
        }
        // The remote description is set now: candidates that came early from the same peer can be applied.
        pendingIce.remove(sid)?.forEach { p ->
            if (p.from == from) answerer.addRemoteIce(p.candidate, p.mid, p.index)
        }
        val connect = connectProvider()
        if (connect == null || !_enabled.value || offerGens[sid] != myGen) {
            offerGens.remove(sid)
            answerer.close()
            return
        }
        val answered = runCatching {
            connect.sendRtc("rtc.answer", from, sid, buildJsonObject { put("sdp", answer) })
        }.isSuccess
        if (!answered || offerGens[sid] != myGen || !_enabled.value) {
            // The broker socket is gone or superseded: there is no one to answer, so no peer is kept.
            offerGens.remove(sid)
            answerer.close()
            return
        }
        // Local candidates: `typ host` only, then the empty end-of-candidates; never logged.
        val iceJob = lane.launch {
            try {
                answerer.localIce.collect { candidate -> sendIce(connect, from, sid, candidate) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                xlog("focusHost: ICE signalling failed (${t::class.simpleName})")
            }
        }
        val stateJob = lane.launch {
            answerer.state.collect { state ->
                if (state == LinkState.FAILED || state == LinkState.CLOSED) detach(sid)
            }
        }
        core.attach(from, sid, AnswererHostLink(answerer))
        answerers[sid] = Peer(sid, from, answerer, iceJob, stateJob)
        xlog("focusHost: answered ${sid.take(12)}")
    }

    private suspend fun sendIce(connect: ConnectClient, to: String, sid: String, candidate: IceCand?) {
        if (candidate != null && candidate.candidate.isNotBlank() && !IceFilter.isHostCandidate(candidate.candidate)) return
        runCatching {
            connect.sendRtc(
                "rtc.ice",
                to,
                sid,
                buildJsonObject {
                    put("candidate", candidate?.candidate ?: "")
                    put("sdp_mid", candidate?.sdpMid ?: "0")
                    put("sdp_mline_index", candidate?.sdpMLineIndex ?: 0)
                },
            )
        }
    }

    private fun detach(sid: String) {
        offerGens.remove(sid)
        pendingFrom.remove(sid)
        pendingIce.remove(sid)
        val peer = answerers.remove(sid) ?: return
        peer.iceJob.cancel()
        peer.stateJob.cancel()
        core.detach(sid)
        runCatching { peer.answerer.close() }
    }

    private fun closeAnswerers() {
        controllerGen++
        pendingFrom.clear()
        pendingIce.clear()
        offerGens.clear()
        for (sid in answerers.keys.toList()) detach(sid)
    }

    // ---- the foreground service -----------------------------------------------------------------------------------

    private fun startService() {
        updateReadiness { it.copy(serviceReady = false) }
        try {
            FocusHostService.start(context)
            servicePending = false
        } catch (t: Exception) {
            // Android 12+ may refuse a background start (ForegroundServiceStartNotAllowedException); onResume retries.
            servicePending = true
            updateReadiness { it.copy(serviceReady = false) }
            xlog("focusHost: foreground start deferred (${t::class.simpleName})")
        }
    }

    /** The service was started but Android refused startForeground inside it: onResume tries again. */
    fun markServicePending() {
        servicePending = true
        updateReadiness { it.copy(serviceReady = false) }
        lane.launch { updateAvailabilityAndCaps() }
    }

    private fun stopService() {
        servicePending = false
        updateReadiness { it.copy(serviceReady = false) }
        runCatching { context.stopService(Intent(context, FocusHostService::class.java)) }
    }

    private fun JsonObject.str(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.contentOrNull
            ?.takeIf { it.isNotEmpty() }

    private companion object {
        const val PREF = "focus.host"
        const val CAPS_REFRESH_MS = 5_000L
        const val MAX_PEERS = 4
        const val MAX_PENDING_ICE = 32
        const val BUSY_LOAD = 0.9
    }
}

/** The one NPU, shared with local playback through [LocalFocusEngine]. */
private class LocalFocusSeparator(private val engine: LocalFocusEngine) : HostSeparator {
    override val model: String = "inst_hq_4"
    override val device: String get() = engine.hostDevice

    override suspend fun separate(window: ShortArray, out: ShortArray, ahead: () -> Long): Boolean =
        engine.separateForHost(window, out, ahead)
}
