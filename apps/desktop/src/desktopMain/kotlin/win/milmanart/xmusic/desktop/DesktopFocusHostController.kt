package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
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
import win.milmanart.xmusic.offload.host.HostLink
import win.milmanart.xmusic.offload.host.HostSeparator
import win.milmanart.xmusic.offload.host.HostSourceFactory
import win.milmanart.xmusic.offload.host.HostTiming
import win.milmanart.xmusic.offload.host.XcoreHostSourceFactory
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.ui.FocusHostUi
import win.milmanart.xmusic.xlog
import kotlin.math.round
import kotlin.concurrent.Volatile

/** Backend contract of local Focus used by the desktop host controller (injectable fake in tests). */
interface DesktopFocusHostBackend {
    val capabilityStates: StateFlow<Map<FeatureKey, FeatureState>>
    val hostModelReady: Boolean
    val hostModelId: String
    val hostModelVersion: String
    val hostBackendLabel: String
    suspend fun refreshCapability()
    suspend fun separateForHost(window: ShortArray, out: ShortArray, ahead: () -> Long): Boolean
}

/** Pure host capability policy (spec B4/B4-5) shared with the broker `caps` contract. */
internal object DesktopFocusHostCapsPolicy {
    const val BUSY_LOAD = 0.9

    fun roundLoad(load: Double): Double = round(load.coerceIn(0.0, 1.0) * 20.0) / 20.0

    fun available(enabled: Boolean, modelReady: Boolean, rtcReady: Boolean, load: Double): Boolean =
        enabled && modelReady && rtcReady && load < BUSY_LOAD
}

/** Path-free snapshot of host readiness used by capabilities and diagnostics. */
data class DesktopFocusHostCaps(
    val enabled: Boolean = false,
    val supported: Boolean = false,
    val modelReady: Boolean = false,
    val rtcReady: Boolean = true,
    val load: Double = 0.0,
    val available: Boolean = false,
    val busy: Boolean = false,
)

/** Path-free host diagnostics (no SDP/ICE/addresses/audio bytes/filesystem paths). */
data class DesktopFocusHostDiagnostics(
    val enabled: Boolean = false,
    val modelReady: Boolean = false,
    val rtcReady: Boolean = true,
    val load: Double = 0.0,
    val available: Boolean = false,
    val busy: Boolean = false,
    val peers: Int = 0,
    val jobsActive: Int = 0,
    val lastError: String = "",
) {
    fun lines(): List<String> = listOf(
        "Focus host: enabled=$enabled modelReady=$modelReady rtcReady=$rtcReady load=$load " +
            "available=$available busy=$busy peers=$peers jobsActive=$jobsActive " +
            "lastError=${lastError.ifBlank { "none" }}",
    )
}

/**
 * Desktop Focus host: owns one [FocusHostCore] (shared with local Focus through [DesktopFocusHostBackend]),
 * answers WebRTC offers through [RtcAnswerer]/[AnswererHostLink] and publishes truthful host caps/capabilities.
 * The host works without local playback ([playerProvider] may return null); role takeover from the broker
 * (`host.release`) disables hosting and updates caps; separator/worker failures degrade the capability and
 * leave the local Focus path on dry/original audio.
 */
class DesktopFocusHostController(
    private val scope: CoroutineScope,
    private val prefs: Prefs,
    private val backend: DesktopFocusHostBackend?,
    private val connectProvider: () -> ConnectClient? = { null },
    private val playerProvider: () -> Player? = { null },
    private val clock: () -> Long = { Platform.monoMs() },
    private val sourceFactory: HostSourceFactory = XcoreHostSourceFactory,
    private val timing: HostTiming = HostTiming(),
    private val answererFactory: () -> RtcAnswerer? = { runCatching { createRtcAnswerer() }.getOrNull() },
    /** Test seam replacing `connectProvider().updateCaps(hostTakeover)`. */
    internal val capsUpdater: ((Boolean) -> Unit)? = null,
    private val log: (String) -> Unit = { xlog("focusHost: $it") },
    private val runLoops: Boolean = true,
    private val capsRefreshMs: Long = 5_000L,
) : AutoCloseable {
    /** Playback availability for the broker `playback` cap (set by DesktopGraph from its live engine state). */
    @Volatile var playbackAvailable: () -> Boolean = { true }

    val modelId: String get() = backend?.hostModelId ?: "inst_hq_4"
    val modelVersion: String get() = backend?.hostModelVersion.orEmpty()
    val backendLabel: String get() = backend?.hostBackendLabel ?: "Unavailable"

    private val lock = Any()
    private val separator = object : HostSeparator {
        override val model: String get() = modelId
        override val device: String get() = backend?.hostBackendLabel ?: "Unavailable"

        override suspend fun separate(window: ShortArray, out: ShortArray, ahead: () -> Long): Boolean {
            val b = backend ?: return false
            return b.separateForHost(window, out, ahead)
        }
    }

    private val core = FocusHostCore(
        scope = scope,
        sourceFactory = sourceFactory,
        separator = separator,
        clock = clock,
        log = log,
        timing = timing,
    )

    val jobsActive: StateFlow<Int> = core.jobsActive
    val load: Double get() = core.load()

    @Volatile private var enabled: Boolean = prefs.get(PREF_HOST) == "1"
    @Volatile private var rtcReady: Boolean = true
    @Volatile private var started: Boolean = false
    @Volatile private var closed: Boolean = false
    private var backendCollector: Job? = null
    private var capsLoop: Job? = null
    @Volatile private var lastCapsSignature: String = ""
    private val answerers = LinkedHashMap<String, Peer>()
    private val pendingIce = HashMap<String, MutableList<PendingIce>>()
    private val pendingFrom = LinkedHashMap<String, String>()
    private val pendingAnswerers = HashMap<String, RtcAnswerer>()
    /** Exact offer identity per SID; stale offers only clean up their own pending entries. */
    private val offerOwners = HashMap<String, Offer>()
    private var controllerGen = 0L
    private var boundConnect: BoundConnect? = null
    private var connectBindingGen = 0L

    /** Test seams around the actual scoped RTC send admission boundary (never set in production). */
    internal var beforeRtcSendAdmissionForTest: (suspend (t: String, sid: String) -> Unit)? = null
    internal var afterRtcSendSettledForTest: ((t: String, sid: String, sent: Boolean) -> Unit)? = null
    /** Test seam invoked after a Connect binding callback has fully settled (never set in production). */
    internal var onBindingCallbackFinishedForTest: ((kind: String) -> Unit)? = null
    /** Per-message completion seam (never set in production). */
    internal var onRtcMessageFinishedForTest: ((t: String, sid: String) -> Unit)? = null
    /** Test seams around the session-ticket collector observation (never set in production). */
    internal var beforeBindingTicketObservationForTest: (suspend (ConnectClient.SyncSession?) -> Unit)? = null
    internal var afterBindingTicketObservationForTest: ((ConnectClient.SyncSession?) -> Unit)? = null

    internal fun pendingOffersForTest(): Int = synchronized(lock) { pendingFrom.size }

    private class Offer(
        val sid: String,
        val from: String,
        val connect: ConnectClient?,
        val ticket: ConnectClient.SyncSession?,
        val bindingGen: Long?,
    ) {
        var deliveryJob: Job? = null
    }

    private data class PendingIce(val from: String, val candidate: String, val mid: String?, val index: Int)

    private class Peer(
        val sid: String,
        val from: String,
        val answerer: RtcAnswerer,
        val iceJob: Job,
        val stateJob: Job,
        val connect: ConnectClient,
        val ticket: ConnectClient.SyncSession,
        val bindingGen: Long?,
    )

    private class BoundConnect(
        val client: ConnectClient,
        val gen: Long,
        val rtcHandler: (JsonObject) -> Unit,
        val releaseHandler: (HostInfo?) -> Unit,
        var ticket: ConnectClient.SyncSession?,
        var sessionJob: Job? = null,
    )

    private val _ui = MutableStateFlow(FocusHostUi(enabled = enabled))
    val ui: StateFlow<FocusHostUi> = _ui.asStateFlow()

    private val _capsState = MutableStateFlow(DesktopFocusHostCaps(enabled = enabled))
    val capsState: StateFlow<DesktopFocusHostCaps> = _capsState.asStateFlow()

    private val _capabilityState = MutableStateFlow<FeatureState>(initialCapability())
    val capabilityState: StateFlow<FeatureState> = _capabilityState.asStateFlow()

    private val _diagnostics = MutableStateFlow(DesktopFocusHostDiagnostics(enabled = enabled))
    val diagnostics: StateFlow<DesktopFocusHostDiagnostics> = _diagnostics.asStateFlow()

    /** Idempotent app start: observes backend readiness and refreshes host caps while enabled. */
    fun start() {
        synchronized(lock) {
            if (closed || started) return
            started = true
        }
        val b = backend
        if (b != null) {
            backendCollector = scope.launch {
                b.capabilityStates.collect {
                    refreshAvailability()
                }
            }
        }
        if (runLoops) {
            capsLoop = scope.launch(Dispatchers.Default) {
                while (isActive && !closed) {
                    delay(capsRefreshMs.coerceAtLeast(250L))
                    if (closed) break
                    refreshAvailability()
                    if (enabled) pushCapsIfChanged()
                }
            }
        }
        refreshAvailability()
        if (enabled) {
            // A persisted host preference at startup asks without stealing the role from another device.
            applyEnable(byUser = false, persist = false)
        } else {
            core.setAvailable(false)
        }
    }

    /** Wires Connect signalling/caps callbacks for one connected client (called before client.start()). */
    fun attachConnect(client: ConnectClient) {
        synchronized(lock) {
            if (closed) return
            val old = boundConnect
            if (old != null) clearBindingCallbacks(old)
            val gen = ++connectBindingGen
            val initialTicket = runCatching { client.syncSession.value }.getOrNull()
            val rtcHandler: (JsonObject) -> Unit = { msg ->
                val ticket = runCatching { client.syncSession.value }.getOrNull()
                scope.launch { onRtcHostForBinding(msg, client, ticket, gen) }
            }
            val releaseHandler: (HostInfo?) -> Unit = { host ->
                val ticket = runCatching { client.syncSession.value }.getOrNull()
                scope.launch { handleRoleReleaseForBinding(host, client, ticket, gen) }
            }
            val bound = BoundConnect(client, gen, rtcHandler, releaseHandler, initialTicket)
            boundConnect = bound
            client.onRtcHost = rtcHandler
            client.onHostRelease = releaseHandler
            client.capsProvider = { capsJson() }
            // Rebinding replaces the signalling owner: old offers, peers and ICE work must never survive it.
            invalidateSignallingLocked()
            val sessionJob = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    client.syncSession.collect { ticket -> onBindingTicketChanged(bound, ticket) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // A closed/broken client ends its own ticket flow; teardown handles the rest.
                }
            }
            bound.sessionJob = sessionJob
            sessionJob.start()
        }
        core.closeAll()
        refreshAvailability()
    }

    /** Detaches Connect callbacks so a closed session cannot deliver stale host events. */
    fun detachConnect(client: ConnectClient?) {
        if (client == null) return
        var detached = false
        synchronized(lock) {
            val bound = boundConnect ?: return
            if (bound.client !== client) return
            boundConnect = null
            ++connectBindingGen
            clearBindingCallbacks(bound)
            invalidateSignallingLocked()
            detached = true
        }
        if (detached) core.closeAll()
    }

    private fun clearBindingCallbacks(bound: BoundConnect) {
        bound.sessionJob?.cancel()
        bound.sessionJob = null
        val client = bound.client
        runCatching { if (client.onRtcHost === bound.rtcHandler) client.onRtcHost = null }
        runCatching { if (client.onHostRelease === bound.releaseHandler) client.onHostRelease = null }
    }

    private suspend fun onBindingTicketChanged(bound: BoundConnect, ticket: ConnectClient.SyncSession?) {
        try {
            beforeBindingTicketObservationForTest?.invoke(ticket)
            synchronized(lock) {
                if (closed || boundConnect !== bound) return
                // A collector callback can be suspended past a newer message-driven observation. Never let a stale
                // ticket observation invalidate offers or peers established under the current session.
                val current = runCatching { bound.client.syncSession.value }.getOrNull()
                if (current !== ticket) return
                if (bound.ticket === ticket) return
                bound.ticket = ticket
                // Sign-out or a replacement account on the same client loses every old offer, peer and channel.
                invalidateSignallingLocked()
            }
        } finally {
            runCatching { afterBindingTicketObservationForTest?.invoke(ticket) }
        }
    }

    fun enable(byUser: Boolean = true) = applyEnable(byUser = byUser, persist = true)

    fun disable(byUser: Boolean = true) {
        applyDisable(byUser = byUser)
    }

    val isEnabled: Boolean get() = enabled

    fun refreshAvailability() {
        if (closed) return
        val modelReady = backend?.hostModelReady == true
        val c = connectProvider()?.ui?.value
        val self = c?.deviceId
        val other = c?.host
            ?.takeIf { it.deviceId.isNotBlank() && it.deviceId != self }
            ?.name
            ?.takeIf { it.isNotBlank() }
        val currentLoad = core.load()
        val busy = currentLoad >= DesktopFocusHostCapsPolicy.BUSY_LOAD
        val available = DesktopFocusHostCapsPolicy.available(enabled, modelReady, rtcReady, currentLoad)
        synchronized(lock) {
            val caps = DesktopFocusHostCaps(
                enabled = enabled,
                supported = modelReady,
                modelReady = modelReady,
                rtcReady = rtcReady,
                load = DesktopFocusHostCapsPolicy.roundLoad(currentLoad),
                available = available,
                busy = busy,
            )
            _capsState.value = caps
            _ui.value = FocusHostUi(
                supported = modelReady || enabled,
                enabled = enabled,
                otherHostName = other,
            )
            _capabilityState.value = capabilityForLocked(caps)
            _diagnostics.value = DesktopFocusHostDiagnostics(
                enabled = enabled,
                modelReady = modelReady,
                rtcReady = rtcReady,
                load = caps.load,
                available = available,
                busy = busy,
                peers = core.peers,
                jobsActive = core.jobsActive.value,
                lastError = _diagnostics.value.lastError,
            )
        }
        core.setAvailable(available)
        if (enabled) {
            val signature = capsJson().toString()
            if (lastCapsSignature.isNotEmpty() && signature != lastCapsSignature) {
                lastCapsSignature = signature
                val updater = capsUpdater
                if (updater != null) {
                    runCatching { updater(false) }
                } else {
                    runCatching { connectProvider()?.updateCaps(hostTakeover = false) }
                }
            }
        }
    }

    private fun initialCapability(): FeatureState = if (enabled) {
        FeatureState.Unavailable(ReasonCode.MODEL_MISSING, "Focus host needs a verified Focus model")
    } else {
        FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER, "Focus host is turned off")
    }

    private fun capabilityForLocked(caps: DesktopFocusHostCaps): FeatureState {
        if (!caps.enabled) {
            return FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER, "Focus host is turned off")
        }
        if (!caps.modelReady) {
            val local = backend?.capabilityStates?.value?.get(FeatureKey.FOCUS_LOCAL)
            return when (local) {
                is FeatureState.NeedsConsent -> FeatureState.NeedsConsent(
                    local.summary.ifBlank { "Focus host needs a model" },
                )
                is FeatureState.Unavailable -> FeatureState.Unavailable(
                    local.reasonCode,
                    "Focus host needs a verified Focus model: ${local.message}",
                )
                else -> FeatureState.Unavailable(
                    ReasonCode.MODEL_MISSING,
                    "Focus host needs a verified Focus model",
                )
            }
        }
        if (!caps.rtcReady) {
            return FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING, "RTC worker is unavailable for Focus host")
        }
        if (caps.busy) {
            return FeatureState.Degraded(
                reasonCode = ReasonCode.SERVICE_UNAVAILABLE,
                message = "Focus host is busy",
                fallbackDetail = backendLabel,
            )
        }
        return FeatureState.Ready(backendLabel.ifBlank { "Focus host" })
    }

    private fun applyEnable(byUser: Boolean, persist: Boolean) {
        if (closed) return
        if (persist) prefs.put(PREF_HOST, "1")
        synchronized(lock) { enabled = true }
        refreshAvailability()
        pushCaps(hostTakeover = byUser)
        log("enabled (${if (byUser) "takeover" else "start"})")
    }

    private fun applyDisable(byUser: Boolean, guard: (() -> Boolean)? = null): Boolean {
        var was = false
        synchronized(lock) {
            if (guard != null && !guard()) return false
            was = enabled
            enabled = false
            invalidateSignallingLocked()
        }
        prefs.put(PREF_HOST, null)
        core.closeAll()
        refreshAvailability()
        if (was || byUser) pushCaps(hostTakeover = false)
        log("disabled")
        return true
    }

    /** `host.release` from the broker: the account's Focus host role moved to another device. */
    internal fun handleRoleRelease(host: HostInfo?) {
        if (!applyDisable(byUser = false, guard = { enabled })) return
        announceRoleRelease(host)
    }

    private fun handleRoleReleaseForBinding(
        host: HostInfo?,
        client: ConnectClient,
        ticket: ConnectClient.SyncSession?,
        bindingGen: Long,
    ) {
        try {
            val applied = applyDisable(byUser = false, guard = {
                enabled && isBindingValidLocked(client, ticket, bindingGen)
            })
            if (applied) announceRoleRelease(host)
        } finally {
            runCatching { onBindingCallbackFinishedForTest?.invoke("release") }
        }
    }

    private fun announceRoleRelease(host: HostInfo?) {
        val name = host?.name?.takeIf { it.isNotBlank() } ?: tr("другое устройство", "another device")
        playerProvider()?.showToast(
            tr("Хост Фокуса теперь «$name», здесь он выключен", "The Focus host is now \"$name\"; it is off here"),
        )
        log("role moved to another device")
    }

    fun capsJson(): JsonObject {
        val modelReady = backend?.hostModelReady == true
        val currentLoad = core.load()
        val available = DesktopFocusHostCapsPolicy.available(enabled, modelReady, rtcReady, currentLoad)
        return buildJsonObject {
            put("playback", runCatching { playbackAvailable() }.getOrDefault(false))
            put("gpu_host", enabled)
            put("host_available", available)
            put("host_load", DesktopFocusHostCapsPolicy.roundLoad(currentLoad))
            put("npu", false)
        }
    }

    private fun pushCaps(hostTakeover: Boolean) {
        val updater = capsUpdater
        if (updater != null) {
            runCatching { updater(hostTakeover) }
        } else {
            runCatching { connectProvider()?.updateCaps(hostTakeover = hostTakeover) }
        }
        lastCapsSignature = capsJson().toString()
    }

    private fun pushCapsIfChanged() {
        if (closed) return
        refreshAvailability()
        val json = capsJson()
        val signature = json.toString()
        if (signature != lastCapsSignature) {
            lastCapsSignature = signature
            val updater = capsUpdater
            if (updater != null) {
                runCatching { updater(false) }
            } else {
                runCatching { connectProvider()?.updateCaps(hostTakeover = false) }
            }
        }
    }

    /** Test seam: attach a [HostLink] directly to the host core (same path used by answered RTC offers). */
    internal fun attachHostLink(peerId: String, sid: String, link: HostLink) {
        core.attach(peerId, sid, link)
    }

    internal fun detachHostLink(sid: String) {
        core.detach(sid)
    }

    // ---- answering sessions --------------------------------------------------------------------------------------

    private fun isBindingValidLocked(
        client: ConnectClient,
        ticket: ConnectClient.SyncSession?,
        bindingGen: Long,
    ): Boolean {
        if (closed) return false
        val bound = boundConnect ?: return false
        if (bound.client !== client || bound.gen != bindingGen) return false
        if (ticket == null || client.syncSession.value !== ticket) return false
        return client.isCurrent(ticket)
    }

    private fun invalidateSignallingLocked() {
        controllerGen += 1
        val offers = offerOwners.values.toList()
        offerOwners.clear()
        for (offer in offers) offer.deliveryJob?.cancel()
        pendingFrom.clear()
        pendingIce.clear()
        val pending = pendingAnswerers.values.toList()
        pendingAnswerers.clear()
        for (answerer in pending) runCatching { answerer.close() }
        val sidList = answerers.keys.toList()
        for (sid in sidList) detachLocked(sid)
    }

    private fun isMessageOwnerLocked(
        client: ConnectClient?,
        ticket: ConnectClient.SyncSession?,
        bindingGen: Long?,
    ): Boolean {
        if (!enabled || closed) return false
        if (client == null) return bindingGen == null
        if (bindingGen != null) return isBindingValidLocked(client, ticket, bindingGen)
        if (boundConnect != null) return false
        return ticket != null && client.syncSession.value === ticket && client.isCurrent(ticket)
    }

    private fun isTicketOwnerLocked(
        client: ConnectClient,
        ticket: ConnectClient.SyncSession?,
        bindingGen: Long?,
    ): Boolean {
        if (ticket == null) return false
        return if (bindingGen != null) {
            isBindingValidLocked(client, ticket, bindingGen)
        } else {
            boundConnect == null && client.syncSession.value === ticket && client.isCurrent(ticket)
        }
    }

    private fun isPeerAuthorizedLocked(peer: Peer): Boolean {
        if (!enabled || closed) return false
        val bound = boundConnect
        if (bound != null) {
            if (bound.client !== peer.connect || bound.gen != peer.bindingGen) return false
        } else if (peer.bindingGen != null) {
            return false
        }
        return peer.connect.syncSession.value === peer.ticket && peer.connect.isCurrent(peer.ticket)
    }

    private fun isPeerAuthorized(sid: String, peer: Peer): Boolean = synchronized(lock) {
        answerers[sid] === peer && isPeerAuthorizedLocked(peer)
    }

    private fun isPeerMessageOwnerLocked(
        peer: Peer,
        client: ConnectClient?,
        ticket: ConnectClient.SyncSession?,
        bindingGen: Long?,
    ): Boolean {
        if (client == null || ticket == null) return false
        if (peer.connect !== client || peer.ticket !== ticket || peer.bindingGen != bindingGen) return false
        return isPeerAuthorizedLocked(peer)
    }

    private fun isOfferMessageOwnerLocked(
        offer: Offer,
        sender: String,
        client: ConnectClient?,
        ticket: ConnectClient.SyncSession?,
        bindingGen: Long?,
    ): Boolean {
        if (!enabled || closed || offer.from != sender) return false
        if (offer.connect !== client || offer.ticket !== ticket || offer.bindingGen != bindingGen) return false
        if (client == null) return false
        return isTicketOwnerLocked(client, ticket, bindingGen)
    }

    private fun isOfferCurrentLocked(
        offer: Offer,
        myGen: Long,
        client: ConnectClient,
        ticket: ConnectClient.SyncSession?,
        bindingGen: Long?,
    ): Boolean {
        val sid = offer.sid
        if (!enabled || closed || controllerGen != myGen) return false
        if (offerOwners[sid] !== offer) return false
        if (pendingFrom[sid] != offer.from) return false
        if (offer.connect !== client || offer.ticket !== ticket || offer.bindingGen != bindingGen) return false
        if (!isTicketOwnerLocked(client, ticket, bindingGen)) return false
        return true
    }

    private fun isPendingOfferBrokerOwnerLocked(
        offer: Offer,
        client: ConnectClient?,
        ticket: ConnectClient.SyncSession?,
        bindingGen: Long?,
    ): Boolean {
        if (!enabled || closed || client == null || ticket == null) return false
        if (offer.connect !== client || offer.ticket !== ticket || offer.bindingGen != bindingGen) return false
        return isTicketOwnerLocked(client, ticket, bindingGen)
    }

    private fun isAnswerAuthorizedLocked(
        offer: Offer,
        myGen: Long,
        client: ConnectClient,
        ticket: ConnectClient.SyncSession?,
        bindingGen: Long?,
    ): Boolean {
        if (!enabled || closed || controllerGen != myGen) return false
        if (offerOwners[offer.sid] !== offer) return false
        if (offer.connect !== client || offer.ticket !== ticket || offer.bindingGen != bindingGen) return false
        if (!isTicketOwnerLocked(client, ticket, bindingGen)) return false
        return ticket != null && client.isCurrent(ticket)
    }

    /** Removes pending state only while [offer] is still its exact owner. */
    private fun removeOwnedOfferLocked(offer: Offer) {
        if (offerOwners[offer.sid] !== offer) return
        offerOwners.remove(offer.sid)
        pendingFrom.remove(offer.sid)
        pendingIce.remove(offer.sid)
    }

    internal suspend fun onRtcHost(msg: JsonObject, connect: ConnectClient? = connectProvider()) {
        if (connect == null) {
            onRtcHostInternal(msg, null, null, null)
            return
        }
        val bound = synchronized(lock) { boundConnect }
        if (bound != null) {
            if (bound.client !== connect) return
            val ticket = runCatching { connect.syncSession.value }.getOrNull()
            onRtcHostForBinding(msg, connect, ticket, bound.gen)
        } else {
            val ticket = runCatching { connect.syncSession.value }.getOrNull()
            onRtcHostInternal(msg, connect, ticket, null)
        }
    }

    private suspend fun onRtcHostForBinding(
        msg: JsonObject,
        client: ConnectClient,
        ticket: ConnectClient.SyncSession?,
        bindingGen: Long,
    ) {
        try {
            if (!enabled || closed) return
            val valid = synchronized(lock) {
                if (!isBindingValidLocked(client, ticket, bindingGen)) return@synchronized false
                val bound = boundConnect
                if (bound != null && bound.gen == bindingGen && bound.client === client && bound.ticket !== ticket) {
                    bound.ticket = ticket
                    invalidateSignallingLocked()
                }
                true
            }
            if (!valid) return
            onRtcHostInternal(msg, client, ticket, bindingGen)
        } finally {
            runCatching { onBindingCallbackFinishedForTest?.invoke("rtc") }
            val t = msg.str("t") ?: ""
            val sid = msg.str("sid") ?: ""
            runCatching { onRtcMessageFinishedForTest?.invoke(t, sid) }
        }
    }

    private suspend fun onRtcHostInternal(
        msg: JsonObject,
        connect: ConnectClient?,
        ticket: ConnectClient.SyncSession?,
        bindingGen: Long?,
    ) {
        if (!enabled || closed) return
        val t = msg.str("t") ?: return
        val sid = msg.str("sid") ?: return
        when (t) {
            "rtc.offer" -> {
                val from = msg.str("from") ?: return
                val sdp = msg.str("sdp") ?: return
                answerOffer(from, sid, sdp, connect, ticket, bindingGen)
            }
            "rtc.ice" -> {
                val candidate = msg.str("candidate") ?: ""
                if (candidate.isBlank() || !IceFilter.isHostCandidate(candidate)) return
                val mid = msg.str("sdp_mid")
                val index = msg.str("sdp_mline_index")?.toIntOrNull() ?: 0
                val sender = msg.str("from") ?: return
                synchronized(lock) {
                    if (!isMessageOwnerLocked(connect, ticket, bindingGen)) return
                    val peer = answerers[sid]
                    if (peer == null) {
                        val pending = offerOwners[sid] ?: return
                        if (!isOfferMessageOwnerLocked(pending, sender, connect, ticket, bindingGen)) return
                        val queue = pendingIce[sid] ?: return
                        if (queue.size < MAX_PENDING_ICE) queue.add(PendingIce(sender, candidate, mid, index))
                        return
                    }
                    if (peer.from != sender) return
                    if (!isPeerMessageOwnerLocked(peer, connect, ticket, bindingGen)) {
                        if (!isPeerAuthorizedLocked(peer)) detachLocked(sid)
                        return
                    }
                    peer.answerer.addRemoteIce(candidate, mid, index)
                }
            }
            "rtc.close" -> {
                val sender = msg.str("from") ?: return
                synchronized(lock) {
                    if (!isMessageOwnerLocked(connect, ticket, bindingGen)) return
                    val pending = offerOwners[sid]
                    if (pending != null && isOfferMessageOwnerLocked(pending, sender, connect, ticket, bindingGen)) {
                        detachLocked(sid)
                    }
                    val peer = answerers[sid]
                    if (peer != null && peer.from == sender) {
                        if (isPeerMessageOwnerLocked(peer, connect, ticket, bindingGen)) {
                            detachLocked(sid)
                        } else if (!isPeerAuthorizedLocked(peer)) {
                            detachLocked(sid)
                        }
                    }
                }
            }
            "error" -> {
                if (msg.str("from") == null) {
                    synchronized(lock) {
                        if (!isMessageOwnerLocked(connect, ticket, bindingGen)) return
                        val pending = offerOwners[sid]
                        if (pending != null && isPendingOfferBrokerOwnerLocked(pending, connect, ticket, bindingGen)) {
                            detachLocked(sid)
                        }
                        val peer = answerers[sid]
                        if (peer != null) {
                            if (isPeerMessageOwnerLocked(peer, connect, ticket, bindingGen)) {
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
        connect: ConnectClient?,
        ticket: ConnectClient.SyncSession?,
        bindingGen: Long?,
    ) {
        if (connect == null) return
        var myGen = 0L
        val offer = synchronized(lock) {
            if (!enabled || closed) return
            if (!isTicketOwnerLocked(connect, ticket, bindingGen)) return
            val existing = pendingFrom[sid]
            if (existing != null && existing != from) return
            if (existing != null) detachLocked(sid)
            if (answerers.containsKey(sid)) detachLocked(sid)
            while (answerers.size + pendingFrom.size >= MAX_PEERS) {
                val oldest = answerers.keys.firstOrNull() ?: pendingFrom.keys.firstOrNull() ?: break
                detachLocked(oldest)
            }
            if (answerers.size + pendingFrom.size >= MAX_PEERS) return
            myGen = controllerGen
            Offer(sid, from, connect, ticket, bindingGen).also { created ->
                offerOwners[sid] = created
                pendingFrom[sid] = from
                pendingIce[sid] = mutableListOf()
            }
        }
        val delivery = scope.launch(start = CoroutineStart.LAZY) {
            deliverOffer(offer, myGen, sdp)
        }
        val owned = synchronized(lock) {
            if (offerOwners[sid] === offer) {
                offer.deliveryJob = delivery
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

    private suspend fun deliverOffer(offer: Offer, myGen: Long, sdp: String) {
        val from = offer.from
        val sid = offer.sid
        val connect = offer.connect ?: return
        val ticket = offer.ticket
        val bindingGen = offer.bindingGen
        var answerer: RtcAnswerer? = null
        var registered = false
        try {
            val created = answererFactory()
            if (created == null) {
                var stillCurrent = false
                synchronized(lock) {
                    stillCurrent = isOfferCurrentLocked(offer, myGen, connect, ticket, bindingGen)
                    removeOwnedOfferLocked(offer)
                }
                if (stillCurrent) {
                    rtcReady = false
                    refreshAvailability()
                    pushCaps(hostTakeover = false)
                }
                return
            }
            answerer = created
            val admitted = synchronized(lock) {
                if (!isOfferCurrentLocked(offer, myGen, connect, ticket, bindingGen)) {
                    removeOwnedOfferLocked(offer)
                    false
                } else {
                    pendingAnswerers[sid] = created
                    true
                }
            }
            if (!admitted) return
            val answer = try {
                created.accept(sdp)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return
            }
            // Keep the reservation and answerer owned through answer delivery: ICE queues, rtc.close/rebinding can
            // cancel it immediately, and it still counts against MAX_PEERS until registration or terminal cleanup.
            val authorized = synchronized(lock) {
                isOfferCurrentLocked(offer, myGen, connect, ticket, bindingGen) &&
                    pendingAnswerers[sid] === created &&
                    pendingFrom[sid] == from
            }
            if (!authorized) return
            val sendAllowed = synchronized(lock) {
                isAnswerAuthorizedLocked(offer, myGen, connect, ticket, bindingGen) &&
                    pendingAnswerers[sid] === created &&
                    pendingFrom[sid] == from
            }
            if (!sendAllowed) return
            val answered = sendScoped(
                connect = connect,
                ticket = ticket,
                t = "rtc.answer",
                to = from,
                sid = sid,
                extra = buildJsonObject { put("sdp", answer) },
                stillAllowed = {
                    synchronized(lock) {
                        isAnswerAuthorizedLocked(offer, myGen, connect, ticket, bindingGen) &&
                            offerOwners[sid] === offer &&
                            pendingAnswerers[sid] === created &&
                            pendingFrom[sid] == from
                    }
                },
            )
            if (!answered) return
            var early: List<PendingIce> = emptyList()
            val didRegister = synchronized(lock) {
                val stillOwned = isAnswerAuthorizedLocked(offer, myGen, connect, ticket, bindingGen) &&
                    offerOwners[sid] === offer &&
                    pendingAnswerers[sid] === created &&
                    pendingFrom[sid] == from
                if (!stillOwned) {
                    false
                } else {
                    val session = ticket
                    if (session == null) {
                        false
                    } else {
                        early = pendingIce.remove(sid) ?: emptyList()
                        pendingFrom.remove(sid)
                        pendingAnswerers.remove(sid)
                        val iceJob = scope.launch(start = CoroutineStart.LAZY) {
                            try {
                                created.localIce.collect { candidate ->
                                    sendIce(connect, ticket, bindingGen, created, from, sid, candidate)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                log("ICE signalling failed")
                            }
                        }
                        val stateJob = scope.launch(start = CoroutineStart.LAZY) {
                            created.state.collect { state ->
                                if (state == LinkState.FAILED || state == LinkState.CLOSED) {
                                    synchronized(lock) { if (answerers[sid]?.answerer === created) detachLocked(sid) }
                                }
                            }
                        }
                        val peer = Peer(sid, from, created, iceJob, stateJob, connect, session, bindingGen)
                        answerers[sid] = peer
                        offerOwners.remove(sid)
                        offer.deliveryJob = null
                        for (p in early) if (p.from == from) created.addRemoteIce(p.candidate, p.mid, p.index)
                        core.attach(from, sid, AnswererHostLink(created), isAuthorized = { isPeerAuthorized(sid, peer) })
                        iceJob.start()
                        stateJob.start()
                        true
                    }
                }
            }
            if (!didRegister) return
            registered = true
            log("answered offer")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Failed attempt; finally removes our reservation and closes our answerer.
        } finally {
            if (!registered) {
                val a = answerer
                if (a != null) {
                    removePendingAnswerer(offer, a)
                    runCatching { a.close() }
                } else {
                    synchronized(lock) { removeOwnedOfferLocked(offer) }
                }
            }
        }
    }

    private fun removePendingAnswerer(offer: Offer, answerer: RtcAnswerer) {
        synchronized(lock) {
            if (pendingAnswerers[offer.sid] === answerer) pendingAnswerers.remove(offer.sid)
            removeOwnedOfferLocked(offer)
        }
    }

    /**
     * Sends RTC signalling through the originating session ticket's captured socket. A reconnect on the same
     * client can happen after the controller's admission check; the scoped send rejects the stale ticket before
     * touching the replacement socket.
     */
    private suspend fun sendScoped(
        connect: ConnectClient,
        ticket: ConnectClient.SyncSession?,
        t: String,
        to: String,
        sid: String,
        extra: JsonObject,
        stillAllowed: () -> Boolean = { true },
    ): Boolean {
        val session = ticket ?: return false
        var sent = false
        try {
            beforeRtcSendAdmissionForTest?.invoke(t, sid)
            currentCoroutineContext().ensureActive()
            if (stillAllowed()) {
                sent = try {
                    connect.sendRtcScoped(session, t, to, sid, extra)
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
            }
        } finally {
            runCatching { afterRtcSendSettledForTest?.invoke(t, sid, sent) }
        }
        return sent
    }

    private suspend fun sendIce(
        connect: ConnectClient,
        ticket: ConnectClient.SyncSession?,
        bindingGen: Long?,
        answerer: RtcAnswerer,
        to: String,
        sid: String,
        candidate: IceCand?,
    ) {
        if (candidate != null && candidate.candidate.isNotBlank() && !IceFilter.isHostCandidate(candidate.candidate)) return
        val peer = synchronized(lock) {
            val current = answerers[sid]
            if (enabled && !closed && current != null && current.answerer === answerer &&
                current.connect === connect && current.ticket === ticket && current.bindingGen == bindingGen &&
                isPeerAuthorizedLocked(current)
            ) {
                current
            } else {
                null
            }
        } ?: return
        sendScoped(
            connect = connect,
            ticket = ticket,
            t = "rtc.ice",
            to = to,
            sid = sid,
            extra = buildJsonObject {
                put("candidate", candidate?.candidate ?: "")
                put("sdp_mid", candidate?.sdpMid ?: "0")
                put("sdp_mline_index", candidate?.sdpMLineIndex ?: 0)
            },
            stillAllowed = {
                synchronized(lock) { answerers[sid] === peer && isPeerAuthorizedLocked(peer) }
            },
        )
    }

    private fun detachLocked(sid: String) {
        offerOwners.remove(sid)?.deliveryJob?.cancel()
        pendingFrom.remove(sid)
        pendingIce.remove(sid)
        pendingAnswerers.remove(sid)?.let { answerer -> runCatching { answerer.close() } }
        val peer = answerers.remove(sid) ?: return
        peer.iceJob.cancel()
        peer.stateJob.cancel()
        core.detach(sid)
        runCatching { peer.answerer.close() }
    }

    override fun close() {
        if (closed) return
        closed = true
        val bound = synchronized(lock) {
            val b = boundConnect
            boundConnect = null
            ++connectBindingGen
            if (b != null) clearBindingCallbacks(b)
            invalidateSignallingLocked()
            b
        }
        if (bound == null) runCatching { detachConnect(connectProvider()) }
        core.closeAll()
        backendCollector?.cancel()
        backendCollector = null
        capsLoop?.cancel()
        capsLoop = null
    }

    private fun JsonObject.str(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content
            ?.takeIf { it.isNotEmpty() }

    companion object {
        const val PREF_HOST = "focus.host"
        private const val MAX_PEERS = 4
        private const val MAX_PENDING_ICE = 32
    }
}
