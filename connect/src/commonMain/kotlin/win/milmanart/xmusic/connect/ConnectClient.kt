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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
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
import win.milmanart.xmusic.platformLocked
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog
import kotlin.concurrent.Volatile
import kotlin.random.Random

/** A broker refusal: [code] is the protocol error code (`bad_code`, `stale_rev`, `no_active_device`, …). */
/** Pref key prefix remembering a failed durable sign-out (desktop hosts append the endpoint fingerprint). */
const val CONNECT_SIGNOUT_PENDING_KEY_PREFIX = "connect.signout.pending"

/**
 * Optional capability for a [SecretStore] to expose a process-wide lock shared by every store instance that
 * addresses the same durable credential slot. ConnectClient serializes credential read/stage/promote/rollback
 * transactions across client instances using this lock (falling back to the store instance identity).
 */
interface CredentialTransactionLockProvider {
    val credentialTransactionLock: Any
}

/**
 * Optional capability reporting whether the backing store is an actual persistent credential slot. ConnectClient
 * uses it to avoid resolving durable sign-out recovery metadata against a RAM-only fallback store (for example an
 * empty InMemorySecretStore supplied while DPAPI self-test is failing). Stores that do not implement this capability
 * keep the historical persistent-slot assumptions.
 */
interface PersistentSecretStoreCapability {
    val isPersistent: Boolean
}

/**
 * Lock per store instance used only when the store does not expose its own shared transaction lock. The store
 * object itself is the identity monitor: clients sharing the exact store instance serialize on it by identity,
 * while no process-wide registry retains discarded stores or clients (L3).
 */
private fun fallbackCredentialLock(secrets: SecretStore): Any = secrets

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
    /** Pref key remembering a failed durable sign-out; scoped per broker endpoint by desktop hosts. */
    private val signOutPendingKey: String = CONNECT_SIGNOUT_PENDING_KEY_PREFIX,
    /** Optional listener available from construction (also covers secret-store failures during init). */
    private val secretStoreFailureListener: ((op: String, error: Throwable) -> Unit)? = null,
    /** Test seam invoked inside the shared credential transaction after init marker inspection, before snapshot read. */
    private val onInitMarkerInspectedForTest: (() -> Unit)? = null,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        explicitNulls = false
        encodeDefaults = false
    }

    private val scopeJob = SupervisorJob()
    private val scope = CoroutineScope(scopeJob + Dispatchers.Default + crashLogger("connect"))
    /** Command/yield/take handlers must not stall the reader. */
    private val handlersJob = SupervisorJob()
    private val handlers = CoroutineScope(handlersJob + Dispatchers.Default + crashLogger("connect"))

    private val _ui = MutableStateFlow(ConnectUi())
    val ui: StateFlow<ConnectUi> = _ui.asStateFlow()
    private val _state = MutableStateFlow(RemoteState())
    val state: StateFlow<RemoteState> = _state.asStateFlow()
    private val _queue = MutableStateFlow(RemoteQueue())
    val queue: StateFlow<RemoteQueue> = _queue.asStateFlow()
    private val _syncSession = MutableStateFlow<SyncSession?>(null)
    /** Ticket of the live authenticated session, or null while offline, signed out, stopped or closed. */
    val syncSession: StateFlow<SyncSession?> = _syncSession.asStateFlow()

    /** Optional envelope preserved by execCmd so the player can distinguish PC-originated commands from local choices. */
    data class CmdEnvelope(val id: String?, val from: String?, val action: String, val args: JsonObject)

    /**
     * Ticket for one authenticated, live broker session. Identity equality only and never rendered as data.
     * A ticket is published after `welcome` carried credentials and both IDs, and invalidated on any socket,
     * credential or lifecycle change.
     */
    class SyncSession internal constructor(
        val accountId: String,
        val deviceId: String,
        internal val gen: Long,
        internal val socket: DefaultClientWebSocketSession,
        /** Sign-out generation captured when this ticket was published; see [isCurrent]. */
        internal val epoch: Long,
    )

    /**
     * Authorization captured at push dispatch time for one player callback. Carries the exact session ticket,
     * generation, socket and sign-out epoch; consumers must recheck [ConnectClient.isCallbackAuthorized] at their
     * execution boundary (e.g. after acquiring the player's serial dispatcher).
     */
    class CallbackAuthorization internal constructor(
        internal val owner: ConnectClient,
        internal val ticket: SyncSession?,
        internal val epoch: Long,
        internal val gen: Long,
        internal val socket: DefaultClientWebSocketSession,
    )

    /** Set by the player: we are the active device and got a remote control command. */
    var onCmd: (suspend (action: String, args: JsonObject) -> Boolean)? = null
    /** Optional envelope-aware handler; when set, called instead of [onCmd]. */
    var onCmdEnvelope: (suspend (CmdEnvelope) -> Boolean)? = null
    /** Session-authorized variants used by the production player; see [CallbackAuthorization]. */
    @Volatile
    var onCmdScoped: (suspend (CallbackAuthorization, String, JsonObject) -> Boolean)? = null
    @Volatile
    var onCmdEnvelopeScoped: (suspend (CallbackAuthorization, CmdEnvelope) -> Boolean)? = null
    /** Set by the player: another device takes over; return the final patch (exact position, not playing). */
    var onYield: (suspend () -> JsonObject)? = null
    @Volatile
    var onYieldScoped: (suspend (CallbackAuthorization) -> JsonObject)? = null
    /** Set by the player: we take over playback; return true if playback/queue applied. */
    var onTake: (suspend (RemoteState, RemoteQueue, play: Boolean) -> Boolean)? = null
    @Volatile
    var onTakeScoped: (suspend (CallbackAuthorization, RemoteState, RemoteQueue, play: Boolean) -> Boolean)? = null
    /** Platform signature verifier for signed broker config (`"xmusic-config-v1\n" + body`). */
    var verifyConfigSignature: ((body: ByteArray, sigHex: String) -> Boolean)? = null
    /**
     * Optional secret-store health hook (`op` is `read`, `write` or `clear`). The desktop graph uses it to surface a
     * failed durable sign-out; the error is always logged as its class name only, never with the stored value.
     */
    var onSecretStoreFailure: ((op: String, error: Throwable) -> Unit)? = null
    /** Called when verified signed config parameters arrive from the broker. */
    var onConfigApplied: ((Map<String, String>) -> Unit)? = null
    /** WebRTC signalling (phase M4); ignored while null. */
    var onRtc: ((JsonObject) -> Unit)? = null
    /** The answering (host) side of WebRTC signalling: `rtc.offer`, `rtc.ice`, `rtc.close`; ignored while null. */
    var onRtcHost: ((JsonObject) -> Unit)? = null
    /** The account's Focus host role moved to another device (`host.release`). */
    var onHostRelease: ((HostInfo?) -> Unit)? = null
    /** Incoming manual `yt.sync.req`: another device wants the YouTube session this phone offers by QR; ignored while null. */
    var onYtSyncRequest: ((from: String, reqId: Int, sid: String, challenge: String) -> Unit)? = null
    /** Incoming automatic `yt.sync.req` carrying `link_id`; never falls through to [onYtSyncRequest]. */
    @Volatile
    var onLinkYtSyncRequest: ((from: String, reqId: Int, sid: String, challenge: String, linkId: String, session: SyncSession?) -> Unit)? = null
    /** Incoming `yt.sync.ack`: that device saved the session (or could not); ignored while null. */
    var onYtSyncAck: ((from: String, sid: String, ok: Boolean, error: String) -> Unit)? = null
    /** Account CRDT mood preference state pushed by the broker (`prefs.state`), legacy unscoped path. */
    var onPrefsState: ((JsonObject) -> Unit)? = null
    /** Scoped uncorrelated `prefs.state` push, delivered only while the captured session ticket is current. */
    @Volatile
    var onSessionPrefsState: ((SyncSession, JsonObject) -> Unit)? = null
    /** Caps of this device, owned by the app; defaults to a plain client. */
    @Volatile
    var capsProvider: () -> JsonObject = { DEFAULT_DEVICE_CAPS }
    /** Optional diagnostic/test hook invoked after a session finished all teardown (state, RPC, socket). */
    @Volatile
    var onSessionTeardown: ((Long) -> Unit)? = null
    /** Optional diagnostic/test hook invoked when the loop is about to wait with no auth work and no token. */
    @Volatile
    var onLoopWaitingForWork: (() -> Unit)? = null
    /** Optional test seam for simulating a full/blocked outgoing channel in final QR frame admission. */
    @Volatile
    var ytSyncResEnqueueForTest: ((DefaultClientWebSocketSession, Frame) -> Boolean)? = null
    /** Optional diagnostic/test hook invoked immediately after a pending auth is published. */
    @Volatile
    var onPendingAuthPublished: (() -> Unit)? = null
    /** Optional diagnostic/test hook invoked before attempt-error epoch validation/publication. */
    @Volatile
    var onBeforeErrorPublish: (() -> Unit)? = null
    /** Optional diagnostic/test hook invoked after a staged credential write completed and the shared lock is free. */
    @Volatile
    var onStagedCredentialWritten: (() -> Unit)? = null
    /** Optional diagnostic/test hook invoked before a destructive credential clear verifies ownership/clears. */
    @Volatile
    var onBeforeCredentialClear: (() -> Unit)? = null
    /** Optional diagnostic/test hook invoked immediately before a destructive RPC's final admission/send check. */
    @Volatile
    var onDestructiveRpcAdmissionForTest: ((String) -> Unit)? = null
    /** Optional diagnostic/test hook invoked inside publish serialization before a publication attempt runs. */
    @Volatile
    var onPublishAdmissionForTest: ((SyncSession) -> Unit)? = null
    /** Optional diagnostic/test hook invoked after a state.put reply and before applying its echo. */
    @Volatile
    var onBeforePublishedEchoForTest: ((SyncSession) -> Unit)? = null
    /** Optional diagnostic/test hook invoked at the final RTC send admission boundary. */
    @Volatile
    var rtcSendAdmissionForTest: ((SyncSession) -> Unit)? = null
    /** Optional diagnostic/test hook invoked after sign-out cancellation, before ticket/epoch invalidation. */
    @Volatile
    var onSignOutInvalidationAttempt: (() -> Unit)? = null

    private val lock = Mutex()
    /** Serializes credential storage transactions across clients sharing one endpoint/credential slot. */
    private val credentialLock: Any =
        (secrets as? CredentialTransactionLockProvider)?.credentialTransactionLock ?: fallbackCredentialLock(secrets)
    private val credentialClientId: Long = Random.nextLong()
    private var credentialTxSeq: Long = 0L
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
    /** Auth picked up by runLoopLocked and currently blocked on the broker; cancellable by signOut/close. */
    private var activeAuth: PendingAuth? = null
    /** Serializes caller cancellation against the single terminal authentication credential/UI commit point. */
    private val authCommitLock = Any()
    private var authSeq = 0L
    /** Incremented for every local sign-out; an in-flight auth session must never persist after a newer epoch. */
    @Volatile
    private var signOutEpoch = 0L
    /** Monotonic session-origin sequence guarding destructive operations against same-client replacement. */
    private var sessionOriginSeq = 0L
    private val pendingRpc = mutableMapOf<Int, PendingRpc>()
    private val usedSyncSids = ArrayDeque<String>()
    private val activeSyncSids = mutableSetOf<String>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var nextId = 1
    @Volatile
    private var sessionGen = 0L
    private var loopJob: Job? = null
    @Volatile
    private var loopGeneration = 0L
    private val loopMutex = Mutex()
    @Volatile
    private var lastRxMs = 0L
    @Volatile
    private var closed = false
    private val closeLock = Any()
    private val lifecycleLock = Any()
    /** Shared monitor guarding ticket publication/invalidation and sign-out epoch changes; see [withSessionOwnership]. */
    private val sessionOwnershipLock = Any()

    // guarded by [lock]
    private var accountId: String? = null
    private var deviceId: String? = null
    private var deviceToken: String? = null
    /** Exact durable active credential this client last restored or committed; guarded by [lock]. */
    private var ownedCredential: String? = null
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
    private var pendingPairConfirm: PairConfirmRequest? = null
    private var pendingPairConfirmSession: SyncSession? = null
    private var pairConfirmPromptSeq = 0L
    // Ephemeral link_prompt_v1 state, guarded by [lock] unless marked volatile.
    private var linkPromptSupported = false
    private var incomingLinkPrompt: IncomingLinkPrompt? = null
    private var incomingLinkPromptSession: SyncSession? = null
    private var incomingLinkPromptSeq = 0L
    private var outgoingLinkAttempt: OutgoingLinkAttempt? = null
    private var outgoingLinkAttemptSession: SyncSession? = null
    private var linkAttemptSeq = 0
    private val linkReadyMutex = Mutex()
    private var linkReadySession: SyncSession? = null
    private var linkReadyValue: Boolean? = null
    private val linkEndNotice = MutableStateFlow<LinkEndNotice?>(null)
    @Volatile
    private var linkOfferEligible = false

    private data class LinkEndNotice(val rid: String?, val attempt: Int?, val reason: String, val gen: Long)
    private var signOutPending = false
    /** False when a pending sign-out could neither be persisted durably nor invalidate the credential itself. */
    private var signOutPendingDurable = true
    /** Unresolved sign-out targets retained in RAM so repeated/overlapping operations cannot downgrade ownership. */
    private var unresolvedPendingSignOut: PendingSignOutMetadata? = null
    private var configVer: Int = prefs.get(KEY_CONFIG_VER)?.toIntOrNull() ?: 0

    /** A `host_takeover` asked for while offline rides on the next `hello` (spec B3). */
    private val takeoverPending = TakeoverPending()
    private var capsTakeoverPending = false
    private var lastCapsUpdateAt = 0L
    private var capsUpdateJob: Job? = null

    private class PendingAuth(
        val id: Long,
        val msg: JsonObject,
        val result: CompletableDeferred<Result<Unit>>,
        /** Sign-out generation captured when the authentication request was created. */
        val authEpoch: Long,
        /** Verified Google subject carried through the same credential commit for `auth.google`. */
        val googleSub: String? = null,
        val googleAuth: Boolean = false,
    ) {
        @Volatile
        var cancelled: Boolean = false
        /** Set under [authCommitLock] only after durable credentials + terminal welcome/UI commit succeeded. */
        @Volatile
        var committed: Boolean = false
        /** Token of the committed replacement session; used to scope destructive close handling to its owner. */
        @Volatile
        var committedToken: String? = null
        /** True when this auth was cancelled by sign-out/credential clearing (never restore prior creds). */
        @Volatile
        var signedOutCancellation: Boolean = false
    }

    /** Ordered per-session push queue; no session push is dispatched until the terminal auth commit opens it. */
    private class SessionPushes(
        val gen: Long,
        val socket: DefaultClientWebSocketSession,
        val epoch: Long,
    ) {
        val queue = Channel<JsonObject>(PUSH_QUEUE_CAPACITY)
        val gate = CompletableDeferred<Boolean>()
    }

    private class AttemptSnapshot(
        val auth: PendingAuth?,
        val token: String?,
        val epoch: Long,
    )

    private data class WelcomePayload(
        val bufferingClock: Boolean,
        val playbackMetadata: Boolean,
        val state: RemoteState?,
        val queue: RemoteQueue?,
        val devices: List<Device>?,
        val host: HostInfo?,
        val profileName: String?,
        val profileEmail: String?,
        val account: String?,
        val device: String?,
        val configVer: Int,
        val linkPromptV1: Boolean,
    )

    private class PendingRpc(
        val sessionGen: Long,
        val expectedTypes: Set<String>?,
        val expectedFrom: String?,
        val expectedSid: String?,
        val deferred: CompletableDeferred<JsonObject>,
        val socket: DefaultClientWebSocketSession? = null,
    )

    private class WsClosed(val code: Int, val reason: String) : Exception("closed ($code)")

    init {
        // A previous sign-out could not delete the persisted credential (I/O/OS error): never restore that token.
        // Retry the deletion now; while it keeps failing the pending evidence stays and auto-restore stays suppressed.
        // Marker inspection, recovery and the ordinary credential snapshot are serialized with every credential
        // transaction on this slot, so a concurrent sign-out cannot slip between the marker check and snapshot read.
        var restored: String? = null
        platformLocked(credentialLock) {
            if (hasSignOutPendingEvidence()) {
                signOutPending = true
                restored = recoverPendingSignOutLocked()
            } else {
                runCatching { onInitMarkerInspectedForTest?.invoke() }
                val saved = readActiveCredentialForInit()
                if (isSecretStoreTombstone(saved)) {
                    // A tombstoned credential is never restored; try to finish deleting it and stay fail-closed.
                    signOutPending = true
                    val invalidation = clearSecretsWithTombstoneFallback()
                    if (invalidation.cleared) {
                        val markerCleared = clearSignOutPendingMarker()
                        signOutPending = !markerCleared
                        signOutPendingDurable = true
                    } else {
                        val persisted = persistSignOutPendingMarkerDetailed(currentStoredOwnershipForMarker())
                        signOutPending = true
                        signOutPendingDurable = persisted.durable || invalidation.invalidated
                    }
                } else {
                    restored = saved
                }
            }
        }
        applyRestoredCredential(restored)
        // Account display name/email are personal data: keep them in RAM only for the live session and purge any
        // legacy plaintext copies from service prefs.
        profileName = null
        profileEmail = null
        runCatching { prefs.put(KEY_PROFILE_NAME, null) }
        runCatching { prefs.put(KEY_PROFILE_EMAIL, null) }
        _ui.value = snapshotUi()
    }

    private fun readActiveCredentialForInit(): String? =
        when (val read = runCatching { secrets.readStrict() }.getOrElse { SecretReadResult.Unreadable(it) }) {
            SecretReadResult.Missing -> null
            is SecretReadResult.Unreadable -> {
                val t = read.error ?: IllegalStateException("secret read failed")
                log("secret read failed (${t::class.simpleName ?: "error"})")
                notifySecretStoreFailure("read", t)
                null
            }
            is SecretReadResult.Present -> when (val active = activeCredentialFromStored(read.value)) {
                SecretReadResult.Missing -> null
                is SecretReadResult.Unreadable -> {
                    val t = active.error ?: IllegalStateException("staged credential malformed")
                    log("secret read failed (${t::class.simpleName ?: "error"})")
                    notifySecretStoreFailure("read", t)
                    null
                }
                is SecretReadResult.Present -> active.value
            }
        }

    private fun applyRestoredCredential(saved: String?) {
        val obj = saved?.let { runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        if (obj != null) {
            val token = obj.str("device_token")
            if (token != null) {
                deviceToken = token
                accountId = obj.str("account_id")
                deviceId = obj.str("device_id")
                googleSub = obj.str("google_sub")
                ownedCredential = saved
            }
        }
    }

    // ---- lifecycle -----------------------------------------------------------------------------------------------

    /** Opens the link (idempotent). Does nothing but idle until there is a device token or a [pair]/[signInGoogle]. */
    fun start() {
        val gen: Long? = platformLocked(lifecycleLock) {
            if (closed || started.value) {
                null
            } else {
                started.value = true
                ++loopGeneration
            }
        }
        if (gen == null) return
        // LAZY: assign loopJob under the lock before the body can inspect lifecycle state.
        val job = scope.launch(start = CoroutineStart.LAZY) { runLoop(gen) }
        val accepted = platformLocked(lifecycleLock) {
            if (closed || !started.value || loopGeneration != gen) {
                false
            } else {
                loopJob = job
                true
            }
        }
        if (accepted) job.start() else job.cancel()
    }

    /** Closes the socket and stops reconnecting. The token stays, so a later [start] links again. */
    fun stop() {
        val snapshot: Triple<Job?, PendingAuth?, DefaultClientWebSocketSession?>? = platformLocked(lifecycleLock) {
            platformLocked(sessionOwnershipLock) {
                bumpSessionOriginSeqLocked()
                _syncSession.value = null
            }
            if (!started.value) {
                null
            } else {
                started.value = false
                loopGeneration++
                val job = loopJob
                loopJob = null
                val pending = platformLocked(closeLock) {
                    val auth = pendingAuth.value
                    pendingAuth.value = null
                    auth
                }
                Triple(job, pending, session.value)
            }
        }
        if (snapshot == null) return
        val (job, pending, s) = snapshot
        job?.cancel()
        pending?.let { auth ->
            if (!auth.result.isCompleted) {
                auth.result.complete(Result.failure(ConnectException("disconnected", "Connection stopped")))
            }
        }
        if (s != null) {
            scope.launch {
                runCatching { withTimeoutOrNull(500) { s.close(CloseReason(CloseReason.Codes.NORMAL, "client closing")) } }
                runCatching { s.cancel() }
            }
        }
    }

    /** Final shutdown: stops reconnecting, closes the socket, cancels background scopes and completes waiting auth. Idempotent. */
    fun close() {
        val (first, pendingToFail) = platformLocked(closeLock) {
            if (closed) {
                false to null
            } else {
                closed = true
                val queued = pendingAuth.value
                pendingAuth.value = null
                val running = activeAuth
                activeAuth = null
                true to listOfNotNull(queued, running).distinct()
            }
        }
        // Non-suspend invalidation guard shared with ticket publication. Never resurrect after close.
        platformLocked(sessionOwnershipLock) {
            bumpSessionOriginSeqLocked()
            _syncSession.value = null
        }
        if (!first) return
        val job: Job? = platformLocked(lifecycleLock) {
            started.value = false
            loopGeneration++
            val j = loopJob
            loopJob = null
            j
        }
        job?.cancel()
        capsUpdateJob?.cancel()
        capsUpdateJob = null
        val s = session.value
        session.value = null
        if (s != null) {
            runCatching { s.cancel(CancellationException("client closed")) }
        }
        for (auth in pendingToFail.orEmpty()) {
            val cancelledNow = platformLocked(authCommitLock) {
                if (auth.committed) {
                    false
                } else {
                    auth.cancelled = true
                    true
                }
            }
            if (cancelledNow && !auth.result.isCompleted) {
                auth.result.complete(Result.failure(ConnectException("disconnected", "Connection closed")))
            }
        }
        scope.cancel()
        handlers.cancel()
    }

    /**
     * Final shutdown with a bounded wait for every background coroutine (including the non-cancellable socket
     * teardown). Calls [close] first, so it is idempotent and safe to call on a client that was never started.
     */
    suspend fun closeAndJoin(timeoutMs: Long = 2_500L) {
        close()
        withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) {
            scopeJob.children.toList().joinAll()
            handlersJob.children.toList().joinAll()
        }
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

    /**
     * Opaque authorization for one account-deletion workflow. Capture it before requesting the deletion challenge
     * (and before suspending in the Google picker) so confirmation and `account.delete` stay pinned to the exact
     * original session socket/generation/epoch even if the same client signs in a replacement meanwhile.
     */
    class AccountDeletionOrigin internal constructor(
        internal val owner: ConnectClient,
        internal val handle: Any,
    )

    /** Captures the immutable deletion origin from the currently ready session; fails offline/stale. */
    suspend fun beginAccountDeletion(): Result<AccountDeletionOrigin> = runCatching {
        AccountDeletionOrigin(this, captureOperationOrigin(requireReady = true))
    }

    private fun resolveDeletionOrigin(origin: AccountDeletionOrigin): OperationOrigin {
        if (origin.owner !== this) throw staleSession()
        val captured = origin.handle as? OperationOrigin ?: throw staleSession()
        if (!operationOriginCurrent(captured)) throw staleSession()
        return captured
    }

    /** Obtains a one-time server challenge for Google sign-in or `account.delete`. */
    suspend fun requestAuthChallenge(
        op: String = "sign_in",
        origin: AccountDeletionOrigin? = null,
    ): Result<String> = runCatching {
        val deletionOrigin = origin?.let {
            if (op != "delete") throw ConnectException("bad_request", "Deletion origin requires delete operation")
            resolveDeletionOrigin(it)
        }
        if (op == "delete" || (_ui.value.ready && session.value != null)) {
            val res = rpc(
                buildJsonObject { put("t", "auth.challenge"); put("op", op) },
                AUTH_TIMEOUT_MS,
                expectedOrigin = deletionOrigin,
            )
            if (deletionOrigin != null && !operationOriginCurrent(deletionOrigin)) throw staleSession()
            return@runCatching res.str("challenge")
                ?: throw ConnectException("bad_challenge", "No challenge returned")
        }
        val url = urlProvider().trim()
        if (url.isEmpty()) throw ConnectException("offline", "No broker URL")
        val s = http.webSocketSession {
            url(url)
            header(HttpHeaders.UserAgent, userAgent)
        }
        try {
            s.send(Frame.Text(buildJsonObject { put("t", "auth.challenge"); put("id", 1); put("op", op) }.toString()))
            val msg = withTimeout(AUTH_TIMEOUT_MS) {
                var found: JsonObject? = null
                for (frame in s.incoming) {
                    if (frame !is Frame.Text) continue
                    val parsed = runCatching { json.parseToJsonElement(frame.readText()) as? JsonObject }.getOrNull()
                    if (parsed != null) {
                        found = parsed
                        break
                    }
                }
                found ?: throw ConnectException("disconnected", "Connection closed")
            }
            if (msg.str("t") == "error") {
                throw ConnectException(msg.str("code") ?: "error", msg.str("message") ?: "error", msg)
            }
            msg.str("challenge") ?: throw ConnectException("bad_challenge", "No challenge returned")
        } finally {
            withContext(NonCancellable) {
                runCatching { withTimeoutOrNull(500) { s.close() } }
                runCatching { s.cancel() }
            }
        }
    }

    /** Monotonic sign-out generation; capture before issuing an auth challenge and pin it through OIDC commit. */
    fun authorizationGeneration(): Long = signOutEpoch

    /** True only while this exact client is open and still at the captured authorization generation. */
    fun isAuthorizationCurrent(expectedGeneration: Long): Boolean = !closed && signOutEpoch == expectedGeneration

    /** Links with a Google ID token (`auth.google`) bound to a broker [challenge]; never clears old creds on failure. */
    suspend fun signInGoogle(
        idToken: String,
        challenge: String,
        expectedAuthGeneration: Long? = null,
    ): Result<Unit> {
        val tok = idToken.trim()
        val ch = challenge.trim()
        if (tok.isEmpty()) return Result.failure(ConnectException("bad_google_token", "Empty token"))
        if (ch.isEmpty()) return Result.failure(ConnectException("bad_challenge", "Missing challenge"))
        val sub = googleSubFromIdToken(tok)
        return authenticate(
            msg = buildJsonObject {
                put("t", "auth.google")
                put("id_token", tok)
                put("challenge", ch)
            },
            googleSub = sub,
            googleAuth = true,
            expectedEpoch = expectedAuthGeneration,
        )
    }

    /** Local, unverified `sub` from the token payload (comparison only; the broker verifies). */
    fun googleSubFromIdToken(tok: String): String? = runCatching {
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

    private suspend fun revokeRemote(deviceId: String, origin: OperationOrigin) {
        if (origin.socket == null) throw ConnectException("offline", "Not connected")
        rpc(
            buildJsonObject { put("t", "device.revoke"); put("device_id", deviceId) },
            PAIR_TIMEOUT_MS,
            expectedOrigin = origin,
        )
    }

    /** Unlinks one device; unlinking this device signs it out. */
    suspend fun revoke(deviceId: String) {
        runCatching {
            val origin = captureOperationOrigin(requireReady = true)
            revokeRemote(deviceId, origin)
            if (deviceId == origin.selfDeviceId) clearCreds(origin.clearRequest(), markManualUnlink = false)
        }.onFailure { failure ->
            if (!(failure is ConnectException && failure.code == "stale_session")) setError(failure)
        }
    }

    /** Unlinks this device (`device.revoke` on itself) and forgets the token. */
    suspend fun signOut() {
        // An explicit sign-out cancels any in-flight pairing/Google authentication, invalidates its epoch and the
        // live sync ticket before any network work, so a broker response racing with this call can never commit
        // credentials or keep the old ticket current while device.revoke is outstanding. The returned origin keeps
        // one dedicated revocation authorization pinned to that exact socket/generation for the in-flight revoke.
        val origin = beginSignOutOrigin()
        val me = origin.selfDeviceId
        if (me != null && origin.wasReady && origin.socket != null) {
            runCatching { revokeRemote(me, origin) }
        }
        // revokeRemote does not clear; clearCreds always invalidates this local session and only deletes the shared
        // durable credential when this exact client still owns it.
        runCatching { clearCreds(origin.clearRequest(), markManualUnlink = true) }
    }

    /** Hands playback to [to] (`transfer`); the target starts playing when [play]. */
    suspend fun transfer(to: String, play: Boolean): Result<Unit> {
        if (!_ui.value.ready) return Result.failure(ConnectException("offline", "Not connected"))
        return runCatching {
            rpc(buildJsonObject { put("t", "transfer"); put("to", to); put("play", play) }, PAIR_TIMEOUT_MS)
        }.map { }
    }

    /**
     * Deletes the Connect account and all server data after fresh Google re-auth bound to [challenge].
     * When [origin] is supplied (the production confirmation workflow) the original pre-picker session is required
     * at admission and after the reply; replacing that session on the same client rejects the deletion before send.
     */
    suspend fun deleteAccount(
        idToken: String,
        challenge: String,
        origin: AccountDeletionOrigin? = null,
    ): Result<Unit> = runCatching {
        val captured = if (origin == null) {
            captureOperationOrigin(requireReady = true)
        } else {
            resolveDeletionOrigin(origin)
        }
        rpc(
            buildJsonObject {
                put("t", "account.delete")
                put("id_token", idToken.trim())
                put("challenge", challenge.trim())
                put("confirm", true)
            },
            AUTH_TIMEOUT_MS,
            expectedOrigin = captured,
        )
        if (!operationOriginCurrent(captured)) throw staleSession()
        clearCreds(captured.clearRequest(), markManualUnlink = true)
    }

    /** Renames this device on the Connect account (`device.update`). */
    suspend fun updateDeviceName(name: String): Result<Unit> = runCatching {
        val clean = name.trim().take(64)
        if (clean.isEmpty()) throw ConnectException("bad_message", "Empty name")
        if (!_ui.value.ready) throw ConnectException("offline", "Not connected")
        rpc(buildJsonObject { put("t", "device.update"); put("name", clean) }, RPC_TIMEOUT_MS)
    }

    /**
     * Responds to an incoming 6-digit pairing confirmation prompt (`pair.approve`), scoped to its session ticket.
     *
     * The exact [PairConfirmRequest] instance received in `ConnectUi.pendingPairConfirm` is the opaque request
     * identity: it must be carried from the dialog callback so a stale callback cannot consume or approve a newer
     * request that happens to reuse the same `req_id` on another account/session.
     */
    suspend fun respondPairConfirm(request: PairConfirmRequest, approve: Boolean): Result<Unit> =
        respondPairConfirmInternal(request.reqId, approve) { pending -> pending === request }

    /** Compatibility overload matching by `req_id`; UI callers must use [respondPairConfirm] with the request. */
    suspend fun respondPairConfirm(reqId: String, approve: Boolean): Result<Unit> =
        respondPairConfirmInternal(reqId, approve) { pending -> pending?.reqId == reqId }

    private suspend fun respondPairConfirmInternal(
        reqId: String,
        approve: Boolean,
        matches: (PairConfirmRequest?) -> Boolean,
    ): Result<Unit> = runCatching {
        var matched = false
        var ticket: SyncSession? = null
        lock.withLock {
            val pending = pendingPairConfirm
            if (matches(pending)) {
                matched = true
                ticket = pendingPairConfirmSession
                pendingPairConfirm = null
                pendingPairConfirmSession = null
                _ui.value = snapshotUi()
            }
        }
        if (!matched) throw ConnectException("stale_pair_confirm", "Pairing confirmation is no longer current")
        val sessionTicket = ticket
            ?: throw ConnectException("stale_pair_confirm", "Pairing confirmation is no longer current")
        if (!_ui.value.ready) throw ConnectException("offline", "Not connected")
        if (!isCurrent(sessionTicket)) throw ConnectException("stale_pair_confirm", "Pairing confirmation is no longer current")
        rpc(
            buildJsonObject { put("t", "pair.approve"); put("req_id", reqId); put("approve", approve) },
            RPC_TIMEOUT_MS,
            expectedSession = sessionTicket,
        )
    }

    /** Fetches up to [limit] playback history entries (`history.get`). */
    suspend fun getHistory(limit: Int = 50): Result<List<HistoryEntry>> = runCatching {
        if (!_ui.value.ready) throw ConnectException("offline", "Not connected")
        val res = rpc(buildJsonObject { put("t", "history.get"); put("limit", limit.coerceIn(1, 200)) }, RPC_TIMEOUT_MS)
        val arr = res["items"] as? JsonArray ?: return@runCatching emptyList()
        arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val tid = obj.str("track_id") ?: return@mapNotNull null
            HistoryEntry(
                trackId = tid,
                title = obj.str("title") ?: tid,
                deviceId = obj.str("device_id"),
                startedTs = obj.long("started_ts"),
                stoppedTs = obj.long("stopped_ts"),
                positionMs = obj.long("position_ms") ?: 0L,
            )
        }
    }

    // ---- automatic link_prompt_v1 coordination ---------------------------------------------------------------

    /**
     * Reconciles `link.ready(can_offer)` with the latest desired eligibility for [ticket]. The target is always read
     * from [linkOfferEligible] under [linkReadyMutex] (never from a stale captured argument), and if the desired value
     * changes while an RPC is in flight we send the newest value before returning. Returns true only when the broker
     * has acknowledged the current desired value for this ticket.
     */
    private suspend fun ensureLinkReady(ticket: SyncSession): Boolean {
        if (!_ui.value.linkPromptSupported) return false
        return linkReadyMutex.withLock {
            if (!isCurrent(ticket)) return@withLock false
            var passes = 0
            while (passes < 4 && isCurrent(ticket) && _ui.value.linkPromptSupported) {
                val target = linkOfferEligible
                if (withLock { linkReadySession === ticket && linkReadyValue == target }) return@withLock true
                try {
                    rpc(
                        buildJsonObject { put("t", "link.ready"); put("can_offer", target) },
                        RPC_TIMEOUT_MS,
                        expectedTypes = setOf("ok"),
                        expectedSession = ticket,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    if (e is ConnectException && e.code in setOf("unknown_type", "bad_request", "bad_message")) {
                        // Old broker without link_prompt_v1: disable the feature and fall back to manual UI.
                        if (_ui.value.linkPromptSupported) mutate { linkPromptSupported = false }
                    }
                    return@withLock false
                }
                withLock {
                    if (_syncSession.value === ticket) {
                        linkReadySession = ticket
                        linkReadyValue = target
                    }
                }
                if (!isCurrent(ticket)) return@withLock false
                // Desired value may have changed while the RPC was in flight; loop to publish the latest value.
                if (withLock { linkReadySession === ticket && linkReadyValue == linkOfferEligible }) {
                    return@withLock true
                }
                passes++
            }
            withLock { linkReadySession === ticket && linkReadyValue == linkOfferEligible }
        }
    }

    private suspend fun ensureLinkReadyWithRetry(ticket: SyncSession, attempts: Int = 2): Boolean {
        repeat(attempts) { index ->
            if (ensureLinkReady(ticket)) return true
            if (!_ui.value.linkPromptSupported || !isCurrent(ticket)) return false
            if (index + 1 < attempts) delay(200L * (index + 1))
        }
        return false
    }

    /** Host updates this device's coarse offer eligibility (foreground, linked+ready, YouTube session present). */
    fun setLinkOfferEligible(canOffer: Boolean) {
        linkOfferEligible = canOffer
        val ticket = _syncSession.value ?: return
        if (!_ui.value.linkPromptSupported || !isCurrent(ticket)) return
        scope.launch {
            // Multiple rapid writers serialize on linkReadyMutex and each re-reads linkOfferEligible after acquiring
            // it, so a delayed false can never overwrite a newer true. Retry transient failures on the live ticket.
            repeat(3) { index ->
                if (!isCurrent(ticket) || !_ui.value.linkPromptSupported) return@launch
                if (ensureLinkReady(ticket)) return@launch
                if (!isCurrent(ticket) || !_ui.value.linkPromptSupported) return@launch
                if (index < 2) delay(250L * (index + 1))
            }
        }
    }

    /** A asks the broker to prompt one eligible same-account device B and returns once queued (or fails). */
    suspend fun requestLinkPrompt(): Result<Unit> {
        val ticket = _syncSession.value ?: return Result.failure(ConnectException("offline", "Not connected"))
        if (!_ui.value.linked || !_ui.value.ready) {
            return Result.failure(ConnectException("offline", tr("Нет связи с сервером", "No connection to the server")))
        }
        if (!_ui.value.linkPromptSupported) {
            return Result.failure(ConnectException("unsupported", tr("Автоматический вход недоступен", "Automatic sign-in is unavailable")))
        }
        if (!isCurrent(ticket)) return Result.failure(staleSession())
        return runCatching {
            if (!ensureLinkReadyWithRetry(ticket)) {
                if (!_ui.value.linkPromptSupported) {
                    throw ConnectException("unsupported", tr("Автоматический вход недоступен", "Automatic sign-in is unavailable"))
                }
                throw ConnectException(
                    "link_not_ready",
                    tr("Не удалось подготовить запрос — попробуйте ещё раз", "Could not prepare the request — try again"),
                )
            }
            val attempt = lock.withLock {
                if (!isCurrent(ticket)) throw staleSession()
                val cur = outgoingLinkAttempt
                if (cur != null && cur.phase != LinkAttemptPhase.ENDED) {
                    throw ConnectException("link_busy", "Link prompt already active")
                }
                val next = ++linkAttemptSeq
                outgoingLinkAttempt = OutgoingLinkAttempt(attempt = next, phase = LinkAttemptPhase.QUEUED)
                outgoingLinkAttemptSession = ticket
                _ui.value = snapshotUi()
                next
            }
            val res = try {
                rpc(
                    buildJsonObject { put("t", "link.request"); put("attempt", attempt) },
                    10_000L,
                    expectedTypes = setOf("link.queued"),
                    expectedSession = ticket,
                )
            } catch (e: Throwable) {
                lock.withLock {
                    if (outgoingLinkAttempt?.attempt == attempt) {
                        outgoingLinkAttempt = null
                        outgoingLinkAttemptSession = null
                        _ui.value = snapshotUi()
                    }
                }
                if (e is ConnectException && e.code == "unknown_type" && _ui.value.linkPromptSupported) {
                    mutate { linkPromptSupported = false }
                }
                throw e
            }
            val rid = res.str("rid")?.takeIf { it.isNotBlank() && it.length <= 64 }
                ?: throw ConnectException("bad_response", "No link prompt id")
            val to = res.str("to")?.takeIf { it.isNotBlank() && it.length <= 64 }
                ?: throw ConnectException("bad_response", "No target device")
            val expires = res.long("expires_ts") ?: 0L
            lock.withLock {
                val cur = outgoingLinkAttempt
                if (cur == null || cur.attempt != attempt || outgoingLinkAttemptSession !== ticket) {
                    throw ConnectException("stale_session", "Link prompt superseded")
                }
                if (cur.phase != LinkAttemptPhase.ENDED) {
                    outgoingLinkAttempt = cur.copy(
                        rid = rid,
                        toDeviceId = to,
                        expiresTs = if (expires > 0L) expires else cur.expiresTs,
                        phase = if (cur.phase == LinkAttemptPhase.SHOWN) LinkAttemptPhase.SHOWN else LinkAttemptPhase.QUEUED,
                    )
                }
                _ui.value = snapshotUi()
            }
            Unit
        }
    }

    /** B acknowledges that its automatic QR offer is rendered and visible; ref is six public digits. */
    suspend fun markLinkShown(rid: String, ref: String): Result<Unit> = runCatching {
        val cleanRid = rid.trim().takeIf { it.isNotEmpty() && it.length <= 64 }
            ?: throw ConnectException("link_stale", "Link prompt is no longer current")
        val cleanRef = ref.trim()
        if (!Regex("^[0-9]{6}$").matches(cleanRef)) throw ConnectException("bad_ref", "Invalid prompt reference")
        val ticket = _syncSession.value ?: throw ConnectException("offline", "Not connected")
        val current = withLock { incomingLinkPrompt?.rid == cleanRid && incomingLinkPromptSession === ticket }
        if (!current || !isCurrent(ticket)) throw ConnectException("link_stale", "Link prompt is no longer current")
        rpc(
            buildJsonObject { put("t", "link.shown"); put("rid", cleanRid); put("ref", cleanRef) },
            RPC_TIMEOUT_MS,
            expectedTypes = setOf("ok"),
            expectedSession = ticket,
        )
    }

    /**
     * Cancels/declines/ends the current automatic attempt or prompt and clears matching local state immediately.
     * Safe to call when already ended (broker returns ok for idempotent terminal cleanup).
     */
    suspend fun endLink(attempt: Int? = null, rid: String? = null, reason: String): Result<Unit> {
        val cleanReason = reason.trim().lowercase()
        if (cleanReason !in setOf("cancelled", "declined", "unavailable", "failed")) {
            return Result.failure(ConnectException("bad_message", "Bad link end reason"))
        }
        if (attempt == null && rid.isNullOrBlank()) {
            return Result.failure(ConnectException("bad_message", "Link end needs attempt or rid"))
        }
        val ticket = _syncSession.value
        val canSend = ticket != null && isCurrent(ticket) && _ui.value.linkPromptSupported
        clearLinkPromptState(attempt = attempt, rid = rid?.trim())
        if (!canSend || ticket == null) return Result.success(Unit)
        return runCatching {
            rpc(
                buildJsonObject {
                    put("t", "link.end")
                    if (attempt != null) put("attempt", attempt)
                    if (!rid.isNullOrBlank()) put("rid", rid.trim())
                    put("reason", cleanReason)
                },
                RPC_TIMEOUT_MS,
                expectedTypes = setOf("ok"),
                expectedSession = ticket,
            )
            Unit
        }
    }

    /** Local-only cleanup after a completed receive or dialog dismissal; no network request is made. */
    suspend fun clearLinkPromptState(attempt: Int? = null, rid: String? = null) {
        lock.withLock {
            val out = outgoingLinkAttempt
            if (out != null && ((attempt != null && out.attempt == attempt) ||
                    (rid != null && out.rid == rid) || (attempt == null && rid == null))) {
                outgoingLinkAttempt = null
                outgoingLinkAttemptSession = null
            }
            val inc = incomingLinkPrompt
            if (inc != null && ((rid != null && inc.rid == rid) || (attempt == null && rid == null))) {
                incomingLinkPrompt = null
                incomingLinkPromptSession = null
            }
            _ui.value = snapshotUi()
        }
    }

    /**
     * Waits (bounded) for the broker's terminal `link.ended` for [linkId] on [expectedSession]. Returns the reason
     * (`completed`, `failed`, `offline`, `expired`, ...) or null when no terminal push arrived before the timeout.
     * Used by receivers after sending `yt.sync.ack(ok=true)` so success means broker-confirmed completion, not merely
     * a locally enqueued frame.
     */
    suspend fun awaitLinkEnded(
        linkId: String,
        expectedSession: SyncSession,
        timeoutMs: Long = 3_500L,
    ): String? {
        val clean = linkId.trim()
        if (clean.isEmpty() || !isCurrent(expectedSession)) return null
        val snapshot = linkEndNotice.value
        if (snapshot != null && snapshot.rid == clean && snapshot.gen == expectedSession.gen && isCurrent(expectedSession)) {
            return snapshot.reason
        }
        return withTimeoutOrNull(timeoutMs) {
            linkEndNotice.first { notice ->
                notice != null && notice.rid == clean && notice.gen == expectedSession.gen &&
                    isCurrent(expectedSession)
            }?.reason
        }
    }

    /**
     * Requests E2E-encrypted YouTube Music session cookies from a linked online PC (`yt.sync.req`).
     * Automatic link prompts pass [linkId] (broker validates the live prompt) and pin [expectedSession].
     */
    suspend fun requestYtSync(
        targetDeviceId: String,
        sid: String,
        challenge: String,
        linkId: String? = null,
        expectedSession: SyncSession? = null,
    ): Result<Pair<String, String>> {
        if (expectedSession != null) {
            if (!isCurrent(expectedSession)) return Result.failure(staleSession())
        } else {
            if (withLock { deviceToken != null } && !_ui.value.ready) {
                repeat(30) {
                    if (_ui.value.ready) return@repeat
                    delay(200)
                }
            }
            if (!_ui.value.ready) {
                return Result.failure(ConnectException("offline", tr("Нет связи с сервером", "No connection to the server")))
            }
        }
        val accepted = withLock {
            if (sid in usedSyncSids || !activeSyncSids.add(sid)) false else true
        }
        if (!accepted) {
            return Result.failure(ConnectException("replay", tr("QR-код уже использован", "This QR code was already used")))
        }
        return try {
            runCatching {
                val res = rpc(
                    buildJsonObject {
                        put("t", "yt.sync.req")
                        put("to", targetDeviceId)
                        put("sid", sid)
                        put("challenge", challenge)
                        if (!linkId.isNullOrBlank()) put("link_id", linkId.trim())
                    },
                    12_000L,
                    expectedTypes = setOf("yt.sync.res"),
                    expectedFrom = targetDeviceId,
                    expectedSid = sid,
                    expectedSession = expectedSession,
                )
                when (val err = res.str("error")) {
                    "expired" -> throw ConnectException(
                        err,
                        tr(
                            "Код устарел — повторите вход",
                            "The code has expired — start sign-in again",
                        ),
                    )
                    "not_signed_in" -> throw ConnectException(
                        err,
                        tr(
                            "На устройстве-источнике не выполнен вход в YouTube Music",
                            "The source device is not signed in to YouTube Music",
                        ),
                    )
                    null -> Unit
                    else -> throw ConnectException(err, err)
                }
                val nonce = res.str("nonce")
                    ?: throw ConnectException("bad_response", tr("Пустой ответ от ПК", "Empty response from the PC"))
                val ct = res.str("ct")
                    ?: throw ConnectException("bad_response", tr("Пустой ответ от ПК", "Empty response from the PC"))
                withLock {
                    if (usedSyncSids.size >= 32) usedSyncSids.removeFirst()
                    usedSyncSids.addLast(sid)
                }
                nonce to ct
            }
        } finally {
            withLock { activeSyncSids.remove(sid) }
        }
    }

    /**
     * Sends `yt.sync.ack` after locally persisting (or failing to persist) the synced YouTube cookies.
     * When [expectedSession] is supplied, delivery is pinned to that exact ticket/socket via trySend and never
     * falls back to a replacement session.
     */
    suspend fun sendYtSyncAck(
        targetDeviceId: String,
        sid: String,
        ok: Boolean,
        error: String? = null,
        expectedSession: SyncSession? = null,
        authorize: (() -> Boolean)? = null,
    ) {
        val payload = buildJsonObject {
            put("t", "yt.sync.ack")
            put("to", targetDeviceId)
            put("sid", sid)
            put("ok", ok)
            if (!ok && !error.isNullOrBlank()) put("error", error.take(120))
        }
        if (expectedSession != null) {
            trySendYtSyncAck(targetDeviceId, sid, ok, error, expectedSession, authorize)
            return
        }
        if (!_ui.value.ready) return
        if (authorize != null && !authorize()) return
        runCatching { send(payload) }
    }

    /** Non-suspending final admission for an ACK pinned to [expectedSession]; false if stale/closed/backpressured. */
    fun trySendYtSyncAck(
        targetDeviceId: String,
        sid: String,
        ok: Boolean,
        error: String? = null,
        expectedSession: SyncSession? = null,
        authorize: (() -> Boolean)? = null,
    ): Boolean {
        val payload = buildJsonObject {
            put("t", "yt.sync.ack")
            put("to", targetDeviceId)
            put("sid", sid)
            put("ok", ok)
            if (!ok && !error.isNullOrBlank()) put("error", error.take(120))
        }
        val frame = Frame.Text(payload.toString())
        if (expectedSession != null) {
            if (!isCurrent(expectedSession)) return false
            if (authorize != null && !authorize()) return false
            if (!isCurrent(expectedSession)) return false
            return enqueueYtSyncRes(expectedSession.socket, frame)
        }
        if (!_ui.value.ready) return false
        if (authorize != null && !authorize()) return false
        val socket = session.value ?: return false
        return enqueueYtSyncRes(socket, frame)
    }

    /**
     * Answers an incoming `yt.sync.req` with the sealed session, or with the reason there is none.
     * When [expectedSession] is set, delivery is pinned to that exact live ticket/socket and never falls back to a
     * replacement socket; [authorize] is rechecked immediately before the frame is written.
     */
    private fun ytSyncResPayload(
        targetDeviceId: String,
        reqId: Int,
        sid: String,
        nonce: String?,
        ct: String?,
        error: String?,
    ): JsonObject = buildJsonObject {
        put("t", "yt.sync.res")
        put("to", targetDeviceId)
        put("re", reqId)
        put("sid", sid)
        if (error != null) {
            put("error", error.take(64))
        } else {
            put("nonce", nonce.orEmpty())
            put("ct", ct.orEmpty())
        }
    }

    /**
     * Non-suspending final-frame admission: checks live ticket + caller authorization and enqueues via trySend.
     * Callers serialize this with revocation (usually while holding their offer lock), so an admitted frame is
     * ordered before revocation and a revoked/backpressured send can never deliver later.
     */
    private fun enqueueYtSyncRes(socket: DefaultClientWebSocketSession, frame: Frame): Boolean =
        ytSyncResEnqueueForTest?.invoke(socket, frame)
            ?: runCatching { socket.outgoing.trySend(frame).isSuccess }.getOrDefault(false)

    fun trySendYtSyncRes(
        targetDeviceId: String,
        reqId: Int,
        sid: String,
        nonce: String? = null,
        ct: String? = null,
        error: String? = null,
        expectedSession: SyncSession? = null,
        authorize: (() -> Boolean)? = null,
    ): Boolean {
        val payload = ytSyncResPayload(targetDeviceId, reqId, sid, nonce, ct, error)
        val frame = Frame.Text(payload.toString())
        if (expectedSession != null) {
            if (!isCurrent(expectedSession)) return false
            if (authorize != null && !authorize()) return false
            if (!isCurrent(expectedSession)) return false
            if (authorize != null && !authorize()) return false
            return enqueueYtSyncRes(expectedSession.socket, frame)
        }
        if (!_ui.value.ready) return false
        if (authorize != null && !authorize()) return false
        val socket = session.value ?: return false
        return enqueueYtSyncRes(socket, frame)
    }

    suspend fun sendYtSyncRes(
        targetDeviceId: String,
        reqId: Int,
        sid: String,
        nonce: String? = null,
        ct: String? = null,
        error: String? = null,
        expectedSession: SyncSession? = null,
        authorize: (() -> Boolean)? = null,
    ): Boolean {
        if (expectedSession != null) {
            return trySendYtSyncRes(targetDeviceId, reqId, sid, nonce, ct, error, expectedSession, authorize)
        }
        val payload = ytSyncResPayload(targetDeviceId, reqId, sid, nonce, ct, error)
        if (!_ui.value.ready) return false
        if (authorize != null && !authorize()) return false
        return runCatching {
            send(payload)
            true
        }.getOrDefault(false)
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
                val res = rpc(buildJsonObject { put("t", "cmd"); put("action", action); put("args", args) })
                if (res.str("t") == "cmd.result" && (res["ok"] as? JsonPrimitive)?.booleanOrNull == false) {
                    log("cmd $action refused")
                    setError("command_refused")
                }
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
                log("cmd $action failed: ${e::class.simpleName ?: "error"}")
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
     * Ticket-scoped RTC signalling: authorizes against [ticket] and sends only through that ticket's captured
     * socket, never falling back to the current `session.value`. Throws `stale_session` when the ticket is no
     * longer live before admission or immediately before the actual socket write.
     */
    suspend fun sendRtcScoped(
        ticket: SyncSession,
        t: String,
        to: String,
        sid: String,
        extra: JsonObject = JsonObject(emptyMap()),
    ) {
        if (!isCurrent(ticket)) throw staleSession()
        val payload = JsonObject(buildJsonObject { put("t", t); put("to", to); put("sid", sid) } + extra)
        val text = payload.toString()
        if (!isCurrent(ticket)) throw staleSession()
        runCatching { rtcSendAdmissionForTest?.invoke(ticket) }
        if (!isCurrent(ticket)) throw staleSession()
        sendOnSocket(ticket.socket, text)
    }

    /**
     * Uploads one batch of local analytics events to the broker's per-account storage so the owner (and the
     * assistant, with the owner's consent) can inspect model/action diagnostics without manual export.
     */
    suspend fun uploadAnalytics(events: List<JsonObject>): Int {
        if (events.isEmpty()) return 0
        val res = rpc(
            buildJsonObject {
                put("t", "analytics")
                put("events", JsonArray(events))
            },
            timeoutMs = 15_000L,
            expectedTypes = setOf("analytics.ack"),
        )
        return (res["count"] as? JsonPrimitive)?.intOrNull ?: events.size
    }

    /** Owner erase: deletes the analytics file this account+device uploaded to the broker. */
    suspend fun clearAnalytics() {
        rpc(
            buildJsonObject { put("t", "analytics.clear") },
            timeoutMs = 10_000L,
            expectedTypes = setOf("analytics.cleared"),
        )
    }

    /** Pulls per-account CRDT mood preference buckets from the broker. */
    suspend fun getPrefs(): JsonObject? = runCatching {
        rpc(
            buildJsonObject { put("t", "prefs.get") },
            timeoutMs = 8_000L,
            expectedTypes = setOf("prefs.state"),
        )
    }.getOrNull()

    /** Pushes this device's own unmerged CRDT mood preference bucket to the broker. */
    suspend fun putPrefs(bucket: JsonObject): JsonObject? = runCatching {
        rpc(
            buildJsonObject {
                put("t", "prefs.put")
                put("bucket", bucket)
            },
            timeoutMs = 8_000L,
            expectedTypes = setOf("prefs.ack", "prefs.state"),
        )
    }.getOrNull()

    /** Owner erase: bumps `erase_epoch` on the broker and clears all synced account preference buckets. */
    suspend fun clearPrefs(eraseEpoch: Long): JsonObject? = runCatching {
        rpc(
            buildJsonObject {
                put("t", "prefs.clear")
                put("erase_epoch", eraseEpoch)
            },
            timeoutMs = 8_000L,
            expectedTypes = setOf("prefs.cleared"),
        )
    }.getOrNull()

    /**
     * Session-scoped analytics upload. Fails with `stale_session` when [s] is no longer the live authenticated
     * ticket; the request is only ever delivered on [s]'s own socket and generation.
     */
    suspend fun uploadAnalytics(s: SyncSession, events: List<JsonObject>): Int {
        if (!isCurrent(s)) throw staleSession()
        if (events.isEmpty()) return 0
        val res = rpc(
            buildJsonObject {
                put("t", "analytics")
                put("events", JsonArray(events))
            },
            timeoutMs = 15_000L,
            expectedTypes = setOf("analytics.ack"),
            expectedSession = s,
        )
        if (!isCurrent(s)) throw staleSession()
        val prim = res["count"] as? JsonPrimitive
        val count = if (prim != null && !prim.isString) prim.intOrNull else null
        if (count == null || count !in 1..events.size) {
            throw ConnectException("bad_response", "Invalid analytics count")
        }
        return count
    }

    /** Session-scoped owner erase of uploaded analytics; see [uploadAnalytics]. */
    suspend fun clearAnalytics(s: SyncSession) {
        if (!isCurrent(s)) throw staleSession()
        rpc(
            buildJsonObject { put("t", "analytics.clear") },
            timeoutMs = 10_000L,
            expectedTypes = setOf("analytics.cleared"),
            expectedSession = s,
        )
        if (!isCurrent(s)) throw staleSession()
    }

    /** Session-scoped preference pull; see [uploadAnalytics]. Never swallows failures. */
    suspend fun getPrefs(s: SyncSession): JsonObject {
        if (!isCurrent(s)) throw staleSession()
        val res = rpc(
            buildJsonObject { put("t", "prefs.get") },
            timeoutMs = 8_000L,
            expectedTypes = setOf("prefs.state"),
            expectedSession = s,
        )
        if (!isCurrent(s)) throw staleSession()
        return res
    }

    /** Session-scoped preference push; see [uploadAnalytics]. */
    suspend fun putPrefs(s: SyncSession, bucket: JsonObject): JsonObject {
        if (!isCurrent(s)) throw staleSession()
        val res = rpc(
            buildJsonObject {
                put("t", "prefs.put")
                put("bucket", bucket)
            },
            timeoutMs = 8_000L,
            expectedTypes = setOf("prefs.ack", "prefs.state"),
            expectedSession = s,
        )
        if (!isCurrent(s)) throw staleSession()
        return res
    }

    /** Session-scoped preference clear; see [uploadAnalytics]. */
    suspend fun clearPrefs(s: SyncSession, eraseEpoch: Long): JsonObject {
        if (!isCurrent(s)) throw staleSession()
        val res = rpc(
            buildJsonObject {
                put("t", "prefs.clear")
                put("erase_epoch", eraseEpoch)
            },
            timeoutMs = 8_000L,
            expectedTypes = setOf("prefs.cleared"),
            expectedSession = s,
        )
        if (!isCurrent(s)) throw staleSession()
        return res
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
    fun publish(
        patch: JsonObject,
        queue: RemoteQueue? = null,
        actionTs: Long? = null,
        forceLastAction: Boolean = false,
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        if (!_ui.value.ready) {
            onResult?.invoke(false)
            return
        }
        // Capture the originating session ticket before launching; both attempts and the echo stay pinned to it.
        val ticket = syncSession.value
        if (ticket == null) {
            onResult?.invoke(false)
            return
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val ok = runCatching {
                publishLock.withLock {
                    runCatching { onPublishAdmissionForTest?.invoke(ticket) }
                    publishNow(ticket, patch, queue, actionTs, forceLastAction)
                }
            }
                .onFailure {
                    if (it is ConnectException && it.code != "offline" && it.code != "disconnected") {
                        log("state.put failed (${it.code})")
                    }
                }
                .getOrDefault(false)
            onResult?.invoke(ok)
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

    private suspend fun authenticate(
        msg: JsonObject,
        googleSub: String? = null,
        googleAuth: Boolean = false,
        expectedEpoch: Long? = null,
    ): Result<Unit> {
        start()
        val pending = withLock {
            val currentEpoch = signOutEpoch
            if (expectedEpoch != null && currentEpoch != expectedEpoch) {
                null
            } else {
                PendingAuth(++authSeq, msg, CompletableDeferred(), currentEpoch, googleSub, googleAuth)
            }
        } ?: return Result.failure(ConnectException("signed_out", "Signed out during authentication"))
        val (accepted, replaced) = platformLocked(closeLock) {
            if (closed) {
                false to null
            } else {
                val prev = pendingAuth.value
                pendingAuth.value = pending
                true to prev
            }
        }
        if (!accepted) return Result.failure(ConnectException("disconnected", "Connection closed"))
        if (replaced != null && replaced !== pending) {
            val cancelledNow = platformLocked(authCommitLock) {
                if (replaced.committed) {
                    false
                } else {
                    replaced.cancelled = true
                    true
                }
            }
            if (cancelledNow && !replaced.result.isCompleted) {
                replaced.result.complete(Result.failure(ConnectException("superseded", "Superseded by newer auth")))
            }
        }
        try {
            runCatching { onPendingAuthPublished?.invoke() }
            currentCoroutineContext().ensureActive()
            if (!started.value) {
                clearPendingAuthReference(pending)
                return Result.failure(ConnectException("disconnected", "Connection closed"))
            }
            if (withLock { signOutEpoch != pending.authEpoch }) {
                clearPendingAuthReference(pending)
                return Result.failure(ConnectException("signed_out", "Signed out during authentication"))
            }
            // An open session is closed so the loop reconnects with this auth message (as on the desktop).
            invalidateSyncSession()
            runCatching { session.value?.close(CloseReason(CloseReason.Codes.NORMAL, "re-auth")) }
            wake.trySend(Unit)
            val res = try {
                withTimeoutOrNull(AUTH_WAIT_MS) { pending.result.await() }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                clearPendingAuthReference(pending)
                return Result.failure(ConnectException("auth_failed", t::class.simpleName ?: "auth failed"))
            }
            if (res == null) {
                val cancelledNow = clearPendingAuthReference(pending)
                if (!cancelledNow) {
                    // A serialized terminal commit won just before the timeout; return its result instead of
                    // reporting a timeout for an already committed session.
                    return withTimeoutOrNull(1_000L) { pending.result.await() }
                        ?: Result.failure(ConnectException("timeout", "auth timed out"))
                }
                return Result.failure(ConnectException("timeout", "auth timed out"))
            }
            return res
        } catch (e: CancellationException) {
            clearPendingAuthReference(pending)
            throw e
        }
    }

    /** Returns true when this call cancelled the pending auth; false when the auth already committed. */
    private fun clearPendingAuthReference(pending: PendingAuth): Boolean {
        val cancelledNow = platformLocked(authCommitLock) {
            if (pending.committed) {
                false
            } else {
                pending.cancelled = true
                true
            }
        }
        platformLocked(closeLock) {
            if (pendingAuth.value === pending) pendingAuth.value = null
            if (activeAuth === pending) activeAuth = null
        }
        return cancelledNow
    }

    // ---- connection loop -----------------------------------------------------------------------------------------

    private suspend fun runLoop(gen: Long) {
        // One connection loop at a time: a successor waits until the previous session's non-cancellable
        // socket shutdown and teardown have completely finished, including while it was suspended.
        loopMutex.withLock {
            if (!started.value || closed || loopGeneration != gen) return@withLock
            runLoopLocked(gen)
        }
    }

    private suspend fun runLoopLocked(gen: Long) {
        var attempt = 0
        while (currentCoroutineContext().isActive && started.value && loopGeneration == gen) {
            val auth = platformLocked(closeLock) {
                val a = pendingAuth.value
                pendingAuth.value = null
                activeAuth = a
                a
            }
            // Capture token and sign-out epoch atomically: a concurrent signOut/clearCreds cannot pair the old
            // token with a newer epoch for automatic token reconnection.
            val snapshot = withLock {
                AttemptSnapshot(auth, deviceToken, auth?.authEpoch ?: signOutEpoch)
            }
            if (auth == null && snapshot.token == null) {
                runCatching { onLoopWaitingForWork?.invoke() }
                wake.receive()
                continue
            }
            val url = urlProvider().trim()
            if (currentAttemptStale(snapshot)) {
                platformLocked(closeLock) { if (activeAuth === auth) activeAuth = null }
                if (auth != null) {
                    val code = if (auth.cancelled) "cancelled" else "signed_out"
                    failAuth(auth, ConnectException(code, if (code == "cancelled") "Authentication cancelled" else "Signed out during authentication"))
                }
                continue
            }
            if (url.isEmpty()) {
                delay(1_000)
                continue
            }

            var fatal = false
            established.value = false
            try {
                runSession(url, snapshot)
            } catch (e: CancellationException) {
                // The loop was stopped/cancelled while an auth message was already picked up: never let the
                // caller wait for the full timeout. After a quick stop/start, hand it to the new loop.
                if (auth != null && !auth.result.isCompleted) {
                    val requeued = platformLocked(closeLock) {
                        if (!closed && started.value && loopGeneration != gen && pendingAuth.value == null) {
                            pendingAuth.value = auth
                            true
                        } else {
                            false
                        }
                    }
                    if (!requeued && !auth.result.isCompleted) {
                        auth.result.complete(Result.failure(ConnectException("cancelled", "Connection cancelled")))
                    }
                }
                throw e
            } catch (e: WsClosed) {
                if (e.code == 4001 || e.code == 4002) {
                    // Only the authenticated owner of the persisted credential may delete it. An uncommitted
                    // replacement auth (pair/Google/token) closing during hello/time must leave the old login intact.
                    var clearRequest: CredentialClearRequest? = null
                    withLock {
                        val ownsCredential = signOutEpoch == snapshot.epoch && when {
                            auth == null -> snapshot.token != null && deviceToken == snapshot.token
                            else -> auth.committed && deviceToken != null && deviceToken == auth.committedToken
                        }
                        if (ownsCredential) clearRequest = captureClearRequestLocked()
                    }
                    val request = clearRequest
                    if (request != null) {
                        log("device removed or account deleted")
                        // Local session invalidation is mandatory even when durable ownership cannot be read; the
                        // shared deletion is conditional inside clearCreds and records ownership-safe recovery.
                        runCatching { clearCreds(request) }
                        fatal = true
                    } else {
                        log("uncommitted replacement session closed (${e.code})")
                    }
                } else if (withLock { signOutEpoch == snapshot.epoch } && started.value && e.code != 1000 && e.code != 0) {
                    publishAttemptError(snapshot, auth, errorMessage("ws_closed_${e.code}"), terminalRace = false)
                }
                failAuth(auth, e)
            } catch (e: ConnectException) {
                if (withLock { signOutEpoch == snapshot.epoch }) log("auth failed (${e.code})")
                // Epoch validation and error publication happen in one mutation so sign-out between them cannot
                // repopulate cleared UI errors.
                val terminalRace = e.code == "signed_out" || e.code == "cancelled"
                publishAttemptError(snapshot, auth, errorCode(e), terminalRace)
                failAuth(auth, e)
                // Only a rejected saved credential invalidates it; a failed explicit replacement preserves the
                // previous valid login (and its stored credential).
                if (e.code == "bad_token" && auth == null) {
                    var clearRequest: CredentialClearRequest? = null
                    withLock {
                        val matched = signOutEpoch == snapshot.epoch && snapshot.token != null && deviceToken == snapshot.token
                        if (matched) clearRequest = captureClearRequestLocked()
                    }
                    val request = clearRequest
                    if (request != null) {
                        runCatching { clearCreds(request) }
                        fatal = true
                    }
                }
            } catch (e: Throwable) {
                if (withLock { signOutEpoch == snapshot.epoch } && started.value) {
                    // Class name only: transport exception messages can embed addresses or handshake details.
                    log(e::class.simpleName ?: "error")
                }
                publishAttemptError(snapshot, auth, errorCode(e), terminalRace = false)
                failAuth(auth, e)
            } finally {
                platformLocked(closeLock) { if (activeAuth === auth) activeAuth = null }
            }

            if (!started.value || loopGeneration != gen) break
            if (fatal) {
                // A fatal credential rejection must never spin immediately: if any token remains (for example a
                // concurrent newer session), apply the normal bounded backoff before the next attempt.
                if (withLock { deviceToken != null }) {
                    val base = RECONNECT_DELAYS_MS[minOf(attempt, RECONNECT_DELAYS_MS.lastIndex)]
                    attempt++
                    val jitter = Random.nextLong(0, (base / 5).coerceAtLeast(1))
                    withTimeoutOrNull(base + jitter) { wake.receive() }
                } else {
                    attempt = 0
                }
                continue
            }
            if (withLock { deviceToken == null }) {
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

    private suspend fun currentAttemptStale(snapshot: AttemptSnapshot): Boolean {
        if (snapshot.auth?.cancelled == true) return true
        return withLock {
            signOutEpoch != snapshot.epoch ||
                (snapshot.auth == null && deviceToken != snapshot.token)
        }
    }

    private suspend fun throwIfAttemptStale(snapshot: AttemptSnapshot) {
        if (snapshot.auth?.cancelled == true) {
            throw ConnectException("cancelled", "Authentication cancelled")
        }
        val stale = withLock {
            signOutEpoch != snapshot.epoch ||
                (snapshot.auth == null && deviceToken != snapshot.token)
        }
        if (stale) throw ConnectException("signed_out", "Signed out during authentication")
    }

    private suspend fun runSession(url: String, snapshot: AttemptSnapshot) {
        val auth = snapshot.auth
        val token = snapshot.token
        throwIfAttemptStale(snapshot)
        val gen = withLock { ++sessionGen }
        val s = http.webSocketSession {
            url(url)
            // Cloudflare rejects library user agents; the broker wants "xMusic/<version> (<platform>)" (§10).
            header(HttpHeaders.UserAgent, userAgent)
        }
        try {
            throwIfAttemptStale(snapshot)
            session.value = s
            lastRxMs = Platform.monoMs()
            if (!mutateIfEpoch(snapshot.epoch) { connected = true; error = null }) {
                throw ConnectException("signed_out", "Signed out during authentication")
            }
            val pushes = SessionPushes(gen, s, snapshot.epoch)
            try {
                coroutineScope {
                    val sessionJob = currentCoroutineContext()[Job]
                    val pushPump = launch { runPushPump(pushes) }
                    val reader = launch { readLoop(s, gen, pushes) }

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
                    throwIfAttemptStale(snapshot)
                    val newToken = ok.str("device_token") ?: token
                        ?: throw ConnectException("bad_token", "no device token")
                    val newAccount = ok.str("account_id")
                    val newDevice = ok.str("device_id")

                    val welcome = rpc(
                        helloMessage(
                            PROTO,
                            json.encodeToJsonElement(DeviceInfo.serializer(), device()),
                            capsProvider(),
                            takeoverPending.inHello,
                        ),
                        AUTH_TIMEOUT_MS,
                    )
                    throwIfAttemptStale(snapshot)
                    val welcomePayload = parseWelcome(welcome)
                    syncClock()
                    throwIfAttemptStale(snapshot)
                    val refreshConfig = welcomePayload.configVer > withLock { configVer }
                    // Terminal commit: candidate credentials stay in memory until hello + clock succeeded, then
                    // cancellation and this commit race solely on authCommitLock/sign-out epoch.
                    commitAuthenticatedSession(
                        attempt = snapshot,
                        welcome = welcomePayload,
                        socket = s,
                        gen = gen,
                        // The session scope job is cancelled immediately when the inner reader fails, unlike the
                        // outer loop job; terminal validation therefore requires this live session coroutine.
                        attemptJob = sessionJob,
                        account = newAccount,
                        device = newDevice,
                        token = newToken,
                        googleSubOverride = auth?.googleSub,
                        googleAuth = auth?.googleAuth == true,
                    )
                    pushes.gate.complete(true)
                    takeoverPending.welcomeApplied()
                    established.value = true
                    if (refreshConfig && verifyConfigSignature != null) {
                        scope.launch { refreshSignedConfig() }
                    }

                    val clock = launch { clockLoop() }
                    val ping = launch { pingLoop(s) }
                    try {
                        reader.join()
                    } finally {
                        clock.cancel()
                        ping.cancel()
                        pushPump.cancel()
                        pushes.queue.cancel()
                    }
                }
            } catch (t: Throwable) {
                // Discard every buffered push from a failed/cancelled/stale attempt; none may reach handlers.
                pushes.gate.complete(false)
                pushes.queue.cancel()
                throw t
            }
        } finally {
            // The coroutine is often already cancelled here (stop/close); the whole teardown must still
            // run, including mutex-protected state/RPC cleanup and closing the socket.
            withContext(NonCancellable) {
                // A dying session may only clear its own ticket.
                clearSyncSessionFor(gen, s)
                val owned = session.compareAndSet(s, null)
                if (owned || closed || !started.value) {
                    mutate {
                        connected = false
                        ready = false
                        devices = emptyList()
                        pendingPairConfirm = null
                        pendingPairConfirmSession = null
                        linkPromptSupported = false
                        incomingLinkPrompt = null
                        incomingLinkPromptSession = null
                        outgoingLinkAttempt = null
                        outgoingLinkAttemptSession = null
                        linkReadySession = null
                        linkReadyValue = null
                        linkEndNotice.value = null
                    }
                }
                teardown(gen)
                // The socket must not stay open when auth or hello threw; nothing has to wait for it, either.
                runCatching { withTimeoutOrNull(1_000) { s.close() } }
                runCatching { s.cancel() }
                runCatching { onSessionTeardown?.invoke(gen) }
            }
        }
    }

    private suspend fun readLoop(s: DefaultClientWebSocketSession, gen: Long, pushes: SessionPushes) {
        try {
            for (frame in s.incoming) {
                lastRxMs = Platform.monoMs()
                if (frame !is Frame.Text) continue
                val msg = runCatching { json.parseToJsonElement(frame.readText()) as? JsonObject }.getOrNull()
                    ?: continue
                val re = msg.int("re")
                if (re != null) {
                    // Correlated replies are consumed first; an unmatched correlated prefs.state (e.g. a late
                    // timeout) must never be mistaken for an uncorrelated peer push.
                    if (completeRpc(re, msg, gen, s)) continue
                    if (msg.str("t") == "prefs.state") continue
                }
                // Never apply session-bound pushes before the terminal auth commit; enqueue in wire order.
                if (!pushes.queue.trySend(msg).isSuccess) {
                    // Bounded backlog overflow: drop the socket so reconnect resynchronizes from a fresh welcome.
                    log("push queue overflow")
                    runCatching { s.close(CloseReason(CloseReason.Codes.GOING_AWAY, "push backlog")) }
                    break
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // A close frame and the channel closing race; the reason below is authoritative.
        }
        val reason = runCatching { withTimeoutOrNull(1_000) { s.closeReason.await() } }.getOrNull()
        throw WsClosed(reason?.code?.toInt() ?: 0, reason?.message.orEmpty())
    }

    private suspend fun runPushPump(pushes: SessionPushes) {
        try {
            if (!pushes.gate.await()) return
            for (msg in pushes.queue) {
                if (!pushSessionCurrent(pushes)) return
                dispatch(msg, pushes)
                if (!pushSessionCurrent(pushes)) return
            }
        } finally {
            pushes.queue.cancel()
        }
    }

    private suspend fun pushSessionCurrent(pushes: SessionPushes): Boolean = withLock { pushSessionCurrentLocked(pushes) }

    private fun pushSessionCurrentLocked(pushes: SessionPushes): Boolean =
        signOutEpoch == pushes.epoch && sessionGen == pushes.gen && session.value === pushes.socket &&
            started.value && !closed && socketOpen(pushes.socket) &&
            platformLocked(sessionOwnershipLock) {
                val ticket = _syncSession.value
                ticket != null && ticket.gen == pushes.gen && ticket.socket === pushes.socket
            }

    private suspend fun mutateIfSession(pushes: SessionPushes, block: () -> Unit): Boolean = lock.withLock {
        if (!pushSessionCurrentLocked(pushes)) return@withLock false
        block()
        _ui.value = snapshotUi()
        true
    }

    private suspend fun sendSessionAck(pushes: SessionPushes, obj: JsonObject): Boolean = lock.withLock {
        if (!pushSessionCurrentLocked(pushes)) return@withLock false
        runCatching { pushes.socket.outgoing.trySend(Frame.Text(obj.toString())).isSuccess }.getOrDefault(false)
    }

    private inline fun runCallback(block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Session callbacks are isolated; cancellation must still cancel the owning session.
        }
    }

    private suspend fun dispatch(msg: JsonObject, pushes: SessionPushes) {
        val socket = pushes.socket
        val gen = pushes.gen
        when (val t = msg.str("t")) {
            "devices" -> applyDevices(msg["devices"] as? JsonArray, msg["host"], pushes)
            "state" -> (msg["state"] as? JsonObject)?.let { applyStateObject(it, pushes) }
            "queue" -> (msg["queue"] as? JsonObject)?.let { applyQueueObject(it, pushes) }
            "cmd" -> execCmd(msg, pushes)
            "yield" -> execYield(msg, pushes)
            "take" -> if (applyTake(msg, pushes)) execTake(msg, pushes)
            "host.release" -> {
                if (!pushSessionCurrent(pushes)) return
                val released = dispatchHostRelease(msg, json, onHostRelease)
                mutateIfSession(pushes) { host = released }
            }
            "pair.confirm" -> {
                val reqId = msg.str("req_id") ?: return
                val dev = msg["device"] as? JsonObject
                val ticket = platformLocked(sessionOwnershipLock) {
                    val cur = _syncSession.value
                    if (cur != null && cur.gen == gen && cur.socket === socket) cur else null
                } ?: return
                mutateIfSession(pushes) {
                    pendingPairConfirm = PairConfirmRequest(
                        reqId = reqId,
                        deviceName = dev?.str("name") ?: tr("Новое устройство", "New device"),
                        platform = dev?.str("platform").orEmpty(),
                        ip = msg.str("ip").orEmpty(),
                        promptId = ++pairConfirmPromptSeq,
                    )
                    pendingPairConfirmSession = ticket
                }
            }
            "link.prompt" -> {
                if (!pushSessionCurrent(pushes)) return
                val rid = msg.str("rid")?.takeIf { it.isNotBlank() && it.length <= 64 } ?: return
                val from = msg.str("from")?.takeIf { it.isNotBlank() && it.length <= 64 } ?: return
                val expires = msg.long("expires_ts") ?: 0L
                if (expires <= serverNowMs()) return
                val name = msg.str("name").orEmpty().filter { it.code >= 0x20 && it.code != 0x7F }.take(64)
                val platform = msg.str("platform").orEmpty().filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(16)
                val ticket = platformLocked(sessionOwnershipLock) {
                    val cur = _syncSession.value
                    if (cur != null && cur.gen == gen && cur.socket === socket) cur else null
                } ?: return
                mutateIfSession(pushes) {
                    if (from == deviceId) return@mutateIfSession
                    incomingLinkPromptSeq += 1
                    incomingLinkPrompt = IncomingLinkPrompt(
                        rid = rid,
                        fromDeviceId = from,
                        fromName = name,
                        platform = platform,
                        expiresTs = expires,
                        promptId = incomingLinkPromptSeq,
                    )
                    incomingLinkPromptSession = ticket
                }
            }
            "link.shown" -> {
                if (!pushSessionCurrent(pushes)) return
                val rid = msg.str("rid")?.takeIf { it.isNotBlank() && it.length <= 64 } ?: return
                val attempt = msg.int("attempt") ?: return
                val from = msg.str("from")?.takeIf { it.isNotBlank() && it.length <= 64 } ?: return
                val ref = msg.str("ref")?.takeIf { Regex("^[0-9]{6}$").matches(it) }
                val expires = msg.long("expires_ts") ?: 0L
                val ticket = platformLocked(sessionOwnershipLock) {
                    val cur = _syncSession.value
                    if (cur != null && cur.gen == gen && cur.socket === socket) cur else null
                } ?: return
                mutateIfSession(pushes) {
                    val cur = outgoingLinkAttempt
                    if (cur != null && outgoingLinkAttemptSession === ticket && cur.attempt == attempt &&
                        cur.phase != LinkAttemptPhase.ENDED &&
                        (cur.rid == null || cur.rid == rid) &&
                        (cur.toDeviceId == null || cur.toDeviceId == from)
                    ) {
                        outgoingLinkAttempt = cur.copy(
                            rid = rid,
                            toDeviceId = from,
                            ref = ref,
                            expiresTs = if (expires > 0L) expires else cur.expiresTs,
                            phase = LinkAttemptPhase.SHOWN,
                        )
                    }
                }
            }
            "link.ended" -> {
                if (!pushSessionCurrent(pushes)) return
                val rid = msg.str("rid")?.takeIf { it.isNotBlank() && it.length <= 64 }
                val reasonRaw = msg.str("reason").orEmpty().lowercase()
                val reason = reasonRaw.takeIf { it in setOf("cancelled", "declined", "unavailable", "failed", "expired", "offline", "completed") }
                    ?: "failed"
                val attempt = msg.int("attempt")
                val ticket = platformLocked(sessionOwnershipLock) {
                    val cur = _syncSession.value
                    if (cur != null && cur.gen == gen && cur.socket === socket) cur else null
                } ?: return
                val applied = mutateIfSession(pushes) {
                    val out = outgoingLinkAttempt
                    if (out != null && outgoingLinkAttemptSession === ticket &&
                        (attempt == null || out.attempt == attempt) &&
                        (rid == null || out.rid == null || out.rid == rid)
                    ) {
                        outgoingLinkAttempt = out.copy(
                            rid = out.rid ?: rid,
                            phase = LinkAttemptPhase.ENDED,
                            reason = reason,
                        )
                    }
                    val inc = incomingLinkPrompt
                    if (inc != null && incomingLinkPromptSession === ticket && rid != null && inc.rid == rid) {
                        incomingLinkPrompt = null
                        incomingLinkPromptSession = null
                    }
                }
                if (applied) linkEndNotice.value = LinkEndNotice(rid, attempt, reason, gen)
            }
            "yt.sync.req" -> {
                if (!pushSessionCurrent(pushes)) return
                val from = msg.str("from") ?: return
                val reqId = msg.int("id") ?: return
                val sid = msg.str("sid") ?: return
                val challenge = msg.str("challenge") ?: return
                if (msg.containsKey("link_id")) {
                    // A present link_id is always a tagged automatic request: malformed/empty values are dropped
                    // outright and never fall through to the manual sender hook.
                    val linkId = msg.str("link_id")?.takeIf { it.isNotBlank() && it.length <= 64 } ?: return
                    val handler = onLinkYtSyncRequest ?: return
                    val ticket = platformLocked(sessionOwnershipLock) {
                        val cur = _syncSession.value
                        if (cur != null && cur.gen == gen && cur.socket === socket) cur else null
                    }
                    runCallback { handler(from, reqId, sid, challenge, linkId, ticket) }
                } else {
                    val handler = onYtSyncRequest ?: return
                    runCallback { handler(from, reqId, sid, challenge) }
                }
            }
            "yt.sync.ack" -> {
                if (!pushSessionCurrent(pushes)) return
                val from = msg.str("from") ?: return
                val sid = msg.str("sid") ?: return
                val ok = (msg["ok"] as? JsonPrimitive)?.booleanOrNull == true
                val handler = onYtSyncAck ?: return
                runCallback { handler(from, sid, ok, msg.str("error").orEmpty()) }
            }
            "prefs.state" -> {
                // Capture the reader's exact ticket (matching this socket/generation) and handler; never infer the
                // push's owner at callback execution. The session-owned pump executes it in FIFO order.
                val scopedHandler = onSessionPrefsState
                val ticket = platformLocked(sessionOwnershipLock) {
                    val cur = _syncSession.value
                    if (cur != null && cur.gen == gen && cur.socket === socket) cur else null
                }
                if (scopedHandler != null && ticket != null && pushSessionCurrent(pushes) && isCurrent(ticket)) {
                    runCallback { scopedHandler.invoke(ticket, msg) }
                }
                // Legacy unscoped push path (compatibility; validated against the live session before invocation).
                val legacyHandler = onPrefsState
                if (legacyHandler != null && pushSessionCurrent(pushes)) {
                    runCallback { legacyHandler.invoke(msg) }
                }
            }
            else -> if (t != null) {
                if (!pushSessionCurrent(pushes)) return
                val hasSid = (msg["sid"] as? JsonPrimitive)?.contentOrNull?.isNotEmpty() == true
                val targets = rtcTargets(t, hasSid)
                if (RtcTarget.CLIENT in targets) runCallback { onRtc?.invoke(msg) }
                if (RtcTarget.HOST in targets) runCallback { onRtcHost?.invoke(msg) }
            }
        }
    }

    private suspend fun clockLoop() {
        while (true) {
            delay(CLOCK_SYNC_INTERVAL_MS)
            try {
                syncClock()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // A failed periodic clock sync leaves the previous offset in place.
            }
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
            currentCoroutineContext().ensureActive()
            val c0 = Platform.nowMs()
            val res = try {
                rpc(buildJsonObject { put("t", "time"); put("c0", c0) })
            } catch (e: CancellationException) {
                throw e // reader/session cancellation must never be swallowed during handshake
            } catch (_: Throwable) {
                return
            }
            currentCoroutineContext().ensureActive()
            val c3 = Platform.nowMs()
            val s1 = res.long("s1") ?: return
            val s2 = res.long("s2") ?: return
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

    private fun parseWelcome(msg: JsonObject): WelcomePayload {
        val prof = msg["profile"] as? JsonObject
        return WelcomePayload(
            bufferingClock = (msg["buffering_clock"] as? JsonPrimitive)?.booleanOrNull == true,
            playbackMetadata = (msg["playback_metadata"] as? JsonPrimitive)?.booleanOrNull == true,
            state = (msg["state"] as? JsonObject)?.let(::parseState),
            queue = (msg["queue"] as? JsonObject)?.let(::parseQueue),
            devices = (msg["devices"] as? JsonArray)?.let(::parseDevices),
            host = json.decodeHostInfo(msg["host"]),
            profileName = prof?.str("name"),
            profileEmail = prof?.str("email"),
            account = msg.str("account_id"),
            device = msg.str("device_id"),
            configVer = msg.int("config_ver") ?: 0,
            linkPromptV1 = (msg["link_prompt_v1"] as? JsonPrimitive)?.booleanOrNull == true,
        )
    }

    private suspend fun refreshSignedConfig() {
        val verifier = verifyConfigSignature ?: return
        val res = runCatching { rpc(buildJsonObject { put("t", "config.get") }, RPC_TIMEOUT_MS) }.getOrNull() ?: return
        val body = res.str("body") ?: return
        val sig = res.str("sig") ?: return
        val bodyBytes = body.encodeToByteArray()
        if (bodyBytes.size > 65_536) return
        val signedPayload = ("xmusic-config-v1\n" + body).encodeToByteArray()
        if (!verifier(signedPayload, sig)) return
        val parsed = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return
        val ver = parsed.int("ver") ?: return
        val curVer = withLock { configVer }
        if (ver <= curVer) return
        val exp = parsed.long("expires_ts")
        if (exp != null && exp < Platform.nowMs()) return
        val params = buildMap<String, String> {
            for (k in ALLOWED_CONFIG_KEYS) {
                parsed.str(k)?.take(64)?.let { put(k, it) }
            }
        }
        mutate { configVer = ver }
        prefs.put(KEY_CONFIG_VER, ver.toString())
        onConfigApplied?.invoke(params)
    }

    private suspend fun applyDevices(arr: JsonArray?, hostElement: JsonElement?, pushes: SessionPushes? = null) {
        if (arr == null) return
        val list = parseDevices(arr)
        val hostInfo = json.decodeHostInfo(hostElement)
        val apply = {
            devices = list
            host = hostInfo
        }
        if (pushes != null) mutateIfSession(pushes, apply) else mutate(apply)
    }

    private fun applyStateLocked(st: RemoteState, force: Boolean = false) {
        if (force || st.rev >= _state.value.rev) {
            _state.value = st
        }
    }

    private suspend fun applyStateObject(obj: JsonObject, pushes: SessionPushes? = null) {
        val st = parseState(obj) ?: return
        val apply = { applyStateLocked(st, force = false) }
        if (pushes != null) mutateIfSession(pushes, apply) else mutate(apply)
    }

    /** Applies a `stale_rev` state payload only while its originating ticket is still current. */
    private suspend fun applyStateObjectForTicket(ticket: SyncSession, obj: JsonObject): Boolean {
        val st = parseState(obj) ?: return false
        return lock.withLock {
            if (!isCurrent(ticket)) return@withLock false
            applyStateLocked(st, force = false)
            _ui.value = snapshotUi()
            true
        }
    }

    private suspend fun applyQueueObject(obj: JsonObject, pushes: SessionPushes? = null) {
        val q = parseQueue(obj) ?: return
        val apply = {
            if (q.ver <= 0 || _queue.value.ver <= 0 || q.ver >= _queue.value.ver) {
                _queue.value = q
            }
        }
        if (pushes != null) mutateIfSession(pushes, apply) else mutate(apply)
    }

    private suspend fun applyTake(msg: JsonObject, pushes: SessionPushes): Boolean {
        val st = (msg["state"] as? JsonObject)?.let { parseState(it) }
        val q = (msg["queue"] as? JsonObject)?.let { parseQueue(it) }
        return mutateIfSession(pushes) {
            if (st != null) applyStateLocked(st, force = true)
            if (q != null) _queue.value = q
        }
    }

    /**
     * Our own `state.put` echo: the broker answers with the new `rev` instead of pushing to us. The echo is only
     * applied while the originating ticket is still current under the state lock, so a delayed A reply can never
     * mutate B's reset state after account replacement.
     */
    private suspend fun applyPublished(ticket: SyncSession, patch: JsonObject, queue: RemoteQueue?, rev: Int?): Boolean =
        lock.withLock {
            if (!isCurrent(ticket)) return@withLock false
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
            _ui.value = snapshotUi()
            true
        }

    private fun callbackAuthorization(pushes: SessionPushes): CallbackAuthorization {
        val ticket = platformLocked(sessionOwnershipLock) {
            val cur = _syncSession.value
            if (cur != null && cur.gen == pushes.gen && cur.socket === pushes.socket) cur else null
        }
        return CallbackAuthorization(this, ticket, pushes.epoch, pushes.gen, pushes.socket)
    }

    /** True only while [auth] still identifies this exact live session ticket, generation, socket and sign-out epoch. */
    fun isCallbackAuthorized(auth: CallbackAuthorization): Boolean {
        if (auth.owner !== this) return false
        return platformLocked(sessionOwnershipLock) {
            val ticket = auth.ticket ?: return@platformLocked false
            if (!isCurrent(ticket)) return@platformLocked false
            if (signOutEpoch != auth.epoch) return@platformLocked false
            if (sessionGen != auth.gen) return@platformLocked false
            if (session.value !== auth.socket) return@platformLocked false
            if (!socketOpen(auth.socket)) return@platformLocked false
            _syncSession.value === ticket
        }
    }

    private suspend fun execCmd(msg: JsonObject, pushes: SessionPushes) {
        if (!pushSessionCurrent(pushes)) return
        val auth = callbackAuthorization(pushes)
        val action = msg.str("action").orEmpty()
        val args = msg["args"] as? JsonObject ?: JsonObject(emptyMap())
        var ok = false
        val scopedEnvHandler = onCmdEnvelopeScoped
        val scopedCmdHandler = onCmdScoped
        val envHandler = onCmdEnvelope
        val handler = onCmd
        if (scopedEnvHandler != null) {
            val env = CmdEnvelope(msg.str("id"), msg.str("from"), action, args)
            ok = try {
                scopedEnvHandler(auth, env)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                log("cmd $action failed: ${t::class.simpleName ?: "error"}")
                false
            }
        } else if (scopedCmdHandler != null) {
            ok = try {
                scopedCmdHandler(auth, action, args)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                log("cmd $action failed: ${t::class.simpleName ?: "error"}")
                false
            }
        } else if (envHandler != null) {
            val env = CmdEnvelope(msg.str("id"), msg.str("from"), action, args)
            ok = try {
                envHandler(env)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                log("cmd $action failed: ${t::class.simpleName ?: "error"}")
                false
            }
        } else if (handler != null) {
            ok = try {
                handler(action, args)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                log("cmd $action failed: ${t::class.simpleName ?: "error"}")
                false
            }
        }
        currentCoroutineContext().ensureActive()
        if (!pushSessionCurrent(pushes)) return
        sendSessionAck(
            pushes,
            buildJsonObject {
                put("t", "cmd.result")
                msg["id"]?.let { put("re", it) }
                msg["from"]?.let { put("to", it) }
                put("ok", ok)
            },
        )
    }

    private suspend fun execYield(msg: JsonObject, pushes: SessionPushes) {
        if (!pushSessionCurrent(pushes)) return
        val auth = callbackAuthorization(pushes)
        var patch: JsonObject? = null
        val scopedHandler = onYieldScoped
        val handler = onYield
        if (scopedHandler != null) {
            patch = try {
                scopedHandler(auth)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        } else if (handler != null) {
            patch = try {
                handler()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        }
        currentCoroutineContext().ensureActive()
        if (!pushSessionCurrent(pushes)) return
        sendSessionAck(
            pushes,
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

    private suspend fun execTake(msg: JsonObject, pushes: SessionPushes) {
        if (!pushSessionCurrent(pushes)) return
        val auth = callbackAuthorization(pushes)
        val st = (msg["state"] as? JsonObject)?.let { parseState(it) } ?: _state.value
        val q = (msg["queue"] as? JsonObject)?.let { parseQueue(it) } ?: _queue.value
        val play = (msg["play"] as? JsonPrimitive)?.booleanOrNull ?: true
        val xfer = msg.str("xfer")
        val scopedHandler = onTakeScoped
        val handler = onTake
        var ok = false
        var errMsg: String? = null
        if (scopedHandler != null) {
            try {
                ok = scopedHandler(auth, st, q, play)
                if (!ok) errMsg = "take refused"
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                log("take failed: ${t::class.simpleName ?: "error"}")
                errMsg = t::class.simpleName ?: "error"
            }
        } else if (handler != null) {
            try {
                ok = handler(st, q, play)
                if (!ok) errMsg = "take refused"
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                log("take failed: ${t::class.simpleName ?: "error"}")
                errMsg = t::class.simpleName ?: "error"
            }
        }
        currentCoroutineContext().ensureActive()
        if (!pushSessionCurrent(pushes)) return
        if (xfer != null) {
            sendSessionAck(
                pushes,
                buildJsonObject {
                    put("t", "take.ack")
                    put("xfer", xfer)
                    put("ok", ok)
                    if (!ok && !errMsg.isNullOrBlank()) put("error", errMsg.take(200))
                },
            )
        }
    }

    // ---- rpc -----------------------------------------------------------------------------------------------------

    private suspend fun rpc(
        obj: JsonObject,
        timeoutMs: Long = RPC_TIMEOUT_MS,
        expectedTypes: Set<String>? = null,
        expectedFrom: String? = null,
        expectedSid: String? = null,
        expectedSession: SyncSession? = null,
        expectedOrigin: OperationOrigin? = null,
    ): JsonObject {
        val s: DefaultClientWebSocketSession
        val gen: Long
        if (expectedOrigin != null) {
            // Destructive RPCs are pinned to the exact operation origin socket/generation/session origin.
            if (!operationOriginCurrent(expectedOrigin)) throw staleSession()
            s = expectedOrigin.socket ?: throw ConnectException("offline", "not connected")
            gen = expectedOrigin.gen
        } else if (expectedSession != null) {
            // Validate before registration and pin delivery to the ticket's own socket and generation.
            if (!isCurrent(expectedSession)) throw staleSession()
            s = expectedSession.socket
            gen = expectedSession.gen
        } else {
            s = session.value ?: throw ConnectException("offline", "not connected")
            gen = withLock { sessionGen }
        }
        val id = rpcLock.withLock { nextId++ }
        val deferred = CompletableDeferred<JsonObject>()
        val pinnedSocket = expectedOrigin?.socket ?: expectedSession?.socket
        rpcLock.withLock {
            pendingRpc[id] = PendingRpc(gen, expectedTypes, expectedFrom, expectedSid, deferred, pinnedSocket)
        }
        try {
            // Validate again immediately before send; never re-read a replacement socket.
            if (expectedOrigin != null) {
                runCatching { onDestructiveRpcAdmissionForTest?.invoke(obj.str("t") ?: "destructive") }
                if (!operationOriginCurrent(expectedOrigin)) throw staleSession()
            } else if (expectedSession != null && !isCurrent(expectedSession)) {
                throw staleSession()
            }
            s.send(Frame.Text(JsonObject(obj + ("id" to JsonPrimitive(id))).toString()))
            val res = withTimeout(timeoutMs) { deferred.await() }
            if (expectedOrigin != null && !operationOriginCurrent(expectedOrigin)) throw staleSession()
            if (expectedSession != null && !isCurrent(expectedSession)) throw staleSession()
            if (res.str("t") == "error") {
                val code = res.str("code") ?: "error"
                throw ConnectException(code, res.str("message") ?: code, res)
            }
            return res
        } catch (e: TimeoutCancellationException) {
            if (expectedOrigin != null && !operationOriginCurrent(expectedOrigin)) throw staleSession()
            if (expectedSession != null && !isCurrent(expectedSession)) throw staleSession()
            throw ConnectException("timeout", "request timed out")
        } finally {
            withContext(NonCancellable) {
                rpcLock.withLock { pendingRpc.remove(id) }
            }
        }
    }

    private suspend fun completeRpc(id: Int, msg: JsonObject, gen: Long, socket: DefaultClientWebSocketSession): Boolean {
        val pending = rpcLock.withLock { pendingRpc[id] } ?: return false
        if (pending.sessionGen != gen) return false
        if (pending.socket != null && pending.socket !== socket) return false
        val t = msg.str("t")
        if (t != "error") {
            if (pending.expectedTypes != null && t !in pending.expectedTypes) return false
            if (pending.expectedFrom != null && msg.str("from") != pending.expectedFrom) return false
            if (pending.expectedSid != null && msg.str("sid") != pending.expectedSid) return false
        }
        pending.deferred.complete(msg)
        return true
    }

    private suspend fun publishNow(
        ticket: SyncSession,
        patch: JsonObject,
        queue: RemoteQueue?,
        actionTs: Long? = null,
        forceLastAction: Boolean = false,
    ): Boolean {
        if (!isCurrent(ticket)) return false
        repeat(2) { attempt ->
            try {
                val baseRev = lock.withLock {
                    if (!isCurrent(ticket)) return@withLock null
                    _state.value.rev
                } ?: return false
                val res = rpc(
                    buildJsonObject {
                        put("t", "state.put")
                        put("base_rev", baseRev)
                        put("patch", patch)
                        if (queue != null) {
                            put("queue", json.encodeToJsonElement(RemoteQueue.serializer(), queue))
                        }
                        if (actionTs != null) put("action_ts", actionTs)
                        if (forceLastAction) put("force_last_action", true)
                    },
                    expectedSession = ticket,
                )
                runCatching { onBeforePublishedEchoForTest?.invoke(ticket) }
                return applyPublished(ticket, patch, queue, res.int("rev"))
            } catch (e: ConnectException) {
                if (e.code == "stale_session") return false
                if (e.code == "stale_rev" && attempt == 0) {
                    val stateObj = e.payload?.get("state") as? JsonObject
                    if (stateObj != null && !applyStateObjectForTicket(ticket, stateObj)) return false
                    val mayRetry = lock.withLock {
                        if (!isCurrent(ticket)) return@withLock false
                        val curActive = _state.value.activeDeviceId
                        val me = deviceId
                        val claimingPlay = (patch["is_playing"] as? JsonPrimitive)?.booleanOrNull == true
                        curActive == null || curActive == me || (!_state.value.isPlaying && claimingPlay)
                    }
                    if (!mayRetry) return false
                } else {
                    throw e
                }
            }
        }
        return false
    }

    private suspend fun send(obj: JsonObject) {
        val s = session.value ?: throw ConnectException("offline", "not connected")
        sendOnSocket(s, obj.toString())
    }

    /** Single socket write path shared by unscoped sends and ticket-scoped RTC delivery. */
    private suspend fun sendOnSocket(socket: DefaultClientWebSocketSession, text: String) {
        socket.send(Frame.Text(text))
    }

    private suspend fun teardown(sessionGen: Long) {
        val lost = ConnectException("disconnected", "connection lost")
        val waiting = rpcLock.withLock {
            val all = pendingRpc.filterValues { it.sessionGen == sessionGen }.values.toList()
            val staleKeys = pendingRpc.filterValues { it.sessionGen == sessionGen }.keys.toList()
            staleKeys.forEach { pendingRpc.remove(it) }
            all
        }
        waiting.forEach { if (!it.deferred.isCompleted) it.deferred.completeExceptionally(lost) }
    }

    // ---- credentials ---------------------------------------------------------------------------------------------

    /** Expected durable credential ownership captured under [lock] before a potentially suspending operation. */
    private sealed interface CredentialOwnership {
        /** This client owns exactly [active] (null means it legitimately owns absence/has no credential). */
        data class Owned(val active: String?) : CredentialOwnership
        /** Ownership could not be proven, so destructive clearing must be skipped. */
        data object Unproven : CredentialOwnership
    }

    private suspend fun captureOwnedCredential(): CredentialOwnership = lock.withLock {
        captureClearRequestLocked().ownership
    }

    private data class CredentialClearRequest(
        val ownership: CredentialOwnership,
        val localToken: String?,
        val localOwned: String?,
    )

    /**
     * Immutable origin of one destructive operation: exact socket/generation/epoch/session-origin sequence, self
     * device id and the local credential snapshot/ownership captured under one [lock] acquisition.
     */
    private class OperationOrigin(
        val socket: DefaultClientWebSocketSession?,
        val gen: Long,
        val epoch: Long,
        val originSeq: Long,
        val selfDeviceId: String?,
        val ownership: CredentialOwnership,
        val localToken: String?,
        val localOwned: String?,
        val wasReady: Boolean,
    ) {
        fun clearRequest(): CredentialClearRequest = CredentialClearRequest(ownership, localToken, localOwned)
    }

    private fun captureClearRequestLocked(): CredentialClearRequest {
        val token = deviceToken
        val owned = ownedCredential
        val ownership = if (token != null) {
            owned?.let { CredentialOwnership.Owned(it) } ?: CredentialOwnership.Unproven
        } else {
            CredentialOwnership.Owned(null)
        }
        return CredentialClearRequest(ownership, token, owned)
    }

    private suspend fun captureOperationOrigin(requireReady: Boolean): OperationOrigin = lock.withLock {
        val s = session.value
        if (requireReady && (!ready || s == null)) throw ConnectException("offline", "Not connected")
        val clear = captureClearRequestLocked()
        val seq = platformLocked(sessionOwnershipLock) { sessionOriginSeq }
        OperationOrigin(
            socket = s,
            gen = sessionGen,
            epoch = signOutEpoch,
            originSeq = seq,
            selfDeviceId = deviceId,
            ownership = clear.ownership,
            localToken = clear.localToken,
            localOwned = clear.localOwned,
            wasReady = ready && s != null,
        )
    }

    /** True only while the exact captured origin socket/generation/epoch/session sequence is still current. */
    private fun operationOriginCurrent(origin: OperationOrigin): Boolean {
        val socket = origin.socket ?: return false
        return platformLocked(sessionOwnershipLock) {
            if (closed || !started.value) return@platformLocked false
            if (signOutEpoch != origin.epoch) return@platformLocked false
            if (sessionGen != origin.gen) return@platformLocked false
            if (session.value !== socket) return@platformLocked false
            if (sessionOriginSeq != origin.originSeq) return@platformLocked false
            socketOpen(socket)
        }
    }

    /**
     * Reads the active durable credential under [credentialLock] for ownership comparison. Returns null when the
     * store cannot be read (ownership is unprovable); missing/tombstoned values map to [CredentialOwnership.Owned]
     * with `active == null`.
     */
    private fun storedActiveCredentialForOwnership(): CredentialOwnership? {
        val read = runCatching { secrets.readStrict() }.getOrElse { SecretReadResult.Unreadable(it) }
        return when (read) {
            SecretReadResult.Missing -> CredentialOwnership.Owned(null)
            is SecretReadResult.Unreadable -> {
                val err = read.error ?: IllegalStateException("secret read failed")
                log("secret ownership read failed (${err::class.simpleName ?: "error"})")
                notifySecretStoreFailure("read", err)
                null
            }
            is SecretReadResult.Present -> when (val active = activeCredentialFromStored(read.value)) {
                SecretReadResult.Missing -> CredentialOwnership.Owned(null)
                is SecretReadResult.Unreadable -> {
                    val err = active.error ?: IllegalStateException("staged credential malformed")
                    log("secret ownership read failed (${err::class.simpleName ?: "error"})")
                    notifySecretStoreFailure("read", err)
                    null
                }
                is SecretReadResult.Present -> {
                    val value = active.value
                    CredentialOwnership.Owned(if (isSecretStoreTombstone(value)) null else value)
                }
            }
        }
    }

    private fun evaluateTerminalLocked(
        attempt: AttemptSnapshot,
        attemptJob: Job?,
        socket: DefaultClientWebSocketSession? = null,
        gen: Long? = null,
    ): Pair<ConnectException?, CancellationException?> {
        val cancelled = attempt.auth?.cancelled == true
        val stopped = attemptJob?.isActive == false || closed || !started.value
        val sessionDead = socket != null && gen != null && (
            session.value !== socket || sessionGen != gen || !socketOpen(socket)
        )
        val epochChanged = signOutEpoch != attempt.epoch
        val tokenChanged = attempt.auth == null && deviceToken != attempt.token
        return when {
            cancelled -> ConnectException("cancelled", "Authentication cancelled") to null
            stopped -> null to CancellationException("Session stopped during authentication")
            sessionDead -> ConnectException("disconnected", "Session closed during authentication") to null
            epochChanged || tokenChanged -> ConnectException("signed_out", "Signed out during authentication") to null
            else -> null to null
        }
    }

    private fun terminalFailureLocked(
        attempt: AttemptSnapshot,
        attemptJob: Job?,
        socket: DefaultClientWebSocketSession? = null,
        gen: Long? = null,
    ): Pair<ConnectException?, CancellationException?> = platformLocked(authCommitLock) {
        evaluateTerminalLocked(attempt, attemptJob, socket, gen)
    }

    private suspend fun commitAuthenticatedSession(
        attempt: AttemptSnapshot,
        welcome: WelcomePayload,
        socket: DefaultClientWebSocketSession,
        gen: Long,
        attemptJob: Job?,
        account: String?,
        device: String?,
        token: String,
        googleSubOverride: String?,
        googleAuth: Boolean,
    ) {
        // Terminal handshake succeeded. Candidate stays non-restorable in a durable staged envelope (which preserves
        // the prior active credential or absence) until a serialized final decision promotes it to the active slot.
        withContext(NonCancellable) {
            invalidateSyncSession()
            lock.withLock {
                var failure: ConnectException? = null
                var stoppedCancellation: CancellationException? = null
                var markerClearFailed = false
                var stagedWritten = false
                var previousSecret: String? = null
                var promoteError: Throwable? = null
                var hadPendingSignOutMarker = false
                var stagedPayload: String? = null
                var stagedSub: String? = null
                var rollbackDone = false
                var skipRollback = false
                val txId = "$credentialClientId-${++credentialTxSeq}"

                val pre = terminalFailureLocked(attempt, attemptJob, socket, gen)
                failure = pre.first
                stoppedCancellation = pre.second
                if (failure == null && stoppedCancellation == null) {
                    val stageResult = platformLocked(credentialLock) {
                        hadPendingSignOutMarker = hasSignOutPendingEvidence()
                        val previousResult = try {
                            secrets.readStrict()
                        } catch (t: Throwable) {
                            SecretReadResult.Unreadable(t)
                        }
                        val previousActive: SecretReadResult = when (previousResult) {
                            SecretReadResult.Missing -> SecretReadResult.Missing
                            is SecretReadResult.Unreadable -> previousResult
                            is SecretReadResult.Present -> activeCredentialFromStored(previousResult.value)
                        }
                        val automaticTokenAuth = attempt.auth == null
                        val storedMatchesOwned = when (previousActive) {
                            SecretReadResult.Missing -> ownedCredential == null
                            is SecretReadResult.Present -> ownedCredential == previousActive.value
                            else -> false
                        }
                        if (previousActive is SecretReadResult.Unreadable) {
                            val err = previousActive.error ?: IllegalStateException("secret read failed")
                            log("secret read failed (${err::class.simpleName ?: "error"})")
                            notifySecretStoreFailure("read", err)
                            // Never convert a read failure into absence: abort without writing or clearing the prior login.
                            StageResult.ReadFailed(ConnectException("secret_read_failed", "Stored credential could not be read"))
                        } else if (automaticTokenAuth && (hadPendingSignOutMarker || !storedMatchesOwned)) {
                            // Automatic token reconnection may only promote a credential that is still ours in the
                            // shared slot and not shadowed by a pending invalidation another client established.
                            StageResult.Rejected(
                                ConnectException("signed_out", "Signed out during authentication"),
                                keepPending = hadPendingSignOutMarker,
                            )
                        } else if (hadPendingSignOutMarker && !hasAuthoritativePersistentSlot()) {
                            // A RAM-only fallback cannot resolve a durable pending marker belonging to the persistent
                            // credential slot; fail closed instead of clearing the marker on promotion.
                            StageResult.Rejected(
                                ConnectException("sign_out_pending", "Pending sign-out cannot be resolved without persistent credential storage"),
                                keepPending = true,
                            )
                        } else {
                            // A pending sign-out means no credential is eligible for restoration/preservation (H1).
                            previousSecret =
                                if (hadPendingSignOutMarker) null else (previousActive as? SecretReadResult.Present)?.value
                            val newAccount = account ?: accountId
                            val newDevice = device ?: deviceId
                            // A non-Google pair that switches accounts must not carry the previous account's google_sub.
                            val crossAccountPair = !googleAuth && account != null && account != accountId
                            val newSub = if (crossAccountPair) null else googleSubOverride ?: googleSub
                            val payload = buildJsonObject {
                                put("account_id", newAccount)
                                put("device_id", newDevice)
                                put("device_token", token)
                                newSub?.let { put("google_sub", it) }
                            }.toString()
                            val stagedEnvelope = stagedCredentialEnvelope(previousSecret, payload, txId)
                            try {
                                // Durable but non-restorable: fresh clients restore only the preserved active credential.
                                secrets.put(stagedEnvelope)
                                stagedWritten = true
                                stagedPayload = payload
                                stagedSub = newSub
                                StageResult.Staged
                            } catch (t: Throwable) {
                                log("secret staging write failed (${t::class.simpleName ?: "error"})")
                                notifySecretStoreFailure("write", t)
                                val current = runCatching { secrets.readStrict() }.getOrElse { SecretReadResult.Unreadable(it) }
                                val currentActive: SecretReadResult = when (current) {
                                    SecretReadResult.Missing -> SecretReadResult.Missing
                                    is SecretReadResult.Unreadable -> current
                                    is SecretReadResult.Present -> activeCredentialFromStored(current.value)
                                }
                                if (hadPendingSignOutMarker) {
                                    // Fail closed: never leave the stale pending-sign-out credential restorable.
                                    rollbackAuthenticationLocked(previousSecret = null, preservePrevious = false)
                                    rollbackDone = true
                                } else if (currentActive !is SecretReadResult.Unreadable && currentActive != previousActive) {
                                    rollbackAuthenticationLocked(
                                        previousSecret,
                                        preservePrevious = shouldPreservePreviousLocked(attempt),
                                    )
                                    rollbackDone = true
                                }
                                StageResult.WriteFailed(t)
                            }
                        }
                    }
                    when (stageResult) {
                        is StageResult.ReadFailed -> failure = stageResult.error
                        is StageResult.WriteFailed -> throw stageResult.error
                        is StageResult.Rejected -> {
                            failure = stageResult.error
                            if (stageResult.keepPending) {
                                signOutPending = true
                                signOutPendingDurable = hasDurablePendingSignOutEvidence() || signOutPendingDurable
                            } else {
                                signOutPending = false
                                signOutPendingDurable = true
                            }
                            clearCredentialFieldsLocked()
                            _ui.value = snapshotUi()
                        }
                        StageResult.Staged -> Unit
                    }
                    if (failure == null && stagedWritten) {
                        // The staging write is durable and the shared transaction lock is released here so another
                        // client for the same endpoint can make progress; ownership is revalidated before promotion
                        // or rollback (H4).
                        runCatching { onStagedCredentialWritten?.invoke() }
                        // Caller cancellation/sign-out/stop may race the staging write above; the staged envelope
                        // never exposes the candidate if the process dies before this final decision.
                        val post = terminalFailureLocked(attempt, attemptJob, socket, gen)
                        failure = post.first
                        stoppedCancellation = post.second
                        if (failure == null && stoppedCancellation == null) {
                            val payload = stagedPayload ?: throw IllegalStateException("staged payload missing")
                            val newSub = stagedSub
                            platformLocked(credentialLock) {
                                val pendingNow = hasSignOutPendingEvidence()
                                platformLocked(authCommitLock) {
                                    val finalCheck = evaluateTerminalLocked(attempt, attemptJob, socket, gen)
                                    if (finalCheck.first != null || finalCheck.second != null) {
                                        failure = finalCheck.first
                                        stoppedCancellation = finalCheck.second
                                    } else {
                                        when (stagedTransactionOwnership(txId)) {
                                            null -> {
                                                failure = ConnectException("secret_read_failed", "Staged credential could not be read")
                                                skipRollback = true
                                            }
                                            false -> {
                                                failure = ConnectException("superseded", "Superseded by newer credential transaction")
                                                skipRollback = true
                                            }
                                            true -> {
                                                when {
                                                    pendingNow && (attempt.auth == null || !hasAuthoritativePersistentSlot()) -> {
                                                        failure = if (attempt.auth == null) {
                                                            ConnectException("signed_out", "Signed out during authentication")
                                                        } else {
                                                            ConnectException(
                                                                "sign_out_pending",
                                                                "Pending sign-out cannot be resolved without persistent credential storage",
                                                            )
                                                        }
                                                        signOutPending = true
                                                        signOutPendingDurable =
                                                            hasDurablePendingSignOutEvidence() || signOutPendingDurable
                                                        clearCredentialFieldsLocked()
                                                        _ui.value = snapshotUi()
                                                        // Roll back the staged envelope without preserving A or clearing the marker.
                                                        rollbackAuthenticationLocked(previousSecret = null, preservePrevious = false)
                                                        rollbackDone = true
                                                    }
                                                    pendingNow && !clearSignOutPendingMarker() -> {
                                                        markerClearFailed = true
                                                        failure = ConnectException("sign_out_pending", "Sign-out marker could not be cleared")
                                                    }
                                                    else -> {
                                                        try {
                                                            // Promotion to the active slot shares the cancellation decision lock: a
                                                            // cancellation can only win before staging or after this promotion commits.
                                                            secrets.put(payload)
                                                            ownedCredential = payload
                                                            val finalAccount = welcome.account ?: account ?: accountId
                                                            val finalDevice = welcome.device ?: device ?: deviceId
                                                            val ownershipChanged = finalAccount != accountId
                                                            if (ownershipChanged) clearAccountDependentStateLocked()
                                                            signOutPending = false
                                                            signOutPendingDurable = true
                                                            unresolvedPendingSignOut = null
                                                            accountId = finalAccount
                                                            deviceId = finalDevice
                                                            deviceToken = token
                                                            googleSub = newSub
                                                            if (googleAuth) runCatching { prefs.put(KEY_MANUAL_UNLINK, null) }
                                                            bufferingClock.value = welcome.bufferingClock
                                                            playbackMetadata.value = welcome.playbackMetadata
                                                            // Any new session invalidates prior pairing confirmations.
                                                            pendingPairConfirm = null
                                                            pendingPairConfirmSession = null
                                                            linkPromptSupported = welcome.linkPromptV1
                                                            incomingLinkPrompt = null
                                                            incomingLinkPromptSession = null
                                                            outgoingLinkAttempt = null
                                                            outgoingLinkAttemptSession = null
                                                            linkAttemptSeq = 0
                                                            linkReadySession = null
                                                            linkReadyValue = null
                                                            linkEndNotice.value = null
                                                            welcome.state?.let { applyStateLocked(it, force = true) }
                                                            welcome.queue?.let { _queue.value = it }
                                                            welcome.devices?.let { devices = it }
                                                            host = welcome.host
                                                            welcome.profileName?.let { profileName = it }
                                                            welcome.profileEmail?.let { profileEmail = it }
                                                            ready = true
                                                            error = null
                                                            _ui.value = snapshotUi()
                                                            publishSyncSession(socket, gen, finalAccount, finalDevice, attempt.epoch)
                                                            attempt.auth?.let { pending ->
                                                                pending.committed = true
                                                                pending.committedToken = token
                                                                if (!pending.result.isCompleted) pending.result.complete(Result.success(Unit))
                                                            }
                                                        } catch (t: Throwable) {
                                                            promoteError = t
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                val promotionFailure = promoteError
                                if (promotionFailure != null) {
                                    // Fail closed under the same shared lock that guarded ownership/promotion.
                                    rollbackAuthenticationLocked(
                                        previousSecret,
                                        preservePrevious = !pendingNow && !hadPendingSignOutMarker && shouldPreservePreviousLocked(attempt),
                                    )
                                    rollbackDone = true
                                } else if (markerClearFailed) {
                                    // Pending-clear marker still shadows the credential: invalidate the replacement fail-closed.
                                    val cleared = runCatching { secrets.clear() }.isSuccess
                                    val tombstoned = if (cleared) false else runCatching { secrets.writeTombstone() }.getOrDefault(false)
                                    val persisted = persistSignOutPendingMarkerDetailed(currentStoredOwnershipForMarker())
                                    signOutPending = true
                                    signOutPendingDurable = cleared || tombstoned || persisted.durable
                                    clearCredentialFieldsLocked()
                                    _ui.value = snapshotUi()
                                    rollbackDone = true
                                }
                            }
                        }
                    }
                }

                val promotionFailure = promoteError
                if (promotionFailure != null) {
                    log("secret promotion failed (${promotionFailure::class.simpleName ?: "error"})")
                    notifySecretStoreFailure("write", promotionFailure)
                    throw promotionFailure
                }
                val failed = failure
                val stopped = stoppedCancellation
                if (failed != null || stopped != null) {
                    if (stagedWritten && !rollbackDone && !skipRollback) {
                        platformLocked(credentialLock) {
                            val owned = stagedTransactionOwnership(txId)
                            if (owned == true) {
                                rollbackAuthenticationLocked(
                                    previousSecret,
                                    preservePrevious = !hadPendingSignOutMarker && shouldPreservePreviousLocked(attempt),
                                )
                            } else if (owned == false) {
                                log("secret rollback skipped: staged transaction was superseded")
                            }
                        }
                    }
                    if (stopped != null) throw stopped
                    throw failed!!
                }
            }
        }
    }

    private sealed interface StageResult {
        data object Staged : StageResult
        data class ReadFailed(val error: ConnectException) : StageResult
        data class WriteFailed(val error: Throwable) : StageResult
        data class Rejected(val error: ConnectException, val keepPending: Boolean) : StageResult
    }

    private fun shouldPreservePreviousLocked(attempt: AttemptSnapshot): Boolean =
        attempt.auth?.signedOutCancellation != true && signOutEpoch == attempt.epoch &&
            !hasSignOutPendingEvidence()

    private sealed interface StoredCredential {
        data class Active(val value: String?) : StoredCredential
        data class Malformed(val error: Throwable) : StoredCredential
    }

    private fun parseStoredCredential(raw: String): StoredCredential {
        val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: return StoredCredential.Active(raw) // preserve opaque legacy blobs as prior value
        if (!obj.containsKey(KEY_CREDENTIAL_STAGE)) return StoredCredential.Active(raw)
        val activeEl = obj[KEY_CREDENTIAL_ACTIVE]
            ?: return StoredCredential.Malformed(IllegalStateException("staged credential missing active"))
        if (activeEl is JsonNull) return StoredCredential.Active(null)
        val prim = activeEl as? JsonPrimitive
        if (prim == null || !prim.isString) {
            return StoredCredential.Malformed(IllegalStateException("staged credential active is malformed"))
        }
        return StoredCredential.Active(prim.contentOrNull)
    }

    /** Maps a persisted blob to its active credential (unwrapping a non-restorable staged transaction). */
    private fun activeCredentialFromStored(raw: String): SecretReadResult = when (val parsed = parseStoredCredential(raw)) {
        is StoredCredential.Active -> parsed.value?.let(SecretReadResult::Present) ?: SecretReadResult.Missing
        is StoredCredential.Malformed -> SecretReadResult.Unreadable(parsed.error)
    }

    private fun stagedCredentialEnvelope(active: String?, pending: String, txId: String): String = buildJsonObject {
        put(KEY_CREDENTIAL_STAGE, 1)
        if (active != null) put(KEY_CREDENTIAL_ACTIVE, active) else put(KEY_CREDENTIAL_ACTIVE, JsonNull)
        put(KEY_CREDENTIAL_PENDING, pending)
        put(KEY_CREDENTIAL_TX, txId)
    }.toString()

    /**
     * True/false when the stored value is readable and belongs/does not belong to [txId]; null when unreadable.
     * A rollback/promotion may only mutate storage while this returns true for its own staged transaction.
     */
    private fun stagedTransactionOwnership(txId: String): Boolean? {
        val current = runCatching { secrets.readStrict() }.getOrElse { SecretReadResult.Unreadable(it) }
        return when (current) {
            SecretReadResult.Missing -> false
            is SecretReadResult.Unreadable -> {
                val err = current.error ?: IllegalStateException("secret read failed")
                log("secret ownership read failed (${err::class.simpleName ?: "error"})")
                notifySecretStoreFailure("read", err)
                null
            }
            is SecretReadResult.Present -> {
                val obj = runCatching { json.parseToJsonElement(current.value) as? JsonObject }.getOrNull()
                if (obj == null || !obj.containsKey(KEY_CREDENTIAL_STAGE)) return false
                val storedTx = (obj[KEY_CREDENTIAL_TX] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                storedTx == txId
            }
        }
    }

    /**
     * Rolls a cancelled/failed replacement back to the prior valid persisted credential when possible, else
     * invalidates the new blob via clear/tombstone. A failed restore keeps a staged envelope preserving prior data
     * and never deletes the previous login merely because a read failed. A failed clear durably records recovery.
     */
    private fun rollbackAuthenticationLocked(previousSecret: String?, preservePrevious: Boolean) {
        if (preservePrevious && previousSecret != null && !isSecretStoreTombstone(previousSecret)) {
            val putOk = runCatching { secrets.put(previousSecret) }.isSuccess
            if (putOk) {
                ownedCredential = previousSecret
                return
            }
            when (val current = runCatching { secrets.readStrict() }.getOrElse { SecretReadResult.Unreadable(it) }) {
                SecretReadResult.Missing -> Unit
                is SecretReadResult.Unreadable -> {
                    val err = current.error ?: IllegalStateException("secret read failed")
                    log("secret rollback read failed (${err::class.simpleName ?: "error"})")
                    notifySecretStoreFailure("read", err)
                    return
                }
                is SecretReadResult.Present -> when (val active = activeCredentialFromStored(current.value)) {
                    is SecretReadResult.Present -> if (active.value == previousSecret) {
                        ownedCredential = previousSecret
                        return
                    }
                    is SecretReadResult.Unreadable -> {
                        log("secret rollback read failed (malformed)")
                        return
                    }
                    SecretReadResult.Missing -> Unit
                }
            }
        }
        val clearResult = runCatching { secrets.clear() }
        if (clearResult.isSuccess) {
            clearCredentialFieldsLocked()
            _ui.value = snapshotUi()
            return
        }
        log("secret rollback clear failed (${clearResult.exceptionOrNull()?.let { it::class.simpleName } ?: "error"})")
        notifySecretStoreFailure("clear", clearResult.exceptionOrNull() ?: IllegalStateException("secret rollback clear failed"))
        val tombstoned = runCatching { secrets.writeTombstone() }.getOrDefault(false)
        if (!tombstoned) log("secret rollback tombstone failed")
        val persisted = persistSignOutPendingMarkerDetailed(currentStoredOwnershipForMarker())
        signOutPending = true
        signOutPendingDurable = tombstoned || persisted.durable
        clearCredentialFieldsLocked()
        _ui.value = snapshotUi()
    }

    /** Drops every account-scoped value derived from pushes/welcome so a replacement account starts clean. */
    private fun clearAccountDependentStateLocked() {
        profileName = null
        profileEmail = null
        devices = emptyList()
        host = null
        pairCode = null
        pairExpiresTs = null
        pendingPairConfirm = null
        pendingPairConfirmSession = null
        linkPromptSupported = false
        incomingLinkPrompt = null
        incomingLinkPromptSession = null
        outgoingLinkAttempt = null
        outgoingLinkAttemptSession = null
        linkAttemptSeq = 0
        linkReadySession = null
        linkReadyValue = null
        _state.value = RemoteState()
        _queue.value = RemoteQueue()
    }

    private fun clearCredentialFieldsLocked() {
        accountId = null
        deviceId = null
        deviceToken = null
        ownedCredential = null
        googleSub = null
        connected = false
        ready = false
        error = null
        clearAccountDependentStateLocked()
    }

    private fun cancelPendingAuth(code: String, message: String) {
        val pending = platformLocked(closeLock) {
            val queued = pendingAuth.value
            pendingAuth.value = null
            val running = activeAuth
            activeAuth = null
            listOfNotNull(queued, running)
        }
        for (p in pending) {
            val cancelledNow = platformLocked(authCommitLock) {
                if (p.committed) {
                    false
                } else {
                    p.cancelled = true
                    if (code == "signed_out") p.signedOutCancellation = true
                    true
                }
            }
            if (cancelledNow && !p.result.isCompleted) {
                p.result.complete(Result.failure(ConnectException(code, message)))
            }
        }
    }

    private data class SecretInvalidationResult(val cleared: Boolean, val invalidated: Boolean)

    private fun clearSecretsWithTombstoneFallback(): SecretInvalidationResult {
        return try {
            secrets.clear()
            SecretInvalidationResult(cleared = true, invalidated = true)
        } catch (t: Throwable) {
            log("secret clear failed (${t::class.simpleName ?: "error"})")
            notifySecretStoreFailure("clear", t)
            val tombstoned = runCatching { secrets.writeTombstone() }.getOrDefault(false)
            if (!tombstoned) log("secret tombstone failed")
            SecretInvalidationResult(cleared = false, invalidated = tombstoned)
        }
    }

    private sealed interface PendingSignOutTarget {
        data class Credential(val fingerprint: String) : PendingSignOutTarget
        data object Absent : PendingSignOutTarget
        data object Unknown : PendingSignOutTarget
    }

    private data class PendingSignOutMetadata(
        val targets: Set<PendingSignOutTarget>,
        val manualUnlink: Boolean,
    )

    private data class PendingMarkerPersistResult(
        val durable: Boolean,
        val metadata: PendingSignOutMetadata,
    )

    private fun signOutPendingOwnerKey(): String = "$signOutPendingKey.owner"

    private fun hasDurablePendingSignOutEvidence(): Boolean =
        prefs.get(signOutPendingKey) == "1" || prefs.get(signOutPendingOwnerKey()) != null

    private fun hasSignOutPendingEvidence(): Boolean =
        signOutPending || hasDurablePendingSignOutEvidence()

    private fun hasAuthoritativePersistentSlot(): Boolean =
        (secrets as? PersistentSecretStoreCapability)?.isPersistent ?: true

    private fun pendingTargetForOwnership(ownership: CredentialOwnership): PendingSignOutTarget =
        when (ownership) {
            is CredentialOwnership.Owned ->
                ownership.active?.let { PendingSignOutTarget.Credential(credentialFingerprint(it)) }
                    ?: PendingSignOutTarget.Absent
            CredentialOwnership.Unproven -> PendingSignOutTarget.Unknown
        }

    private fun credentialFingerprint(value: String): String {
        var hash = -0x340D631B7BDDDCDBL // FNV-1a 64-bit offset basis 0xcbf29ce484222325
        for (byte in value.encodeToByteArray()) {
            hash = hash xor (byte.toLong() and 0xFFL)
            hash *= 0x100000001B3L // FNV prime
        }
        return hash.toULong().toString(16).padStart(16, '0')
    }

    private fun normalizePendingMetadata(metadata: PendingSignOutMetadata?): PendingSignOutMetadata? {
        if (metadata == null) return null
        val targets = linkedSetOf<PendingSignOutTarget>()
        if (PendingSignOutTarget.Unknown in metadata.targets) targets.add(PendingSignOutTarget.Unknown)
        val credentials = metadata.targets.filterIsInstance<PendingSignOutTarget.Credential>()
            .distinctBy { it.fingerprint }
            .sortedBy { it.fingerprint }
        targets.addAll(credentials)
        // Absence is only meaningful when no concrete credential or unknown fail-closed target exists.
        if (targets.isEmpty() && PendingSignOutTarget.Absent in metadata.targets) {
            targets.add(PendingSignOutTarget.Absent)
        }
        if (targets.isEmpty()) return null
        return PendingSignOutMetadata(targets, metadata.manualUnlink)
    }

    private fun mergePendingMetadata(
        first: PendingSignOutMetadata?,
        second: PendingSignOutMetadata?,
    ): PendingSignOutMetadata? {
        if (first == null) return second
        if (second == null) return first
        return normalizePendingMetadata(
            PendingSignOutMetadata(
                first.targets + second.targets,
                first.manualUnlink || second.manualUnlink,
            ),
        )
    }

    private fun encodePendingSignOutOwner(metadata: PendingSignOutMetadata): String {
        val tokens = ArrayList<String>()
        if (PendingSignOutTarget.Unknown in metadata.targets) tokens.add("unknown")
        if (PendingSignOutTarget.Absent in metadata.targets) tokens.add("none")
        metadata.targets.filterIsInstance<PendingSignOutTarget.Credential>()
            .map { it.fingerprint }
            .sorted()
            .forEach { tokens.add(it) }
        return "v2:${if (metadata.manualUnlink) "1" else "0"}:${tokens.joinToString(",")}"
    }

    private fun parsePendingSignOutMetadata(raw: String?): PendingSignOutMetadata? {
        if (raw == null) return null
        val parts = raw.split(':')
        if (parts.size != 3) return null
        val manualUnlink = when (parts[2].takeIf { parts[0] == "v1" } ?: parts[1]) {
            "1" -> true
            "0" -> false
            else -> return null
        }
        when (parts[0]) {
            "v1" -> {
                val target = when (val part = parts[1]) {
                    "none" -> PendingSignOutTarget.Absent
                    else -> {
                        if (part.length != 16 || part.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
                        PendingSignOutTarget.Credential(part)
                    }
                }
                return PendingSignOutMetadata(setOf(target), manualUnlink)
            }
            "v2" -> {
                val tokenList = parts[2].split(',').filter { it.isNotEmpty() }
                if (tokenList.isEmpty()) return null
                val targets = linkedSetOf<PendingSignOutTarget>()
                for (token in tokenList) {
                    val target = when (token) {
                        "unknown" -> PendingSignOutTarget.Unknown
                        "none" -> PendingSignOutTarget.Absent
                        else -> {
                            if (token.length != 16 || token.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
                            PendingSignOutTarget.Credential(token)
                        }
                    }
                    targets.add(target)
                }
                return normalizePendingMetadata(PendingSignOutMetadata(targets, manualUnlink))
            }
            else -> return null
        }
    }

    /**
     * Persists crash-recoverable sign-out ownership evidence. The owner metadata and legacy `"1"` marker are separate
     * durable writes; recovery recognizes either surviving key (including owner-without-marker after an interrupted
     * write). Existing unresolved targets are preserved/merged so repeated or overlapping operations cannot downgrade
     * a concrete credential fingerprint to absence/unknown. Returns whether durable recovery evidence covers the
     * merged targets; false means neither a durable marker/owner nor credential invalidation could be established.
     */
    private fun persistSignOutPendingMarkerDetailed(
        ownership: CredentialOwnership = CredentialOwnership.Unproven,
        manualUnlink: Boolean = false,
    ): PendingMarkerPersistResult {
        val ownerKey = signOutPendingOwnerKey()
        val existingRaw = runCatching { prefs.get(ownerKey) }.getOrNull()
        val parsedExisting = parsePendingSignOutMetadata(existingRaw)
        val existing = when {
            existingRaw == null -> null
            parsedExisting != null -> parsedExisting
            // Malformed/foreign metadata stays fail-closed, never silently treated as absence.
            else -> PendingSignOutMetadata(setOf(PendingSignOutTarget.Unknown), false)
        }
        val base = mergePendingMetadata(existing, unresolvedPendingSignOut)
        val newTarget = pendingTargetForOwnership(ownership)
        val merged = normalizePendingMetadata(
            mergePendingMetadata(
                base,
                PendingSignOutMetadata(setOf(newTarget), manualUnlink),
            ),
        ) ?: PendingSignOutMetadata(setOf(PendingSignOutTarget.Unknown), manualUnlink)
        unresolvedPendingSignOut = merged
        val metadata = encodePendingSignOutOwner(merged)
        val ownerOk = runCatching { prefs.putDurable(ownerKey, metadata) }.getOrDefault(false)
        if (!ownerOk) log("sign-out owner metadata write failed")
        val markerOk = runCatching { prefs.putDurable(signOutPendingKey, "1") }.getOrDefault(false)
        if (!markerOk) log("sign-out marker write failed")
        val markerPresent = markerOk || runCatching { prefs.get(signOutPendingKey) == "1" }.getOrDefault(false)
        val existingCoversMerged = existingRaw != null && when {
            parsedExisting == null -> true
            else -> merged.targets.all { it in parsedExisting.targets } &&
                (!merged.manualUnlink || parsedExisting.manualUnlink)
        }
        // A successful owner write is self-sufficient evidence (init checks owner even without marker). Existing
        // covering metadata or a marker-only legacy fail-closed state also protects the slot; a failed owner write
        // with old non-covering metadata does not.
        val durable = ownerOk || existingCoversMerged ||
            (existingRaw == null && markerPresent) ||
            (markerPresent && merged.targets == setOf(PendingSignOutTarget.Unknown))
        if (!durable) log("sign-out pending recovery evidence was not durably established")
        return PendingMarkerPersistResult(durable, merged)
    }

    private fun clearSignOutPendingMarker(): Boolean {
        val markerOk = runCatching { prefs.putDurable(signOutPendingKey, null) }.getOrDefault(false)
        if (!markerOk) {
            log("sign-out marker clear failed")
            return false
        }
        val ownerOk = runCatching { prefs.putDurable(signOutPendingOwnerKey(), null) }.getOrDefault(false)
        if (!ownerOk) log("sign-out owner metadata clear failed")
        if (ownerOk) unresolvedPendingSignOut = null
        return ownerOk
    }

    private fun clearSignOutPendingMarkerIfPresent(): Boolean {
        if (!hasSignOutPendingEvidence()) return true
        return clearSignOutPendingMarker()
    }

    private fun currentStoredOwnershipForMarker(): CredentialOwnership =
        storedActiveCredentialForOwnership() ?: CredentialOwnership.Unproven

    /**
     * Ownership-safe restart recovery for a pending sign-out. Called under [credentialLock] when marker or owner
     * evidence is present. Returns a replacement credential to restore when storage now belongs to a different owner;
     * never deletes a credential that does not match the recorded target. A RAM-only fallback store is not
     * authoritative for a durable persistent slot and never resolves/clears recovery evidence.
     */
    private fun recoverPendingSignOutLocked(): String? {
        val rawOwner = prefs.get(signOutPendingOwnerKey())
        val metadata = parsePendingSignOutMetadata(rawOwner)
        val manualUnlink = metadata?.manualUnlink == true
        fun clearMarkerAndWriteManual(manual: Boolean): Boolean {
            if (manual) runCatching { prefs.put(KEY_MANUAL_UNLINK, "1") }
            val markerCleared = clearSignOutPendingMarker()
            signOutPending = !markerCleared
            signOutPendingDurable = if (markerCleared) true else hasDurablePendingSignOutEvidence()
            return markerCleared
        }
        if (!hasAuthoritativePersistentSlot()) {
            log("pending sign-out recovery deferred: secret store is not persistent")
            signOutPending = true
            signOutPendingDurable = hasDurablePendingSignOutEvidence()
            return null
        }
        val read = runCatching { secrets.readStrict() }.getOrElse { SecretReadResult.Unreadable(it) }
        fun resolveWithoutActive(): String? {
            val invalidation = clearSecretsWithTombstoneFallback()
            if (invalidation.cleared) {
                clearMarkerAndWriteManual(manualUnlink)
            } else {
                val persisted = persistSignOutPendingMarkerDetailed(CredentialOwnership.Owned(null), manualUnlink)
                signOutPending = true
                signOutPendingDurable = persisted.durable || invalidation.invalidated
            }
            return null
        }
        when (read) {
            SecretReadResult.Missing -> {
                clearMarkerAndWriteManual(manualUnlink)
                return null
            }
            is SecretReadResult.Unreadable -> {
                val err = read.error ?: IllegalStateException("secret read failed")
                log("pending sign-out read failed (${err::class.simpleName ?: "error"})")
                notifySecretStoreFailure("read", err)
                signOutPending = true
                signOutPendingDurable = hasDurablePendingSignOutEvidence()
                return null
            }
            is SecretReadResult.Present -> {
                val stored = read.value
                if (isSecretStoreTombstone(stored)) return resolveWithoutActive()
                return when (val active = activeCredentialFromStored(stored)) {
                    SecretReadResult.Missing -> resolveWithoutActive()
                    is SecretReadResult.Unreadable -> {
                        val err = active.error ?: IllegalStateException("staged credential malformed")
                        log("pending sign-out read failed (${err::class.simpleName ?: "error"})")
                        notifySecretStoreFailure("read", err)
                        signOutPending = true
                        signOutPendingDurable = hasDurablePendingSignOutEvidence()
                        null
                    }
                    is SecretReadResult.Present -> {
                        val activeValue = active.value
                        if (isSecretStoreTombstone(activeValue)) return resolveWithoutActive()
                        val targets = metadata?.targets ?: setOf(PendingSignOutTarget.Unknown)
                        val activeFingerprint = credentialFingerprint(activeValue)
                        val matchesTarget = targets.any {
                            it is PendingSignOutTarget.Credential && it.fingerprint == activeFingerprint
                        }
                        val targetUnknown = metadata == null || PendingSignOutTarget.Unknown in targets
                        when {
                            matchesTarget -> {
                                if (manualUnlink) runCatching { prefs.put(KEY_MANUAL_UNLINK, "1") }
                                val invalidation = clearSecretsWithTombstoneFallback()
                                if (invalidation.cleared) {
                                    val markerCleared = clearSignOutPendingMarker()
                                    signOutPending = !markerCleared
                                    signOutPendingDurable = true
                                } else {
                                    val persisted = persistSignOutPendingMarkerDetailed(
                                        CredentialOwnership.Owned(activeValue),
                                        manualUnlink,
                                    )
                                    signOutPending = true
                                    signOutPendingDurable = persisted.durable || invalidation.invalidated
                                }
                                null
                            }
                            targetUnknown -> {
                                // Legacy/unparseable/incomplete ownership metadata: fail closed without deleting an
                                // unidentifiable credential (it could already be a replacement).
                                signOutPending = true
                                signOutPendingDurable = hasDurablePendingSignOutEvidence()
                                null
                            }
                            else -> {
                                // A different credential is now stored: preserve it, clear the stale pending evidence
                                // and restore the replacement login.
                                val markerCleared = clearSignOutPendingMarker()
                                signOutPending = !markerCleared
                                signOutPendingDurable = true
                                activeValue
                            }
                        }
                    }
                }
            }
        }
    }

    private fun bumpSignOutEpochLocked() {
        if (signOutEpoch == Long.MAX_VALUE) signOutEpoch = 0L else signOutEpoch += 1
    }

    private fun bumpSessionOriginSeqLocked() {
        if (sessionOriginSeq == Long.MAX_VALUE) sessionOriginSeq = 0L else sessionOriginSeq += 1
    }

    /**
     * Cancels in-flight auth, invalidates the public ticket/epoch and returns one immutable origin for the dedicated
     * revocation authorization. The origin remains valid only while its exact socket/generation/epoch/session-origin
     * sequence stays current; any replacement auth advances the sequence and rejects the destructive RPC.
     */
    private suspend fun beginSignOutOrigin(): OperationOrigin {
        cancelPendingAuth("signed_out", "Signed out")
        runCatching { onSignOutInvalidationAttempt?.invoke() }
        return lock.withLock {
            val clear = captureClearRequestLocked()
            val s = session.value
            val gen = sessionGen
            val wasReady = ready && s != null
            val selfDeviceId = deviceId
            val (epoch, seq) = platformLocked(sessionOwnershipLock) {
                // Ticket invalidation and epoch advance share the ownership monitor, so a session-ownership block
                // either completes before sign-out is observed or sees the old ticket/epoch invalid immediately after.
                bumpSignOutEpochLocked()
                bumpSessionOriginSeqLocked()
                _syncSession.value = null
                signOutEpoch to sessionOriginSeq
            }
            OperationOrigin(
                socket = s,
                gen = gen,
                epoch = epoch,
                originSeq = seq,
                selfDeviceId = selfDeviceId,
                ownership = clear.ownership,
                localToken = clear.localToken,
                localOwned = clear.localOwned,
                wasReady = wasReady,
            )
        }
    }

    /**
     * Mandatory local session invalidation always clears this client's RAM credential/UI/session ticket. Shared
     * durable storage deletion is conditional: it happens only while the exact credential this operation captured is
     * still stored. When ownership cannot be read or deletion fails, an ownership-scoped pending marker is persisted so
     * restart recovery can delete only that credential and never a replacement.
     */
    private suspend fun clearCreds(
        request: CredentialClearRequest,
        markManualUnlink: Boolean = false,
    ): Boolean {
        var applied = false
        var closedSession: DefaultClientWebSocketSession? = null
        lock.withLock {
            if (deviceToken != request.localToken || ownedCredential != request.localOwned) {
                log("credential clear skipped: local session belongs to a newer owner")
                return@withLock
            }
            runCatching { onBeforeCredentialClear?.invoke() }
            if (deviceToken != request.localToken || ownedCredential != request.localOwned) {
                log("credential clear skipped: local session was replaced while waiting to clear")
                return@withLock
            }
            // Mandatory local invalidation: never leave a signed-out/rejected token usable in RAM or keep the live
            // ticket current merely because durable storage could not be read or proven owned.
            cancelPendingAuth("signed_out", "Signed out")
            platformLocked(sessionOwnershipLock) {
                bumpSignOutEpochLocked()
                bumpSessionOriginSeqLocked()
                _syncSession.value = null
            }
            applied = true
            closedSession = session.value
            var pending = false
            var pendingDurable = signOutPendingDurable
            platformLocked(credentialLock) {
                val ownership = request.ownership
                val ownershipOwned = ownership as? CredentialOwnership.Owned
                val stored = storedActiveCredentialForOwnership()
                val storedOwned = stored as? CredentialOwnership.Owned
                val hadPendingSignOutMarker = hasSignOutPendingEvidence()
                val localPendingFingerprints = unresolvedPendingSignOut?.targets
                    ?.filterIsInstance<PendingSignOutTarget.Credential>()
                    ?.map { it.fingerprint }
                    ?.toSet()
                    .orEmpty()
                val storedMatchesLocalPending = storedOwned?.active?.let { credentialFingerprint(it) in localPendingFingerprints } == true
                if (hadPendingSignOutMarker && !hasAuthoritativePersistentSlot()) {
                    // A RAM-only fallback must never resolve durable pending evidence belonging to the persistent slot.
                    log("credential clear deferred: non-persistent store cannot resolve durable pending sign-out")
                    runCatching { secrets.clear() }
                    pending = true
                    pendingDurable = hasDurablePendingSignOutEvidence()
                } else {
                    when {
                        stored == null -> {
                            log("credential clear deferred: stored credential unreadable")
                            val persisted = persistSignOutPendingMarkerDetailed(ownership, markManualUnlink)
                            pending = true
                            pendingDurable = persisted.durable
                            if (!persisted.durable) {
                                log("credential clear deferred: no durable recovery evidence could be established")
                            }
                        }
                        ownershipOwned == null || storedOwned == null -> {
                            log("credential clear deferred: credential ownership unprovable")
                            val persisted = persistSignOutPendingMarkerDetailed(ownership, markManualUnlink)
                            pending = true
                            pendingDurable = persisted.durable
                            if (!persisted.durable) {
                                log("credential clear deferred: no durable recovery evidence could be established")
                            }
                        }
                        storedOwned.active != ownershipOwned.active &&
                            !(ownershipOwned.active == null && storedMatchesLocalPending) -> {
                            log("credential clear skipped: durable credential belongs to a newer owner")
                            // Preserve the newer credential and its shared preferences/sign-out state.
                            pending = hasSignOutPendingEvidence()
                            pendingDurable = if (pending) {
                                hasDurablePendingSignOutEvidence() || signOutPendingDurable
                            } else {
                                true
                            }
                        }
                        else -> {
                            // Ownership proven under the shared credential lock.
                            val invalidation = clearSecretsWithTombstoneFallback()
                            val markerCleared = when {
                                !invalidation.cleared -> {
                                    val persisted = persistSignOutPendingMarkerDetailed(ownership, markManualUnlink)
                                    pendingDurable = persisted.durable || invalidation.invalidated
                                    false
                                }
                                hadPendingSignOutMarker -> {
                                    val ok = clearSignOutPendingMarker()
                                    if (!ok) pendingDurable = hasDurablePendingSignOutEvidence() || invalidation.invalidated
                                    ok
                                }
                                else -> {
                                    pendingDurable = invalidation.invalidated
                                    true
                                }
                            }
                            runCatching { prefs.put(KEY_PROFILE_NAME, null) }
                            runCatching { prefs.put(KEY_PROFILE_EMAIL, null) }
                            // An explicit unlink must not auto-link again on the next launch: the Google button stays.
                            // Written only while ownership was just proven, under the same lock as credential deletion.
                            if (markManualUnlink) runCatching { prefs.put(KEY_MANUAL_UNLINK, "1") }
                            pending = !invalidation.cleared || !markerCleared
                            if (pending) {
                                if (hasDurablePendingSignOutEvidence() || invalidation.invalidated) pendingDurable = true
                            } else {
                                pendingDurable = true
                            }
                        }
                    }
                }
            }
            signOutPending = pending
            signOutPendingDurable = if (pending) pendingDurable else true
            // Do not bump sessionGen mid-session: runSession/teardown own that generation for pending RPC cleanup.
            clearCredentialFieldsLocked()
            _ui.value = snapshotUi()
        }
        if (!applied) return false
        takeoverPending.welcomeApplied()
        runCatching { closedSession?.close(CloseReason(CloseReason.Codes.NORMAL, "signed out")) }
        return true
    }

    private suspend fun selfId(): String? = withLock { deviceId }

    // ---- helpers -------------------------------------------------------------------------------------------------

    /**
     * True only while [s] is the exact reference ticket of the live, authenticated, linked and ready session:
     * reference equality, socket equality, generation, sign-out epoch, open socket, started, ready, linked and
     * matching IDs. The entire check is atomic with respect to ticket publication/invalidation and sign-out epoch
     * changes via [sessionOwnershipLock]; it never acquires the suspension [lock].
     */
    fun isCurrent(s: SyncSession): Boolean = platformLocked(sessionOwnershipLock) {
        if (_syncSession.value !== s) return@platformLocked false
        if (closed) return@platformLocked false
        if (signOutEpoch != s.epoch) return@platformLocked false
        if (session.value !== s.socket) return@platformLocked false
        if (sessionGen != s.gen) return@platformLocked false
        if (!socketOpen(s.socket)) return@platformLocked false
        if (!started.value) return@platformLocked false
        val ui = _ui.value
        if (!ui.connected || !ui.ready || !ui.linked) return@platformLocked false
        if (ui.accountId != s.accountId || ui.deviceId != s.deviceId) return@platformLocked false
        s.accountId.isNotBlank() && s.deviceId.isNotBlank()
    }

    /**
     * Runs [block] while holding the monitor shared by all ticket publication/invalidation and sign-out epoch
     * mutations. A final [isCurrent] check plus a durable commit inside [block] therefore cannot race sign-out or
     * ticket invalidation. [block] may call [isCurrent] (the monitor is reentrant) and must not acquire other
     * ConnectClient locks or suspend.
     */
    fun <T> withSessionOwnership(ticket: SyncSession, block: () -> T): T =
        platformLocked(sessionOwnershipLock) {
            // The ticket is carried for the caller's guard; ownership is decided by isCurrent(ticket) inside block.
            block()
        }

    private fun socketOpen(socket: DefaultClientWebSocketSession): Boolean =
        runCatching { socket.isActive && !socket.closeReason.isCompleted }.getOrDefault(false)

    /**
     * Publishes a fresh ticket for the live socket only after a successful welcome with credentials and both IDs.
     * Caller has already published [ConnectUi] before ticket collectors are notified by [MutableStateFlow.value].
     */
    private fun publishSyncSession(
        socket: DefaultClientWebSocketSession,
        gen: Long,
        account: String?,
        device: String?,
        expectedEpoch: Long? = null,
    ) {
        if (account.isNullOrBlank() || device.isNullOrBlank()) return
        var published: SyncSession? = null
        var announceLinkReady = false
        platformLocked(sessionOwnershipLock) {
            val ui = _ui.value
            // Capture the sign-out epoch under the ownership monitor at publication time.
            val epoch = signOutEpoch
            val epochOk = expectedEpoch == null || epoch == expectedEpoch
            val valid = epochOk && !closed && started.value && sessionGen == gen && session.value === socket &&
                socketOpen(socket) && ui.ready && ui.linked && ui.accountId == account && ui.deviceId == device
            if (valid) {
                val ticket = SyncSession(account, device, gen, socket, epoch)
                _syncSession.value = ticket
                published = ticket
                announceLinkReady = ui.linkPromptSupported
            }
        }
        val ticket = published
        if (ticket != null && announceLinkReady) {
            // Initial link_prompt_v1 registration (even with can_offer=false) serializes before any request.
            scope.launch { ensureLinkReadyWithRetry(ticket, 3) }
        }
    }

    private fun invalidateSyncSession() {
        platformLocked(sessionOwnershipLock) {
            bumpSessionOriginSeqLocked()
            if (_syncSession.value != null) _syncSession.value = null
        }
    }

    private fun clearSyncSessionFor(gen: Long, socket: DefaultClientWebSocketSession) {
        platformLocked(sessionOwnershipLock) {
            val cur = _syncSession.value
            if (cur != null && cur.gen == gen && cur.socket === socket) {
                bumpSessionOriginSeqLocked()
                _syncSession.value = null
            }
        }
    }

    private fun staleSession(): ConnectException = ConnectException("stale_session", "Session changed")

    private suspend fun <T> withLock(block: () -> T): T = lock.withLock { block() }

    /** One atomic change of the internal fields plus the [ConnectUi] it produces. */
    private suspend fun mutate(block: () -> Unit) = lock.withLock {
        block()
        _ui.value = snapshotUi()
    }

    /** Mutates state only while [expectedEpoch] is still the current sign-out generation. */
    private suspend fun mutateIfEpoch(expectedEpoch: Long, block: () -> Unit): Boolean = lock.withLock {
        if (signOutEpoch != expectedEpoch) return@withLock false
        block()
        _ui.value = snapshotUi()
        true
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
            pendingPairConfirm = pendingPairConfirm,
            linkPromptSupported = linkPromptSupported,
            incomingLinkPrompt = incomingLinkPrompt,
            outgoingLinkAttempt = outgoingLinkAttempt,
            signOutPending = signOutPending,
            signOutPendingDurable = signOutPendingDurable,
        )
    }

    private fun notifySecretStoreFailure(op: String, error: Throwable) {
        secretStoreFailureListener?.let { listener -> runCatching { listener(op, error) } }
        onSecretStoreFailure?.let { listener -> runCatching { listener(op, error) } }
    }

    private fun errorCode(t: Throwable): String = when (t) {
        is ConnectException -> t.code.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(64).ifBlank { "error" }
        else -> t::class.simpleName?.take(64) ?: "error"
    }

    private fun errorMessage(message: String): String =
        message.filter { it.isLetterOrDigit() || it == '_' || it == '-' || it == ' ' }.trim().take(120).ifBlank { "error" }

    /**
     * Publishes an attempt error only if the attempt's sign-out epoch is still current at the moment the shared UI
     * state is mutated; stale attempts never repopulate errors after sign-out cleared them.
     */
    private suspend fun publishAttemptError(
        attempt: AttemptSnapshot,
        auth: PendingAuth?,
        message: String,
        terminalRace: Boolean,
    ): Boolean {
        runCatching { onBeforeErrorPublish?.invoke() }
        return lock.withLock {
            if (signOutEpoch != attempt.epoch) return@withLock false
            if (terminalRace && (deviceToken == null || auth?.cancelled == true)) return@withLock false
            error = message
            _ui.value = snapshotUi()
            true
        }
    }

    /** Only a sanitized protocol code or exception class reaches [ConnectUi.error]; broker text is never echoed. */
    private suspend fun setError(t: Throwable) {
        setError(errorCode(t))
    }

    private suspend fun setError(message: String) {
        val safe = errorMessage(message)
        mutate { error = safe }
    }

    private fun parseDevices(arr: JsonArray): List<Device> = arr.mapNotNull { el ->
        (el as? JsonObject)?.let { runCatching { json.decodeFromJsonElement(Device.serializer(), it) }.getOrNull() }
    }

    private fun parseState(obj: JsonObject): RemoteState? =
        runCatching { json.decodeFromJsonElement(RemoteState.serializer(), obj) }.getOrNull()

    private fun parseQueue(obj: JsonObject): RemoteQueue? {
        val itemsArr = obj["items"] as? JsonArray ?: return null
        val items = itemsArr.mapNotNull { json.decodeQueueSong(it) }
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
        const val PUSH_QUEUE_CAPACITY = 256
        const val KEY_CREDENTIAL_STAGE = "xmusic_connect_staged_v1"
        const val KEY_CREDENTIAL_ACTIVE = "active"
        const val KEY_CREDENTIAL_PENDING = "pending"
        const val KEY_CREDENTIAL_TX = "tx"
        const val PROTO = 2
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
        const val KEY_CONFIG_VER = "connect.config.ver"
        const val CAPS_MIN_INTERVAL_MS = 300L
        val ALLOWED_CONFIG_KEYS = listOf("innertube_web_version", "innertube_android_version", "innertube_ios_version")
    }
}
