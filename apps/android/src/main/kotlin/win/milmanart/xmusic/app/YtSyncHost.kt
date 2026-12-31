package win.milmanart.xmusic.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import win.milmanart.xmusic.connect.ConnectClient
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
    /** Deterministic test seam invoked before final `yt.sync.res` delivery. */
    internal var beforeFinalDeliveryForTest: (suspend () -> Unit)? = null

    private val _ui = MutableStateFlow(YtSyncOfferUi())
    val ui: StateFlow<YtSyncOfferUi> = _ui.asStateFlow()

    /** Wires the Connect handlers; safe to call more than once. */
    fun start() {
        app.connect.onYtSyncRequest = ::onRequest
        app.connect.onYtSyncAck = { from, sid, ok, error -> onAck(from, sid, ok, error) }
    }

    /** Starts a new offer; the sheet's «Обновить» does the same. Errors are stable machine codes. */
    fun show() {
        if (stopped) return
        val ui = app.connect.ui.value
        val deviceId = ui.deviceId?.takeIf { it.isNotBlank() }
        when {
            deviceId == null || !ui.linked -> return fail("not_linked")
            !ui.ready -> return fail("offline")
        }
        val cookies = app.currentYouTubeCookie()
        if (!hasYouTubeSessionCookie(cookies)) return fail("not_signed_in")
        val fresh = createYtSyncOffer(deviceId)
        val ticket = app.connect.syncSession.value
        val epoch = app.ytSessionEpoch
        val oldTicker: Job?
        val gen: Long
        synchronized(lock) {
            if (stopped) {
                fresh.key.fill(0)
                return
            }
            oldTicker = ticker
            ticker = null
            state.start(fresh)
            offerTicket = ticket
            offerEpoch = epoch
            gen = state.generation
            _ui.value = state.snapshotUi()
        }
        oldTicker?.cancel()
        val newTicker = scope.launch {
            while (true) {
                delay(1_000)
                var stop = false
                synchronized(lock) {
                    if (stopped || state.generation != gen || state.offer !== fresh) {
                        stop = true
                    } else if (state.done) {
                        stop = true
                    } else if (!liveReadyLocked()) {
                        state.cancel()
                        _ui.value = state.snapshotUi()
                        stop = true
                    } else if (state.expireIfDue()) {
                        _ui.value = state.snapshotUi()
                        stop = true
                    } else {
                        _ui.value = state.snapshotUi()
                    }
                }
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
    fun cancel() {
        val oldTicker: Job?
        synchronized(lock) {
            oldTicker = ticker
            ticker = null
            state.cancel()
            offerTicket = null
            _ui.value = state.snapshotUi()
        }
        oldTicker?.cancel()
    }

    private fun fail(message: String) {
        val oldTicker: Job?
        synchronized(lock) {
            oldTicker = ticker
            ticker = null
            state.fail(message)
            offerTicket = null
            _ui.value = state.snapshotUi()
        }
        oldTicker?.cancel()
    }

    private fun liveReadyLocked(): Boolean {
        if (stopped) return false
        val held = state.offer ?: return false
        if (!state.isLiveNow()) return false
        val ui = app.connect.ui.value
        val deviceId = ui.deviceId?.takeIf { it.isNotBlank() } ?: return false
        if (!ui.linked || !ui.ready || deviceId != held.deviceId) return false
        val ticket = offerTicket ?: return false
        if (app.connect.syncSession.value !== ticket) return false
        if (!app.connect.isCurrent(ticket)) return false
        return app.ytSessionEpoch == offerEpoch
    }

    private fun onRequest(from: String, reqId: Int, sid: String, challenge: String) {
        val request: YtSyncOfferState.HeldRequest
        val pinnedTicket: ConnectClient.SyncSession
        synchronized(lock) {
            val live = liveReadyLocked()
            val ticket = offerTicket
            if (!live || ticket == null) {
                scope.launch { app.connect.sendYtSyncRes(from, reqId, sid, error = "expired") }
                return
            }
            val begun = state.beginRequest(from, sid, liveReady = true)
            if (begun == null) {
                scope.launch { app.connect.sendYtSyncRes(from, reqId, sid, error = "expired") }
                return
            }
            request = begun
            pinnedTicket = ticket
            _ui.value = state.snapshotUi()
        }
        val sendJob = scope.launch(Dispatchers.IO) {
            try {
                val cookies = app.currentYouTubeCookie()
                if (!hasYouTubeSessionCookie(cookies)) {
                    scope.launch { app.connect.sendYtSyncRes(from, reqId, sid, error = "not_signed_in") }
                    return@launch
                }
                val sealed = runCatching {
                    sealYtSync(request.key, sid, request.offer.deviceId, from, challenge, cookies!!)
                }.getOrElse {
                    scope.launch { app.connect.sendYtSyncRes(from, reqId, sid, error = "expired") }
                    return@launch
                }
                val stillValid = synchronized(lock) {
                    liveReadyLocked() && state.requestStillValid(request, liveReady = true)
                }
                if (stillValid) {
                    scope.launch {
                        beforeFinalDeliveryForTest?.invoke()
                        // Pin delivery to the original live ticket and revalidate cancel/expiry/reconnect immediately
                        // before writing so a replacement socket never receives the old sealed session.
                        app.connect.sendYtSyncRes(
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
        sendJob.invokeOnCompletion { request.key.fill(0) }
    }

    private fun onAck(from: String, sid: String, ok: Boolean, error: String) {
        var oldTicker: Job? = null
        val applied = synchronized(lock) {
            if (state.offer == null) return
            val changed = state.onAck(from, sid, ok, error)
            if (changed && ok) {
                oldTicker = ticker
                ticker = null
            }
            if (changed) _ui.value = state.snapshotUi()
            changed
        }
        if (applied) oldTicker?.cancel()
    }

    internal fun activeOfferKeyForTest(): ByteArray? = synchronized(lock) { state.offer?.key }

    internal fun offerStateForTest(): YtSyncOfferState = synchronized(lock) { state }
}
