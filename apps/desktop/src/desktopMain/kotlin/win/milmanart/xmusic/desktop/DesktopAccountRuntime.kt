package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.JsChallengeSolver
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.ui.DesktopAccountUi
import win.milmanart.xmusic.ui.YtSyncOfferUi
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Local delegate over the JS solver that observes confirmed runtime failures without exposing process messages.
 * Cancellation is not a solver failure.
 */
internal class ObservedJsChallengeSolver(private val delegate: JsChallengeSolver) : JsChallengeSolver {
    private val _failed = MutableStateFlow(false)
    val failed: StateFlow<Boolean> = _failed.asStateFlow()

    override suspend fun solve(
        playerKey: String,
        getPlayerJs: suspend () -> String,
        nChallenges: List<String>,
        sigChallenges: List<String>,
    ): Pair<Map<String, String>, Map<String, String>> {
        return try {
            delegate.solve(playerKey, getPlayerJs, nChallenges, sigChallenges)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            _failed.value = true
            throw t
        }
    }
}

/**
 * Runtime owner of the desktop YouTube Music / Connect identity surfaces (R1/P9):
 * one [DesktopYouTubeAuth], an optional [DesktopGoogleAuth] for a configured Connect client and an optional
 * [DesktopYtSyncHost]. It publishes the confirmed [accountUi] snapshot, capability state, serialized QR sender
 * operations and bounded receive/sign-out lifecycles.
 */
internal class DesktopAccountRuntime(
    private val yt: InnerTube,
    private val youtubeSecrets: DesktopSecretStore,
    solver: DesktopJsSolver?,
    scope: CoroutineScope,
    private val prefs: FilePrefs,
    private val connect: ConnectClient?,
    private val connectConfigured: Boolean = connect != null,
    private val connectCapability: () -> FeatureState = {
        val ui = connect?.ui?.value
        when {
            connect == null -> FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER, "")
            ui?.linked == true && ui.ready -> FeatureState.Ready("Connect")
            ui?.linked == true -> FeatureState.Unavailable(ReasonCode.SERVICE_UNAVAILABLE, "")
            else -> FeatureState.Unavailable(ReasonCode.SIGN_IN_REQUIRED, "")
        }
    },
    private val googleConfig: GoogleOAuthConfig = GoogleOAuthConfig.load(),
    private val googleAuthFactory: (GoogleOAuthConfig) -> DesktopGoogleAuth? = { DesktopGoogleAuth(it) },
    private val googleSignInRunner: (suspend (nonce: String, openBrowser: (String) -> Boolean) -> Result<String>)? = null,
    private val hostFactory: (ConnectClient, CoroutineScope, DesktopYouTubeAuth) -> DesktopYtSyncHost =
        { client, hostScope, auth -> DesktopYtSyncHost(client, hostScope, auth) },
    private val openBrowser: (String) -> Boolean = { url -> openExternalUrl(url) },
    private val solverRuntimeFailed: () -> Boolean = { false },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val ownsSolver = solver == null
    private val solverObj: DesktopJsSolver = solver ?: DesktopJsSolver(denoPath = null)
    private val runtimeJob = SupervisorJob(scope.coroutineContext[Job])
    private val runtimeScope = CoroutineScope(scope.coroutineContext + runtimeJob + ioDispatcher)

    val auth: DesktopYouTubeAuth = DesktopYouTubeAuth(yt, youtubeSecrets, solverObj, runtimeScope, connect, prefs)

    /** True only when a real Google OAuth client configuration is present and Connect is configured. */
    val googleConfigured: Boolean = connectConfigured && (
        googleSignInRunner != null ||
            googleConfig.webClientId != null ||
            googleConfig.desktopClientId != null
        )

    internal val googleAuth: DesktopGoogleAuth? = if (googleConfigured) {
        runCatching { googleAuthFactory(googleConfig) }.getOrNull()
    } else {
        null
    }

    val host: DesktopYtSyncHost? = if (connect != null) {
        hostFactory(connect, runtimeScope, auth)
    } else {
        null
    }

    private val emptyOffer = MutableStateFlow(YtSyncOfferUi())
    val ytSyncOffer: StateFlow<YtSyncOfferUi> = host?.ui ?: emptyOffer.asStateFlow()

    private val noticeLock = Any()
    private val pendingNotices = ArrayDeque<String>()
    @Volatile private var noticeHandler: ((String) -> Unit)? = null

    private val snapshotLock = Any()
    private var lastAuthEpoch: Long = auth.sessionEpoch
    private var sessionGeneration: Long = 0L

    private val _accountUi = MutableStateFlow(DesktopAccountUi())
    val accountUi: StateFlow<DesktopAccountUi> = _accountUi.asStateFlow()

    private val restoreLock = Any()
    private var restoreStarted = false
    @Volatile private var restoreDone = false
    private val restoreCompletion = CompletableDeferred<Unit>()

    private val stopStarted = AtomicBoolean(false)
    private val stopDone = CompletableDeferred<Unit>()
    @Volatile private var closed = false

    private val activeOidc = AtomicReference<Job?>(null)
    private val activeReceive = AtomicReference<Job?>(null)
    private val oidcGeneration = AtomicLong(0L)
    /** Serializes OIDC generation allocation, active-job registration and invalidation. */
    private val oidcRegistrationLock = Any()
    /** Serializes the complete loopback-sign-in lifetime through its DesktopGoogleAuth cleanup. */
    private val oidcLifetime = Mutex()
    /** Test seams for deterministic overlapping-OIDC ownership checks (never set in production). */
    internal var beforeOidcRegisterForTest: (suspend () -> Unit)? = null
    internal var beforeOidcResultCheckForTest: (suspend () -> Unit)? = null
    internal var afterOidcLifetimeLockedForTest: (suspend () -> Unit)? = null
    internal var oidcCleanupTimeoutMsForTest: Long? = null
    /** Test seam: invoked after each queued QR consumer operation has fully settled (never set in production). */
    internal var onQrOperationCompletedForTest: (() -> Unit)? = null
    private val receiveGuard = AtomicBoolean(false)

    private val qrOps = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    /** Serializes QR authorization reads/invalidation; never held across slow cookie/browser work. */
    private val qrAdmissionLock = Any()
    private val manualQrToken = AtomicLong(0L)
    private val autoQrToken = AtomicLong(0L)
    private var manualQrEpoch = 0L
    private var autoQrEpoch = 0L
    private var activeAutoRid: String? = null
    private val linkModalBusyFlow = MutableStateFlow(false)

    private val connectUiFlow: StateFlow<ConnectUi> = connect?.ui ?: MutableStateFlow(ConnectUi())
    private val connectTicketFlow: StateFlow<Any?> = connect?.syncSession ?: MutableStateFlow<Any?>(null)

    init {
        auth.onNotice = { message -> deliverNotice(message) }
        runCatching { host?.start() }
        refreshSnapshot()
        // Live account snapshot: auth state, InnerTube signed-in/cookie boundary, Premium flow and Connect UI.
        runtimeScope.launch {
            combine(
                auth.state,
                yt.signedIn,
                yt.premiumState,
                connectUiFlow,
                auth.sessionEpochFlow,
            ) { _, _, _, _, _ -> Unit }.collect { refreshSnapshot() }
        }
        // Any QR sender operation runs on IO in FIFO order; stale tokens never publish after cancel/close.
        runtimeScope.launch {
            for (op in qrOps) {
                runCatching { op() }
                runCatching { onQrOperationCompletedForTest?.invoke() }
            }
        }
        // Automatic link prompt owner independent of Compose frame scheduling: restore the window (it may be
        // minimized or hidden in the tray where recomposition can be paused) and mint the targeted offer even if
        // the UI is not currently composing. The shared UI renders the modal as soon as the window is visible.
        runtimeScope.launch {
            var activePromptRid: String? = null
            connectUiFlow.collect { ui ->
                val prompt = ui.incomingLinkPrompt
                if (prompt == null) {
                    if (activePromptRid != null) {
                        val oldRid = activePromptRid
                        activePromptRid = null
                        cancelAutomaticQr(oldRid)
                    }
                } else if (prompt.rid != activePromptRid) {
                    activePromptRid = prompt.rid
                    runCatching { onLinkPromptRestore?.invoke() }
                    showAutomaticQr(prompt.rid, prompt.fromDeviceId, prompt.expiresTs)
                }
            }
        }
        // Retire an active offer when the session or Connect identity/boundary is lost or replaced; also publish
        // the coarse link_prompt_v1 offer eligibility (Windows stays eligible while minimized/tray-hidden).
        runtimeScope.launch {
            var previous: HostGuard? = null
            combine(
                auth.state,
                yt.signedIn,
                connectUiFlow,
                connectTicketFlow,
                linkModalBusyFlow,
            ) { authState, ytSigned, ui, ticket, modalBusy ->
                HostGuard(
                    signedIn = authState.signedIn && ytSigned,
                    linked = ui.linked,
                    ready = ui.ready,
                    deviceId = ui.deviceId,
                    accountId = ui.accountId,
                    ticketIdentity = ticket?.let { System.identityHashCode(it) },
                    modalBusy = modalBusy,
                )
            }.distinctUntilChanged().collect { guard ->
                val prev = previous
                previous = guard
                val h = host ?: return@collect
                val eligible = guard.signedIn && guard.linked && guard.ready && !guard.deviceId.isNullOrBlank() &&
                    !guard.modalBusy
                connect?.setLinkOfferEligible(eligible)
                val active = h.ui.value.uri != null || h.ui.value.sent
                val becameInvalid = !guard.signedIn || !guard.linked || !guard.ready || guard.deviceId.isNullOrBlank()
                val identityChanged = prev != null && (
                    prev.ticketIdentity != guard.ticketIdentity ||
                        prev.deviceId != guard.deviceId ||
                        prev.accountId != guard.accountId
                    )
                if (active && (becameInvalid || identityChanged)) h.cancel()
                if (guard.modalBusy && h.ui.value.linkId != null) h.cancelAutomaticOffer()
            }
        }
    }

    private data class HostGuard(
        val signedIn: Boolean,
        val linked: Boolean,
        val ready: Boolean,
        val deviceId: String?,
        val accountId: String?,
        val ticketIdentity: Int?,
        val modalBusy: Boolean,
    )

    /** Competing modal state (Focus/update/account-delete/pair-confirm/sign-in) pauses new automatic offers only. */
    fun setLinkModalBusy(busy: Boolean) {
        linkModalBusyFlow.value = busy
    }

    /** Called by the desktop host to restore/show the main window when an automatic link prompt arrives. */
    @Volatile
    var onLinkPromptRestore: (() -> Unit)? = null

    /** Installs the single toast owner and drains any notice raised before the graph subscribed. */
    fun setNoticeHandler(handler: ((String) -> Unit)?) {
        val pending: List<String>
        synchronized(noticeLock) {
            noticeHandler = handler
            pending = if (handler != null) {
                val copy = pendingNotices.toList()
                pendingNotices.clear()
                copy
            } else {
                emptyList()
            }
        }
        if (handler != null) {
            for (message in pending) runCatching { handler.invoke(message) }
        }
    }

    private fun deliverNotice(message: String) {
        val handler: ((String) -> Unit)?
        synchronized(noticeLock) {
            handler = noticeHandler
            if (handler == null) {
                if (pendingNotices.size < 16) pendingNotices.addLast(message)
                return
            }
        }
        runCatching { handler?.invoke(message) }
    }

    private fun accountSnapshot(generation: Long): DesktopAccountUi {
        val authState = auth.state.value
        val ytSigned = yt.signedIn.value
        val active = authState.signedIn && ytSigned
        val ytPremium = yt.premiumState.value
        val premium = when {
            !active -> null
            authState.premium || ytPremium == true -> true
            ytPremium == false -> false
            else -> null
        }
        val googleNotice = if (connectConfigured && !googleConfigured) {
            tr("OAuth не настроен", "Google sign-in is not configured")
        } else {
            null
        }
        return DesktopAccountUi(
            signedIn = active,
            account = if (active) authState.account else null,
            premium = premium,
            loading = authState.loading,
            sessionGeneration = generation,
            googleNotice = googleNotice,
            onReceiveUri = if (host != null) ({ raw -> receiveUri(raw) }) else null,
            onReceiveLinkUri = if (host != null) { raw, rid, sender -> receiveUri(raw, linkId = rid, expectedSender = sender) } else null,
            onSignOutAll = ::signOutAll,
        )
    }

    private fun refreshSnapshot() {
        val generation: Long
        synchronized(snapshotLock) {
            val epoch = auth.sessionEpoch
            if (epoch != lastAuthEpoch) {
                lastAuthEpoch = epoch
                sessionGeneration += 1
            }
            generation = sessionGeneration
        }
        _accountUi.value = accountSnapshot(generation)
    }

    /** Runs the local YouTube restore exactly once (on IO), before the first Home session or resume restore. */
    suspend fun restoreOnce() {
        val caller: Boolean
        synchronized(restoreLock) {
            caller = !restoreStarted
            if (caller) restoreStarted = true
        }
        if (!caller) {
            restoreCompletion.await()
            return
        }
        try {
            auth.restoreOnStart()
        } finally {
            synchronized(restoreLock) { restoreDone = true }
            refreshSnapshot()
            restoreCompletion.complete(Unit)
        }
    }

    fun youtubeCapability(): FeatureState {
        if (restoreStarted && !restoreDone) return FeatureState.Probing
        val authState = auth.state.value
        val ytSigned = yt.signedIn.value
        val connectUi = connectUiFlow.value
        if (authState.loading) return FeatureState.Probing
        val active = authState.signedIn && ytSigned
        val hasChannel = connect != null && connectUi.linked && connectUi.ready && !connectUi.deviceId.isNullOrBlank()
        if (!active && !hasChannel) {
            val cState = connectCapability()
            val reason = (cState as? FeatureState.Unavailable)?.reasonCode?.let { code ->
                when (code) {
                    ReasonCode.DISABLED_BY_USER, ReasonCode.PROBE_FAILED,
                    ReasonCode.SIGN_IN_REQUIRED, ReasonCode.SERVICE_UNAVAILABLE,
                    -> code
                    else -> ReasonCode.SERVICE_UNAVAILABLE
                }
            } ?: ReasonCode.SERVICE_UNAVAILABLE
            return FeatureState.Unavailable(reason, unavailableReasonMessage(reason))
        }
        val solverOk = solverObj.isAvailable && !solverRuntimeFailed()
        val ramStore = !youtubeSecrets.isPersistent
        val unverified = active && authState.account == null && !authState.loading
        val messages = ArrayList<String>()
        var details = ArrayList<String>()
        if (!solverOk) {
            messages += denoSolverUnavailableMessage()
            details.add("basic")
        }
        if (ramStore) {
            messages += tr("Сеанс действует до закрытия приложения", "This session lasts until you close the app")
            details.add("session-only")
        }
        if (unverified) {
            messages += tr("Данные аккаунта недоступны", "Account details unavailable")
            if (details.isEmpty()) details.add("basic")
        }
        if (messages.isNotEmpty()) {
            val reason = when {
                !solverOk -> ReasonCode.RUNTIME_MISSING
                ramStore -> ReasonCode.PLATFORM_UNSUPPORTED
                else -> ReasonCode.SERVICE_UNAVAILABLE
            }
            return FeatureState.Degraded(
                reasonCode = reason,
                message = messages.joinToString(" · "),
                fallbackDetail = details.joinToString("+"),
            )
        }
        return auth.capabilityState()
    }

    private fun unavailableReasonMessage(reason: ReasonCode): String = when (reason) {
        ReasonCode.DISABLED_BY_USER ->
            tr("Вход в YouTube Music недоступен: синхронизация устройств выключена", "YouTube Music sign-in is unavailable: device sync is off")
        ReasonCode.PROBE_FAILED ->
            tr("Вход в YouTube Music недоступен: проверьте адрес Connect", "YouTube Music sign-in is unavailable: check the Connect address")
        ReasonCode.SIGN_IN_REQUIRED ->
            tr("Вход в YouTube Music недоступен: привяжите устройство Connect", "YouTube Music sign-in is unavailable: pair a Connect device")
        else ->
            tr("Вход в YouTube Music недоступен: сервер Connect недоступен", "YouTube Music sign-in is unavailable: Connect server is unreachable")
    }

    // ---- Google OIDC for Connect only ---------------------------------------------------------------------------

    /**
     * Runs one Google loopback sign-in attempt for the Connect challenge passed as [nonce]. Never starts a second
     * challenge and never returns a cancelled attempt as success.
     */
    suspend fun signInWithGoogle(nonce: String?): Result<String> {
        val challenge = nonce?.trim().orEmpty()
        if (challenge.isEmpty()) {
            return Result.failure(SignInError(tr("Некорректный запрос входа", "Invalid sign-in request")))
        }
        val runner = googleSignInRunner
        val google = googleAuth
        if (runner == null && google == null) {
            return Result.failure(SignInError(tr("OAuth не настроен", "Google sign-in is not configured")))
        }
        if (closed || !runtimeScope.isActive) {
            return Result.failure(SignInError(tr("Вход отменён", "Sign-in cancelled")))
        }
        // Generation allocation and active-job ownership registration are one atomic decision. An older
        // invocation that resumes later can never replace or cancel a newer owner.
        val (attemptGeneration, job, previous) = synchronized(oidcRegistrationLock) {
            if (closed || !runtimeScope.isActive) {
                return Result.failure(SignInError(tr("Вход отменён", "Sign-in cancelled")))
            }
            val gen = oidcGeneration.incrementAndGet()
            val created = runtimeScope.async(start = CoroutineStart.LAZY) {
                try {
                    if (runner != null) {
                        runner(challenge) { url -> openBrowser(url) }
                    } else {
                        google!!.signIn(nonce = challenge, openBrowser = { url -> openBrowser(url) })
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    Result.failure(SignInError(tr("Не удалось войти", "Sign-in failed")))
                }
            }
            val prev = activeOidc.getAndSet(created)
            Triple(gen, created, prev)
        }
        previous?.cancel()
        val lifetimeOwned = AtomicBoolean(false)
        var cleanupRegistered = false
        val releaseLifetime = {
            if (lifetimeOwned.compareAndSet(true, false)) oidcLifetime.unlock()
        }
        try {
            beforeOidcRegisterForTest?.invoke()
            // A superseded invocation must not queue behind the current owner's lifetime.
            val stillRegistered = synchronized(oidcRegistrationLock) {
                !closed && runtimeScope.isActive && oidcGeneration.get() == attemptGeneration &&
                    activeOidc.get() === job
            }
            if (!stillRegistered) {
                job.cancel()
                return Result.failure(SignInError(tr("Вход отменён", "Sign-in cancelled")))
            }
            // The lifetime mutex is released only when the previous attempt's job has fully completed, including
            // the DesktopGoogleAuth finally block that stops its loopback server and its executor. A cleanup that
            // exceeds the bounded wait is an explicit failure instead of overlapping the still-bound server.
            // Ownership is recorded inside the timed block: Kotlin permits timeout after that block completes but
            // before its result is delivered, so `finally` must still release a mutex whose result was lost.
            val acquired = withTimeoutOrNull(oidcCleanupTimeoutMs()) {
                oidcLifetime.lock()
                lifetimeOwned.set(true)
                afterOidcLifetimeLockedForTest?.invoke()
                true
            } ?: false
            if (!acquired) {
                job.cancel()
                return Result.failure(oidcCleanupTimeoutError())
            }
            // Ownership transfers to the job completion handler until the attempt has fully finished.
            job.invokeOnCompletion { releaseLifetime() }
            cleanupRegistered = true
            // Recheck ownership after acquiring the serialized lifetime slot and start under the registration lock.
            val started = synchronized(oidcRegistrationLock) {
                if (closed || !runtimeScope.isActive || oidcGeneration.get() != attemptGeneration ||
                    activeOidc.get() !== job || !job.start()
                ) {
                    false
                } else {
                    true
                }
            }
            if (!started) {
                job.cancel()
                releaseLifetime()
                return Result.failure(SignInError(tr("Вход отменён", "Sign-in cancelled")))
            }
            val result = job.await()
            beforeOidcResultCheckForTest?.invoke()
            // Consume the result only while this exact attempt still owns the OIDC slot and generation.
            val stillOwns = synchronized(oidcRegistrationLock) {
                !closed && oidcGeneration.get() == attemptGeneration && activeOidc.get() === job
            }
            if (!stillOwns) {
                return Result.failure(SignInError(tr("Вход отменён", "Sign-in cancelled")))
            }
            return result
        } catch (ce: CancellationException) {
            job.cancel()
            if (!currentCoroutineContext().isActive) {
                withContext(NonCancellable) {
                    withTimeoutOrNull(oidcCleanupTimeoutMs()) { job.join() }
                }
                throw ce
            }
            return Result.failure(SignInError(tr("Вход отменён", "Sign-in cancelled")))
        } catch (_: Throwable) {
            job.cancel()
            return Result.failure(SignInError(tr("Не удалось войти", "Sign-in failed")))
        } finally {
            synchronized(oidcRegistrationLock) {
                if (activeOidc.get() === job) activeOidc.set(null)
            }
            // Before job ownership transfer (or if the job already completed), release here. Once transferred, the
            // completion handler holds the guarantee and unlocks when the attempt's cleanup has fully finished.
            if (!cleanupRegistered || job.isCompleted) releaseLifetime()
        }
    }

    private fun oidcCleanupTimeoutMs(): Long =
        oidcCleanupTimeoutMsForTest ?: OIDC_CLEANUP_JOIN_TIMEOUT_MS

    private fun oidcCleanupTimeoutError(): SignInError =
        SignInError(tr("Предыдущая попытка входа ещё завершается", "A previous sign-in attempt is still finishing"))

    // ---- QR receive / send ----------------------------------------------------------------------------------------

    private fun receiveErrorMessage(): String =
        tr("Не удалось получить сессию. Обновите код и повторите попытку", "Could not receive the session. Refresh the code and try again")

    /** Receives a phone URI, applies the session once and immediately discards the returned cookie string. */
    suspend fun receiveUri(
        raw: String,
        linkId: String? = null,
        expectedSender: String? = null,
    ): Result<Unit> {
        val h = host ?: return Result.failure(IllegalStateException(receiveErrorMessage()))
        if (closed || !runtimeScope.isActive) return Result.failure(IllegalStateException(receiveErrorMessage()))
        if (!receiveGuard.compareAndSet(false, true)) {
            return Result.failure(IllegalStateException(receiveErrorMessage()))
        }
        val job = runtimeScope.async {
            try {
                @Suppress("UNUSED_VARIABLE")
                val ignored = h.receiveFromUri(raw, linkId = linkId, expectedSender = expectedSender)
                // Map to Unit immediately: the cookie header never leaves the host/auth boundary.
                ignored.map { }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                Result.failure(IllegalStateException(receiveErrorMessage()))
            }
        }
        activeReceive.set(job)
        try {
            return job.await()
        } catch (ce: CancellationException) {
            job.cancel()
            if (!currentCoroutineContext().isActive) throw ce
            return Result.failure(IllegalStateException(receiveErrorMessage()))
        } finally {
            activeReceive.compareAndSet(job, null)
            receiveGuard.set(false)
        }
    }

    private fun enqueueQr(auto: Boolean, block: suspend (() -> Boolean, () -> Boolean) -> Unit) {
        val token: Long
        val epoch: Long
        synchronized(qrAdmissionLock) {
            if (closed) return
            if (auto) {
                autoQrToken.incrementAndGet()
                autoQrEpoch += 1
                epoch = autoQrEpoch
                token = autoQrToken.get()
                // A newer automatic offer supersedes any pending manual publication; a scoped manual cancel below
                // must not invalidate this automatic epoch.
                manualQrToken.incrementAndGet()
                manualQrEpoch += 1
            } else {
                manualQrToken.incrementAndGet()
                manualQrEpoch += 1
                epoch = manualQrEpoch
                token = manualQrToken.get()
                // Opening a manual dialog supersedes a pending automatic publication/offer.
                autoQrToken.incrementAndGet()
                autoQrEpoch += 1
                activeAutoRid = null
            }
        }
        val authorizePublication = {
            synchronized(qrAdmissionLock) {
                if (closed || epoch < 0) false
                else if (auto) autoQrToken.get() == token && autoQrEpoch == epoch
                else manualQrToken.get() == token && manualQrEpoch == epoch
            }
        }
        val authorizeOffer = {
            synchronized(qrAdmissionLock) {
                if (closed) false else if (auto) autoQrEpoch == epoch else manualQrEpoch == epoch
            }
        }
        qrOps.trySend {
            if (authorizePublication()) block(authorizePublication, authorizeOffer)
        }
    }

    /** Starts/refreshes the PC -> phone QR offer; reading the protected cookie store happens on IO. */
    fun showQr() {
        enqueueQr(auto = false) { authorizePublication, authorizeOffer ->
            host?.showAuthorized(authorizePublication, authorizeOffer)
        }
    }

    fun refreshQr() {
        enqueueQr(auto = false) { authorizePublication, authorizeOffer ->
            host?.showAuthorized(authorizePublication, authorizeOffer)
        }
    }

    /** Starts an automatic targeted offer for an incoming broker link prompt (no manual click on B). */
    fun showAutomaticQr(rid: String, fromDeviceId: String, expiresTs: Long) {
        synchronized(qrAdmissionLock) {
            if (!closed) activeAutoRid = rid
        }
        enqueueQr(auto = true) { authorizePublication, authorizeOffer ->
            host?.showAutomatic(rid, fromDeviceId, expiresTs, authorizePublication, authorizeOffer)
        }
    }

    /** Cancels only the manual QR publication/offer; a newer automatic prompt offer is left untouched. */
    fun cancelManualQr() {
        synchronized(qrAdmissionLock) {
            manualQrToken.incrementAndGet()
            manualQrEpoch += 1
        }
        runCatching { host?.cancelManualOffer() }
    }

    /** Cancels the current automatic offer (optionally only [rid]); never interrupts a newer RID or manual offer. */
    fun cancelAutomaticQr(rid: String? = null) {
        synchronized(qrAdmissionLock) {
            if (rid != null && activeAutoRid != null && activeAutoRid != rid) return
            if (rid != null && activeAutoRid == null && host?.ui?.value?.linkId?.let { it != rid } == true) return
            if (rid == null || activeAutoRid == rid) activeAutoRid = null
            autoQrToken.incrementAndGet()
            autoQrEpoch += 1
        }
        runCatching { host?.cancelAutomaticOffer(rid) }
    }

    /** Full cancel for sign-out/teardown: revokes both manual and automatic work and clears whatever is shown. */
    fun cancelQr() {
        synchronized(qrAdmissionLock) {
            manualQrToken.incrementAndGet()
            manualQrEpoch += 1
            autoQrToken.incrementAndGet()
            autoQrEpoch += 1
            activeAutoRid = null
        }
        runCatching { host?.cancel() }
    }

    /** Single sign-out owner: stops exchange, then runs one checked YouTube + Connect sign-out. */
    suspend fun signOutAll(): Result<Unit> {
        activeReceive.getAndSet(null)?.cancel()
        val priorOidc = synchronized(oidcRegistrationLock) {
            oidcGeneration.incrementAndGet()
            activeOidc.getAndSet(null)
        }
        priorOidc?.cancel()
        if (priorOidc != null) {
            withTimeoutOrNull(OIDC_CLEANUP_JOIN_TIMEOUT_MS) { priorOidc.join() }
        }
        runCatching { host?.cancel() }
        val result = auth.signOutAllChecked()
        refreshSnapshot()
        return result
    }

    /** Stops all account work and joins its coroutines; idempotent and bounded. */
    suspend fun stopAndJoin() {
        if (!stopStarted.compareAndSet(false, true)) {
            withTimeoutOrNull(STOP_JOIN_TIMEOUT_MS) { stopDone.await() }
            return
        }
        try {
            runCatching { connect?.setLinkOfferEligible(false) }
            synchronized(qrAdmissionLock) {
                closed = true
                manualQrToken.incrementAndGet()
                manualQrEpoch += 1
                autoQrToken.incrementAndGet()
                autoQrEpoch += 1
                activeAutoRid = null
            }
            qrOps.close()
            val priorOidc = synchronized(oidcRegistrationLock) {
                oidcGeneration.incrementAndGet()
                activeOidc.getAndSet(null)
            }
            priorOidc?.cancel()
            activeReceive.getAndSet(null)?.cancel()
            runCatching { host?.cancel() }
            runtimeJob.cancel()
            withContext(NonCancellable) {
                withTimeoutOrNull(STOP_JOIN_TIMEOUT_MS) { runtimeJob.cancelAndJoin() }
                runCatching { host?.stop() }
                if (ownsSolver) runCatching { solverObj.close() }
            }
        } finally {
            stopDone.complete(Unit)
        }
    }

    private companion object {
        const val STOP_JOIN_TIMEOUT_MS = 2_500L
        const val OIDC_CLEANUP_JOIN_TIMEOUT_MS = 5_000L
    }
}
