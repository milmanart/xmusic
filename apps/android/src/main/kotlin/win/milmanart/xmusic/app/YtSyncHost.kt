package win.milmanart.xmusic.app

import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.crashLogger
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.ui.YtSyncOfferUi

/**
 * This phone as the sender of its YouTube Music session (the PC's «Показать QR»): it offers a short-lived QR, seals the
 * cookies for the one device that scans it and reports the outcome.
 */
class YtSyncHost(private val app: XMusicApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + crashLogger("ytSyncHost"))
    private val lock = Any()
    private var offer: YtSyncOffer? = null
    private var expiresAtMs = 0L
    private var sent = false
    private var done = false
    private var failure: String? = null
    private var ticker: Job? = null

    private val _ui = MutableStateFlow(YtSyncOfferUi())
    val ui: StateFlow<YtSyncOfferUi> = _ui.asStateFlow()

    /** Wires the Connect handlers; safe to call more than once. */
    fun start() {
        app.connect.onYtSyncRequest = ::onRequest
        app.connect.onYtSyncAck = { _, sid, ok, error -> onAck(sid, ok, error) }
    }

    /** Starts a new offer; the sheet's «Обновить» does the same. */
    fun show() {
        val state = app.connect.ui.value
        val deviceId = state.deviceId?.takeIf { it.isNotBlank() }
        when {
            deviceId == null || !state.linked ->
                return fail(tr("Устройство не привязано", "This device is not linked"))
            !state.ready ->
                return fail(tr("Нет связи с сервером — попробуйте ещё раз", "No connection to the server — try again"))
            !hasSession(app.ytSecrets.get()) ->
                return fail(tr("Сначала войдите в YouTube Music", "Sign in to YouTube Music first"))
        }
        val fresh = createYtSyncOffer(deviceId)
        synchronized(lock) {
            offer?.key?.fill(0)
            offer = fresh
            expiresAtMs = Platform.nowMs() + TTL_MS
            sent = false
            done = false
            failure = null
        }
        publish()
        ticker?.cancel()
        ticker = scope.launch {
            while (true) {
                delay(1_000)
                val finished = synchronized(lock) { offer == null || done || Platform.nowMs() >= expiresAtMs }
                publish()
                if (finished) break
            }
        }
    }

    /** Ends the offer; its key never outlives the code on screen. */
    fun cancel() {
        ticker?.cancel()
        ticker = null
        synchronized(lock) {
            offer?.key?.fill(0)
            offer = null
            sent = false
            done = false
            failure = null
        }
        publish()
    }

    private fun fail(message: String) {
        ticker?.cancel()
        ticker = null
        synchronized(lock) {
            offer?.key?.fill(0)
            offer = null
            sent = false
            done = false
            failure = message
        }
        publish()
    }

    private fun onRequest(from: String, reqId: Int, sid: String, challenge: String) {
        val deviceId: String
        val key: ByteArray
        synchronized(lock) {
            val held = offer
            if (held == null || sent || done || Platform.nowMs() >= expiresAtMs || !sameSid(held.sid, sid)) {
                scope.launch { app.connect.sendYtSyncRes(from, reqId, sid, error = "expired") }
                return
            }
            // One request per code: the key is spent here even if sealing fails below. The request works on its own
            // copy, so a cancel or refresh that wipes the offer's key cannot clear the material mid-seal.
            deviceId = held.deviceId
            key = held.key.copyOf()
            sent = true
        }
        publish()
        try {
            val cookies = app.ytSecrets.get()
            if (!hasSession(cookies)) {
                scope.launch { app.connect.sendYtSyncRes(from, reqId, sid, error = "not_signed_in") }
                return
            }
            val sealed = runCatching {
                sealYtSync(key, sid, deviceId, from, challenge, cookies!!)
            }.getOrElse {
                scope.launch { app.connect.sendYtSyncRes(from, reqId, sid, error = "expired") }
                return
            }
            scope.launch { app.connect.sendYtSyncRes(from, reqId, sid, nonce = sealed.first, ct = sealed.second) }
        } finally {
            key.fill(0)
        }
    }

    private fun onAck(sid: String, ok: Boolean, error: String) {
        synchronized(lock) {
            val held = offer ?: return
            if (!sameSid(held.sid, sid)) return
            if (ok) {
                done = true
                failure = null
            } else {
                failure = error.ifBlank { "save_failed" }
            }
        }
        publish()
    }

    private fun publish() {
        _ui.value = synchronized(lock) {
            val held = offer
            YtSyncOfferUi(
                uri = held?.uri,
                remainingSec = if (held == null) 0 else ((expiresAtMs - Platform.nowMs()) / 1_000).coerceAtLeast(0).toInt(),
                sent = sent,
                done = done,
                error = failure,
            )
        }
    }

    private fun hasSession(cookies: String?): Boolean =
        !cookies.isNullOrBlank() && ("__Secure-3PAPISID=" in cookies || "SAPISID=" in cookies)

    private fun sameSid(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    private companion object {
        const val TTL_MS = 180_000L  // as on the PC
    }
}
