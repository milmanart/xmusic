package win.milmanart.xmusic.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.linkShownReference
import win.milmanart.xmusic.crashLogger
import win.milmanart.xmusic.ui.YtSyncOfferUi

/**
 * This phone as the sender of its YouTube Music session (the PC's «Показать QR»): it offers a short-lived QR, seals the
 * cookies for the one device that scans it and reports the outcome. Hardened to match the desktop host:
 * one request per code, exact recipient/SID ACK verification, key wipe on cancel/expiry/successful ACK (`ok=true`;
 * a failed ACK keeps the key until retry/cancel/expiry), live Connect session ticket + YouTube session epoch pinning,
 * and allowlisted UI/ACK error categories.
 */
class YtSyncHost(private val app: XMusicApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + crashLogger("ytSyncHost"))
    private val lock = Any()
    private val state = YtSyncOfferState()
    private var ticker: Job? = null
    private var offerTicket: ConnectClient.SyncSession? = null
    private var offerEpoch = 0L
    private var stopped = false
    private val deliveryJobs = mutableSetOf<Job>()
    private val bindLock = Any()
    private var boundClient: ConnectClient? = null
    private val requestHandler: (String, Int, String, String) -> Unit = { from, reqId, sid, challenge ->
        onRequest(from, reqId, sid, challenge, null, null)
    }
    private val linkRequestHandler: (String, Int, String, String, String, ConnectClient.SyncSession?) -> Unit =
        { from, reqId, sid, challenge, linkId, session ->
            onRequest(from, reqId, sid, challenge, linkId, session)
        }
    private val ackHandler: (String, String, Boolean, String) -> Unit = { from, sid, ok, error ->
        onAck(from, sid, ok, error)
    }
    /** Deterministic test seam invoked before final `yt.sync.res` delivery. */
    internal var beforeFinalDeliveryForTest: (suspend () -> Unit)? = null
    /** Deterministic test seam invoked once the final delivery job has fully settled (including cancellation). */
    internal var onFinalDeliveryFinishedForTest: (() -> Unit)? = null

    private fun drainDeliveryJobsLocked(): List<Job> {
        if (deliveryJobs.isEmpty()) return emptyList()
        val jobs = deliveryJobs.toList()
        deliveryJobs.clear()
        return jobs
    }

    private val _ui = MutableStateFlow(YtSyncOfferUi())
    val ui: StateFlow<YtSyncOfferUi> = _ui.asStateFlow()

    /** Wires the Connect handlers on a specific/current client; safe to call more than once and on replacement. */
    internal fun rebindConnect(client: ConnectClient? = app.connect) {
        val c = client ?: return
        var oldTicker: Job? = null
        var staleJobs: List<Job> = emptyList()
        synchronized(bindLock) {
            val old = boundClient
            if (old === c) return
            boundClient = c
            if (old != null) {
                runCatching { if (old.onYtSyncRequest === requestHandler) old.onYtSyncRequest = null }
                runCatching { if (old.onLinkYtSyncRequest === linkRequestHandler) old.onLinkYtSyncRequest = null }
                runCatching { if (old.onYtSyncAck === ackHandler) old.onYtSyncAck = null }
            }
            c.onYtSyncRequest = requestHandler
            c.onLinkYtSyncRequest = linkRequestHandler
            c.onYtSyncAck = ackHandler
            // An offer pinned to the previous endpoint/client cannot survive rebinding.
            if (old != null) {
                synchronized(lock) {
                    oldTicker = ticker
                    ticker = null
                    if (state.offer != null) {
                        state.cancel()
                        offerTicket = null
                        _ui.value = state.snapshotUi()
                    }
                    staleJobs = drainDeliveryJobsLocked()
                }
            }
        }
        oldTicker?.cancel()
        staleJobs.forEach { it.cancel() }
    }

    /** Wires the Connect handlers; safe to call more than once. */
    fun start() {
        rebindConnect(app.connect)
    }

    /** Starts a new offer; the sheet's «Обновить» does the same. Errors are stable machine codes. */
    fun show() {
        if (stopped) return
        val client = app.connect
        rebindConnect(client)
        val ui = client.ui.value
        val deviceId = ui.deviceId?.takeIf { it.isNotBlank() }
        when {
            deviceId == null || !ui.linked -> return fail("not_linked")
            !ui.ready -> return fail("offline")
        }
        // Single atomic epoch+cookie snapshot through the publication gate; a replacement login in progress
        // blocks here until its epoch is published, so the offer can never bind the wrong cookie to an old epoch.
        val snapshot = app.currentYouTubeCookieSnapshot()
        if (snapshot == null || !hasYouTubeSessionCookie(snapshot.cookie)) return fail("not_signed_in")
        val fresh = createYtSyncOffer(deviceId)
        val ticket = client.syncSession.value
        val epoch = snapshot.epoch
        val oldTicker: Job?
        val staleJobs: List<Job>
        val gen: Long
        synchronized(lock) {
            if (stopped) {
                fresh.key.fill(0)
                return
            }
            oldTicker = ticker
            ticker = null
            staleJobs = drainDeliveryJobsLocked()
            state.start(fresh)
            offerTicket = ticket
            offerEpoch = epoch
            gen = state.generation
            _ui.value = state.snapshotUi()
        }
        oldTicker?.cancel()
        staleJobs.forEach { it.cancel() }
        val newTicker = scope.launch {
            while (true) {
                delay(1_000)
                var stop = false
                var jobsToCancel: List<Job> = emptyList()
                synchronized(lock) {
                    if (stopped || state.generation != gen || state.offer !== fresh) {
                        stop = true
                    } else if (state.done) {
                        stop = true
                    } else if (!liveReadyLocked()) {
                        if (state.linkId != null) state.fail("offline") else state.cancel()
                        jobsToCancel = drainDeliveryJobsLocked()
                        _ui.value = state.snapshotUi()
                        stop = true
                    } else if (state.expireIfDue()) {
                        jobsToCancel = drainDeliveryJobsLocked()
                        _ui.value = state.snapshotUi()
                        stop = true
                    } else {
                        _ui.value = state.snapshotUi()
                    }
                }
                jobsToCancel.forEach { it.cancel() }
                if (stop) break
            }
        }
        synchronized(lock) {
            if (!stopped && state.generation == gen && state.offer === fresh) {
                ticker?.cancel()
                ticker = newTicker
            } else {
                newTicker.cancel()
            }
        }
    }

    /** Starts a targeted automatic offer bound to broker prompt [rid] for requester [fromDeviceId]. */
    fun showAutomatic(rid: String, fromDeviceId: String, expiresTs: Long) {
        if (stopped) return
        val client = app.connect
        rebindConnect(client)
        val ui = client.ui.value
        val deviceId = ui.deviceId?.takeIf { it.isNotBlank() }
        when {
            deviceId == null || !ui.linked -> return failAutomatic(rid, "not_linked")
            !ui.ready -> return failAutomatic(rid, "offline")
        }
        val snapshot = app.currentYouTubeCookieSnapshot()
        if (snapshot == null || !hasYouTubeSessionCookie(snapshot.cookie)) return failAutomatic(rid, "not_signed_in")
        val fresh = createYtSyncOffer(deviceId)
        val ticket = client.syncSession.value
        val epoch = snapshot.epoch
        val remainingMs = (expiresTs - client.serverNowMs()).coerceIn(0L, 90_000L)
        val localDeadline = win.milmanart.xmusic.Platform.nowMs() + remainingMs
        val oldTicker: Job?
        val staleJobs: List<Job>
        val gen: Long
        synchronized(lock) {
            if (stopped) {
                fresh.key.fill(0)
                return
            }
            oldTicker = ticker
            ticker = null
            staleJobs = drainDeliveryJobsLocked()
            state.start(
                fresh,
                linkId = rid,
                ref = linkShownReference(fresh.sid),
                preboundRecipient = fromDeviceId,
                expiresAtMsOverride = localDeadline,
            )
            offerTicket = ticket
            offerEpoch = epoch
            gen = state.generation
            _ui.value = state.snapshotUi()
        }
        oldTicker?.cancel()
        staleJobs.forEach { it.cancel() }
        val newTicker = scope.launch {
            while (true) {
                delay(1_000)
                var stop = false
                var jobsToCancel: List<Job> = emptyList()
                synchronized(lock) {
                    if (stopped || state.generation != gen || state.offer !== fresh) {
                        stop = true
                    } else if (state.done) {
                        stop = true
                    } else if (!liveReadyLocked()) {
                        if (state.linkId != null) state.fail("offline") else state.cancel()
                        jobsToCancel = drainDeliveryJobsLocked()
                        _ui.value = state.snapshotUi()
                        stop = true
                    } else if (state.expireIfDue()) {
                        jobsToCancel = drainDeliveryJobsLocked()
                        _ui.value = state.snapshotUi()
                        stop = true
                    } else {
                        _ui.value = state.snapshotUi()
                    }
                }
                jobsToCancel.forEach { it.cancel() }
                if (stop) break
            }
        }
        synchronized(lock) {
            if (!stopped && state.generation == gen && state.offer === fresh) {
                ticker?.cancel()
                ticker = newTicker
            } else {
                newTicker.cancel()
            }
        }
    }

    /** Ends the offer; its key never outlives the code on screen. */
    fun cancel() = cancelWhere { true }

    /** Scoped manual-offer cancel: a newer automatic prompt offer is left untouched. */
    fun cancelManual() = cancelWhere { it == null }

    /** Scoped automatic-offer cancel (optionally only [rid]); never cancels a manual offer. */
    fun cancelAutomatic(rid: String? = null) = cancelWhere { current ->
        current != null && (rid == null || current == rid)
    }

    private fun cancelWhere(matches: (String?) -> Boolean) {
        val oldTicker: Job?
        val staleJobs: List<Job>
        synchronized(lock) {
            if (!matches(state.linkId)) return
            oldTicker = ticker
            ticker = null
            state.cancel()
            offerTicket = null
            staleJobs = drainDeliveryJobsLocked()
            _ui.value = state.snapshotUi()
        }
        oldTicker?.cancel()
        staleJobs.forEach { it.cancel() }
    }

    private fun fail(message: String) {
        val oldTicker: Job?
        val staleJobs: List<Job>
        synchronized(lock) {
            oldTicker = ticker
            ticker = null
            state.failManual(message)
            offerTicket = null
            staleJobs = drainDeliveryJobsLocked()
            _ui.value = state.snapshotUi()
        }
        oldTicker?.cancel()
        staleJobs.forEach { it.cancel() }
    }

    /** Automatic prompt validation failed before a QR exists: keep rid so B can show its error/fallback. */
    private fun failAutomatic(rid: String, message: String) {
        val oldTicker: Job?
        val staleJobs: List<Job>
        synchronized(lock) {
            oldTicker = ticker
            ticker = null
            state.failForLink(rid, message)
            offerTicket = null
            staleJobs = drainDeliveryJobsLocked()
            _ui.value = state.snapshotUi()
        }
        oldTicker?.cancel()
        staleJobs.forEach { it.cancel() }
    }

    private fun liveReadyLocked(): Boolean {
        if (stopped) return false
        val held = state.offer ?: return false
        if (!state.isLiveNow()) return false
        val client = boundClient ?: return false
        val ui = client.ui.value
        val deviceId = ui.deviceId?.takeIf { it.isNotBlank() } ?: return false
        if (!ui.linked || !ui.ready || deviceId != held.deviceId) return false
        val ticket = offerTicket ?: return false
        if (client.syncSession.value !== ticket) return false
        if (!client.isCurrent(ticket)) return false
        return app.ytSessionEpoch == offerEpoch
    }

    private fun sendExpiredPinnedLocked(from: String, reqId: Int, sid: String) {
        val client = boundClient ?: return
        val ticket = offerTicket ?: client.syncSession.value ?: return
        client.trySendYtSyncRes(
            from,
            reqId,
            sid,
            error = "expired",
            expectedSession = ticket,
            authorize = { synchronized(lock) { boundClient === client && client.syncSession.value === ticket } },
        )
    }

    private fun sendPinnedError(
        from: String,
        reqId: Int,
        sid: String,
        error: String,
        pinnedClient: ConnectClient,
        pinnedTicket: ConnectClient.SyncSession,
    ) {
        pinnedClient.trySendYtSyncRes(
            from,
            reqId,
            sid,
            error = error,
            expectedSession = pinnedTicket,
            authorize = { synchronized(lock) { boundClient === pinnedClient } },
        )
    }

    private fun onRequest(
        from: String,
        reqId: Int,
        sid: String,
        challenge: String,
        requestLinkId: String?,
        dispatchTicket: ConnectClient.SyncSession?,
    ) {
        val request: YtSyncOfferState.HeldRequest
        val pinnedTicket: ConnectClient.SyncSession
        val pinnedClient: ConnectClient
        val requestEpoch: Long
        val sendJob: Job
        synchronized(lock) {
            val live = liveReadyLocked()
            val ticket = offerTicket
            val client = boundClient
            if (!live || ticket == null || client == null || (dispatchTicket != null && dispatchTicket !== ticket)) {
                sendExpiredPinnedLocked(from, reqId, sid)
                return
            }
            val begun = state.beginRequest(from, sid, liveReady = true, requestLinkId = requestLinkId)
            if (begun == null) {
                sendExpiredPinnedLocked(from, reqId, sid)
                return
            }
            request = begun
            pinnedTicket = ticket
            pinnedClient = client
            requestEpoch = offerEpoch
            _ui.value = state.snapshotUi()
            // Launch and register under the revocation lock so cancel/expire/refresh cannot miss this job.
            sendJob = scope.launch(Dispatchers.IO) {
                try {
                    // Generation-bound cookie read: returns nothing if a replacement YouTube login is being
                    // published or has already replaced this offer's epoch.
                    val cookies = app.youtubeCookieForEpoch(requestEpoch)
                    if (!hasYouTubeSessionCookie(cookies)) {
                        sendPinnedError(from, reqId, sid, "not_signed_in", pinnedClient, pinnedTicket)
                        return@launch
                    }
                    val sealed = runCatching {
                        sealYtSync(request.key, sid, request.offer.deviceId, from, challenge, cookies!!)
                    }.getOrElse {
                        sendPinnedError(from, reqId, sid, "expired", pinnedClient, pinnedTicket)
                        return@launch
                    }
                    beforeFinalDeliveryForTest?.invoke()
                    currentCoroutineContext().ensureActive()
                    // Final admission is serialized with revocation under the host lock and never suspends on
                    // outgoing backpressure: trySend either queues immediately or fails without a later retry.
                    val client = boundClient ?: return@launch
                    synchronized(lock) {
                        val stillValid = liveReadyLocked() && state.requestStillValid(request, liveReady = true)
                        if (stillValid && client === pinnedClient) {
                            client.trySendYtSyncRes(
                                from,
                                reqId,
                                sid,
                                nonce = sealed.first,
                                ct = sealed.second,
                                expectedSession = pinnedTicket,
                                authorize = {
                                    synchronized(lock) {
                                        liveReadyLocked() && state.requestStillValid(request, liveReady = true)
                                    }
                                },
                            )
                        }
                    }
                } finally {
                    request.key.fill(0)
                }
            }
            deliveryJobs.add(sendJob)
        }
        sendJob.invokeOnCompletion {
            synchronized(lock) { deliveryJobs.remove(sendJob) }
            request.key.fill(0)
            onFinalDeliveryFinishedForTest?.invoke()
        }
    }

    private fun onAck(from: String, sid: String, ok: Boolean, error: String) {
        var oldTicker: Job? = null
        var staleJobs: List<Job> = emptyList()
        val applied = synchronized(lock) {
            if (state.offer == null) return
            val changed = state.onAck(from, sid, ok, error)
            if (changed && ok) {
                oldTicker = ticker
                ticker = null
                staleJobs = drainDeliveryJobsLocked()
            }
            if (changed) _ui.value = state.snapshotUi()
            changed
        }
        if (applied) {
            oldTicker?.cancel()
            staleJobs.forEach { it.cancel() }
        }
    }

    internal fun activeOfferKeyForTest(): ByteArray? = synchronized(lock) { state.offer?.key }

    internal fun offerStateForTest(): YtSyncOfferState = synchronized(lock) { state }
}
