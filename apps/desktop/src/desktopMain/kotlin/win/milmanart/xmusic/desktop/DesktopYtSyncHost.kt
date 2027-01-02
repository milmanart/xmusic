package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectException
import win.milmanart.xmusic.connect.linkShownReference
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.ui.YtSyncOfferUi
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Desktop side of the E2EE YouTube Music session transfer (`yt.sync.req` / `yt.sync.res` / `yt.sync.ack`):
 *
 * - **Sender (PC -> Phone):** [show] offers a short-lived QR (`ui`), seals the stored cookies for the one device
 *   that scans it and wipes the one-time key immediately when that request copies it for sealing (and on
 *   [cancel]/expiry). Expiry drops the URI and wipes the key while the sheet shows "Code expired"; late operations
 *   from an old offer can never send data to a later recipient.
 * - **Receiver (Phone -> PC):** [receiveFromUri] parses a phone QR, checks the live linked/ready Connect session and
 *   ticket, asks the phone for the sealed session, decrypts it locally and hands the cookie header to
 *   [onCookiesReceived]. Failures are reduced to fixed localized messages and stable ACK categories.
 */
open class DesktopYtSyncHost(
    private val connect: ConnectClient,
    private val scope: CoroutineScope,
    private val cookiesProvider: () -> String?,
    private val onCookiesReceived: suspend (String) -> Boolean,
    private val sessionIdentity: () -> Any? = { null },
) {
    /** Convenience wiring against [DesktopYouTubeAuth] (sender reads persisted cookies, receiver applies them). */
    constructor(connect: ConnectClient, scope: CoroutineScope, auth: DesktopYouTubeAuth) : this(
        connect = connect,
        scope = scope,
        cookiesProvider = { auth.currentCookieHeader() },
        onCookiesReceived = { auth.applySyncedCookies(it) },
        sessionIdentity = { auth.sessionEpoch },
    )

    private val lock = Any()
    private val receiveInFlight = AtomicBoolean(false)
    private var offer: YtSyncOffer? = null
    private var expiresAtMs = 0L
    private var sent = false
    private var done = false
    private var failure: String? = null
    private var expectedRecipient: String? = null
    private var ticker: Job? = null
    private var offerGeneration = 0L
    private var offerSessionIdentity: Any? = null
    private var offerTicket: ConnectClient.SyncSession? = null
    private var offerAuthorization: (() -> Boolean)? = null
    private var offerLinkRid: String? = null
    private var offerRef: String? = null
    private var admissionGeneration = 0L
    @Volatile private var stopped = false
    private val deliveryJobs = mutableSetOf<Job>()
    internal var nowMs: () -> Long = { Platform.nowMs() }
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

    /** Wires the Connect handlers; safe to call more than once. */
    fun start() {
        connect.onYtSyncRequest = { from, reqId, sid, challenge -> onRequest(from, reqId, sid, challenge, null, null) }
        connect.onLinkYtSyncRequest = { from, reqId, sid, challenge, linkId, session ->
            if (session != null && connect.isCurrent(session)) {
                onRequest(from, reqId, sid, challenge, linkId, session)
            }
        }
        connect.onYtSyncAck = { from, sid, ok, error -> onAck(from, sid, ok, error) }
    }

    private fun failLocked(message: String) {
        offer?.key?.fill(0)
        offer = null
        expiresAtMs = 0L
        sent = false
        done = false
        expectedRecipient = null
        offerAuthorization = null
        offerLinkRid = null
        offerRef = null
        failure = message
        offerGeneration += 1
    }

    private fun fail(message: String) {
        val oldTicker: Job?
        val staleJobs: List<Job>
        synchronized(lock) {
            oldTicker = ticker
            ticker = null
            failLocked(message)
            staleJobs = drainDeliveryJobsLocked()
        }
        oldTicker?.cancel()
        staleJobs.forEach { it.cancel() }
        publish()
    }

    /** Starts a new manual offer; the sheet's refresh button does the same. Errors are stable machine codes. */
    fun show() = showInternal(authorizePublication = null, authorizeOffer = null)

    internal fun showAuthorized(authorizePublication: () -> Boolean, authorizeOffer: () -> Boolean) =
        showInternal(authorizePublication, authorizeOffer)

    /** Starts a targeted automatic offer bound to [rid] and requester [fromDeviceId] with prompt expiry cap. */
    internal fun showAutomatic(
        rid: String,
        fromDeviceId: String,
        expiresTs: Long,
        authorizePublication: () -> Boolean,
        authorizeOffer: () -> Boolean,
    ) = showInternal(
        authorizePublication = authorizePublication,
        authorizeOffer = authorizeOffer,
        autoRid = rid,
        autoRecipient = fromDeviceId,
        autoExpiresTs = expiresTs,
    )

    private fun showInternal(
        authorizePublication: (() -> Boolean)?,
        authorizeOffer: (() -> Boolean)?,
        autoRid: String? = null,
        autoRecipient: String? = null,
        autoExpiresTs: Long? = null,
    ) {
        if (stopped) return
        val startAdmission = synchronized(lock) {
            if (stopped) return
            admissionGeneration
        }
        val state = connect.ui.value
        val deviceId = state.deviceId?.takeIf { it.isNotBlank() }
        if (deviceId == null || !state.linked) {
            failAuthorized("not_linked", startAdmission, authorizePublication, autoRid)
            return
        }
        if (!state.ready) {
            failAuthorized("offline", startAdmission, authorizePublication, autoRid)
            return
        }
        val stored = runCatching { cookiesProvider() }
        val storedCookies = stored.getOrNull()
        if (stored.isFailure) {
            failAuthorized("save_failed", startAdmission, authorizePublication, autoRid)
            return
        }
        if (!hasSession(storedCookies)) {
            failAuthorized("not_signed_in", startAdmission, authorizePublication, autoRid)
            return
        }
        val fresh = createYtSyncOffer(deviceId)
        val ticket = connect.syncSession.value
        val identity = sessionIdentity()
        var oldTicker: Job? = null
        var staleJobs: List<Job> = emptyList()
        var gen = 0L
        synchronized(lock) {
            if (stopped || admissionGeneration != startAdmission ||
                (authorizePublication != null && !runCatching { authorizePublication() }.getOrDefault(false))
            ) {
                fresh.key.fill(0)
                return
            }
            oldTicker = ticker
            staleJobs = drainDeliveryJobsLocked()
            offer?.key?.fill(0)
            offer = fresh
            val ttlDeadline = nowMs() + TTL_MS
            val autoDeadline = autoExpiresTs?.let { serverDeadline ->
                val remaining = (serverDeadline - connect.serverNowMs()).coerceIn(0L, TTL_MS)
                nowMs() + remaining
            }
            expiresAtMs = if (autoDeadline != null) minOf(ttlDeadline, autoDeadline) else ttlDeadline
            sent = false
            done = false
            failure = null
            expectedRecipient = autoRecipient
            offerLinkRid = autoRid
            offerRef = autoRid?.let { linkShownReference(fresh.sid) }
            offerGeneration += 1
            gen = offerGeneration
            offerSessionIdentity = identity
            offerTicket = ticket
            offerAuthorization = authorizeOffer
            ticker = null
        }
        oldTicker?.cancel()
        staleJobs.forEach { it.cancel() }
        publish()
        val newTicker = scope.launch {
            while (true) {
                delay(1_000)
                var stop = false
                var jobsToCancel: List<Job> = emptyList()
                synchronized(lock) {
                    if (offer !== fresh || offerGeneration != gen || stopped) {
                        stop = true
                    } else if (done) {
                        stop = true
                    } else if (!liveReadyLocked(fresh, gen)) {
                        offer?.key?.fill(0)
                        offer = null
                        expiresAtMs = 0L
                        sent = false
                        done = false
                        expectedRecipient = null
                        offerAuthorization = null
                        failure = if (offerLinkRid != null) "offline" else null
                        offerGeneration += 1
                        jobsToCancel = drainDeliveryJobsLocked()
                        _ui.value = snapshotLocked()
                        stop = true
                    } else if (nowMs() >= expiresAtMs) {
                        // Expiry removes the offer material entirely; the sheet still renders "Code expired".
                        offer?.key?.fill(0)
                        offer = null
                        expiresAtMs = 0L
                        sent = false
                        done = false
                        expectedRecipient = null
                        offerAuthorization = null
                        failure = null
                        offerGeneration += 1
                        jobsToCancel = drainDeliveryJobsLocked()
                        _ui.value = snapshotLocked()
                        stop = true
                    } else {
                        _ui.value = snapshotLocked()
                    }
                }
                jobsToCancel.forEach { it.cancel() }
                if (stop) break
            }
        }
        synchronized(lock) {
            if (offer === fresh && offerGeneration == gen) {
                ticker?.cancel()
                ticker = newTicker
            } else {
                newTicker.cancel()
            }
        }
    }

    private fun failAuthorized(
        message: String,
        startAdmission: Long,
        authorizePublication: (() -> Boolean)?,
        autoRid: String? = null,
    ): Boolean {
        var oldTicker: Job? = null
        var staleJobs: List<Job> = emptyList()
        synchronized(lock) {
            if (stopped || admissionGeneration != startAdmission ||
                (authorizePublication != null && !runCatching { authorizePublication() }.getOrDefault(false))
            ) {
                return false
            }
            oldTicker = ticker
            ticker = null
            offerLinkRid = autoRid
            offerRef = null
            failLocked(message)
            staleJobs = drainDeliveryJobsLocked()
        }
        oldTicker?.cancel()
        staleJobs.forEach { it.cancel() }
        publish()
        return true
    }

    /** Ends the offer; its key never outlives the code on screen. */
    fun cancel() {
        cancelScoped(incrementAdmission = true) { true }
    }

    /**
     * Scoped manual-offer cancellation: leaves a newer automatic prompt/offer untouched. Safe if the host has already
     * published or started an automatic offer.
     */
    internal fun cancelManualOffer() {
        cancelScoped(incrementAdmission = false) { offerLinkRid == null }
    }

    /** Scoped automatic-offer cancellation (optionally only for [rid]); never touches a manual offer. */
    internal fun cancelAutomaticOffer(rid: String? = null) {
        cancelScoped(incrementAdmission = false) { currentRid ->
            currentRid != null && (rid == null || currentRid == rid)
        }
    }

    private fun cancelScoped(incrementAdmission: Boolean, matches: (String?) -> Boolean) {
        val oldTicker: Job?
        val staleJobs: List<Job>
        synchronized(lock) {
            if (stopped || !matches(offerLinkRid)) return
            if (incrementAdmission) admissionGeneration += 1
            oldTicker = ticker
            ticker = null
            offer?.key?.fill(0)
            offer = null
            expiresAtMs = 0L
            sent = false
            done = false
            failure = null
            expectedRecipient = null
            offerAuthorization = null
            offerLinkRid = null
            offerRef = null
            offerGeneration += 1
            staleJobs = drainDeliveryJobsLocked()
        }
        oldTicker?.cancel()
        staleJobs.forEach { it.cancel() }
        publish()
    }

    /** Shutdown: stops every timer and wipes any offer material without publishing late state. */
    internal fun stop() {
        val oldTicker: Job?
        val staleJobs: List<Job>
        synchronized(lock) {
            stopped = true
            admissionGeneration += 1
            oldTicker = ticker
            ticker = null
            offer?.key?.fill(0)
            offer = null
            expiresAtMs = 0L
            sent = false
            done = false
            failure = null
            expectedRecipient = null
            offerAuthorization = null
            offerLinkRid = null
            offerRef = null
            offerGeneration += 1
            staleJobs = drainDeliveryJobsLocked()
        }
        oldTicker?.cancel()
        staleJobs.forEach { it.cancel() }
        synchronized(lock) { _ui.value = YtSyncOfferUi() }
    }

    /** Test hook: the live one-time key of the current offer, so tests can assert it is wiped on [cancel]/expiry. */
    internal fun activeOfferKeyForTest(): ByteArray? = synchronized(lock) { offer?.key }

    private fun liveReadyLocked(token: YtSyncOffer, generation: Long): Boolean {
        if (stopped || offer !== token || offerGeneration != generation) return false
        val authorize = offerAuthorization
        if (authorize != null && !runCatching { authorize() }.getOrDefault(false)) return false
        if (nowMs() >= expiresAtMs) return false
        val state = connect.ui.value
        val deviceId = state.deviceId?.takeIf { it.isNotBlank() } ?: return false
        if (!state.linked || !state.ready || deviceId != token.deviceId) return false
        if (connect.syncSession.value !== offerTicket) return false
        val ticket = offerTicket ?: return false
        if (!connect.isCurrent(ticket)) return false
        return sessionIdentity() == offerSessionIdentity
    }

    private fun onRequest(
        from: String,
        reqId: Int,
        sid: String,
        challenge: String,
        linkId: String?,
        requestTicket: ConnectClient.SyncSession?,
    ) {
        val deviceId: String
        val key: ByteArray
        val token: YtSyncOffer
        val generation: Long
        val pinnedTicket: ConnectClient.SyncSession
        val sendJob: Job
        synchronized(lock) {
            val held = offer
            val ticket = offerTicket
            val boundRid = offerLinkRid
            val boundRecipient = if (boundRid != null) expectedRecipient else null
            val manual = boundRid == null
            val bindingOk = if (manual) {
                linkId == null
            } else {
                linkId == boundRid && from == boundRecipient
            }
            val valid = held != null && ticket != null && !sent && !done && !stopped &&
                nowMs() < expiresAtMs && sameSid(held.sid, sid) &&
                from.isNotBlank() && from != held.deviceId &&
                (requestTicket == null || requestTicket === ticket) &&
                bindingOk &&
                liveReadyLocked(held, offerGeneration)
            if (!valid) {
                val pinned = offerTicket
                scope.launch {
                    if (pinned != null && connect.isCurrent(pinned)) {
                        connect.trySendYtSyncRes(from, reqId, sid, error = "expired", expectedSession = pinned)
                    } else {
                        connect.sendYtSyncRes(from, reqId, sid, error = "expired")
                    }
                }
                return
            }
            val h = held!!
            // One request per code: the key is spent and URI retired here even if sealing fails below. The request
            // works on its own copy, so a cancel or refresh that wipes the offer's key cannot clear material mid-seal.
            deviceId = h.deviceId
            key = h.key.copyOf()
            // Strictly single-use: wipe the offer's key as soon as the one-shot seal job owns its copy.
            h.key.fill(0)
            h.retireUri()
            token = h
            generation = offerGeneration
            pinnedTicket = ticket!!
            sent = true
            expectedRecipient = from
            // Launch and register under the revocation lock so cancel/expire/refresh cannot miss this job.
            sendJob = scope.launch(Dispatchers.IO) {
                try {
                    val cookies = runCatching { cookiesProvider() }.getOrNull()
                    if (!hasSession(cookies)) {
                        connect.trySendYtSyncRes(
                            from, reqId, sid, error = "not_signed_in", expectedSession = pinnedTicket,
                        )
                        return@launch
                    }
                    val sealed = runCatching {
                        sealYtSync(key, sid, deviceId, from, challenge, cookies!!)
                    }.getOrElse {
                        connect.trySendYtSyncRes(
                            from, reqId, sid, error = "expired", expectedSession = pinnedTicket,
                        )
                        return@launch
                    }
                    beforeFinalDeliveryForTest?.invoke()
                    currentCoroutineContext().ensureActive()
                    // Final admission is serialized with revocation under the host lock and never suspends on
                    // outgoing backpressure: trySend either queues immediately or fails without a later retry.
                    synchronized(lock) {
                        val stillValid = liveReadyLocked(token, generation) && expectedRecipient == from &&
                            !done && nowMs() < expiresAtMs
                        if (stillValid) {
                            connect.trySendYtSyncRes(
                                from,
                                reqId,
                                sid,
                                nonce = sealed.first,
                                ct = sealed.second,
                                expectedSession = pinnedTicket,
                                authorize = {
                                    synchronized(lock) {
                                        liveReadyLocked(token, generation) && expectedRecipient == from &&
                                            !done && nowMs() < expiresAtMs
                                    }
                                },
                            )
                        }
                    }
                } finally {
                    key.fill(0)
                }
            }
            deliveryJobs.add(sendJob)
        }
        publish()
        sendJob.invokeOnCompletion {
            synchronized(lock) { deliveryJobs.remove(sendJob) }
            key.fill(0)
            onFinalDeliveryFinishedForTest?.invoke()
        }
    }

    private fun onAck(from: String, sid: String, ok: Boolean, error: String) {
        var oldTicker: Job? = null
        var staleJobs: List<Job> = emptyList()
        synchronized(lock) {
            val held = offer ?: return
            if (done || !sent) return
            if (expectedRecipient == null || expectedRecipient != from) return
            if (!sameSid(held.sid, sid)) return
            if (ok) {
                // Done is enough for the sheet to close; remove the offer material immediately.
                held.key.fill(0)
                offer = null
                expiresAtMs = 0L
                sent = false
                expectedRecipient = null
                offerAuthorization = null
                done = true
                failure = null
                offerGeneration += 1
                oldTicker = ticker
                ticker = null
                staleJobs = drainDeliveryJobsLocked()
            } else {
                failure = normalizeAckError(error)
            }
        }
        oldTicker?.cancel()
        staleJobs.forEach { it.cancel() }
        publish()
    }

    private fun normalizeAckError(error: String): String {
        val clean = error.trim().lowercase()
        return when (clean) {
            "save_failed", "expired", "not_signed_in", "cancelled", "not_xmusic", "invalid_qr", "invalid_uri", "bad_qr" -> clean
            else -> "save_failed"
        }
    }

    private fun snapshotLocked(): YtSyncOfferUi {
        val held = offer
        return YtSyncOfferUi(
            uri = held?.uri,
            remainingSec = if (held == null || expiresAtMs <= 0L) 0 else ((expiresAtMs - nowMs()) / 1_000).coerceAtLeast(0).toInt(),
            sent = sent,
            done = done,
            error = failure,
            generation = offerGeneration,
            linkId = offerLinkRid,
            ref = offerRef,
        )
    }

    private fun publish() {
        synchronized(lock) { _ui.value = snapshotLocked() }
    }

    private class ReceiveFailure(val code: String, message: String) : Exception(message)

    private fun receiveErrorMessage(): String =
        tr("Не удалось получить сессию. Обновите код и повторите попытку", "Could not receive the session. Refresh the code and try again")

    private fun notXmusicMessage(): String = tr("Это не QR-код xMusic", "This is not an xMusic QR code")

    private fun stableAckCategory(t: Throwable): String = when (t) {
        is ReceiveFailure -> t.code
        is ConnectException -> when (t.code) {
            "expired", "not_signed_in", "replay", "offline" -> t.code
            else -> "failed"
        }
        else -> "failed"
    }

    private suspend fun verifyLive(payload: YtSyncPayload, myDid: String, ticket: ConnectClient.SyncSession) {
        val ui = connect.ui.value
        if (!ui.linked || !ui.ready) throw ReceiveFailure("not_ready", receiveErrorMessage())
        val currentDid = ui.deviceId?.takeIf { it.isNotBlank() }
        if (currentDid == null || currentDid != myDid) throw ReceiveFailure("not_ready", receiveErrorMessage())
        if (payload.deviceId == currentDid) throw ReceiveFailure("self", receiveErrorMessage())
        if (connect.syncSession.value !== ticket || !connect.isCurrent(ticket)) {
            throw ReceiveFailure("stale", receiveErrorMessage())
        }
        if (!currentCoroutineContext().isActive) throw CancellationException("cancelled")
    }

    /**
     * Phone -> PC: scans a phone's `xmusic://yt-sync` QR, requests the sealed session over Connect and applies it.
     * The ephemeral key and challenge are wiped/one-shot; the returned cookie header is never logged. Failures
     * return fixed localized messages and send only a stable category in `yt.sync.ack`.
     */
    open suspend fun receiveFromUri(
        rawUri: String,
        linkId: String? = null,
        expectedSender: String? = null,
    ): Result<String> {
        val payload = parseYtSyncUri(rawUri)
            ?: return Result.failure(IllegalStateException(notXmusicMessage()))
        if (expectedSender != null && payload.deviceId != expectedSender) {
            payload.key.fill(0)
            return Result.failure(IllegalStateException(receiveErrorMessage()))
        }
        if (!receiveInFlight.compareAndSet(false, true)) {
            payload.key.fill(0)
            return Result.failure(IllegalStateException(receiveErrorMessage()))
        }
        var gotRes = false
        var lastTicket: ConnectClient.SyncSession? = null
        try {
            val ui = connect.ui.value
            val myDid = ui.deviceId?.takeIf { it.isNotBlank() }
                ?: throw ReceiveFailure("not_ready", receiveErrorMessage())
            if (!ui.linked || !ui.ready) throw ReceiveFailure("not_ready", receiveErrorMessage())
            if (payload.deviceId == myDid) throw ReceiveFailure("self", receiveErrorMessage())
            val ticket = connect.syncSession.value
                ?: throw ReceiveFailure("not_ready", receiveErrorMessage())
            lastTicket = ticket
            if (!connect.isCurrent(ticket)) throw ReceiveFailure("stale", receiveErrorMessage())
            if (!currentCoroutineContext().isActive) throw CancellationException("cancelled")
            val challengeBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(challengeBytes)
            val response = connect.requestYtSync(
                payload.deviceId,
                payload.sid,
                challenge,
                linkId = linkId,
                expectedSession = ticket,
            )
            // The request reached the peer round-trip boundary (response or server error): failures send an ACK
            // with a stable category, while ok=true is sent only after cookies were actually applied.
            gotRes = true
            val (nonce, ct) = response.getOrThrow()
            // Live linked/ready/device and the exact same Connect ticket must still hold before decryption/apply.
            verifyLive(payload, myDid, ticket)
            val cookie = decryptYtSync(payload.key, payload.sid, payload.deviceId, myDid, challenge, nonce, ct)
            verifyLive(payload, myDid, ticket)
            if (!onCookiesReceived(cookie)) {
                throw ReceiveFailure("save_failed", receiveErrorMessage())
            }
            val ackSent = connect.trySendYtSyncAck(
                payload.deviceId,
                payload.sid,
                ok = true,
                expectedSession = ticket,
            )
            val confirmed = ackSent && (
                linkId == null ||
                    connect.awaitLinkEnded(linkId, ticket) == "completed"
                )
            if (!confirmed) {
                // Cookies were applied locally, but broker/peer confirmation was not completed.
                return Result.failure(
                    ConnectException(
                        "confirmation_lost",
                        tr(
                            "Сессия сохранена на устройстве, но подтверждение не получено",
                            "Session saved on this device, but confirmation was not received",
                        ),
                    )
                )
            }
            return Result.success(cookie)
        } catch (e: CancellationException) {
            if (gotRes) lastTicket?.let { pinned ->
                withContext(NonCancellable) {
                    runCatching {
                        connect.sendYtSyncAck(
                            payload.deviceId,
                            payload.sid,
                            ok = false,
                            error = "cancelled",
                            expectedSession = pinned,
                        )
                    }
                }
            }
            throw e
        } catch (e: Throwable) {
            val category = stableAckCategory(e)
            if (gotRes) lastTicket?.let { pinned ->
                withContext(NonCancellable) {
                    runCatching {
                        connect.sendYtSyncAck(
                            payload.deviceId,
                            payload.sid,
                            ok = false,
                            error = category,
                            expectedSession = pinned,
                        )
                    }
                }
            }
            return Result.failure(IllegalStateException(receiveErrorMessage()))
        } finally {
            payload.key.fill(0)
            receiveInFlight.set(false)
        }
    }

    private fun hasSession(cookies: String?): Boolean =
        !cookies.isNullOrBlank() && ("__Secure-3PAPISID=" in cookies || "SAPISID=" in cookies)

    private fun sameSid(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    private companion object {
        const val TTL_MS = 90_000L
    }
}
