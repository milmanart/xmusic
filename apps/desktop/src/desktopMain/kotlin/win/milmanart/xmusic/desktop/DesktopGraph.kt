package win.milmanart.xmusic.desktop

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import win.milmanart.xmusic.AppLanguage
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.acquireHttpClient
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.createAudioEngine
import win.milmanart.xmusic.capability.CapabilityRegistry
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.connect.connectHttpClient
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.personalization.ChoiceTracker
import win.milmanart.xmusic.personalization.ContextSnapshot
import win.milmanart.xmusic.personalization.localCalendarOf
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.releaseHttpClient
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog
import java.nio.file.Files
import java.nio.file.Path
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Per-process dependency graph of the unified desktop client (guest catalog by default, opt-in Connect).
 *
 * Construction order:
 * 1. `AppLanguage.refresh()` so `Lang.current` (UI strings + InnerTube `hl`) is valid before any UI.
 * 2. [FilePrefs] in the isolated `xMusic-Unified` profile directory (never the Python client's profile).
 * 3. `Platform.httpClient()` (OkHttp, no disk cache) -> `InnerTube(http, prefs, jsSolver = null)` (guest path).
 * 4. `createAudioEngine()` in a guarded attempt; on failure an [UnavailableAudioEngine] is used and
 *    `AUDIO_ENGINE` is registered as `Unavailable(RUNTIME_MISSING, ...)` - the app still browses the catalog.
 * 5. [DesktopPersonalizationService]: durable SQLite personalization store (`<profile>/personalization.db`,
 *    fail-closed in-memory fallback), model registry, `ChoiceTracker`, `HomeSessionCoordinator` and token-owned
 *    `Telemetry` installed before the player exists; the resolved Connect endpoint is configured before start and
 *    the tracker is bound to the player. `DesktopDownloads` under `<profile>/downloads` and `Player(yt, http,
 *    engine)` with persisted quality/volume and the tracker attached; downloads are wired to the player.
 * 6. Opt-in Connect (`DesktopConnectConfig`): only when the profile explicitly configures a validated broker URL is
 *    a Connect session (separate WebSocket client + endpoint-scoped DPAPI secret store) created, attached to the
 *    player and personalization before start.
 * 7. `DesktopIntegration` from `integrationFactory` (no-op by default/tests/smoke; production passes real OS
 *    adapters) with sleep inhibition bound to actual local playback, media buttons bound only for a supported
 *    adapter, and the power monitor started once without a readiness precondition.
 * 8. Honest [CapabilityRegistry] states for every [FeatureKey] of the desktop slice, with `AUDIO_ENGINE`,
 *    `OFFLINE_DOWNLOADS`, `CONNECT_SYNC`, `PERSONALIZATION_SYNC` and OS integration keys following live runtime
 *    state.
 *
 * [shutdown] is deterministic, bounded, idempotent and thread-safe; [shutdownBlocking] is the wrapper for
 * non-suspending callers (window close, tray Quit, JVM shutdown hook). Cleanup runs once on an independent job and
 * all callers await the same completion result with their own budget.
 */
class DesktopGraph private constructor(
    /** Effective isolated profile directory (`%LOCALAPPDATA%\xMusic-Unified`, macOS Application Support, etc.). */
    val profileDir: Path,
    /** Thread-safe, atomically written `prefs.json` (service data only, never secrets). */
    val prefs: FilePrefs,
    /** Secret store of the graph: the Connect endpoint store when configured, otherwise a RAM-only store. */
    val secrets: DesktopSecretStore,
    /** Honest capability snapshot for the whole UI. */
    val capabilities: CapabilityRegistry,
    /** Real xcore engine, or [UnavailableAudioEngine] when the native library/engine could not start. */
    val engine: AudioEngine,
    /** Non-null when native engine creation failed (diagnostics; also attached to [UnavailableAudioEngine.cause]). */
    val engineFailure: Throwable?,
    /** Process HTTP client acquired via [acquireHttpClient] (released on shutdown). */
    val http: HttpClient,
    /** Guest-only InnerTube (`jsSolver = null`, never signed in). */
    val yt: InnerTube,
    /** Durable personalization runtime (SQLite store, model registry, Home session, telemetry, Connect sync). */
    val personalization: DesktopPersonalizationService,
    /** The one player of the process (guest catalog, downloads attached, opt-in Connect, no offload). */
    val player: Player,
    /** OS integration bridges (real Windows adapters in production, no-op in tests/smoke/other OSes). */
    val integration: DesktopIntegration,
    /** Durable offline downloads store (also assigned to [player].downloads). */
    val downloads: DesktopDownloads,
    /** Resolved Connect broker configuration (disabled by default). */
    val connectConfig: DesktopConnectConfig,
    /** Opt-in Connect client; null unless [connectConfig] is a validated [DesktopConnectConfig.Configured]. */
    val connect: ConnectClient?,
    private val connectSession: DesktopConnectSession?,
    private val capsPlayback: AtomicBoolean,
    private val resumeEnabled: Boolean,
) : AutoCloseable {
    /** True while Connect is explicitly configured (not disabled/invalid). */
    val connectEnabled: Boolean get() = connectConfig is DesktopConnectConfig.Configured

    /** True when the Connect credential is persisted with OS encryption (Windows DPAPI); false for session-only. */
    val connectPersistent: Boolean get() = connectSession?.isPersistent == true

    /** Broker endpoint fingerprint of the configured Connect URL, or null when Connect is not configured. */
    val connectEndpointId: String? get() = (connectConfig as? DesktopConnectConfig.Configured)?.endpointId

    /** Current generation's tracker; rotates with the service boundary (erase/bind/wipe/toggle). */
    val choiceTracker: ChoiceTracker get() = personalization.choiceTracker

    private val shutdownLock = Any()
    private var shutdownStarted = false
    private var shutdownComplete = false
    private val shutdownCompletion = CompletableDeferred<Boolean>()
    private val shutdownLaunchOnce = AtomicBoolean(false)
    private val engineCloseOnce = AtomicBoolean(false)
    @Volatile private var deviceErrorCode: Int? = null
    private val backgroundJob = SupervisorJob()
    private val backgroundScope = CoroutineScope(backgroundJob + Dispatchers.Default)
    private var syncStatusObserver: Job? = null
    private var downloadsObserver: Job? = null
    private var sleepObserver: Job? = null
    private var mediaSessionObserver: Job? = null
    private var resumeRestoreJob: Job? = null
    private var resumeSaveJob: Job? = null
    private val sleepHeld = AtomicBoolean(false)
    private val powerEventsStarted = AtomicBoolean(false)
    private val suspended = AtomicBoolean(false)
    private val powerResumeCounter = AtomicLong(0L)
    private val mediaSessionBindFailed = AtomicBoolean(false)
    private val visibilityLock = Any()
    private var windowVisible = false

    /** Test-only hook awaited at the entry of every periodic resume save task. */
    @Volatile internal var beforePeriodicSave: suspend () -> Unit = {}

    /** Test-only hook awaited immediately before the W3 close/drain call during shutdown. */
    @Volatile internal var beforePersonalizationClose: suspend () -> Unit = {}

    /** Number of accepted power-resume callbacks delivered to this graph (diagnostics/tests). */
    internal val powerResumeCount: Long get() = powerResumeCounter.get()

    /** True once the independent cleanup job has completed (regardless of whether it succeeded). */
    internal val isShutdownFinished: Boolean get() = synchronized(shutdownLock) { shutdownComplete }

    init {
        player.onAudioDeviceError = { code -> onAudioDeviceError(code) }
        val connectUiFlow: StateFlow<ConnectUi> = connect?.ui ?: MutableStateFlow(ConnectUi())
        // Resume: save the queue/position periodically, and restore a fresh local save on start unless an opt-in
        // Connect session is linked (then the server resume wins; the local record is a bounded fallback).
        if (resumeEnabled) {
            resumeSaveJob = backgroundScope.launch {
                runResumeSaveLoop(DesktopResume.AUTO_SAVE_INTERVAL_MS, beforeSave = {
                    beforePeriodicSave()
                }, save = {
                    DesktopResume.saveCurrentSerial(prefs, player)
                })
            }
            resumeRestoreJob = backgroundScope.launch {
                val c = connect
                if (c == null || c.ui.value.linked != true) {
                    runCatching { DesktopResume.restorePending(prefs, player, c, linkedAtStart = false) }
                        .onFailure { xlog("desktop: resume restore failed (${it::class.simpleName})") }
                } else {
                    runCatching {
                        awaitLinkedResumeFallback(c.ui, RESUME_FALLBACK_MS) { linkedAtStart ->
                            DesktopResume.restorePending(prefs, player, c, linkedAtStart = linkedAtStart)
                        }
                    }.onFailure { xlog("desktop: resume fallback failed (${it::class.simpleName})") }
                }
            }
        }
        // OFFLINE_DOWNLOADS follows storage initialization and real playback availability.
        downloadsObserver = backgroundScope.launch {
            downloads.initState.collect {
                runCatching { capabilities.set(FeatureKey.OFFLINE_DOWNLOADS, currentDownloadsState()) }
            }
        }
        // Sleep inhibitor: acquired only while local audio really plays; released on pause/error/takeover/suspend/shutdown.
        if (integration.sleepInhibitor.isSupported) {
            sleepObserver = backgroundScope.launch {
                combine(player.ui, connectUiFlow) { ui, connectUi -> shouldInhibitSleep(ui, connectUi.remoteActive) }
                    .distinctUntilChanged()
                    .collect { want ->
                        if (isShuttingDown()) return@collect
                        val shouldHold = want && !suspended.get()
                        if (shouldHold) {
                            if (sleepHeld.compareAndSet(false, true)) {
                                val ok = runCatching { integration.sleepInhibitor.acquire("playback") }.getOrDefault(false)
                                if (!ok) sleepHeld.set(false)
                            }
                        } else if (sleepHeld.compareAndSet(true, false)) {
                            runCatching { integration.sleepInhibitor.release() }
                        }
                    }
            }
        }
        // Keep CONNECT_SYNC and PERSONALIZATION_SYNC honest from live Connect + committed history status, also
        // in local-only mode so committing history/erase updates the capability without Connect.
        syncStatusObserver = backgroundScope.launch {
            combine(connectUiFlow, personalization.status) { ui, status -> ui to status }
                .collect { (ui, status) ->
                    if (isShuttingDown()) return@collect
                    runCatching {
                        capabilities.set(
                            FeatureKey.CONNECT_SYNC,
                            connectCapabilityState(connectConfig, ui, connectPersistent),
                        )
                        capabilities.set(
                            FeatureKey.PERSONALIZATION_SYNC,
                            personalizationSyncStateFor(status, ui),
                        )
                    }
                }
        }
        // OS media session (SMTC / Now Playing / MPRIS): media buttons drive the player; the current track + timeline
        // are pushed to the OS and the session is cleared when nothing is loaded. Bind only for a supported adapter.
        if (integration.mediaSession.isSupported) {
            val bound = runCatching {
                integration.mediaSession.bindButtons(
                    onPlay = { runCatching { player.play() } },
                    onPause = { runCatching { player.pause() } },
                    onNext = { runCatching { player.next() } },
                    onPrev = { runCatching { player.prev() } },
                    onSeek = { ms -> runCatching { player.seekTo(ms.coerceAtLeast(0L)) } },
                )
            }.getOrDefault(false)
            if (!bound) {
                xlog("desktop: media session button binding did not start")
                mediaSessionBindFailed.set(true)
                runCatching { (integration.mediaSession as? AutoCloseable)?.close() }
                    .onFailure { xlog("desktop: failed media session bridge close failed (${it::class.simpleName})") }
                refreshIntegrationCapabilities()
            } else {
                mediaSessionObserver = backgroundScope.launch {
                    combine(player.ui, player.progress) { ui, pr -> mediaSessionState(ui, pr) }
                        .distinctUntilChanged()
                        .collect { state ->
                            if (isShuttingDown()) return@collect
                            runCatching {
                                if (state == null) integration.mediaSession.clear() else integration.mediaSession.update(state)
                            }.onFailure { xlog("desktop: media session update failed (${it::class.simpleName})") }
                        }
                }
            }
        }
        // Suspend/resume: always attempt to start the power monitor once (no readiness preflight); its Boolean result
        // is the running state. Suspend pauses local playback and drops sleep inhibition; resume only refreshes
        // network/Connect and never retries audio or starts playback.
        val started = try {
            integration.powerEvents.start(
                onSuspend = { runCatching { onPowerSuspend() } },
                onResume = { runCatching { onPowerResume() } },
            )
        } catch (t: Throwable) {
            xlog("desktop: power event monitor start failed (${t::class.simpleName})")
            false
        }
        powerEventsStarted.set(started)
        if (!started && integration.powerEvents !== NoopPowerEventMonitor) {
            xlog("desktop: power event monitor did not start")
        }
        // Initial visible session once (Home foreground session + network refresh).
        onWindowVisible()
    }

    /** Suspend handler: pauses only local playback (never sends a remote pause) and releases the sleep inhibitor. */
    private fun onPowerSuspend() {
        if (isShuttingDown()) return
        suspended.set(true)
        runCatching { player.pauseLocal() }
            .onFailure { xlog("desktop: pause on suspend failed (${it::class.simpleName})") }
        if (sleepHeld.compareAndSet(true, false)) {
            runCatching { integration.sleepInhibitor.release() }
                .onFailure { xlog("desktop: sleep release on suspend failed (${it::class.simpleName})") }
        }
    }

    /** Resume handler: network/Connect refresh only. Never retries the audio device, plays or publishes playing. */
    private fun onPowerResume() {
        if (isShuttingDown()) return
        suspended.set(false)
        powerResumeCounter.incrementAndGet()
        refreshNetworkAndConnect()
    }

    private fun refreshNetworkAndConnect() {
        runCatching { player.onNetworkChanged() }
            .onFailure { xlog("desktop: network refresh failed (${it::class.simpleName})") }
        runCatching { connect?.onForeground() }
            .onFailure { xlog("desktop: Connect foreground failed (${it::class.simpleName})") }
    }

    /** True while the OS power-event monitor was started by this graph, still supported and not shutting down. */
    internal val powerEventsActive: Boolean
        get() = powerEventsStarted.get() && integration.powerEvents.isSupported && !isShuttingDown()

    private fun onAudioDeviceError(code: Int?) {
        if (isShuttingDown()) return
        deviceErrorCode = code
        capsPlayback.set(code == null && engine !is UnavailableAudioEngine)
        // Advertised broker capabilities must follow real playback availability.
        runCatching { connect?.updateCaps() }
        val state = if (code == null) {
            if (engine is UnavailableAudioEngine) {
                FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING, audioEngineUnavailableMessage(engine.reason))
            } else {
                FeatureState.Ready(engine.version)
            }
        } else {
            FeatureState.Unavailable(ReasonCode.HARDWARE_MISSING, audioEngineDeviceErrorMessage(code))
        }
        runCatching { capabilities.set(FeatureKey.AUDIO_ENGINE, state) }
        // Offline playback is only Ready while the audio engine/device can actually play.
        runCatching { capabilities.set(FeatureKey.OFFLINE_DOWNLOADS, currentDownloadsState()) }
    }

    /** Live OFFLINE_DOWNLOADS state: storage initialization + real playback availability. */
    private fun currentDownloadsState(): FeatureState = downloadsCapabilityState(
        init = downloads.initState.value,
        engineUnavailableReason = (engine as? UnavailableAudioEngine)?.reason,
        deviceErrorCode = deviceErrorCode,
    )

    /** True while the graph is running with a real (non-fallback) xcore engine; false after shutdown. */
    val audioEngineAvailable: Boolean get() = !isShutdownComplete() && engine !is UnavailableAudioEngine

    /** Current `AUDIO_ENGINE` capability state (Ready while running with a real engine, Unknown after shutdown). */
    val audioEngineState: FeatureState get() = capabilities.get(FeatureKey.AUDIO_ENGINE)

    private fun mediaSessionUnavailableState(): FeatureState = FeatureState.Unavailable(
        ReasonCode.ADAPTER_NOT_WIRED,
        if (Lang.isRu) "Системная медиасессия (SMTC/Now Playing/MPRIS) не подключена"
        else "OS media session bridge (SMTC/Now Playing/MPRIS) is not wired",
    )

    private fun applyIntegrationCapabilities() {
        val states = integration.capabilityStates().toMutableMap()
        if (mediaSessionBindFailed.get()) {
            states[FeatureKey.MEDIA_SESSION] = mediaSessionUnavailableState()
        }
        capabilities.setAll(states)
    }

    /** Re-publishes localized capability descriptions after a runtime language switch (no restart required). */
    fun refreshCapabilitiesForLanguage() {
        if (isShutdownComplete()) return
        val error = deviceErrorCode
        val engineState = if (engine is UnavailableAudioEngine) {
            FeatureState.Unavailable(
                ReasonCode.RUNTIME_MISSING,
                audioEngineUnavailableMessage(engine.reason),
            )
        } else if (error != null) {
            FeatureState.Unavailable(ReasonCode.HARDWARE_MISSING, audioEngineDeviceErrorMessage(error))
        } else {
            FeatureState.Ready(engine.version)
        }
        // Recompute the dynamic Connect/downloads/personalization states from the live objects so a language switch
        // never resets them.
        val connectState = connectCapabilityState(connectConfig, connect?.ui?.value, connectPersistent)
        val personalizationState = personalizationSyncStateFor(personalization.status.value, connect?.ui?.value)
        capabilities.setAll(desktopCapabilities(engineState, integration, connectState, currentDownloadsState(), personalizationState))
        if (mediaSessionBindFailed.get()) {
            runCatching { capabilities.set(FeatureKey.MEDIA_SESSION, mediaSessionUnavailableState()) }
        }
    }

    /** Re-publishes OS integration capability states after a tray/hotkey adapter was installed or removed. */
    fun refreshIntegrationCapabilities() {
        if (isShutdownComplete()) return
        runCatching { applyIntegrationCapabilities() }
    }

    /** Re-publishes `PERSONALIZATION_SYNC` after the history switch was toggled in Settings. */
    fun refreshPersonalizationCapability() {
        if (isShutdownComplete()) return
        runCatching {
            capabilities.set(
                FeatureKey.PERSONALIZATION_SYNC,
                personalizationSyncStateFor(personalization.status.value, connect?.ui?.value),
            )
        }
    }

    /**
     * Called on ordinary window focus/foreground: refreshes network state and lets an opt-in Connect session probe
     * its socket/reconnect. Never forces paused playback to start and never starts a new Home session.
     */
    fun onForeground() {
        if (isShuttingDown()) return
        refreshNetworkAndConnect()
    }

    /**
     * Called on an actual hidden -> visible window/tray transition (idempotent). Starts one fresh Home session and
     * refreshes network/Connect. Repeated notifications while visible are a no-op.
     */
    fun onWindowVisible() {
        if (isShuttingDown()) return
        val transitioned = synchronized(visibilityLock) {
            if (windowVisible) false else {
                windowVisible = true
                true
            }
        }
        if (!transitioned) return
        runCatching { personalization.onHomeForeground() }
            .onFailure { xlog("desktop: Home foreground failed (${it::class.simpleName})") }
        refreshNetworkAndConnect()
    }

    /** Called on a visible -> hidden window/tray transition (idempotent). Stops the active Home session. */
    fun onBackground() {
        if (isShuttingDown()) return
        val transitioned = synchronized(visibilityLock) {
            if (!windowVisible) false else {
                windowVisible = false
                true
            }
        }
        if (!transitioned) return
        runCatching { personalization.onBackground() }
            .onFailure { xlog("desktop: Home background failed (${it::class.simpleName})") }
    }

    /** Human-readable (technical) reason when the native engine is unavailable; null when it is real. */
    val audioEngineUnavailableReason: String? get() = (engine as? UnavailableAudioEngine)?.reason

    /** Version string of the active engine, or `"unavailable"` for [UnavailableAudioEngine]. */
    val xcoreVersion: String get() = engine.version

    private fun beginShutdown() {
        val launch = synchronized(shutdownLock) {
            shutdownStarted = true
            shutdownLaunchOnce.compareAndSet(false, true)
        }
        if (!launch) return
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val ok = try {
                withContext(NonCancellable) { runCleanup() }
            } catch (t: Throwable) {
                xlog("desktop: shutdown failed (${t::class.simpleName})")
                false
            }
            synchronized(shutdownLock) { shutdownComplete = true }
            shutdownCompletion.complete(ok)
        }
    }

    /**
     * Deterministic bounded shutdown. Cleanup starts once on an independent IO job; every caller awaits the same
     * completion value with its own budget. Returns true only when cleanup completed successfully within the budget.
     * A caller timeout or cancellation never cancels the actual cleanup; a completed failure stays false forever.
     */
    suspend fun shutdown(timeoutMs: Long = DEFAULT_SHUTDOWN_TIMEOUT_MS): Boolean {
        beginShutdown()
        return try {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) { shutdownCompletion.await() } ?: false
        } catch (e: CancellationException) {
            // Cleanup is owned by its independent job and continues to completion.
            throw e
        }
    }

    private suspend fun runCleanup(): Boolean {
        var ok = true
        fun recordFailure(op: String, t: Throwable) {
            ok = false
            xlog("desktop: $op failed (${t::class.simpleName ?: "error"})")
        }
        suspend fun joinObserver(name: String, job: Job?) {
            if (job == null) return
            try {
                job.cancelAndJoin()
            } catch (t: Throwable) {
                recordFailure(name, t)
            }
        }

        // 1. Fence and join all observation jobs before touching shared resources.
        joinObserver("media_session_observer", mediaSessionObserver)
        mediaSessionObserver = null
        joinObserver("sleep_observer", sleepObserver)
        sleepObserver = null
        joinObserver("downloads_observer", downloadsObserver)
        downloadsObserver = null
        joinObserver("sync_status_observer", syncStatusObserver)
        syncStatusObserver = null
        joinObserver("resume_restore", resumeRestoreJob)
        resumeRestoreJob = null
        joinObserver("resume_save", resumeSaveJob)
        resumeSaveJob = null

        // 2. Release any held sleep inhibition.
        if (sleepHeld.getAndSet(false)) {
            try {
                integration.sleepInhibitor.release()
            } catch (t: Throwable) {
                recordFailure("sleep release", t)
            }
        }

        // 3. Final serial resume save while the player is still alive (after periodic saver joined).
        if (resumeEnabled) {
            try {
                DesktopResume.saveCurrentSerial(prefs, player)
            } catch (t: Throwable) {
                recordFailure("final resume save", t)
            }
        }

        // 4. Close OS integration outside locks and verify native SMTC teardown.
        try {
            integration.close()
        } catch (t: Throwable) {
            recordFailure("integration close", t)
        }
        powerEventsStarted.set(false)
        val smtc = integration.mediaSession as? WindowsSmtcBridge
        if (smtc != null && !smtc.teardownComplete) {
            ok = false
            xlog("desktop: media session teardown incomplete")
        }

        // 5. Stop personalization sync jobs, then shut down the player and dependent resources.
        try {
            personalization.stopSync()
        } catch (t: Throwable) {
            recordFailure("personalization stopSync", t)
        }
        val playerResult = try {
            withTimeoutOrNull(PLAYER_SHUTDOWN_TIMEOUT_MS) { runCatching { player.shutdown() } }
        } catch (t: Throwable) {
            recordFailure("player shutdown", t)
            null
        }
        if (playerResult == null) {
            ok = false
            xlog("desktop: player shutdown timed out after $PLAYER_SHUTDOWN_TIMEOUT_MS ms")
        } else if (playerResult.isFailure) {
            recordFailure("player shutdown", playerResult.exceptionOrNull() ?: IllegalStateException("player shutdown"))
        }
        try {
            val downloadsResult = withTimeoutOrNull(DOWNLOADS_SHUTDOWN_TIMEOUT_MS) {
                downloads.closeAndJoin(DOWNLOADS_SHUTDOWN_TIMEOUT_MS)
            }
            if (downloadsResult == null) {
                ok = false
                xlog("desktop: downloads shutdown timed out after $DOWNLOADS_SHUTDOWN_TIMEOUT_MS ms")
            }
        } catch (t: Throwable) {
            recordFailure("downloads shutdown", t)
        }
        val session = connectSession
        if (session != null) {
            try {
                val clientClosed = withTimeoutOrNull(CONNECT_SHUTDOWN_TIMEOUT_MS) {
                    session.client.closeAndJoin(CONNECT_SHUTDOWN_TIMEOUT_MS)
                }
                if (clientClosed == null) {
                    ok = false
                    xlog("desktop: Connect client shutdown timed out after $CONNECT_SHUTDOWN_TIMEOUT_MS ms")
                }
            } catch (t: Throwable) {
                recordFailure("Connect client shutdown", t)
            }
            try {
                session.close()
            } catch (t: Throwable) {
                recordFailure("Connect session close", t)
            }
        }
        backgroundScope.cancel()
        try {
            val joined = withTimeoutOrNull(BACKGROUND_SHUTDOWN_TIMEOUT_MS) { backgroundJob.cancelAndJoin() }
            if (joined == null) {
                ok = false
                xlog("desktop: background scope shutdown timed out after $BACKGROUND_SHUTDOWN_TIMEOUT_MS ms")
            }
        } catch (t: Throwable) {
            recordFailure("background scope shutdown", t)
        }

        // 6. W3 close/drain (single owner of drain + SQLite close).
        try {
            beforePersonalizationClose()
        } catch (t: Throwable) {
            recordFailure("beforePersonalizationClose hook", t)
        }
        val drained = try {
            personalization.closeAndDrain()
        } catch (t: Throwable) {
            recordFailure("personalization close", t)
            false
        }
        if (!drained) {
            ok = false
            xlog("desktop: personalization close incomplete")
        }

        // 7. Engine (once), secrets, runtime capabilities, HTTP lease and prefs flush.
        if (engineCloseOnce.compareAndSet(false, true)) {
            try {
                engine.close()
            } catch (t: Throwable) {
                recordFailure("audio engine close", t)
            }
        }
        try {
            secrets.close()
        } catch (t: Throwable) {
            recordFailure("secrets close", t)
        }
        // Runtime-backed capabilities are no longer live after shutdown; do not keep stale Ready/Unavailable states.
        try {
            capabilities.setAll(
                listOf(
                    FeatureKey.AUDIO_ENGINE, FeatureKey.OFFLINE_DOWNLOADS, FeatureKey.CONNECT_SYNC,
                    FeatureKey.PERSONALIZATION_SYNC,
                    FeatureKey.SYSTEM_TRAY, FeatureKey.GLOBAL_HOTKEYS, FeatureKey.MEDIA_SESSION, FeatureKey.SLEEP_INHIBIT,
                ).associateWith { FeatureState.Unknown },
            )
        } catch (t: Throwable) {
            recordFailure("capabilities reset", t)
        }
        try {
            releaseHttpClient()
        } catch (t: Throwable) {
            recordFailure("releaseHttpClient", t)
        }
        val flushed = try {
            prefs.flush()
        } catch (t: Throwable) {
            recordFailure("prefs flush", t)
            false
        }
        if (!flushed) {
            ok = false
            xlog("desktop: prefs flush failed")
        }
        return ok
    }

    /**
     * Blocking shutdown for the window close handler, the JVM shutdown hook and tests that are not in a
     * coroutine. Waits at most [timeoutMs] for cleanup; returns true only when cleanup completed successfully
     * within the budget. A later call never turns a completed failure into true.
     */
    fun shutdownBlocking(timeoutMs: Long = DEFAULT_SHUTDOWN_TIMEOUT_MS): Boolean {
        beginShutdown()
        return try {
            runBlocking {
                withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) { shutdownCompletion.await() } ?: false
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (e: CancellationException) {
            false
        }
    }

    private fun isShutdownComplete(): Boolean = synchronized(shutdownLock) { shutdownComplete }

    private fun isShuttingDown(): Boolean = synchronized(shutdownLock) { shutdownStarted || shutdownComplete }

    override fun close() {
        shutdownBlocking()
    }

    companion object {
        /** Display/version string of the unified desktop slice. */
        const val APP_VERSION = "0.5.0-unified"

        /** Upper bound for waiting on `player.shutdown()` before continuing with the rest of cleanup. */
        const val PLAYER_SHUTDOWN_TIMEOUT_MS = 3_000L

        /** Fallback delay before restoring a local queue/position when the account server did not answer. */
        const val RESUME_FALLBACK_MS = 15_000L

        /** Upper bound for joining the Connect client's background coroutines during shutdown. */
        const val CONNECT_SHUTDOWN_TIMEOUT_MS = 2_500L

        /** Upper bound for cancelling downloads worker operations during shutdown. */
        const val DOWNLOADS_SHUTDOWN_TIMEOUT_MS = 2_500L

        /** Upper bound for joining the graph's own background scope during shutdown. */
        const val BACKGROUND_SHUTDOWN_TIMEOUT_MS = 2_000L

        /** Default bound for the whole blocking/suspending shutdown (player wait + engine + HTTP + prefs). */
        const val DEFAULT_SHUTDOWN_TIMEOUT_MS = 8_000L

        const val PREF_AUDIO_VOLUME = "audio.volume"
        const val PREF_AUDIO_QUALITY = "audio.quality"

        /** Default local output volume when `audio.volume` is absent/invalid (matches the Python desktop). */
        const val DEFAULT_VOLUME = 0.8f

        /**
         * Builds the graph. Performs no network requests by itself; a fresh profile never touches the Python
         * profile or any production broker/update endpoint. Connect opens a socket only when [connectConfig] (or the
         * profile's explicit opt-in) resolves to a validated broker URL.
         *
         * @param profileDir isolated profile directory; defaults to [DesktopProfile.resolveProfileDir].
         * @param audioEngineFactory engine factory, injectable for tests; defaults to the native xcore factory.
         * @param connectConfig explicit Connect configuration override (tests, smoke mode); null resolves prefs/env.
         * @param connectHttpFactory WebSocket HTTP client factory for Connect; injectable for tests.
         * @param connectSecretsFactory endpoint-scoped secret store factory for Connect; injectable for tests.
         */
        fun create(
            profileDir: Path = DesktopProfile.resolveProfileDir(),
            audioEngineFactory: () -> AudioEngine = { createAudioEngine() },
            connectConfig: DesktopConnectConfig? = null,
            connectHttpFactory: () -> HttpClient = { connectHttpClient() },
            connectSecretsFactory: (Path, String) -> DesktopSecretStore = { dir, endpointId ->
                DesktopSecretStores.connectToken(dir, endpointId)
            },
            integrationFactory: () -> DesktopIntegration = { DesktopIntegration.noop() },
            restoreResume: Boolean = true,
        ): DesktopGraph {
            // One language decision before any UI string or YouTube `hl` is produced.
            AppLanguage.refresh()

            val dir = profileDir.toAbsolutePath().normalize()
            require(!DesktopProfile.isLegacyPythonProfileDir(dir)) {
                "Refusing to use the existing Python xMusic profile directory ($dir); " +
                    "the unified desktop keeps its own xMusic-Unified profile."
            }
            runCatching { Files.createDirectories(dir) }
                .onFailure { xlog("desktop: cannot create profile directory (${it::class.simpleName})") }

            val prefs = FilePrefs(DesktopProfile.prefsFile(dir))
            val resolvedConnect = connectConfig ?: DesktopConnectConfig.resolve(prefs)
            val capabilities = CapabilityRegistry()

            // Shared OkHttp client (no disk cache) with owner reference counting; released on shutdown.
            val http = acquireHttpClient()
            var createdEngine: AudioEngine? = null
            var createdSession: DesktopConnectSession? = null
            var createdDownloads: DesktopDownloads? = null
            var createdPlayer: Player? = null
            var createdIntegration: DesktopIntegration? = null
            var createdPersonalization: DesktopPersonalizationService? = null
            try {
                // Guest-only: no JS challenge solver, no cookies, never signed in.
                val yt = InnerTube(http, prefs, jsSolver = null)

                val engineAttempt = runCatching { audioEngineFactory() }
                val engineFailure = engineAttempt.exceptionOrNull()
                val engine: AudioEngine
                val engineState: FeatureState
                if (engineFailure == null) {
                    engine = engineAttempt.getOrThrow()
                    engineState = FeatureState.Ready(engine.version)
                } else {
                    val reason = describeEngineFailure(engineFailure)
                    xlog("desktop: xcore audio engine unavailable: $reason")
                    engine = UnavailableAudioEngine(reason, engineFailure)
                    engineState = FeatureState.Unavailable(
                        ReasonCode.RUNTIME_MISSING,
                        audioEngineUnavailableMessage(reason),
                    )
                }

                createdEngine = engine
                // Durable personalization runtime (SQLite + model registry + Home session + token-owned Telemetry);
                // endpoint is configured before start so the sync pump can validate scopes as soon as it binds.
                val personalization = DesktopPersonalizationService(
                    profileDir = dir,
                    prefs = prefs,
                    connectProvider = { createdSession?.client },
                )
                createdPersonalization = personalization
                if (resolvedConnect is DesktopConnectConfig.Configured) {
                    personalization.configureEndpoint(resolvedConnect.endpointId)
                }
                personalization.start()

                // Durable offline downloads under <profile>/downloads; playback uses the same xcore engine path.
                val downloads = DesktopDownloads.create(
                    profileDir = dir,
                    yt = yt,
                    http = http,
                    qualityProvider = { createdPlayer?.quality ?: Quality.AUTO },
                    toast = { message -> createdPlayer?.showToast(message) },
                )
                createdDownloads = downloads

                val player = Player(yt, http, engine).also { p ->
                    // Offload/RTC and sign-in callbacks stay unwired; Connect is attached below when explicitly opted in.
                    p.downloads = downloads
                    p.quality = prefs.get(PREF_AUDIO_QUALITY)
                        ?.trim()
                        ?.let { runCatching { Quality.valueOf(it) }.getOrNull() }
                        ?: Quality.AUTO
                    val restoredVolume = prefs.get(PREF_AUDIO_VOLUME)
                        ?.trim()
                        ?.toFloatOrNull()
                        ?.takeIf { it.isFinite() }
                        ?.coerceIn(0f, 1f)
                        ?: DEFAULT_VOLUME
                    p.restoreVolume(restoredVolume)
                    // Persist later user changes through the same atomic prefs file.
                    p.onVolumeChanged = { v -> prefs.put(PREF_AUDIO_VOLUME, v.toString()) }
                    p.onQualityChanged = { q -> prefs.put(PREF_AUDIO_QUALITY, q.name) }
                    createdPlayer = p
                }
                // Bind the current tracker and every rotated boundary tracker to the player.
                personalization.bindTracker { tracker -> createdPlayer?.attachChoiceTracker(tracker) }

                // Production passes DesktopIntegration.forCurrentOs(); tests/smoke default to honest no-ops.
                val integration = integrationFactory()
                createdIntegration = integration

                // Advertised playback capability follows the real engine (updated on device errors/recovery).
                val capsPlayback = AtomicBoolean(engine !is UnavailableAudioEngine)
                if (resolvedConnect is DesktopConnectConfig.Configured) {
                    createdSession = createDesktopConnectSession(
                        config = resolvedConnect,
                        profileDir = dir,
                        prefs = prefs,
                        version = APP_VERSION,
                        capsProvider = { desktopDeviceCaps(capsPlayback.get()) },
                        attach = { client ->
                            player.attachConnect(client)
                            personalization.attachSession(client)
                        },
                        httpFactory = connectHttpFactory,
                        secretsFactory = connectSecretsFactory,
                    )
                }
                val session = createdSession
                val secrets: DesktopSecretStore = session?.secrets ?: InMemorySecretStore()
                val connectState = connectCapabilityState(resolvedConnect, session?.client?.ui?.value, session?.isPersistent == true)
                val downloadsState = downloadsCapabilityState(
                    init = downloads.initState.value,
                    engineUnavailableReason = (engine as? UnavailableAudioEngine)?.reason,
                    deviceErrorCode = null,
                )
                val personalizationState = personalizationSyncStateFor(
                    personalization.status.value,
                    session?.client?.ui?.value,
                )
                capabilities.setAll(
                    desktopCapabilities(engineState, integration, connectState, downloadsState, personalizationState),
                )

                return DesktopGraph(
                    profileDir = dir,
                    prefs = prefs,
                    secrets = secrets,
                    capabilities = capabilities,
                    engine = engine,
                    engineFailure = engineFailure,
                    http = http,
                    yt = yt,
                    personalization = personalization,
                    player = player,
                    integration = integration,
                    downloads = downloads,
                    connectConfig = resolvedConnect,
                    connect = session?.client,
                    connectSession = session,
                    capsPlayback = capsPlayback,
                    resumeEnabled = restoreResume,
                )
            } catch (t: Throwable) {
                // Same ownership ordering as normal shutdown: close integration, stop sync, shut down player,
                // downloads, Connect session, drain personalization, close engine once, release HTTP lease.
                runCatching {
                    runBlocking(Dispatchers.IO) {
                        withContext(NonCancellable) {
                            val integration = createdIntegration
                            if (integration != null) {
                                runCatching { integration.close() }
                                val smtc = integration.mediaSession as? WindowsSmtcBridge
                                if (smtc != null && !smtc.teardownComplete) {
                                    xlog("desktop: media session teardown incomplete")
                                }
                            }
                            val personalization = createdPersonalization
                            if (personalization != null) runCatching { personalization.stopSync() }
                            val player = createdPlayer
                            if (player != null) {
                                runCatching {
                                    withTimeoutOrNull(PLAYER_SHUTDOWN_TIMEOUT_MS) { runCatching { player.shutdown() } }
                                }
                            }
                            val downloads = createdDownloads
                            if (downloads != null) {
                                runCatching {
                                    withTimeoutOrNull(DOWNLOADS_SHUTDOWN_TIMEOUT_MS) {
                                        downloads.closeAndJoin(DOWNLOADS_SHUTDOWN_TIMEOUT_MS)
                                    }
                                }
                            }
                            val session = createdSession
                            if (session != null) {
                                runCatching {
                                    withTimeoutOrNull(CONNECT_SHUTDOWN_TIMEOUT_MS) {
                                        session.client.closeAndJoin(CONNECT_SHUTDOWN_TIMEOUT_MS)
                                    }
                                }
                                runCatching { session.close() }
                            }
                            if (personalization != null) {
                                runCatching { personalization.closeAndDrain() }
                            }
                            val engine = createdEngine
                            if (engine != null) runCatching { engine.close() }
                        }
                    }
                }
                runCatching { releaseHttpClient() }
                throw t
            }
        }

        /** Honest capability states of the desktop slice; everything not wired stays unavailable with a reason. */
        fun desktopCapabilities(
            engineState: FeatureState,
            integration: DesktopIntegration = DesktopIntegration.noop(),
            connectState: FeatureState = connectCapabilityState(DesktopConnectConfig.Disabled, null, false),
            downloadsState: FeatureState = FeatureState.Unavailable(
                ReasonCode.NOT_IMPLEMENTED,
                if (Lang.isRu) "Загрузки недоступны в этом режиме" else "Downloads are not available in this mode",
            ),
            personalizationState: FeatureState = personalizationSyncState(historyEnabled = true, connectUi = null),
        ): Map<FeatureKey, FeatureState> {
            val ru = Lang.isRu
            fun msg(ruText: String, enText: String) = if (ru) ruText else enText
            fun unavailable(reason: ReasonCode, ruText: String, enText: String) =
                FeatureState.Unavailable(reason, msg(ruText, enText))

            val states = LinkedHashMap<FeatureKey, FeatureState>()
            states[FeatureKey.AUDIO_ENGINE] = engineState
            states[FeatureKey.AUDIO_FEATURES] = unavailable(
                ReasonCode.ADAPTER_NOT_WIRED,
                "Анализ аудиопризнаков пока недоступен на компьютере",
                "Audio feature analysis is not available on desktop yet",
            )
            states[FeatureKey.EQUALIZER] = unavailable(
                ReasonCode.NOT_IMPLEMENTED,
                "Обработка звука эквалайзером пока в разработке",
                "Equalizer audio processing is still in development",
            )
            states[FeatureKey.FOCUS_LOCAL] = unavailable(
                ReasonCode.ADAPTER_NOT_WIRED,
                "Режим Focus на компьютере пока недоступен",
                "On-device Focus mode is not available on desktop yet",
            )
            states[FeatureKey.FOCUS_NPU] = unavailable(
                ReasonCode.ADAPTER_NOT_WIRED,
                "Ускорение NPU пока недоступно на компьютере",
                "NPU acceleration is not available on desktop yet",
            )
            states[FeatureKey.FOCUS_GPU] = unavailable(
                ReasonCode.ADAPTER_NOT_WIRED,
                "Ускорение GPU пока недоступно на компьютере",
                "GPU acceleration is not available on desktop yet",
            )
            states[FeatureKey.FOCUS_HOST] = unavailable(
                ReasonCode.NOT_IMPLEMENTED,
                "Роль хоста Фокуса пока недоступна на компьютере",
                "Focus host mode is not available on desktop yet",
            )
            states[FeatureKey.AUDIO_MOOD] = unavailable(
                ReasonCode.ADAPTER_NOT_WIRED,
                "Определение настроения по звуку пока недоступно на компьютере",
                "Live audio mood detection is not available on desktop yet",
            )
            states[FeatureKey.PERSONALIZATION_SYNC] = personalizationState
            states[FeatureKey.CONNECT_SYNC] = connectState
            states[FeatureKey.YOUTUBE_SIGN_IN] = unavailable(
                ReasonCode.ADAPTER_NOT_WIRED,
                "Вход в YouTube Music пока недоступен — каталог и поиск работают без аккаунта",
                "YouTube Music sign-in is not available yet — catalog and search work without an account",
            )
            states[FeatureKey.OFFLINE_DOWNLOADS] = downloadsState
            states[FeatureKey.TRACK_VIDEO] = unavailable(
                ReasonCode.NOT_IMPLEMENTED,
                "Видеоклипы треков пока недоступны на компьютере",
                "Track music videos are not available on desktop yet",
            )
            states[FeatureKey.SUBTITLE_TRANSLATION] = unavailable(
                ReasonCode.NOT_IMPLEMENTED,
                "Перевод субтитров на устройстве пока недоступен на компьютере",
                "On-device subtitle translation is not available on desktop yet",
            )
            states[FeatureKey.UPDATES] = unavailable(
                ReasonCode.NOT_IMPLEMENTED,
                "Автоматические обновления пока недоступны в этой версии",
                "Automatic updates are not available in this build yet",
            )
            states[FeatureKey.WIDGETS] = unavailable(
                ReasonCode.NOT_IMPLEMENTED,
                "Виджеты рабочего стола пока недоступны",
                "Desktop widgets are not available yet",
            )
            // SYSTEM_TRAY, GLOBAL_HOTKEYS, MEDIA_SESSION, SLEEP_INHIBIT come from the bridges' real support flags.
            states.putAll(integration.capabilityStates())
            // Defensive: every known key gets an explicit honest state (none should stay Unknown).
            for (key in FeatureKey.entries) {
                if (key !in states) {
                    states[key] = unavailable(
                        ReasonCode.NOT_IMPLEMENTED,
                        "Функция пока недоступна в этой версии",
                        "This feature is not available in this build yet",
                    )
                }
            }
            return states
        }

        /**
         * Honest OFFLINE_DOWNLOADS state: Probing during storage initialization, Unavailable(IO_ERROR) if the
         * storage cannot be prepared, Unavailable(RUNTIME_MISSING/HARDWARE_MISSING) when the xcore engine or output
         * device cannot play, and Ready("Local WebM/Opus") only when both storage and playback are real.
         */
        fun downloadsCapabilityState(
            init: DownloadsInitState,
            engineUnavailableReason: String?,
            deviceErrorCode: Int?,
        ): FeatureState {
            val ru = Lang.isRu
            return when {
                init == DownloadsInitState.LOADING -> FeatureState.Probing
                init == DownloadsInitState.FAILED -> FeatureState.Unavailable(
                    ReasonCode.IO_ERROR,
                    if (ru) "Не удалось подготовить хранилище загрузок"
                    else "Download storage could not be initialized",
                )
                engineUnavailableReason != null -> FeatureState.Unavailable(
                    ReasonCode.RUNTIME_MISSING,
                    audioEngineUnavailableMessage(engineUnavailableReason),
                )
                deviceErrorCode != null -> FeatureState.Unavailable(
                    ReasonCode.HARDWARE_MISSING,
                    audioEngineDeviceErrorMessage(deviceErrorCode),
                )
                else -> FeatureState.Ready("Local WebM/Opus")
            }
        }

        /** Localized "audio engine unavailable" text used both for the capability message and the UI banner. */
        fun audioEngineUnavailableMessage(reason: String): String =
            if (Lang.isRu) "Аудиоядро xcore недоступно: $reason"
            else "xcore audio engine unavailable: $reason"

        /** Localized reason for an output-device failure reported by xcore at play/start time. */
        fun audioEngineDeviceErrorMessage(code: Int): String =
            if (Lang.isRu) "Устройство вывода звука недоступно (код $code)"
            else "Audio output device unavailable (code $code)"

        private fun describeEngineFailure(error: Throwable): String {
            val root = generateSequence(error) { it.cause }.last()
            val name = root::class.simpleName ?: "Error"
            val detail = root.message
                ?.lineSequence()
                ?.firstOrNull { it.isNotBlank() }
                ?.trim()
                ?.take(240)
            return if (detail.isNullOrEmpty()) name else "$name: $detail"
        }
    }
}

/**
 * Periodic auto-save loop for the resume record. The task body runs as one non-cancellable unit so a shutdown
 * cancel/join waits for an in-flight save to finish before the final serial save runs; the next delay observes
 * cancellation and ends the loop.
 */
internal suspend fun runResumeSaveLoop(
    delayMs: Long,
    beforeSave: suspend () -> Unit = {},
    save: suspend () -> Unit,
) {
    while (currentCoroutineContext().isActive) {
        delay(delayMs)
        withContext(NonCancellable) {
            try {
                beforeSave()
                save()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                xlog("desktop: periodic resume save failed (${t::class.simpleName})")
            }
        }
    }
}

/**
 * Bounded fallback for an initially linked Connect session: waits until the first welcome resolves (ready) or the
 * session unlinks. Only a genuine timeout while still linked and not ready invokes [restore] with
 * `linkedAtStart = true`; a ready (even empty) welcome ends this attempt without a local restore.
 */
internal suspend fun awaitLinkedResumeFallback(
    connectUi: StateFlow<ConnectUi>,
    timeoutMs: Long,
    restore: suspend (linkedAtStart: Boolean) -> Unit,
): Boolean {
    val resolved = withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) {
        connectUi.first { it.ready || !it.linked }
    }
    if (resolved != null) return false
    val current = connectUi.value
    if (current.linked && !current.ready) {
        restore(true)
        return true
    }
    return false
}

/**
 * System-only context for personalization decisions on desktop: local time/date/season from the OS clock and
 * timezone. Device sensors (pose/light/motion/charging/DND) are unknown — we never fabricate sensor data.
 */
internal fun desktopContextSnapshot(
    nowUtcMs: Long = Platform.nowMs(),
    tzOffsetMin: Int = TimeZone.getDefault().getOffset(nowUtcMs) / 60_000,
): ContextSnapshot {
    val cal = localCalendarOf(nowUtcMs, tzOffsetMin)
    return ContextSnapshot(
        snapshotId = ChoiceTracker.newId("snap"),
        capturedUtcMs = nowUtcMs,
        tzOffsetMin = tzOffsetMin,
        localDate = cal.localDate,
        localHour = cal.localHour,
        localMinute = cal.localMinute,
        dayOfWeek = cal.dayOfWeek,
        isWeekend = cal.isWeekend,
        month = cal.month,
        season = cal.season,
    )
}

/**
 * Honest `PERSONALIZATION_SYNC` state. Compatibility overload delegates to the full overload with
 * `persistent = true, bound = true, pending = false`.
 */
fun personalizationSyncState(historyEnabled: Boolean, connectUi: ConnectUi?): FeatureState =
    personalizationSyncState(historyEnabled, connectUi, persistent = true, bound = true, pending = false)

/**
 * Honest `PERSONALIZATION_SYNC` state for the desktop slice:
 * - durable storage failed -> `Unavailable(IO_ERROR)`;
 * - history turned off -> `Unavailable(DISABLED_BY_USER)`;
 * - Connect unlinked -> `Unavailable(SIGN_IN_REQUIRED)`;
 * - linked but offline, unbound, active server retry or cleanup pending -> `Unavailable(SERVICE_UNAVAILABLE)`;
 * - only then `Ready("Connect CRDT")` for a persistent, healthy store.
 */
fun personalizationSyncState(
    historyEnabled: Boolean,
    connectUi: ConnectUi?,
    persistent: Boolean,
    bound: Boolean,
    pending: Boolean,
): FeatureState = when {
    !persistent -> FeatureState.Unavailable(
        ReasonCode.IO_ERROR,
        tr("Хранилище истории недоступно", "History storage unavailable"),
    )
    !historyEnabled -> FeatureState.Unavailable(
        ReasonCode.DISABLED_BY_USER,
        tr("История рекомендаций выключена", "Recommendation history is off"),
    )
    connectUi?.linked != true -> FeatureState.Unavailable(
        ReasonCode.SIGN_IN_REQUIRED,
        tr(
            "Привяжите устройство к Connect для синхронизации рекомендаций",
            "Pair this device with Connect to sync recommendations",
        ),
    )
    connectUi.ready != true || !bound || pending -> FeatureState.Unavailable(
        ReasonCode.SERVICE_UNAVAILABLE,
        tr(
            "Синхронизация рекомендаций ждёт сервер Connect",
            "Recommendation sync is waiting for the Connect server",
        ),
    )
    else -> FeatureState.Ready("Connect CRDT")
}

/** Maps committed W3 history status + live Connect UI to the honest PERSONALIZATION_SYNC capability state. */
internal fun personalizationSyncStateFor(status: DesktopHistoryStatus, connectUi: ConnectUi?): FeatureState =
    personalizationSyncState(
        historyEnabled = status.enabled,
        connectUi = connectUi,
        persistent = status.persistent && !status.failed,
        bound = status.bound && !status.failed,
        pending = status.pending || status.cleanupPending,
    )
