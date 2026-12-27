package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.ui.YtSyncOfferUi
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Desktop side of the E2EE YouTube Music session transfer (`yt.sync.req` / `yt.sync.res` / `yt.sync.ack`):
 *
 * - **Sender (PC -> Phone):** [show] offers a short-lived QR (`ui`), seals the stored cookies for the one device
 *   that scans it and wipes the one-time key on [cancel]/expiry.
 * - **Receiver (Phone -> PC):** [receiveFromUri] parses a phone QR, asks the phone over Connect for the sealed
 *   session, decrypts it locally and hands the cookie header to [onCookiesReceived].
 */
class DesktopYtSyncHost(
    private val connect: ConnectClient,
    private val scope: CoroutineScope,
    private val cookiesProvider: () -> String?,
    private val onCookiesReceived: suspend (String) -> Boolean,
) {
    /** Convenience wiring against [DesktopYouTubeAuth] (sender reads persisted cookies, receiver applies them). */
    constructor(connect: ConnectClient, scope: CoroutineScope, auth: DesktopYouTubeAuth) : this(
        connect = connect,
        scope = scope,
        cookiesProvider = { auth.currentCookieHeader() },
        onCookiesReceived = { auth.applySyncedCookies(it) },
    )

    private val lock = Any()
    private var offer: YtSyncOffer? = null
    private var expiresAtMs = 0L
    private var sent = false
    private var done = false
    private var failure: String? = null
    private var ticker: Job? = null
    internal var nowMs: () -> Long = { Platform.nowMs() }

    private val _ui = MutableStateFlow(YtSyncOfferUi())
    val ui: StateFlow<YtSyncOfferUi> = _ui.asStateFlow()

    /** Wires the Connect handlers; safe to call more than once. */
    fun start() {
        connect.onYtSyncRequest = ::onRequest
        connect.onYtSyncAck = { _, sid, ok, error -> onAck(sid, ok, error) }
    }

    /** Starts a new offer; the sheet's refresh button does the same. */
    fun show() {
        val state = connect.ui.value
        val deviceId = state.deviceId?.takeIf { it.isNotBlank() }
        when {
            deviceId == null || !state.linked ->
                return fail(tr("Устройство не привязано", "This device is not linked"))
            !state.ready ->
                return fail(tr("Нет связи с сервером — попробуйте ещё раз", "No connection to the server — try again"))
            !hasSession(cookiesProvider()) ->
                return fail(tr("Сначала войдите в YouTube Music", "Sign in to YouTube Music first"))
        }
        val fresh = createYtSyncOffer(deviceId)
        synchronized(lock) {
            offer?.key?.fill(0)
            offer = fresh
            expiresAtMs = nowMs() + TTL_MS
            sent = false
            done = false
            failure = null
        }
        publish()
        ticker?.cancel()
        ticker = scope.launch {
            while (true) {
                delay(1_000)
                val finished = synchronized(lock) { offer == null || done || nowMs() >= expiresAtMs }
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

    /** Test hook: the live one-time key of the current offer, so tests can assert it is wiped on [cancel]. */
    internal fun activeOfferKeyForTest(): ByteArray? = synchronized(lock) { offer?.key }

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
            if (held == null || sent || done || nowMs() >= expiresAtMs || !sameSid(held.sid, sid)) {
                scope.launch { connect.sendYtSyncRes(from, reqId, sid, error = "expired") }
                return
            }
            // One request per code: the key is spent here even if sealing fails below. The request works on its
            // own copy, so a cancel or refresh that wipes the offer's key cannot clear the material mid-seal.
            deviceId = held.deviceId
            key = held.key.copyOf()
            sent = true
        }
        publish()
        try {
            val cookies = cookiesProvider()
            if (!hasSession(cookies)) {
                scope.launch { connect.sendYtSyncRes(from, reqId, sid, error = "not_signed_in") }
                return
            }
            val sealed = runCatching {
                sealYtSync(key, sid, deviceId, from, challenge, cookies!!)
            }.getOrElse {
                scope.launch { connect.sendYtSyncRes(from, reqId, sid, error = "expired") }
                return
            }
            scope.launch { connect.sendYtSyncRes(from, reqId, sid, nonce = sealed.first, ct = sealed.second) }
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
                remainingSec = if (held == null) 0 else ((expiresAtMs - nowMs()) / 1_000).coerceAtLeast(0).toInt(),
                sent = sent,
                done = done,
                error = failure,
            )
        }
    }

    /**
     * Phone -> PC: scans a phone's `xmusic://yt-sync` QR, requests the sealed session over Connect and applies it.
     * The ephemeral key and challenge are wiped/one-shot; the returned cookie header is never logged.
     */
    suspend fun receiveFromUri(rawUri: String): Result<String> {
        val payload = parseYtSyncUri(rawUri)
            ?: return Result.failure(IllegalStateException(tr("Это не QR-код xMusic", "This is not an xMusic QR code")))
        var gotRes = false
        return try {
            val challengeBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(challengeBytes)
            val (nonce, ct) = connect.requestYtSync(payload.deviceId, payload.sid, challenge).getOrThrow()
            gotRes = true
            val myDid = connect.ui.value.deviceId?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException(tr("Устройство не привязано", "This device is not linked"))
            val cookie = decryptYtSync(payload.key, payload.sid, payload.deviceId, myDid, challenge, nonce, ct)
            if (!onCookiesReceived(cookie)) {
                throw IllegalStateException(tr("Не удалось сохранить сессию в хранилище", "Could not save session to storage"))
            }
            runCatching { connect.sendYtSyncAck(payload.deviceId, payload.sid, ok = true) }
            Result.success(cookie)
        } catch (e: CancellationException) {
            if (gotRes) runCatching { connect.sendYtSyncAck(payload.deviceId, payload.sid, ok = false, error = "cancelled") }
            throw e
        } catch (e: Throwable) {
            val msg = e.message ?: tr("Не удалось получить сессию с другого устройства", "Could not get the session from the other device")
            if (gotRes) runCatching { connect.sendYtSyncAck(payload.deviceId, payload.sid, ok = false, error = msg) }
            Result.failure(IllegalStateException(msg))
        } finally {
            payload.key.fill(0)
        }
    }

    private fun hasSession(cookies: String?): Boolean =
        !cookies.isNullOrBlank() && ("__Secure-3PAPISID=" in cookies || "SAPISID=" in cookies)

    private fun sameSid(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    private companion object {
        const val TTL_MS = 180_000L
    }
}
