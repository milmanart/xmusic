package win.milmanart.xmusic.desktop

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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
import win.milmanart.xmusic.releaseHttpClient
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.personalization.ChoiceTracker
import win.milmanart.xmusic.personalization.ContextSnapshot
import win.milmanart.xmusic.personalization.localCalendarOf
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.xlog
import java.nio.file.Files
import java.nio.file.Path
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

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
 *    in-memory fallback), model registry, `ChoiceTracker`, `HomeSessionCoordinator` and local-only `Telemetry`
 *    installed before the player exists; `DesktopDownloads` under `<profile>/downloads` and `Player(yt, http,
 *    engine)` with persisted quality/volume and the tracker attached; downloads are wired to the player.
 *    Offload/RTC, sign-in and update callbacks stay unwired; uploads only happen when opt-in Connect is ready.
 * 6. Opt-in Connect (`DesktopConnectConfig`): only when the profile explicitly configures a validated broker URL is
 *    a Connect session (separate WebSocket client + endpoint-scoped DPAPI secret store) created, attached to the
 *    player and started. A fresh profile keeps `connect = null` and opens no broker connection.
 * 7. `DesktopIntegration` from `integrationFactory` (no-op by default/tests/smoke; production passes real OS
 *    adapters) with sleep inhibition bound to actual local playback.
 * 8. Honest [CapabilityRegistry] states for every [FeatureKey] of the desktop slice, with `AUDIO_ENGINE`,
 *    `OFFLINE_DOWNLOADS`, `CONNECT_SYNC`, `PERSONALIZATION_SYNC` and OS integration keys following live runtime
 *    state.
 *
 * [shutdown] is deterministic, bounded, idempotent and thread-safe; [shutdownBlocking] is the wrapper for
 * non-suspending callers (window close, tray Quit, JVM shutdown hook).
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
    /** Choice tracker writing into [personalization]; attached to [player]. */
    val choiceTracker: ChoiceTracker,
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

    private val shutdownLock = Any()
    private var shutdownStarted = false
    private var shutdownComplete = false
    private val engineCloseOnce = AtomicBoolean(false)
    @Volatile private var deviceErrorCode: Int? = null
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var connectObserver: Job? = null
    private var downloadsObserver: Job? = null
    private var sleepObserver: Job? = null
    private var mediaSessionObserver: Job? = null
    private var resumeSaveJob: Job? = null
    private val sleepHeld = AtomicBoolean(false)
    private val powerEventsStarted = AtomicBoolean(false)

    init {
        player.onAudioDeviceError = { code -> onAudioDeviceError(code) }
        // Bind the opt-in Connect client to personalization (remote prefs.state + periodic prefs/analytics loops)
        // and open the first Home recommendation session off the UI thread.
        runCatching { personalization.attachConnect(connect) }
            .onFailure { xlog("desktop: personalization Connect attach failed (${it::class.simpleName})") }
        runCatching { personalization.onHomeForeground() }
        // Auto-save the queue/position (paused) every 30 s, and restore a fresh local save on start unless an
        // opt-in Connect session is linked (then the server resume wins; local save is a bounded fallback).
        if (resumeEnabled) {
            resumeSaveJob = backgroundScope.launch {
                while (true) {
                    delay(DesktopResume.AUTO_SAVE_INTERVAL_MS)
                    runCatching { DesktopResume.saveCurrent(prefs, player) }
                }
            }
            val linked = connect?.ui?.value?.linked == true
            if (!linked) {
                runCatching { DesktopResume.restoreIfIdle(prefs, player) }
            } else {
                backgroundScope.launch {
                    delay(RESUME_FALLBACK_MS)
                    if (player.ui.value.current == null) {
                        runCatching { DesktopResume.restoreIfIdle(prefs, player) }
                    }
                }
            }
        }
        // OFFLINE_DOWNLOADS follows storage initialization and real playback availability.
        downloadsObserver = backgroundScope.launch {
            downloads.initState.collect {
                runCatching { capabilities.set(FeatureKey.OFFLINE_DOWNLOADS, currentDownloadsState()) }
            }
        }
        // Sleep inhibitor: acquired only while local audio really plays; released on pause/error/takeover/shutdown.
        if (integration.sleepInhibitor.isSupported) {
            val connectUiFlow = connect?.ui ?: MutableStateFlow(ConnectUi())
            sleepObserver = backgroundScope.launch {
                combine(player.ui, connectUiFlow) { ui, connectUi -> shouldInhibitSleep(ui, connectUi.remoteActive) }
                    .distinctUntilChanged()
                    .collect { want ->
                        if (synchronized(shutdownLock) { shutdownStarted || shutdownComplete }) return@collect
                        if (want) {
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
        val c = connect
        if (c != null) {
            // Keep CONNECT_SYNC honest while the broker connects, drops, reconnects or the user signs out.
            connectObserver = backgroundScope.launch {
                c.ui.collect { ui ->
                    runCatching {
                        capabilities.set(
                            FeatureKey.CONNECT_SYNC,
                            connectCapabilityState(connectConfig, ui, connectPersistent),
                        )
                        capabilities.set(
                            FeatureKey.PERSONALIZATION_SYNC,
                            personalizationSyncState(personalization.historyEnabled(), ui),
                        )
                    }
                }
            }
        }
        // OS media session (SMTC / Now Playing / MPRIS): media buttons drive the player; the current track + timeline
        // are pushed to the OS and the session is cleared when nothing is loaded.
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
            if (!bound) xlog("desktop: media session button binding did not start")
            mediaSessionObserver = backgroundScope.launch {
                combine(player.ui, player.progress) { ui, pr -> mediaSessionState(ui, pr) }
                    .distinctUntilChanged()
                    .collect { state ->
                        if (synchronized(shutdownLock) { shutdownStarted || shutdownComplete }) return@collect
                        runCatching {
                            if (state == null) integration.mediaSession.clear() else integration.mediaSession.update(state)
                        }.onFailure { xlog("desktop: media session update failed (${it::class.simpleName})") }
                    }
            }
        }
        // Suspend/resume: pause local playback and drop sleep inhibition on suspend; refresh network/Connect and retry
        // a failed audio output on resume. Never forces paused playback to start.
        if (integration.powerEvents.isSupported) {
            val started = runCatching {
                integration.powerEvents.start(
                    onSuspend = { runCatching { onPowerSuspend() } },
                    onResume = { runCatching { onPowerResume() } },
                )
            }.getOrDefault(false)
            if (started) {
                powerEventsStarted.set(true)
            } else {
                xlog("desktop: power event monitor did not start")
            }
        }
    }

    /** Suspend handler: pauses only local playback (never sends a remote pause) and releases the sleep inhibitor. */
    private fun onPowerSuspend() {
        if (synchronized(shutdownLock) { shutdownStarted || shutdownComplete }) return
        runCatching { player.pauseLocal() }
            .onFailure { xlog("desktop: pause on suspend failed (${it::class.simpleName})") }
        if (sleepHeld.compareAndSet(true, false)) {
            runCatching { integration.sleepInhibitor.release() }
                .onFailure { xlog("desktop: sleep release on suspend failed (${it::class.simpleName})") }
        }
    }

    /** Resume handler: foreground refresh (network/Connect) plus an output retry when the device had failed. */
    private fun onPowerResume() {
        if (synchronized(shutdownLock) { shutdownStarted || shutdownComplete }) return
        onForeground()
        if (player.ui.value.audioDeviceError != null) {
            runCatching { player.retryAudioDevice() }
                .onFailure { xlog("desktop: audio device retry on resume failed (${it::class.simpleName})") }
        }
    }

    /** True while the OS power-event monitor was started by this graph (diagnostics/tests). */
    internal val powerEventsActive: Boolean get() = powerEventsStarted.get() && !isShutdownComplete()

    private fun onAudioDeviceError(code: Int?) {
        if (synchronized(shutdownLock) { shutdownStarted || shutdownComplete }) return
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
        val personalizationState = personalizationSyncState(personalization.historyEnabled(), connect?.ui?.value)
        capabilities.setAll(desktopCapabilities(engineState, integration, connectState, currentDownloadsState(), personalizationState))
    }

    /** Re-publishes OS integration capability states after a tray/hotkey adapter was installed or removed. */
    fun refreshIntegrationCapabilities() {
        if (isShutdownComplete()) return
        runCatching { capabilities.setAll(integration.capabilityStates()) }
    }

    /** Re-publishes `PERSONALIZATION_SYNC` after the history switch was toggled in Settings. */
    fun refreshPersonalizationCapability() {
        if (isShutdownComplete()) return
        runCatching {
            capabilities.set(
                FeatureKey.PERSONALIZATION_SYNC,
                personalizationSyncState(personalization.historyEnabled(), connect?.ui?.value),
            )
        }
    }

    /**
     * Called when the app window becomes foreground again: drops stale preloads on network changes and lets an
     * opt-in Connect session probe its socket/reconnect. Never forces paused playback to start.
     */
    fun onForeground() {
        if (isShutdownComplete()) return
        runCatching { player.onNetworkChanged() }
        runCatching { connect?.onForeground() }
    }

    /** Human-readable (technical) reason when the native engine is unavailable; null when it is real. */
    val audioEngineUnavailableReason: String? get() = (engine as? UnavailableAudioEngine)?.reason

    /** Version string of the active engine, or `"unavailable"` for [UnavailableAudioEngine]. */
    val xcoreVersion: String get() = engine.version

    /**
     * Deterministic shutdown: stops the player (`player.shutdown()`, bounded by [PLAYER_SHUTDOWN_TIMEOUT_MS]),
     * closes the OS integration bridges, closes this graph's audio engine exactly once, clears the session
     * secret store, marks `AUDIO_ENGINE` as `Unknown`, releases this graph's reference to the shared HTTP
     * client/OkHttp dispatcher/pool and flushes prefs.
     *
     * The cleanup itself runs in a [NonCancellable] background job from the first caller only, so cancelling a
     * caller or hitting [timeoutMs] never leaves the engine or OkHttp threads behind and never blocks the caller
     * past its budget. Concurrent callers wait (bounded by [timeoutMs]) for the cleanup to finish; later calls
     * return immediately. Calling it twice is safe.
     */
    suspend fun shutdown(timeoutMs: Long = DEFAULT_SHUTDOWN_TIMEOUT_MS) {
        val owner = synchronized(shutdownLock) {
            when {
                shutdownComplete -> return
                shutdownStarted -> false
                else -> {
                    shutdownStarted = true
                    true
                }
            }
        }
        if (!owner) {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) {
                while (!isShutdownComplete()) delay(10)
            }
            return
        }
        val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                withContext(NonCancellable) { runCleanup() }
            } finally {
                synchronized(shutdownLock) {
                    shutdownComplete = true
                    shutdownStarted = false
                }
            }
        }
        try {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) { cleanup.join() }
        } catch (e: CancellationException) {
            // Cleanup is owned by its own job and continues to completion.
            throw e
        }
    }

    private suspend fun runCleanup() {
        resumeSaveJob?.cancel()
        resumeSaveJob = null
        if (resumeEnabled) runCatching { DesktopResume.saveCurrent(prefs, player) }
        val playerResult = withTimeoutOrNull(PLAYER_SHUTDOWN_TIMEOUT_MS) {
            runCatching { player.shutdown() }
        }
        if (playerResult == null) {
            xlog("desktop: player shutdown timed out after $PLAYER_SHUTDOWN_TIMEOUT_MS ms")
        } else if (playerResult.isFailure) {
            xlog("desktop: player shutdown failed (${playerResult.exceptionOrNull()?.let { it::class.simpleName }})")
        }

        // Player streams are closed; cancel queued downloads/transfers and wait (bounded) for their cleanup.
        runCatching { withTimeoutOrNull(DOWNLOADS_SHUTDOWN_TIMEOUT_MS) { downloads.closeAndJoin(DOWNLOADS_SHUTDOWN_TIMEOUT_MS) } }
            .onFailure { xlog("desktop: downloads shutdown failed (${it::class.simpleName})") }
        downloadsObserver?.cancel()
        downloadsObserver = null

        // Stop capability observation, then close the opt-in Connect session (bounded wait for its coroutines).
        connectObserver?.cancel()
        connectObserver = null
        val session = connectSession
        if (session != null) {
            runCatching { withTimeoutOrNull(CONNECT_SHUTDOWN_TIMEOUT_MS) { session.client.closeAndJoin(CONNECT_SHUTDOWN_TIMEOUT_MS) } }
            runCatching { session.close() }
                .onFailure { xlog("desktop: Connect session close failed (${it::class.simpleName})") }
        }
        backgroundScope.cancel()

        // Flush telemetry, stop personalization loops and close the durable SQLite store.
        runCatching { personalization.close() }
            .onFailure { xlog("desktop: personalization close failed (${it::class.simpleName})") }

        // Release any held sleep inhibition before closing the native bridge (which also joins its thread).
        sleepObserver?.cancel()
        sleepObserver = null
        mediaSessionObserver?.cancel()
        mediaSessionObserver = null
        if (sleepHeld.getAndSet(false)) runCatching { integration.sleepInhibitor.release() }
        powerEventsStarted.set(false)

        runCatching { integration.close() }
            .onFailure { xlog("desktop: integration close failed (${it::class.simpleName})") }

        if (engineCloseOnce.compareAndSet(false, true)) {
            runCatching { engine.close() }
                .onFailure { xlog("desktop: audio engine close failed (${it::class.simpleName})") }
        }

        // Closes the store's session state: RAM-only values are wiped; a persistent (DPAPI) store keeps its
        // encrypted credential on disk until explicit sign-out calls clear().
        runCatching { secrets.close() }

        // Runtime-backed capabilities are no longer live after shutdown; do not keep stale Ready/Unavailable states.
        runCatching {
            capabilities.setAll(
                listOf(
                    FeatureKey.AUDIO_ENGINE, FeatureKey.OFFLINE_DOWNLOADS, FeatureKey.CONNECT_SYNC,
                    FeatureKey.PERSONALIZATION_SYNC,
                    FeatureKey.SYSTEM_TRAY, FeatureKey.GLOBAL_HOTKEYS, FeatureKey.MEDIA_SESSION, FeatureKey.SLEEP_INHIBIT,
                ).associateWith { FeatureState.Unknown },
            )
        }

        // Releases this graph's HTTP client reference; a successor graph keeps the shared client alive.
        runCatching { releaseHttpClient() }
            .onFailure { xlog("desktop: releaseHttpClient failed (${it::class.simpleName})") }

        runCatching { prefs.flush() }
            .onFailure { xlog("desktop: prefs flush failed (${it::class.simpleName})") }
    }

    /**
     * Blocking shutdown for the window close handler, the JVM shutdown hook and tests that are not in a
     * coroutine. Waits at most [timeoutMs] for [shutdown] to finish; returns true when shutdown is complete.
     */
    fun shutdownBlocking(timeoutMs: Long = DEFAULT_SHUTDOWN_TIMEOUT_MS): Boolean {
        if (isShutdownComplete()) return true
        return runBlocking {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) {
                shutdown(timeoutMs)
                isShutdownComplete()
            } ?: isShutdownComplete()
        }
    }

    private fun isShutdownComplete(): Boolean = synchronized(shutdownLock) { shutdownComplete }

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

        /** Default bound for the whole blocking/suspending shutdown (player wait + engine + HTTP + prefs). */
        const val DEFAULT_SHUTDOWN_TIMEOUT_MS = 8_000L

        const val PREF_AUDIO_VOLUME = "audio.volume"
        const val PREF_AUDIO_QUALITY = "audio.quality"

        /** Default local output volume when `audio.volume` is absent or invalid (matches the Python desktop). */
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
                // Durable personalization runtime (SQLite + model registry + Home session + local Telemetry); its
                // Telemetry is installed before the player exists so playback events are recorded from the first tick.
                val personalization = DesktopPersonalizationService(
                    profileDir = dir,
                    prefs = prefs,
                    connectProvider = { createdSession?.client },
                )
                createdPersonalization = personalization
                personalization.start()
                val tracker = personalization.choiceTracker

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
                    p.attachChoiceTracker(tracker)
                    createdPlayer = p
                }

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
                        attach = { client -> player.attachConnect(client) },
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
                val personalizationState = personalizationSyncState(
                    personalization.historyEnabled(),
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
                    choiceTracker = tracker,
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
                // Stop the player ticker before closing its engine, then release downloads, Connect, native
                // integration threads (sleep inhibitor worker) and the shared HTTP client reference.
                // runCatching: an interrupted caller must not skip the remaining cleanup below.
                runCatching {
                    runBlocking {
                        withTimeoutOrNull(PLAYER_SHUTDOWN_TIMEOUT_MS) { runCatching { createdPlayer?.shutdown() } }
                    }
                }
                runCatching { createdSession?.close() }
                runCatching { createdDownloads?.close() }
                runCatching { createdPersonalization?.close() }
                runCatching { createdIntegration?.close() }
                runCatching { createdEngine?.close() }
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
 * Honest `PERSONALIZATION_SYNC` state, mirroring the Android host: unavailable when the owner turned history off,
 * Ready("Connect CRDT") while the opt-in Connect session is ready, waiting for the server when linked but not ready,
 * and sign-in required otherwise (fresh desktop profile, Connect not configured or not paired yet).
 */
fun personalizationSyncState(historyEnabled: Boolean, connectUi: ConnectUi?): FeatureState = when {
    !historyEnabled -> FeatureState.Unavailable(
        ReasonCode.DISABLED_BY_USER,
        if (Lang.isRu) "История рекомендаций выключена" else "Recommendation history is off",
    )
    connectUi?.ready == true -> FeatureState.Ready("Connect CRDT")
    connectUi?.linked == true -> FeatureState.Unavailable(
        ReasonCode.SERVICE_UNAVAILABLE,
        if (Lang.isRu) "Синхронизация рекомендаций ждёт сервер Connect"
        else "Recommendation sync is waiting for the Connect server",
    )
    else -> FeatureState.Unavailable(
        ReasonCode.SIGN_IN_REQUIRED,
        if (Lang.isRu) "Привяжите устройство к Connect для синхронизации рекомендаций"
        else "Pair this device with Connect to sync recommendations",
    )
}
