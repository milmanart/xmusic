package win.milmanart.xmusic.app

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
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
import win.milmanart.xmusic.connect.ConnectUi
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
    val rtcReady: Boolean = true,
    val busy: Boolean = false,
)

/** Local Focus operations the host controller needs; production wraps [LocalFocusEngine], tests use a fake. */
internal interface FocusHostLocalBridge {
    val npuAvailableFlow: StateFlow<Boolean?>
    val runtime: StateFlow<FocusRuntime>
    val moduleChoice: StateFlow<String?>
    val focusHostMock: Boolean
    val moduleEnabledForHost: Boolean
    val hostModelReady: Boolean
    val npuAvailable: Boolean
    val hostDevice: String
    fun probeNpu()
    fun setHostEnabled(on: Boolean)
    suspend fun separateForHost(window: ShortArray, out: ShortArray, ahead: () -> Long): Boolean
}

private class LocalFocusEngineBridge(private val engine: LocalFocusEngine) : FocusHostLocalBridge {
    override val npuAvailableFlow: StateFlow<Boolean?> get() = engine.npuAvailableFlow
    override val runtime: StateFlow<FocusRuntime> get() = engine.runtime
    override val moduleChoice: StateFlow<String?> get() = engine.moduleChoice
    override val focusHostMock: Boolean get() = engine.focusHostMock
    override val moduleEnabledForHost: Boolean get() = engine.moduleEnabledForHost
    override val hostModelReady: Boolean get() = engine.hostModelReady
    override val npuAvailable: Boolean get() = engine.npuAvailable
    override val hostDevice: String get() = engine.hostDevice
    override fun probeNpu() = engine.probeNpu()
    override fun setHostEnabled(on: Boolean) = engine.setHostEnabled(on)
    override suspend fun separateForHost(window: ShortArray, out: ShortArray, ahead: () -> Long): Boolean =
        engine.separateForHost(window, out, ahead)
}

/** One bound Connect client/endpoint; callbacks capture this binding and the session ticket it observed. */
internal interface FocusHostEndpoint {
    /** Stable identity compared against [connectProvider] replacements. */
    val identity: Any
    val ui: StateFlow<ConnectUi>
    val ticket: Any?
    /** Session ticket changes (null on sign-out/offline, a new ticket on reauthentication/reconnect). */
    val sessionFlow: Flow<Any?>
    fun isCurrent(ticket: Any?): Boolean
    fun updateCaps(hostTakeover: Boolean)
    suspend fun sendRtcScoped(ticket: Any, t: String, to: String, sid: String, extra: JsonObject)
    fun installCallbacks(caps: () -> JsonObject, release: (HostInfo?) -> Unit, rtc: (JsonObject) -> Unit)
    fun detachCallbacks(caps: () -> JsonObject, release: (HostInfo?) -> Unit, rtc: (JsonObject) -> Unit)
}

private class ConnectClientEndpoint(private val client: ConnectClient) : FocusHostEndpoint {
    override val identity: Any get() = client
    override val ui: StateFlow<ConnectUi> get() = client.ui
    override val ticket: Any? get() = runCatching { client.syncSession.value }.getOrNull()
    override val sessionFlow: Flow<Any?> get() = client.syncSession
    override fun isCurrent(ticket: Any?): Boolean =
        ticket is ConnectClient.SyncSession && client.isCurrent(ticket)
    override fun updateCaps(hostTakeover: Boolean) = client.updateCaps(hostTakeover)
    override suspend fun sendRtcScoped(ticket: Any, t: String, to: String, sid: String, extra: JsonObject) {
        val session = ticket as? ConnectClient.SyncSession
            ?: throw IllegalStateException("RTC send requires the bound session ticket")
        client.sendRtcScoped(session, t, to, sid, extra)
    }
    override fun installCallbacks(
        caps: () -> JsonObject,
        release: (HostInfo?) -> Unit,
        rtc: (JsonObject) -> Unit,
    ) {
        client.capsProvider = caps
        client.onHostRelease = release
        client.onRtcHost = rtc
    }
    override fun detachCallbacks(
        caps: () -> JsonObject,
        release: (HostInfo?) -> Unit,
        rtc: (JsonObject) -> Unit,
    ) {
        runCatching { if (client.onHostRelease === release) client.onHostRelease = null }
        runCatching { if (client.onRtcHost === rtc) client.onRtcHost = null }
        runCatching { if (client.capsProvider === caps) client.capsProvider = { buildJsonObject { } } }
    }
}

/**
 * The phone as the account's one Focus host (spec B4): owns the host core, the answering sessions, the broker caps
 * and the role transitions. One per app; [start] is idempotent and is called when the activity first appears.
 *
 * Never logs SDP, ICE candidates or audio bytes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FocusHostController private constructor(
    private val scope: CoroutineScope,
    private val endpointProvider: () -> FocusHostEndpoint?,
    private val clientProvider: (() -> ConnectClient?)?,
    private val playerProvider: () -> Player?,
    private val prefs: Prefs,
    private val localFocus: FocusHostLocalBridge,
    private val answererFactory: () -> RtcAnswerer?,
    private val log: (String) -> Unit,
    private val startServiceAction: () -> Unit,
    private val stopServiceAction: () -> Unit,
) {
    constructor(
        context: Context,
        scope: CoroutineScope,
        connectProvider: () -> ConnectClient?,
        playerProvider: () -> Player?,
        prefs: Prefs,
        localFocus: LocalFocusEngine,
    ) : this(
        scope = scope,
        endpointProvider = { connectProvider()?.let(::ConnectClientEndpoint) },
        clientProvider = connectProvider,
        playerProvider = playerProvider,
        prefs = prefs,
        localFocus = LocalFocusEngineBridge(localFocus),
        answererFactory = { runCatching { createRtcAnswerer() }.getOrNull() },
        log = { message -> xlog(message) },
        startServiceAction = { FocusHostService.start(context) },
        stopServiceAction = { runCatching { context.stopService(Intent(context, FocusHostService::class.java)) } },
    )

    internal constructor(
        scope: CoroutineScope,
        prefs: Prefs,
        localFocus: FocusHostLocalBridge,
        endpointProvider: () -> FocusHostEndpoint?,
        answererFactory: () -> RtcAnswerer?,
        playerProvider: () -> Player? = { null },
        log: (String) -> Unit = {},
        startServiceAction: () -> Unit = {},
        stopServiceAction: () -> Unit = {},
    ) : this(
        scope = scope,
        endpointProvider = endpointProvider,
        clientProvider = null,
        playerProvider = playerProvider,
        prefs = prefs,
        localFocus = localFocus,
        answererFactory = answererFactory,
        log = log,
        startServiceAction = startServiceAction,
        stopServiceAction = stopServiceAction,
    )

    /** Every mutable controller field (above all the answerer map) is guarded by [lock]. */
    private val lock = Any()
    private val lane = CoroutineScope(scope.coroutineContext + Dispatchers.Default.limitedParallelism(1))

    private val core = FocusHostCore(
        scope = scope,
        sourceFactory = XcoreHostSourceFactory,
        separator = LocalFocusSeparator(localFocus),
        clock = { Platform.monoMs() },
        log = { log("focusHost: $it") },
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
    private val pendingAnswerers = HashMap<String, RtcAnswerer>()
    private val pendingFrom = LinkedHashMap<String, String>()
    private val offerGens = HashMap<String, Long>()
    private val offerAuth = HashMap<String, OfferAuth>()
    private val offerJobs = HashMap<String, Job>()
    private var controllerGen = 0L
    private var started = false
    private var capsJob: Job? = null
    private var uiCollector: Job? = null
    private var bound: BoundEndpoint? = null
    private var bindingGen = 0L
    private val capsHandler: () -> JsonObject = { capsJson() }

    /** Deterministic test barriers for stale callback completion. */
    internal var onRtcFinishedForTest: (() -> Unit)? = null
    internal var onReleaseFinishedForTest: (() -> Unit)? = null
    /** Per-message completion seam (never set in production). */
    internal var onRtcMessageFinishedForTest: ((t: String, sid: String) -> Unit)? = null
    /** Test seams around the actual scoped RTC send admission boundary (never set in production). */
    internal var beforeRtcSendAdmissionForTest: (suspend (t: String, sid: String) -> Unit)? = null
    internal var afterRtcSendSettledForTest: ((t: String, sid: String, sent: Boolean) -> Unit)? = null
    /** Test seams around the endpoint session-ticket collector observation (never set in production). */
    internal var beforeTicketObservationForTest: (suspend (ticket: Any?) -> Unit)? = null
    internal var afterTicketObservationForTest: ((ticket: Any?) -> Unit)? = null

    internal fun pendingOffersForTest(): Int = synchronized(lock) { pendingFrom.size }

    private data class PendingIce(
        val from: String,
        val candidate: String,
        val mid: String?,
        val index: Int,
    )

    private class Peer(
        val sid: String,
        val from: String,
        val answerer: RtcAnswerer,
        val iceJob: Job,
        val stateJob: Job,
        val endpoint: FocusHostEndpoint,
        val ticket: Any,
        val bindingGen: Long,
    )

    private class OfferAuth(
        val endpoint: FocusHostEndpoint,
        val ticket: Any,
        val bindingGen: Long,
    )

    private class BoundEndpoint(
        val endpoint: FocusHostEndpoint,
        val gen: Long,
        val rtcHandler: (JsonObject) -> Unit,
        val releaseHandler: (HostInfo?) -> Unit,
        var ticket: Any?,
        var sessionJob: Job? = null,
    )

    @Volatile private var servicePending = false
    @Volatile private var lastCapsSignature = ""
    @Volatile private var lastPlaybackOk: Boolean? = null

    /**
     * Rebind caps and RTC signalling handlers whenever the Connect client is replaced (A -> B -> A). Safe to call
     * before [start] (installs the caps provider before the new client greets the broker) and after it.
     */
    internal fun rebindConnect(client: ConnectClient? = clientProvider?.invoke()) {
        val c = client ?: return
        rebindEndpoint(ConnectClientEndpoint(c))
    }

    internal fun rebindEndpoint(endpoint: FocusHostEndpoint?) {
        val c = endpoint ?: return
        var changed = false
        var previousCollector: Job? = null
        synchronized(lock) {
            val old = bound
            if (old != null && old.endpoint.identity === c.identity) {
                if (started && uiCollector == null) {
                    uiCollector = lane.launch { c.ui.collect { refreshUi() } }
                }
            } else {
                changed = true
                if (old != null) {
                    old.sessionJob?.cancel()
                    old.sessionJob = null
                    old.endpoint.detachCallbacks(capsHandler, old.releaseHandler, old.rtcHandler)
                }
                val gen = ++bindingGen
                val initialTicket = runCatching { c.ticket }.getOrNull()
                val rtcHandler: (JsonObject) -> Unit = { msg ->
                    val ticket = runCatching { c.ticket }.getOrNull()
                    lane.launch { onRtcHostForBinding(msg, c, ticket, gen) }
                }
                val releaseHandler: (HostInfo?) -> Unit = { host ->
                    val ticket = runCatching { c.ticket }.getOrNull()
                    lane.launch { onHostReleaseForBinding(host, c, ticket, gen) }
                }
                val endpointBound = BoundEndpoint(c, gen, rtcHandler, releaseHandler, initialTicket)
                bound = endpointBound
                c.installCallbacks(capsHandler, releaseHandler, rtcHandler)
                // Rebinding replaces the signalling owner: old offers, peers and ICE work must never survive it.
                invalidateSignallingLocked()
                val sessionJob = lane.launch(start = CoroutineStart.LAZY) {
                    try {
                        c.sessionFlow.collect { ticket -> onEndpointTicketChanged(endpointBound, ticket) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        // A closed/broken client ends its own ticket flow; teardown handles the rest.
                    }
                }
                endpointBound.sessionJob = sessionJob
                sessionJob.start()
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
            rebindEndpoint(endpointProvider())
            return
        }
        started = true
        localFocus.probeNpu()
        rebindEndpoint(endpointProvider())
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
                        val connect = endpointProvider() ?: return@collect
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
        synchronized(lock) { _enabled.value = true }
        if (byUser) updateReadiness { it.copy(rtcReady = true) }
        servicePending = false
        updateReadiness { it.copy(serviceReady = false, busy = core.load() >= BUSY_LOAD) }
        localFocus.setHostEnabled(true)
        updateAvailability()
        startService()
        endpointProvider()?.updateCaps(hostTakeover = byUser)
        lastCapsSignature = capsJson().toString()
        refreshUi()
        log("focusHost: enabled (${if (byUser) "takeover" else "start"})")
    }

    /** User off, notification button, or the broker moved the role elsewhere. */
    fun disable(byUser: Boolean) = lane.launch { applyDisable(byUser) }

    private fun applyDisable(byUser: Boolean, guard: (() -> Boolean)? = null): Boolean {
        var wasEnabled = false
        synchronized(lock) {
            if (guard != null && !guard()) return false
            wasEnabled = _enabled.value
            invalidateSignallingLocked()
            _enabled.value = false
        }
        prefs.put(PREF, null)
        servicePending = false
        updateReadiness { it.copy(serviceReady = false) }
        localFocus.setHostEnabled(false)
        core.closeAll()
        stopService()
        updateAvailability()
        if (wasEnabled || byUser) {
            endpointProvider()?.updateCaps(hostTakeover = false)
            lastCapsSignature = capsJson().toString()
        }
        refreshUi()
        log("focusHost: disabled")
        return true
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
        val connect = endpointProvider() ?: return
        val signature = capsJson().toString()
        if (signature != lastCapsSignature) {
            lastCapsSignature = signature
            connect.updateCaps(hostTakeover = false)
        }
    }

    /** Called by [FocusHostService] when the notification's «Выключить» action is tapped. */
    fun disableFromNotification() = disable(byUser = true)

    // ---- role and caps -------------------------------------------------------------------------------------------

    private fun onHostReleaseForBinding(
        host: HostInfo?,
        endpoint: FocusHostEndpoint,
        ticket: Any?,
        bindingGen: Long,
    ) {
        try {
            val applied = applyDisable(byUser = false, guard = {
                _enabled.value && isBindingValidLocked(endpoint, ticket, bindingGen)
            })
            if (!applied) return
            val name = host?.name?.takeIf { it.isNotBlank() } ?: tr("другое устройство", "another device")
            playerProvider()?.showToast(
                tr("Хост Фокуса теперь «$name», здесь он выключен", "The Focus host is now \"$name\"; it is off here"),
            )
            log("focusHost: role moved to another device")
        } finally {
            onReleaseFinishedForTest?.invoke()
        }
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
        val c = endpointProvider() ?: return
        val signature = capsJson().toString()
        if (signature != lastCapsSignature) {
            lastCapsSignature = signature
            c.updateCaps(hostTakeover = false)
        }
    }

    private fun refreshUi() {
        val c = endpointProvider()?.ui?.value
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

    private fun isBindingValidLocked(
        endpoint: FocusHostEndpoint,
        ticket: Any?,
        bindingGen: Long,
    ): Boolean {
        val current = bound ?: return false
        if (current.endpoint.identity !== endpoint.identity || current.gen != bindingGen) return false
        if (ticket == null || endpoint.ticket !== ticket) return false
        return endpoint.isCurrent(ticket)
    }

    private fun isMessageOwnerLocked(
        endpoint: FocusHostEndpoint,
        ticket: Any?,
        bindingGen: Long,
    ): Boolean = _enabled.value && isBindingValidLocked(endpoint, ticket, bindingGen)

    private fun isPeerAuthorizedLocked(peer: Peer): Boolean =
        _enabled.value && isBindingValidLocked(peer.endpoint, peer.ticket, peer.bindingGen)

    private fun isPeerAuthorized(sid: String, peer: Peer): Boolean = synchronized(lock) {
        answerers[sid] === peer && isPeerAuthorizedLocked(peer)
    }

    private fun isPeerMessageOwnerLocked(
        peer: Peer,
        endpoint: FocusHostEndpoint,
        ticket: Any?,
        bindingGen: Long,
    ): Boolean {
        if (ticket == null) return false
        if (peer.endpoint.identity !== endpoint.identity) return false
        if (peer.ticket !== ticket || peer.bindingGen != bindingGen) return false
        return isPeerAuthorizedLocked(peer)
    }

    private fun isOfferMessageOwnerLocked(
        sid: String,
        sender: String,
        endpoint: FocusHostEndpoint,
        ticket: Any?,
        bindingGen: Long,
    ): Boolean {
        if (ticket == null || !offerGens.containsKey(sid) || pendingFrom[sid] != sender) return false
        val owner = offerAuth[sid] ?: return false
        if (owner.endpoint.identity !== endpoint.identity) return false
        if (owner.ticket !== ticket || owner.bindingGen != bindingGen) return false
        return isBindingValidLocked(endpoint, ticket, bindingGen)
    }

    private fun isOfferCurrentLocked(
        sid: String,
        from: String,
        myGen: Long,
        endpoint: FocusHostEndpoint,
        ticket: Any?,
        bindingGen: Long,
    ): Boolean {
        if (!_enabled.value || offerGens[sid] != myGen || pendingFrom[sid] != from) return false
        val owner = offerAuth[sid] ?: return false
        if (owner.endpoint.identity !== endpoint.identity || owner.ticket !== ticket || owner.bindingGen != bindingGen) {
            return false
        }
        return isBindingValidLocked(endpoint, ticket, bindingGen)
    }

    private fun isPendingOfferBrokerOwnerLocked(
        sid: String,
        endpoint: FocusHostEndpoint,
        ticket: Any?,
        bindingGen: Long,
    ): Boolean {
        if (ticket == null || !offerGens.containsKey(sid)) return false
        val owner = offerAuth[sid] ?: return false
        if (owner.endpoint.identity !== endpoint.identity) return false
        if (owner.ticket !== ticket || owner.bindingGen != bindingGen) return false
        return isBindingValidLocked(endpoint, ticket, bindingGen)
    }

    private fun isAnswerAuthorizedLocked(
        sid: String,
        myGen: Long,
        endpoint: FocusHostEndpoint,
        ticket: Any?,
        bindingGen: Long,
    ): Boolean {
        if (!_enabled.value || offerGens[sid] != myGen) return false
        val owner = offerAuth[sid] ?: return false
        if (owner.endpoint.identity !== endpoint.identity || owner.ticket !== ticket || owner.bindingGen != bindingGen) {
            return false
        }
        return isBindingValidLocked(endpoint, ticket, bindingGen)
    }

    private fun removeOfferLocked(sid: String) {
        offerGens.remove(sid)
        offerAuth.remove(sid)
        offerJobs.remove(sid)
    }

    private fun invalidateSignallingLocked() {
        controllerGen += 1
        val jobs = offerJobs.values.toList()
        offerJobs.clear()
        for (job in jobs) job.cancel()
        pendingFrom.clear()
        pendingIce.clear()
        offerGens.clear()
        offerAuth.clear()
        val pending = pendingAnswerers.values.toList()
        pendingAnswerers.clear()
        for (answerer in pending) runCatching { answerer.close() }
        for (sid in answerers.keys.toList()) detachLocked(sid)
    }

    private suspend fun onEndpointTicketChanged(endpointBound: BoundEndpoint, ticket: Any?) {
        try {
            beforeTicketObservationForTest?.invoke(ticket)
            synchronized(lock) {
                if (bound !== endpointBound) return
                // A collector observation can be suspended past a newer message-driven binding. Ignore it unless
                // it still matches the endpoint's current session ticket.
                val current = runCatching { endpointBound.endpoint.ticket }.getOrNull()
                if (current !== ticket) return
                if (endpointBound.ticket === ticket) return
                endpointBound.ticket = ticket
                // Sign-out or a replacement account on the same client loses every old offer, peer and channel.
                invalidateSignallingLocked()
            }
        } finally {
            runCatching { afterTicketObservationForTest?.invoke(ticket) }
        }
    }

    private suspend fun onRtcHostForBinding(
        msg: JsonObject,
        endpoint: FocusHostEndpoint,
        ticket: Any?,
        bindingGen: Long,
    ) {
        try {
            if (!_enabled.value) return
            val valid = synchronized(lock) {
                if (!isBindingValidLocked(endpoint, ticket, bindingGen)) return@synchronized false
                val current = bound
                if (current != null && current.endpoint.identity === endpoint.identity &&
                    current.gen == bindingGen && current.ticket !== ticket
                ) {
                    current.ticket = ticket
                    invalidateSignallingLocked()
                }
                true
            }
            if (!valid) return
            onRtcHostInternal(msg, endpoint, ticket, bindingGen)
        } finally {
            onRtcFinishedForTest?.invoke()
            val t = msg.str("t") ?: ""
            val sid = msg.str("sid") ?: ""
            runCatching { onRtcMessageFinishedForTest?.invoke(t, sid) }
        }
    }

    private suspend fun onRtcHostInternal(
        msg: JsonObject,
        endpoint: FocusHostEndpoint,
        ticket: Any?,
        bindingGen: Long,
    ) {
        if (!_enabled.value) return
        val t = msg.str("t") ?: return
        val sid = msg.str("sid") ?: return
        when (t) {
            "rtc.offer" -> {
                val from = msg.str("from") ?: return
                val sdp = msg.str("sdp") ?: return
                answerOffer(from, sid, sdp, endpoint, ticket, bindingGen)
            }
            "rtc.ice" -> {
                val candidate = msg.str("candidate") ?: ""
                // The end-of-candidates marker and anything but a `typ host` candidate never reaches libwebrtc.
                if (candidate.isBlank() || !IceFilter.isHostCandidate(candidate)) return
                val mid = msg.str("sdp_mid")
                val index = msg.str("sdp_mline_index")?.toIntOrNull() ?: 0
                val sender = msg.str("from") ?: return
                synchronized(lock) {
                    if (!isMessageOwnerLocked(endpoint, ticket, bindingGen)) return
                    val peer = answerers[sid]
                    if (peer == null) {
                        // The client trickles right after its offer; the answer may still be in the making.
                        if (!isOfferMessageOwnerLocked(sid, sender, endpoint, ticket, bindingGen)) return
                        val queue = pendingIce[sid] ?: return
                        if (queue.size < MAX_PENDING_ICE) queue.add(PendingIce(sender, candidate, mid, index))
                        return
                    }
                    if (peer.from != sender) return
                    if (!isPeerMessageOwnerLocked(peer, endpoint, ticket, bindingGen)) {
                        if (!isPeerAuthorizedLocked(peer)) detachLocked(sid)
                        return
                    }
                    peer.answerer.addRemoteIce(candidate, mid, index)
                }
            }
            "rtc.close" -> {
                // Only the client that owns the session may close it.
                val sender = msg.str("from") ?: return
                synchronized(lock) {
                    if (!isMessageOwnerLocked(endpoint, ticket, bindingGen)) return
                    if (isOfferMessageOwnerLocked(sid, sender, endpoint, ticket, bindingGen)) {
                        detachLocked(sid)
                    }
                    val peer = answerers[sid]
                    if (peer != null && peer.from == sender) {
                        if (isPeerMessageOwnerLocked(peer, endpoint, ticket, bindingGen)) {
                            detachLocked(sid)
                        } else if (!isPeerAuthorizedLocked(peer)) {
                            detachLocked(sid)
                        }
                    }
                }
            }
            "error" -> {
                // Errors come from the broker itself; a peer cannot send t=error (and must not close others' peers).
                if (msg.str("from") == null) {
                    synchronized(lock) {
                        if (!isMessageOwnerLocked(endpoint, ticket, bindingGen)) return
                        if (isPendingOfferBrokerOwnerLocked(sid, endpoint, ticket, bindingGen)) {
                            detachLocked(sid)
                        }
                        val peer = answerers[sid]
                        if (peer != null) {
                            if (isPeerMessageOwnerLocked(peer, endpoint, ticket, bindingGen)) {
                                detachLocked(sid)
                            } else if (!isPeerAuthorizedLocked(peer)) {
                                detachLocked(sid)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun answerOffer(
        from: String,
        sid: String,
        sdp: String,
        endpoint: FocusHostEndpoint,
        ticket: Any?,
        bindingGen: Long,
    ) {
        val sessionTicket = ticket ?: return
        // The same sid is a retry: replace it. At most MAX_PEERS sessions (active + pending); the oldest makes room.
        var myGen = 0L
        synchronized(lock) {
            if (!_enabled.value) return
            if (!isBindingValidLocked(endpoint, sessionTicket, bindingGen)) return
            val existingPending = pendingFrom[sid]
            if (existingPending != null && existingPending != from) {
                log("focusHost: ignoring offer for pending sid ${sid.take(12)} from different peer")
                return
            }
            detachLocked(sid)
            while (answerers.size + pendingFrom.size >= MAX_PEERS) {
                val oldest = answerers.keys.firstOrNull() ?: pendingFrom.keys.firstOrNull() ?: break
                detachLocked(oldest)
            }
            if (answerers.size + pendingFrom.size >= MAX_PEERS) {
                log("focusHost: peer limit reached")
                return
            }
            myGen = ++controllerGen
            offerGens[sid] = myGen
            offerAuth[sid] = OfferAuth(endpoint, sessionTicket, bindingGen)
            pendingFrom[sid] = from
            pendingIce[sid] = mutableListOf()
        }
        val delivery = lane.launch(start = CoroutineStart.LAZY) {
            deliverOffer(from, sid, sdp, myGen, endpoint, sessionTicket, bindingGen)
        }
        val owned = synchronized(lock) {
            if (offerGens[sid] == myGen && offerAuth.containsKey(sid)) {
                offerJobs[sid] = delivery
                true
            } else {
                false
            }
        }
        if (!owned) {
            delivery.cancel()
            return
        }
        delivery.start()
        delivery.join()
    }

    private suspend fun deliverOffer(
        from: String,
        sid: String,
        sdp: String,
        myGen: Long,
        endpoint: FocusHostEndpoint,
        sessionTicket: Any,
        bindingGen: Long,
    ) {
        var answerer: RtcAnswerer? = null
        var registered = false
        try {
            val created = try {
                answererFactory()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                updateReadiness { it.copy(rtcReady = false) }
                lane.launch { updateAvailabilityAndCaps() }
                log("focusHost: answerer unavailable (${t::class.simpleName})")
                return
            }
            if (created == null) {
                updateReadiness { it.copy(rtcReady = false) }
                lane.launch { updateAvailabilityAndCaps() }
                log("focusHost: answerer unavailable")
                return
            }
            answerer = created
            val admitted = synchronized(lock) {
                if (isOfferCurrentLocked(sid, from, myGen, endpoint, sessionTicket, bindingGen)) {
                    pendingAnswerers[sid] = created
                    true
                } else {
                    false
                }
            }
            if (!admitted) return
            val answer = try {
                created.accept(sdp)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                log("focusHost: offer failed (${t::class.simpleName})")
                return
            }
            // Keep the reservation and answerer owned through answer delivery: ICE queues, rtc.close/rebinding can
            // cancel it immediately, and it still counts against MAX_PEERS until registration or terminal cleanup.
            val authorized = synchronized(lock) {
                isOfferCurrentLocked(sid, from, myGen, endpoint, sessionTicket, bindingGen) &&
                    pendingAnswerers[sid] === created &&
                    pendingFrom[sid] == from
            }
            if (!authorized) return
            // Obtain and check the current Connect provider after the suspended accept against the captured binding.
            val providerEndpoint = runCatching { endpointProvider() }.getOrNull()
            val sendAllowed = synchronized(lock) {
                isAnswerAuthorizedLocked(sid, myGen, endpoint, sessionTicket, bindingGen) &&
                    pendingAnswerers[sid] === created &&
                    pendingFrom[sid] == from &&
                    providerEndpoint?.identity === endpoint.identity
            }
            if (!sendAllowed || providerEndpoint == null) return
            val answered = sendAnswerScoped(
                providerEndpoint = providerEndpoint,
                sessionTicket = sessionTicket,
                from = from,
                sid = sid,
                answer = answer,
                stillAllowed = {
                    synchronized(lock) {
                        val currentProvider = runCatching { endpointProvider() }.getOrNull()
                        isAnswerAuthorizedLocked(sid, myGen, endpoint, sessionTicket, bindingGen) &&
                            pendingAnswerers[sid] === created &&
                            pendingFrom[sid] == from &&
                            currentProvider?.identity === endpoint.identity
                    }
                },
            )
            if (!answered) return
            var early: List<PendingIce> = emptyList()
            val currentProvider = runCatching { endpointProvider() }.getOrNull()
            val didRegister = synchronized(lock) {
                val stillAllowed = isAnswerAuthorizedLocked(sid, myGen, endpoint, sessionTicket, bindingGen) &&
                    pendingAnswerers[sid] === created &&
                    pendingFrom[sid] == from &&
                    currentProvider?.identity === endpoint.identity
                if (!stillAllowed) {
                    false
                } else {
                    early = pendingIce.remove(sid) ?: emptyList()
                    pendingFrom.remove(sid)
                    pendingAnswerers.remove(sid)
                    removeOfferLocked(sid)
                    // Local candidates: `typ host` only, then the empty end-of-candidates; never logged.
                    val iceJob = lane.launch(start = CoroutineStart.LAZY) {
                        try {
                            created.localIce.collect { candidate ->
                                sendIce(endpoint, sessionTicket, bindingGen, created, from, sid, candidate)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            log("focusHost: ICE signalling failed (${t::class.simpleName})")
                        }
                    }
                    val stateJob = lane.launch(start = CoroutineStart.LAZY) {
                        created.state.collect { state ->
                            if (state == LinkState.FAILED || state == LinkState.CLOSED) {
                                synchronized(lock) {
                                    if (answerers[sid]?.answerer === created) detachLocked(sid)
                                }
                            }
                        }
                    }
                    val peer = Peer(sid, from, created, iceJob, stateJob, endpoint, sessionTicket, bindingGen)
                    answerers[sid] = peer
                    for (p in early) if (p.from == from) created.addRemoteIce(p.candidate, p.mid, p.index)
                    core.attach(from, sid, AnswererHostLink(created), isAuthorized = { isPeerAuthorized(sid, peer) })
                    iceJob.start()
                    stateJob.start()
                    true
                }
            }
            if (!didRegister) return
            registered = true
            log("focusHost: answered ${sid.take(12)}")
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log("focusHost: offer failed (${t::class.simpleName})")
        } finally {
            if (!registered) {
                val a = answerer
                clearOffer(sid, from, myGen, a)
                if (a != null) runCatching { a.close() }
            }
        }
    }

    private suspend fun sendAnswerScoped(
        providerEndpoint: FocusHostEndpoint,
        sessionTicket: Any,
        from: String,
        sid: String,
        answer: String,
        stillAllowed: () -> Boolean,
    ): Boolean {
        var sent = false
        try {
            beforeRtcSendAdmissionForTest?.invoke("rtc.answer", sid)
            currentCoroutineContext().ensureActive()
            if (stillAllowed()) {
                sent = try {
                    providerEndpoint.sendRtcScoped(
                        sessionTicket,
                        "rtc.answer",
                        from,
                        sid,
                        buildJsonObject { put("sdp", answer) },
                    )
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
            }
        } finally {
            runCatching { afterRtcSendSettledForTest?.invoke("rtc.answer", sid, sent) }
        }
        return sent
    }

    private fun clearOffer(sid: String, from: String, myGen: Long, answerer: RtcAnswerer?) {
        synchronized(lock) {
            if (answerer != null && pendingAnswerers[sid] === answerer) pendingAnswerers.remove(sid)
            if (offerGens[sid] == myGen) {
                removeOfferLocked(sid)
                if (pendingFrom[sid] == from) {
                    pendingFrom.remove(sid)
                    pendingIce.remove(sid)
                }
            }
        }
    }

    private suspend fun sendIce(
        endpoint: FocusHostEndpoint,
        ticket: Any,
        bindingGen: Long,
        answerer: RtcAnswerer,
        to: String,
        sid: String,
        candidate: IceCand?,
    ) {
        if (candidate != null && candidate.candidate.isNotBlank() && !IceFilter.isHostCandidate(candidate.candidate)) return
        val currentProvider = runCatching { endpointProvider() }.getOrNull()
        val peer = synchronized(lock) {
            val current = answerers[sid]
            if (_enabled.value && current != null && current.answerer === answerer &&
                current.endpoint.identity === endpoint.identity &&
                current.ticket === ticket && current.bindingGen == bindingGen &&
                currentProvider?.identity === endpoint.identity &&
                isPeerAuthorizedLocked(current)
            ) {
                current
            } else {
                null
            }
        } ?: return
        if (currentProvider == null) return
        runCatching {
            endpoint.sendRtcScoped(
                ticket,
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

    private fun detachLocked(sid: String) {
        offerJobs.remove(sid)?.cancel()
        removeOfferLocked(sid)
        pendingFrom.remove(sid)
        pendingIce.remove(sid)
        pendingAnswerers.remove(sid)?.let { runCatching { it.close() } }
        val peer = answerers.remove(sid) ?: return
        peer.iceJob.cancel()
        peer.stateJob.cancel()
        core.detach(sid)
        runCatching { peer.answerer.close() }
    }

    // ---- the foreground service -----------------------------------------------------------------------------------

    private fun startService() {
        updateReadiness { it.copy(serviceReady = false) }
        try {
            startServiceAction()
            servicePending = false
        } catch (t: Exception) {
            // Android 12+ may refuse a background start (ForegroundServiceStartNotAllowedException); onResume retries.
            servicePending = true
            updateReadiness { it.copy(serviceReady = false) }
            log("focusHost: foreground start deferred (${t::class.simpleName})")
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
        stopServiceAction()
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

/** The one NPU, shared with local playback through [FocusHostLocalBridge]. */
private class LocalFocusSeparator(private val engine: FocusHostLocalBridge) : HostSeparator {
    override val model: String = "inst_hq_4"
    override val device: String get() = engine.hostDevice

    override suspend fun separate(window: ShortArray, out: ShortArray, ahead: () -> Long): Boolean =
        engine.separateForHost(window, out, ahead)
}
