package win.milmanart.xmusic.connect

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.client.request.url
import io.ktor.http.HttpHeaders
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.crashLogger
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog
import kotlin.concurrent.Volatile
import kotlin.random.Random

/** A broker refusal: [code] is the protocol error code (`bad_code`, `stale_rev`, `no_active_device`, …). */
class ConnectException(
    val code: String,
    message: String = code,
    /** The whole `{"t":"error"}` message: `stale_rev` carries the current state here. */
    val payload: JsonObject? = null,
) : Exception(message)

/**
 * xMusic Connect client (docs/ARCHITECTURE.md §6, proto 1), logic only — no UI.
 *
 * One per app. Runs its own connection loop on [Dispatchers.Default]: auth → hello/welcome → clock → pushes.
 * The player attaches its handlers ([onCmd], [onYield], [onTake]) and reads [ui], [state] and [queue];
 * publishing state is the player's job ([publish]) and makes this device the active one (§6.4).
 *
 * Never logs tokens, pair codes or the socket URL.
 */
class ConnectClient(
    private val http: HttpClient,
    private val secrets: SecretStore,
    private val prefs: Prefs,
    private val device: () -> DeviceInfo,
    private val urlProvider: () -> String,
    private val userAgent: String,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        explicitNulls = false
        encodeDefaults = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + crashLogger("connect"))
    /** Command/yield/take handlers must not stall the reader. */
    private val handlers = CoroutineScope(SupervisorJob() + Dispatchers.Default + crashLogger("connect"))

    private val _ui = MutableStateFlow(ConnectUi())
    val ui: StateFlow<ConnectUi> = _ui.asStateFlow()
    private val _state = MutableStateFlow(RemoteState())
    val state: StateFlow<RemoteState> = _state.asStateFlow()
    private val _queue = MutableStateFlow(RemoteQueue())
    val queue: StateFlow<RemoteQueue> = _queue.asStateFlow()

    /** Set by the player: we are the active device and got a remote control command. */
    var onCmd: (suspend (action: String, args: JsonObject) -> Boolean)? = null
    /** Set by the player: another device takes over; return the final patch (exact position, not playing). */
    var onYield: (suspend () -> JsonObject)? = null
    /** Set by the player: we take over playback. */
    var onTake: (suspend (RemoteState, RemoteQueue, play: Boolean) -> Unit)? = null
    /** WebRTC signalling (phase M4); ignored while null. */
    var onRtc: ((JsonObject) -> Unit)? = null
    /** The answering (host) side of WebRTC signalling: `rtc.offer`, `rtc.ice`, `rtc.close`; ignored while null. */
    var onRtcHost: ((JsonObject) -> Unit)? = null
    /** The account's Focus host role moved to another device (`host.release`). */
    var onHostRelease: ((HostInfo?) -> Unit)? = null
    /** Caps of this device, owned by the app; defaults to a plain client. */
    @Volatile
    var capsProvider: () -> JsonObject = { DEFAULT_DEVICE_CAPS }

    private val lock = Mutex()
    private val rpcLock = Mutex()
    private val publishLock = Mutex()
    private val started = MutableStateFlow(false)
    private val established = MutableStateFlow(false)
    private val session = MutableStateFlow<DefaultClientWebSocketSession?>(null)
    private val clockOffset = MutableStateFlow(0L)
    private val bufferingClock = MutableStateFlow(false)
    val supportsBufferingClock: Boolean get() = bufferingClock.value
    private val playbackMetadata = MutableStateFlow(false)
    val supportsPlaybackMetadata: Boolean get() = playbackMetadata.value
    private val pendingAuth = MutableStateFlow<PendingAuth?>(null)
    private val pendingRpc = mutableMapOf<Int, CompletableDeferred<JsonObject>>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var nextId = 1
    private var loopJob: Job? = null
    @Volatile
    private var lastRxMs = 0L

    // guarded by [lock]
    private var accountId: String? = null
    private var deviceId: String? = null
    private var deviceToken: String? = null
    private var googleSub: String? = null
    private var profileName: String? = null
    private var profileEmail: String? = null
    private var devices: List<Device> = emptyList()
    private var host: HostInfo? = null
    private var connected = false
    private var ready = false
    private var error: String? = null
    private var pairCode: String? = null
    private var pairExpiresTs: Long? = null

    /** A `host_takeover` asked for while offline rides on the next `hello` (spec B3). */
    private val takeoverPending = TakeoverPending()
    private var capsTakeoverPending = false
    private var lastCapsUpdateAt = 0L
    private var capsUpdateJob: Job? = null

    private class PendingAuth(val msg: JsonObject, val result: CompletableDeferred<Result<Unit>>)

    private class WsClosed(val code: Int, val reason: String) : Exception("closed ($code)")

    init {
        val saved = runCatching { secrets.get() }.getOrNull()
        val obj = saved?.let { runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        if (obj != null) {
            val token = obj.str("device_token")
            if (token != null) {
                deviceToken = token
                accountId = obj.str("account_id")
                deviceId = obj.str("device_id")
                googleSub = obj.str("google_sub")
            }
        }
        profileName = prefs.get(KEY_PROFILE_NAME)
        profileEmail = prefs.get(KEY_PROFILE_EMAIL)
        _ui.value = snapshotUi()
    }

    // ---- lifecycle -----------------------------------------------------------------------------------------------

    /** Opens the link (idempotent). Does nothing but idle until there is a device token or a [pair]/[signInGoogle]. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        loopJob = scope.launch { runLoop() }
    }

    /** Closes the socket and stops reconnecting. The token stays, so a later [start] links again. */
    fun stop() {
        if (!started.compareAndSet(true, false)) return
        loopJob?.cancel()
        loopJob = null
        scope.launch { runCatching { session.value?.close(CloseReason(CloseReason.Codes.NORMAL, "client closing")) } }
    }

    /** Probes an open socket and wakes any reconnect backoff when returning to foreground. */
    fun onForeground() {
        scope.launch {
            val s = session.value
            if (s != null) {
                runCatching { s.send(Frame.Text("""{"t":"ping"}""")) }
                    .onFailure {
                        runCatching { s.close(CloseReason(CloseReason.Codes.GOING_AWAY, "foreground probe failed")) }
                    }
            }
            wake.trySend(Unit)
        }
    }

    /** Keep a working control session while the audio offload opens a new path. */
    fun onNetworkChanged() {
        scope.launch {
            if (!started.value) return@launch
            wake.trySend(Unit)
            // The default network changed: the old socket is bound to the previous one (e.g. cellular, which Android
            // keeps up for a while after Wi-Fi returns), so a probe over it still succeeds and the broker keeps seeing
            // the cellular address: no same-LAN host until the socket died (pong timeout, ~45 s). Reconnect now.
            val s = session.value ?: return@launch
            log("network changed, reconnecting")
            runCatching { s.close(CloseReason(CloseReason.Codes.NORMAL, "network changed")) }
            if (session.value === s) s.cancel(CancellationException("network changed"))
        }
    }

    // ---- public API ----------------------------------------------------------------------------------------------

    /** Links this device with the 6-digit code from another device (`auth.pair`). */
    suspend fun pair(code: String): Result<Unit> {
        val clean = code.filter { it.isDigit() }
        if (clean.length != 6) return Result.failure(ConnectException("bad_code", "Code must be 6 digits"))
        return authenticate(buildJsonObject { put("t", "auth.pair"); put("code", clean) })
    }

    /** Links with a Google ID token (`auth.google`); the broker creates the account on the first sign-in.
     * The account follows the Google identity: a different `sub` revokes the old device first. */
    suspend fun signInGoogle(idToken: String): Result<Unit> {
        val tok = idToken.trim()
        if (tok.isEmpty()) return Result.failure(ConnectException("bad_google_token", "Empty token"))
        val sub = googleSubFromIdToken(tok)
        val stored = withLock { googleSub }
        val linked = withLock { deviceToken != null }
        if (linked && stored != null && sub != null && stored != sub) {
            log("google identity changed: revoking old device before relink")
            runCatching { signOut() }
        }
        return authenticate(buildJsonObject { put("t", "auth.google"); put("id_token", tok) }).also { r ->
            if (r.isSuccess && sub != null) {
                mutate { googleSub = sub }
                persistGoogleSub(sub)
                prefs.put(KEY_MANUAL_UNLINK, null)
            }
        }
    }

    /** Local, unverified `sub` from the token payload (comparison only; the broker verifies). */
    internal fun googleSubFromIdToken(tok: String): String? = runCatching {
        val payload = tok.split(".").getOrNull(1) ?: return null
        val bytes = b64urlDecode(payload) ?: return null
        val obj = json.parseToJsonElement(bytes.decodeToString()) as? JsonObject
        obj?.str("sub")
    }.getOrNull()

    private fun b64urlDecode(s: String): ByteArray? = runCatching {
        val table = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        var t = s.replace('-', '+').replace('_', '/')
        repeat((4 - t.length % 4) % 4) { t += "=" }
        val out = mutableListOf<Byte>()
        var i = 0
        while (i < t.length) {
            val c0 = table.indexOf(t[i]); val c1 = table.indexOf(t[i + 1])
            val c2 = if (t[i + 2] == '=') 0 else table.indexOf(t[i + 2])
            val c3 = if (t[i + 3] == '=') 0 else table.indexOf(t[i + 3])
            if (c0 < 0 || c1 < 0) return null
            val b0 = (c0 shl 2) or (c1 shr 4)
            out.add(b0.toByte())
            if (t[i + 2] != '=') out.add((((c1 and 0xF) shl 4) or (c2 shr 2)).toByte())
            if (t[i + 3] != '=') out.add((((c2 and 0x3) shl 6) or c3).toByte())
            i += 4
        }
        out.toByteArray()
    }.getOrNull()

    /** A fresh 6-digit code for pairing another device (valid 5 minutes). */
    suspend fun createPairCode(): Result<String> = runCatching {
        if (!_ui.value.ready) throw ConnectException("offline", "Not connected")
        val res = rpc(buildJsonObject { put("t", "pair.create") }, PAIR_TIMEOUT_MS)
        val code = res.str("code") ?: throw ConnectException("error", "no code")
        val expires = res.long("expires_ts")
        mutate { pairCode = code; pairExpiresTs = expires }
        code
    }

    /** Unlinks one device; unlinking this device signs it out. */
    suspend fun revoke(deviceId: String) {
        runCatching {
            if (!_ui.value.ready) throw ConnectException("offline", "Not connected")
            rpc(buildJsonObject { put("t", "device.revoke"); put("device_id", deviceId) }, PAIR_TIMEOUT_MS)
            if (deviceId == selfId()) clearCreds()
        }.onFailure { setError(it) }
    }

    /** Unlinks this device (`device.revoke` on itself) and forgets the token. */
    suspend fun signOut() {
        val me = selfId()
        if (me != null) runCatching { revoke(me) }
        runCatching { clearCreds() }
        // An explicit unlink must not auto-link again on the next launch: the Google button stays.
        prefs.put(KEY_MANUAL_UNLINK, "1")
    }

    /** Hands playback to [to] (`transfer`); the target starts playing when [play]. */
    suspend fun transfer(to: String, play: Boolean): Result<Unit> {
        if (!_ui.value.ready) return Result.failure(ConnectException("offline", "Not connected"))
        return runCatching {
            rpc(buildJsonObject { put("t", "transfer"); put("to", to); put("play", play) }, PAIR_TIMEOUT_MS)
        }.map { }
    }

    /** Requests E2E-encrypted YouTube Music session cookies from a linked online PC (`yt.sync.req`). */
    suspend fun requestYtSync(targetDeviceId: String, sid: String): Result<Pair<String, String>> {
        if (withLock { deviceToken != null } && !_ui.value.ready) {
            repeat(30) {
                if (_ui.value.ready) return@repeat
                delay(200)
            }
        }
        if (!_ui.value.ready) {
            return Result.failure(ConnectException("offline", tr("Нет связи с сервером", "No connection to the server")))
        }
        return runCatching {
            val res = rpc(
                buildJsonObject {
                    put("t", "yt.sync.req")
                    put("to", targetDeviceId)
                    put("sid", sid)
                },
                12_000L,
            )
            when (val err = res.str("error")) {
                "expired" -> throw ConnectException(
                    err,
                    tr(
                        "QR-код устарел — нажмите «Обновить» на ПК",
                        "The QR code has expired — tap \"Refresh\" on the PC",
                    ),
                )
                "not_signed_in" -> throw ConnectException(
                    err,
                    tr("На ПК не выполнен вход в YouTube Music", "The PC is not signed in to YouTube Music"),
                )
                null -> Unit
                else -> throw ConnectException(err, err)
            }
            val nonce = res.str("nonce")
                ?: throw ConnectException("bad_response", tr("Пустой ответ от ПК", "Empty response from the PC"))
            val ct = res.str("ct")
                ?: throw ConnectException("bad_response", tr("Пустой ответ от ПК", "Empty response from the PC"))
            nonce to ct
        }
    }

    /** Fire and forget; a refusal lands in [ConnectUi.error] (as on the desktop). */
    fun sendCmd(
        action: String,
        args: JsonObject = JsonObject(emptyMap()),
        onUnavailable: (() -> Unit)? = null,
    ) {
        val target = _ui.value.activeDeviceId
        val knownDevices = _ui.value.devices
        scope.launch {
            if (!_ui.value.remoteActive) {
                onUnavailable?.invoke()
                return@launch
            }
            if (_ui.value.activeDeviceId != target) return@launch
            try {
                rpc(buildJsonObject { put("t", "cmd"); put("action", action); put("args", args) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (e is ConnectException && e.code in setOf("active_offline", "no_active_device")) {
                    mutate {
                        if (_state.value.activeDeviceId == target && devices === knownDevices) {
                            devices = devices.filterNot { it.deviceId == target }
                        }
                    }
                    if (!_ui.value.remoteActive) onUnavailable?.invoke()
                    return@launch
                }
                log("cmd $action failed: ${e.message ?: e::class.simpleName}")
                setError(e)
            }
        }
    }

    /**
     * Sends signalling in caller order. SDP and ICE candidates stay out of logs.
     */
    suspend fun sendRtc(t: String, to: String, sid: String, extra: JsonObject = JsonObject(emptyMap())) {
        if (!_ui.value.ready) throw ConnectException("offline", "Not connected")
        send(JsonObject(buildJsonObject { put("t", t); put("to", to); put("sid", sid) } + extra))
    }

    /**
     * Sends `device.update` with [capsProvider]'s caps (and `host_takeover` when asked). Offline it only remembers the
     * takeover so the next `hello` carries it. Rapid calls are coalesced: one message at most every 300 ms.
     */
    fun updateCaps(hostTakeover: Boolean = false) {
        if (!capsUpdateAllowed(_ui.value.ready, hostTakeover, takeoverPending)) return
        val wait = CAPS_MIN_INTERVAL_MS - (Platform.monoMs() - lastCapsUpdateAt)
        if (wait <= 0L) {
            scope.launch { sendCapsUpdate(hostTakeover) }
            return
        }
        capsTakeoverPending = capsTakeoverPending || hostTakeover
        if (capsUpdateJob?.isActive == true) return
        capsUpdateJob = scope.launch {
            delay(wait)
            val takeover = capsTakeoverPending
            capsTakeoverPending = false
            sendCapsUpdate(takeover)
        }
    }

    private suspend fun sendCapsUpdate(hostTakeover: Boolean) {
        if (!_ui.value.ready) return
        lastCapsUpdateAt = Platform.monoMs()
        runCatching { rpc(capsUpdateMessage(capsProvider(), hostTakeover)) }
            .onFailure {
                if (it is ConnectException && it.code != "offline" && it.code != "disconnected") {
                    log("device.update failed (${it.code})")
                }
            }
    }

    /** `state.put` with the current revision; retries once when the broker answers `stale_rev` (§6.4). */
    fun publish(patch: JsonObject, queue: RemoteQueue? = null) {
        if (!_ui.value.ready) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            runCatching { publishLock.withLock { publishNow(patch, queue) } }.onFailure {
                if (it is ConnectException && it.code != "offline" && it.code != "disconnected") {
                    log("state.put failed (${it.code})")
                }
            }
        }
    }

    /** The broker's clock, ms since the Unix epoch (§6.2: local + offset of the best `time` exchange). */
    fun serverNowMs(): Long = Platform.nowMs() + clockOffset.value

    /** The position to show for the shared state (§6.4): `position_ms + (is_playing ? server_now − server_ts : 0)`. */
    fun positionNowMs(st: RemoteState = _state.value): Long {
        var pos = st.positionMs.coerceAtLeast(0)
        if (st.isPlaying && !st.isBuffering && st.serverTs > 0) pos += (serverNowMs() - st.serverTs).coerceAtLeast(0)
        return pos.coerceAtLeast(0)
    }

    // ---- auth ----------------------------------------------------------------------------------------------------

    private suspend fun authenticate(msg: JsonObject): Result<Unit> {
        start()
        val pending = PendingAuth(msg, CompletableDeferred())
        pendingAuth.value = pending
        // An open session is closed so the loop reconnects with this auth message (as on the desktop).
        runCatching { session.value?.close(CloseReason(CloseReason.Codes.NORMAL, "re-auth")) }
        wake.trySend(Unit)
        return withTimeoutOrNull(AUTH_WAIT_MS) { pending.result.await() }
            ?: Result.failure(ConnectException("timeout", "auth timed out"))
    }

    // ---- connection loop -----------------------------------------------------------------------------------------

    private suspend fun runLoop() {
        var attempt = 0
        while (currentCoroutineContext().isActive && started.value) {
            val auth = pendingAuth.value
            if (auth != null) pendingAuth.value = null
            val token = withLock { deviceToken }
            if (auth == null && token == null) {
                wake.receive()
                continue
            }
            val url = urlProvider().trim()
            if (url.isEmpty()) {
                delay(1_000)
                continue
            }

            var fatal = false
            established.value = false
            try {
                runSession(url, auth, token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: WsClosed) {
                if (e.code == 4001 || e.code == 4002) {
                    log("device removed or account deleted")
                    runCatching { clearCreds() }
                    fatal = true
                } else if (started.value && e.code != 1000 && e.code != 0) {
                    setError(e.message ?: "closed")
                }
                failAuth(auth, e)
            } catch (e: ConnectException) {
                log("auth failed (${e.code})")
                setError(e.message ?: e.code)
                failAuth(auth, e)
                if (e.code == "bad_token") {
                    runCatching { clearCreds() }
                    fatal = true
                }
            } catch (e: Throwable) {
                if (started.value) {
                    log("${e::class.simpleName}: ${e.message ?: ""}")
                }
                setError(e)
                failAuth(auth, e)
            } finally {
                teardown()
            }

            if (!started.value) break
            if (fatal || withLock { deviceToken } == null) {
                attempt = 0
                continue
            }
            if (established.value) attempt = 0
            val base = RECONNECT_DELAYS_MS[minOf(attempt, RECONNECT_DELAYS_MS.lastIndex)]
            attempt++
            val jitter = Random.nextLong(0, (base / 5).coerceAtLeast(1))
            withTimeoutOrNull(base + jitter) { wake.receive() }
        }
    }

    private suspend fun failAuth(auth: PendingAuth?, e: Throwable) {
        if (auth != null && !auth.result.isCompleted) auth.result.complete(Result.failure(e))
    }

    private suspend fun runSession(url: String, auth: PendingAuth?, token: String?) {
        val s = http.webSocketSession {
            url(url)
            // Cloudflare rejects library user agents; the broker wants "xMusic/<version> (<platform>)" (§10).
            header(HttpHeaders.UserAgent, userAgent)
        }
        session.value = s
        lastRxMs = Platform.monoMs()
        mutate { connected = true; error = null }
        try {
            coroutineScope {
                val reader = launch { readLoop(s) }

                val ok = if (auth != null) {
                    rpc(
                        JsonObject(
                            auth.msg + mapOf(
                                "device" to json.encodeToJsonElement(DeviceInfo.serializer(), device()),
                            ),
                        ),
                        AUTH_TIMEOUT_MS,
                    )
                } else {
                    rpc(
                        buildJsonObject {
                            put("t", "auth.token")
                            put("token", token ?: throw ConnectException("offline", "no token"))
                        },
                        AUTH_TIMEOUT_MS,
                    )
                }
                val newToken = ok.str("device_token") ?: token
                    ?: throw ConnectException("bad_token", "no device token")
                storeCreds(ok.str("account_id"), ok.str("device_id"), newToken)

                val welcome = rpc(
                    helloMessage(
                        PROTO,
                        json.encodeToJsonElement(DeviceInfo.serializer(), device()),
                        capsProvider(),
                        takeoverPending.inHello,
                    ),
                    AUTH_TIMEOUT_MS,
                )
                applyWelcome(welcome)
                takeoverPending.welcomeApplied()
                syncClock()
                established.value = true
                auth?.result?.complete(Result.success(Unit))

                val clock = launch { clockLoop() }
                val ping = launch { pingLoop(s) }
                try {
                    reader.join()
                } finally {
                    clock.cancel()
                    ping.cancel()
                }
            }
        } finally {
            session.compareAndSet(s, null)
            mutate { connected = false; ready = false; devices = emptyList() }
            // The socket must not stay open when auth or hello threw; nothing has to wait for it, either.
            withContext(NonCancellable) {
                runCatching { withTimeoutOrNull(1_000) { s.close() } }
                runCatching { s.cancel() }
            }
        }
    }

    private suspend fun readLoop(s: DefaultClientWebSocketSession) {
        try {
            for (frame in s.incoming) {
                lastRxMs = Platform.monoMs()
                if (frame !is Frame.Text) continue
                val msg = runCatching { json.parseToJsonElement(frame.readText()) as? JsonObject }.getOrNull()
                    ?: continue
                val re = msg.int("re")
                if (re != null && completeRpc(re, msg)) continue
                dispatch(msg)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // A close frame and the channel closing race; the reason below is authoritative.
        }
        val reason = runCatching { withTimeoutOrNull(1_000) { s.closeReason.await() } }.getOrNull()
        throw WsClosed(reason?.code?.toInt() ?: 0, reason?.message.orEmpty())
    }

    private suspend fun dispatch(msg: JsonObject) {
        when (val t = msg.str("t")) {
            "devices" -> applyDevices(msg["devices"] as? JsonArray, msg["host"])
            "state" -> (msg["state"] as? JsonObject)?.let { applyStateObject(it) }
            "queue" -> (msg["queue"] as? JsonObject)?.let { applyQueueObject(it) }
            "cmd" -> handlers.launch { execCmd(msg) }
            "yield" -> handlers.launch { execYield(msg) }
            "take" -> {
                applyTake(msg)
                handlers.launch { execTake(msg) }
            }
            "host.release" -> {
                val released = dispatchHostRelease(msg, json, onHostRelease)
                mutate { host = released }
            }
            else -> if (t != null) {
                val hasSid = (msg["sid"] as? JsonPrimitive)?.contentOrNull?.isNotEmpty() == true
                val targets = rtcTargets(t, hasSid)
                if (RtcTarget.CLIENT in targets) runCatching { onRtc?.invoke(msg) }
                if (RtcTarget.HOST in targets) runCatching { onRtcHost?.invoke(msg) }
            }
        }
    }

    private suspend fun clockLoop() {
        while (true) {
            delay(CLOCK_SYNC_INTERVAL_MS)
            runCatching { syncClock() }
        }
    }

    private suspend fun pingLoop(s: DefaultClientWebSocketSession) {
        val ping = buildJsonObject { put("t", "ping") }.toString()
        while (true) {
            delay(PING_INTERVAL_MS)
            if (Platform.monoMs() - lastRxMs > 45_000L) {
                runCatching { s.close(CloseReason(CloseReason.Codes.GOING_AWAY, "pong timeout")) }
                return
            }
            runCatching { s.send(Frame.Text(ping)) }.onFailure {
                runCatching { s.close(CloseReason(CloseReason.Codes.GOING_AWAY, "ping send failed")) }
                return
            }
        }
    }

    /** 5 exchanges, the smallest RTT wins: `offset = ((s1−c0)+(s2−c3))/2` (§6.2). */
    private suspend fun syncClock() {
        var bestRtt: Long? = null
        var bestOffset = clockOffset.value
        repeat(5) {
            val c0 = Platform.nowMs()
            val res = runCatching { rpc(buildJsonObject { put("t", "time"); put("c0", c0) }) }.getOrNull() ?: return@repeat
            val c3 = Platform.nowMs()
            val s1 = res.long("s1") ?: return@repeat
            val s2 = res.long("s2") ?: return@repeat
            val rtt = ((c3 - c0) - (s2 - s1).coerceAtLeast(0)).coerceAtLeast(0)
            val offset = ((s1 - c0) + (s2 - c3)) / 2
            val best = bestRtt
            if (best == null || rtt < best) {
                bestRtt = rtt
                bestOffset = offset
            }
        }
        clockOffset.value = bestOffset
    }

    // ---- pushes --------------------------------------------------------------------------------------------------

    private suspend fun applyWelcome(msg: JsonObject) {
        bufferingClock.value = (msg["buffering_clock"] as? JsonPrimitive)?.booleanOrNull == true
        playbackMetadata.value = (msg["playback_metadata"] as? JsonPrimitive)?.booleanOrNull == true
        val st = (msg["state"] as? JsonObject)?.let { parseState(it) }
        val q = (msg["queue"] as? JsonObject)?.let { parseQueue(it) }
        val devs = (msg["devices"] as? JsonArray)?.let { parseDevices(it) }
        val hostInfo = json.decodeHostInfo(msg["host"])
        val prof = msg["profile"] as? JsonObject
        mutate {
            accountId = msg.str("account_id") ?: accountId
            deviceId = msg.str("device_id") ?: deviceId
            if (st != null) _state.value = st
            if (q != null) _queue.value = q
            if (devs != null) devices = devs
            host = hostInfo
            if (prof != null) {
                profileName = prof.str("name") ?: profileName
                profileEmail = prof.str("email") ?: profileEmail
                prefs.put(KEY_PROFILE_NAME, profileName)
                prefs.put(KEY_PROFILE_EMAIL, profileEmail)
            }
            ready = true
            error = null
        }
    }

    private suspend fun applyDevices(arr: JsonArray?, hostElement: JsonElement?) {
        if (arr == null) return
        val list = parseDevices(arr)
        val hostInfo = json.decodeHostInfo(hostElement)
        mutate {
            devices = list
            host = hostInfo
        }
    }

    private suspend fun applyStateObject(obj: JsonObject) = mutate { _state.value = parseState(obj) }

    private suspend fun applyQueueObject(obj: JsonObject) = mutate { _queue.value = parseQueue(obj) }

    private suspend fun applyTake(msg: JsonObject) = mutate {
        (msg["state"] as? JsonObject)?.let { _state.value = parseState(it) }
        (msg["queue"] as? JsonObject)?.let { _queue.value = parseQueue(it) }
    }

    /** Our own `state.put` echo: the broker answers with the new `rev` instead of pushing to us. */
    private suspend fun applyPublished(patch: JsonObject, queue: RemoteQueue?, rev: Int?) = mutate {
        val cur = _state.value
        val merged = JsonObject(
            cur.toJson() + patch + buildJsonObject {
                put("rev", rev ?: cur.rev)
                put("active_device_id", deviceId)
                put("server_ts", serverNowMs())
            },
        )
        _state.value = runCatching { json.decodeFromJsonElement(RemoteState.serializer(), merged) }
            .getOrDefault(cur)
        if (queue != null) _queue.value = queue.copy(ver = maxOf(_queue.value.ver + 1, 1))
    }

    private suspend fun execCmd(msg: JsonObject) {
        val action = msg.str("action").orEmpty()
        val args = msg["args"] as? JsonObject ?: JsonObject(emptyMap())
        var ok = false
        val handler = onCmd
        if (handler != null) {
            ok = runCatching { handler(action, args) }.getOrElse {
                log("cmd $action failed: ${it.message ?: it::class.simpleName}")
                false
            }
        }
        runCatching {
            send(
                buildJsonObject {
                    put("t", "cmd.result")
                    msg["id"]?.let { put("re", it) }
                    msg["from"]?.let { put("to", it) }
                    put("ok", ok)
                },
            )
        }
    }

    private suspend fun execYield(msg: JsonObject) {
        var patch: JsonObject? = null
        val handler = onYield
        if (handler != null) {
            patch = runCatching { handler() }.getOrNull()
        }
        runCatching {
            send(
                buildJsonObject {
                    put("t", "yielded")
                    msg["xfer"]?.let { put("xfer", it) }
                    patch?.let { p ->
                        (p["position_ms"] as? JsonPrimitive)?.longOrNull?.let { put("position_ms", it) }
                        if ("track_id" in p) p["track_id"]?.let { put("track_id", it) }
                        (p["index"] as? JsonPrimitive)?.intOrNull?.let { put("index", it) }
                        (p["queue"] as? JsonObject)?.let { put("queue", it) }
                    }
                },
            )
        }
    }

    private suspend fun execTake(msg: JsonObject) {
        val st = (msg["state"] as? JsonObject)?.let { parseState(it) } ?: _state.value
        val q = (msg["queue"] as? JsonObject)?.let { parseQueue(it) } ?: _queue.value
        val play = (msg["play"] as? JsonPrimitive)?.booleanOrNull ?: true
        val handler = onTake ?: return
        runCatching { handler(st, q, play) }.onFailure { log("take failed: ${it.message}") }
    }

    // ---- rpc -----------------------------------------------------------------------------------------------------

    private suspend fun rpc(obj: JsonObject, timeoutMs: Long = RPC_TIMEOUT_MS): JsonObject {
        val s = session.value ?: throw ConnectException("offline", "not connected")
        val id = rpcLock.withLock { nextId++ }
        val deferred = CompletableDeferred<JsonObject>()
        rpcLock.withLock { pendingRpc[id] = deferred }
        try {
            s.send(Frame.Text(JsonObject(obj + ("id" to JsonPrimitive(id))).toString()))
            val res = withTimeout(timeoutMs) { deferred.await() }
            if (res.str("t") == "error") {
                val code = res.str("code") ?: "error"
                throw ConnectException(code, res.str("message") ?: code, res)
            }
            return res
        } catch (e: TimeoutCancellationException) {
            throw ConnectException("timeout", "request timed out")
        } finally {
            rpcLock.withLock { pendingRpc.remove(id) }
        }
    }

    private suspend fun completeRpc(id: Int, msg: JsonObject): Boolean {
        val deferred = rpcLock.withLock { pendingRpc[id] } ?: return false
        deferred.complete(msg)
        return true
    }

    private suspend fun publishNow(patch: JsonObject, queue: RemoteQueue?) {
        repeat(2) { attempt ->
            try {
                val res = rpc(
                    buildJsonObject {
                        put("t", "state.put")
                        put("base_rev", _state.value.rev)
                        put("patch", patch)
                        if (queue != null) {
                            put("queue", json.encodeToJsonElement(RemoteQueue.serializer(), queue))
                        }
                    },
                )
                applyPublished(patch, queue, res.int("rev"))
                return
            } catch (e: ConnectException) {
                if (e.code == "stale_rev" && attempt == 0) {
                    (e.payload?.get("state") as? JsonObject)?.let { applyStateObject(it) }
                } else {
                    throw e
                }
            }
        }
    }

    private suspend fun send(obj: JsonObject) {
        val s = session.value ?: throw ConnectException("offline", "not connected")
        s.send(Frame.Text(obj.toString()))
    }

    private suspend fun teardown() {
        session.value = null
        mutate { connected = false; ready = false; devices = emptyList() }
        val lost = ConnectException("disconnected", "connection lost")
        val waiting = rpcLock.withLock {
            val all = pendingRpc.values.toList()
            pendingRpc.clear()
            all
        }
        waiting.forEach { if (!it.isCompleted) it.completeExceptionally(lost) }
    }

    // ---- credentials ---------------------------------------------------------------------------------------------

    private suspend fun storeCreds(account: String?, device: String?, token: String) = mutate {
        accountId = account ?: accountId
        deviceId = device ?: deviceId
        deviceToken = token
        secrets.put(
            buildJsonObject {
                put("account_id", accountId)
                put("device_id", deviceId)
                put("device_token", deviceToken)
                googleSub?.let { put("google_sub", it) }
            }.toString(),
        )
    }

    private fun persistGoogleSub(sub: String) {
        val cur = runCatching { secrets.get() }.getOrNull()
        val obj = cur?.let { runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        val merged = buildJsonObject {
            obj?.entries?.forEach { (k, v) -> if (k != "google_sub") put(k, v) }
            put("google_sub", sub)
        }
        runCatching { secrets.put(merged.toString()) }
    }

    private suspend fun clearCreds() {
        runCatching { secrets.clear() }
        prefs.put(KEY_PROFILE_NAME, null)
        prefs.put(KEY_PROFILE_EMAIL, null)
        mutate {
            accountId = null
            deviceId = null
            deviceToken = null
            googleSub = null
            profileName = null
            profileEmail = null
            devices = emptyList()
            host = null
            pairCode = null
            pairExpiresTs = null
            _state.value = RemoteState()
            _queue.value = RemoteQueue()
        }
        takeoverPending.welcomeApplied()
        runCatching { session.value?.close(CloseReason(CloseReason.Codes.NORMAL, "signed out")) }
    }

    private suspend fun selfId(): String? = withLock { deviceId }

    // ---- helpers -------------------------------------------------------------------------------------------------

    private suspend fun <T> withLock(block: () -> T): T = lock.withLock { block() }

    /** One atomic change of the internal fields plus the [ConnectUi] it produces. */
    private suspend fun mutate(block: () -> Unit) = lock.withLock {
        block()
        _ui.value = snapshotUi()
    }

    private fun snapshotUi(): ConnectUi {
        val active = _state.value.activeDeviceId
        val remote = ready && deviceId != null && active != null && active != deviceId &&
            devices.any { it.deviceId == active && it.online }
        return ConnectUi(
            linked = deviceToken != null,
            connected = connected,
            ready = ready,
            accountId = accountId,
            deviceId = deviceId,
            profileName = profileName,
            profileEmail = profileEmail,
            devices = devices,
            host = host,
            activeDeviceId = active,
            remoteActive = remote,
            remoteDeviceName = if (remote) devices.firstOrNull { it.deviceId == active }?.name else null,
            error = error,
            pairCode = pairCode,
            pairExpiresTs = pairExpiresTs,
        )
    }

    private suspend fun setError(t: Throwable) = setError(t.message ?: t::class.simpleName ?: "error")

    private suspend fun setError(message: String) = mutate { error = message.take(200) }

    private fun parseDevices(arr: JsonArray): List<Device> = arr.mapNotNull { el ->
        (el as? JsonObject)?.let { runCatching { json.decodeFromJsonElement(Device.serializer(), it) }.getOrNull() }
    }

    private fun parseState(obj: JsonObject): RemoteState =
        runCatching { json.decodeFromJsonElement(RemoteState.serializer(), obj) }
            .getOrDefault(RemoteState())

    private fun parseQueue(obj: JsonObject): RemoteQueue {
        val items = (obj["items"] as? JsonArray)?.mapNotNull { json.decodeQueueSong(it) }.orEmpty()
        return RemoteQueue(ver = obj.int("ver") ?: 0, context = obj.str("context"), items = items)
    }

    private fun RemoteState.toJson(): JsonObject = buildJsonObject {
        put("rev", rev)
        put("active_device_id", activeDeviceId)
        put("track_id", trackId)
        put("queue_ver", queueVer)
        put("index", index)
        put("position_ms", positionMs)
        put("server_ts", serverTs)
        put("is_playing", isPlaying)
        put("is_buffering", isBuffering)
        put("volume", volume)
        put("vocal_off", vocalOff)
        put("quality", quality)
        put("shuffle", shuffle)
        put("repeat", repeat)
        playbackMeta?.let { put("playback_meta", json.encodeToJsonElement(PlaybackMetadata.serializer(), it)) }
    }

    private fun JsonObject.prim(key: String): JsonPrimitive? = this[key] as? JsonPrimitive

    private fun JsonObject.str(key: String): String? =
        prim(key)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.contentOrNull?.takeIf { it.isNotEmpty() }

    private fun JsonObject.int(key: String): Int? = prim(key)?.intOrNull

    private fun JsonObject.long(key: String): Long? = prim(key)?.jsonPrimitive?.contentOrNull?.toLongOrNull()

    private fun log(msg: String) = xlog("connect: $msg")

    private companion object {
        const val PROTO = 1
        const val AUTH_TIMEOUT_MS = 15_000L
        const val AUTH_WAIT_MS = 25_000L
        const val RPC_TIMEOUT_MS = 10_000L
        const val PAIR_TIMEOUT_MS = 15_000L
        const val PING_INTERVAL_MS = 20_000L
        const val CLOCK_SYNC_INTERVAL_MS = 10 * 60 * 1000L
        val RECONNECT_DELAYS_MS = longArrayOf(500, 1_000, 2_000, 4_000, 8_000, 16_000, 30_000)
        const val KEY_PROFILE_NAME = "connect.profile.name"
        const val KEY_PROFILE_EMAIL = "connect.profile.email"
        const val KEY_MANUAL_UNLINK = "connect.manual.unlink"
        const val CAPS_MIN_INTERVAL_MS = 300L
    }
}
