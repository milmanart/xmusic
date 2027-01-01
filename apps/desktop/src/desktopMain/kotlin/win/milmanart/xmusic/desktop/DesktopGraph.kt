package win.milmanart.xmusic.desktop

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import win.milmanart.xmusic.AppLanguage
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.noRedirectHttpClient
import win.milmanart.xmusic.acquireHttpClient
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.DecoderCapabilitySnapshot
import win.milmanart.xmusic.audio.WEBM_OPUS
import win.milmanart.xmusic.audio.createAudioEngine
import win.milmanart.xmusic.audio.isNativeDecoderEngine
import win.milmanart.xmusic.audio.probeDesktopDecoderCapability
import win.milmanart.xmusic.capability.CapabilityRegistry
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.connect.connectHttpClient
import win.milmanart.xmusic.desktop.discord.DesktopDiscordAvailability
import win.milmanart.xmusic.desktop.discord.DesktopDiscordController
import win.milmanart.xmusic.desktop.discord.DesktopDiscordService
import win.milmanart.xmusic.desktop.discord.DesktopDiscordServiceEnv
import win.milmanart.xmusic.desktop.discord.DiscordPlaybackSnapshot
import win.milmanart.xmusic.desktop.discord.NoopDesktopDiscordService
import win.milmanart.xmusic.innertube.AudioFormat
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.JsChallengeSolver
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.StreamSupport
import win.milmanart.xmusic.innertube.TrackArtist
import win.milmanart.xmusic.ml.DesktopFocusModelCatalog
import win.milmanart.xmusic.ml.UnwiredWindowsDirectMlBridge
import win.milmanart.xmusic.ml.WindowsDirectMlBridge
import win.milmanart.xmusic.offload.OffloadClient
import win.milmanart.xmusic.personalization.ChoiceTracker
import win.milmanart.xmusic.personalization.ContextSnapshot
import win.milmanart.xmusic.personalization.localCalendarOf
import win.milmanart.xmusic.player.FolderState
import win.milmanart.xmusic.player.FolderStatus
import win.milmanart.xmusic.player.HostDeviceKind
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.releaseHttpClient
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.ui.DesktopVideoRuntime
import win.milmanart.xmusic.ui.canGoNext
import win.milmanart.xmusic.xlog
import win.milmanart.xmusic.desktop.update.UpdateInstalledTarget
import win.milmanart.xmusic.desktop.update.UpdateRuntime
import java.nio.file.Files
import java.nio.file.Path
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

/** Coherent, sanitized music-folder state published only after persistence/scanning settles. */
internal data class DesktopFolderSnapshot(
    val folder: FolderState = FolderState(),
    val sessionOnly: Boolean = false,
    val notice: String? = null,
    val blocked: Boolean = false,
    val generation: Long = 0L,
)

private const val RESUME_RECORD_KEY = "resume.record.v1"
private val resumeArtworkJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/** Removes remote artwork URLs from a pending downloads-context local resume record before it is restored. */
private fun scrubDownloadsArtworkFromPendingResume(prefs: FilePrefs) {
    val raw = runCatching { prefs.get(RESUME_RECORD_KEY) }.getOrNull() ?: return
    val root = runCatching { resumeArtworkJson.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
    val point = root["point"] as? JsonObject ?: return
    val context = (point["context"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (context != "downloads") return
    val queue = point["queue"] as? JsonArray ?: return
    var changed = false
    val cleaned = JsonArray(queue.map { element ->
        val obj = element as? JsonObject ?: return@map element
        if (obj.containsKey("thumb")) {
            changed = true
            JsonObject(obj - "thumb")
        } else {
            obj
        }
    })
    if (!changed) return
    val newPoint = JsonObject(point + ("queue" to cleaned))
    val newRoot = JsonObject(root + ("point" to newPoint))
    runCatching { prefs.put(RESUME_RECORD_KEY, newRoot.toString()) }
}

/**
 * Per-process dependency graph of the unified desktop client (guest catalog by default, opt-in Connect and an
 * independent opt-in YouTube Music web session).
 *
 * Construction order:
 * 1. `AppLanguage.refresh()` so `Lang.current` (UI strings + InnerTube `hl`) is valid before any UI.
 * 2. [FilePrefs] in the isolated `xMusic-Unified` profile directory (never the Python client's profile).
 * 3. A guarded JS solver + separate YouTube secret store; one shared [InnerTube] for the player, downloads and
 *    YouTube auth (the solver is passed as null when Deno is unavailable - the basic path keeps working).
 * 4. `createAudioEngine()` in a guarded attempt; on failure an [UnavailableAudioEngine] is used and
 *    `AUDIO_ENGINE` is registered as `Unavailable(RUNTIME_MISSING, ...)` - the app still browses the catalog.
 *    Before the player exists, [DesktopAudioSettings] restores the output-device choice and EQ profile.
 * 5. [DesktopPersonalizationService]: durable SQLite personalization store (`<profile>/personalization.db`,
 *    fail-closed in-memory fallback), model registry, `ChoiceTracker`, `HomeSessionCoordinator` and token-owned
 *    `Telemetry` installed before the player exists; the resolved Connect endpoint is configured before start and
 *    the tracker is bound to the player. `DesktopDownloads` under `<profile>/downloads` and `Player(yt, http,
 *    engine, hostDeviceKind = PC)` with persisted quality/volume, the stream warmer and the tracker attached.
 * 6. Connect (`DesktopConnectConfig`): a validated broker URL (Windows release default, explicit profile/env opt-in
 *    or override) creates a Connect session (separate WebSocket client + endpoint-scoped DPAPI secret store),
 *    attached to the player, personalization and account runtime before start. Dev/test/smoke profiles without
 *    configuration keep Connect disabled.
 * 7. `DesktopIntegration` from `integrationFactory` (no-op by default/tests/smoke; production passes real OS
 *    adapters) with sleep inhibition bound to actual local playback, media buttons/global hotkeys routed through
 *    one deduplicating owner, and the power monitor started once without a readiness precondition.
 * 8. Honest [CapabilityRegistry] states for every [FeatureKey] of the desktop slice, published from live state.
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
    /** Shared InnerTube for catalog, playback, downloads and YouTube auth. */
    val yt: InnerTube,
    /** Durable personalization runtime (SQLite store, model registry, Home session, telemetry, Connect sync). */
    val personalization: DesktopPersonalizationService,
    /** The one player of the process (downloads attached, opt-in Connect, PC origins, no offload). */
    val player: Player,
    /** OS integration bridges (real Windows adapters in production, no-op in tests/smoke/other OSes). */
    val integration: DesktopIntegration,
    /** Durable offline downloads store (also assigned to [player].downloads). */
    val downloads: DesktopDownloads,
    /** Resolved Connect broker configuration (dev/test default disabled; Windows release default configured). */
    val connectConfig: DesktopConnectConfig,
    /** Connect client; null unless [connectConfig] is a validated [DesktopConnectConfig.Configured]. */
    val connect: ConnectClient?,
    private val connectSession: DesktopConnectSession?,
    private val capsPlayback: AtomicBoolean,
    private val resumeEnabled: Boolean,
    internal val audioSettings: DesktopAudioSettings,
    internal val accounts: DesktopAccountRuntime?,
    private val playbackQualityFlow: MutableStateFlow<Quality>,
    private val solver: DesktopJsSolver?,
    private val youtubeSecrets: DesktopSecretStore?,
    private val graphJob: Job,
    private val graphScope: CoroutineScope,
    private val smoke: Boolean,
    /** True only for the packaged Windows release app image (`-Dxmusic.release=1`). */
    internal val releaseMode: Boolean,
    private val solverFailure: StateFlow<Boolean>? = null,
    private val decoderMaskFlow: MutableStateFlow<Int>,
    internal val decoderAdapterAvailable: Boolean,
    private val decoderCapabilityProvider: (AudioEngine) -> DecoderCapabilitySnapshot,
    private val metadataEnricher: DesktopTrackEnricher,
    private val folderSettings: DesktopFolderSettings? = null,
    private val ownsHttpClientLease: Boolean = true,
    /** Off-UI Discord controller: no-op in smoke/non-Windows; state is local to the desktop settings card. */
    val discord: DesktopDiscordController = NoopDesktopDiscordService(DesktopDiscordAvailability.UNAVAILABLE),
    /** Desktop in-app updater owned by the graph (wired into `App(updates = ...)` by Main). */
    val updater: DesktopUpdater,
    /** Explicit restart/update launcher sharing the graph player/prefs and install root. */
    val relaunch: DesktopRelaunch,
    /** Local desktop Focus controller (installed model catalog + W4a-W separator bridge). */
    internal val focusLocal: DesktopLocalFocus? = null,
    /** Desktop Focus host controller (W4b host core + receiver caps). */
    internal val focusHost: DesktopFocusHostController? = null,
    private val focusOffload: OffloadClient? = null,
) : AutoCloseable {
    /** True while Connect is explicitly configured (not disabled/invalid). */
    val connectEnabled: Boolean get() = connectConfig is DesktopConnectConfig.Configured

    /** True when the Connect credential is persisted with OS encryption (Windows DPAPI); false for session-only. */
    val connectPersistent: Boolean get() = connectSession?.isPersistent == true

    /** Broker endpoint fingerprint of the configured Connect URL, or null when Connect is not configured. */
    val connectEndpointId: String? get() = (connectConfig as? DesktopConnectConfig.Configured)?.endpointId

    /** Effective close-to-tray preference shown by the settings card (release default, explicit prefs override). */
    internal fun isCloseToTrayEnabled(): Boolean =
        closeToTraySetting(prefs, releaseMode = releaseMode, smokeMode = smoke)

    /** True only when the window close button must hide to the tray and keep playback alive. */
    internal fun shouldHideWindowToTray(trayInstalled: Boolean, windowAvailable: Boolean): Boolean =
        shouldHideWindowToTray(
            prefs = prefs,
            trayInstalled = trayInstalled,
            windowAvailable = windowAvailable,
            releaseMode = releaseMode,
            smokeMode = smoke,
        )

    /** Current generation's tracker; rotates with the service boundary (erase/bind/wipe/toggle). */
    val choiceTracker: ChoiceTracker get() = personalization.choiceTracker

    /** Last quality accepted locally or from a remote command (UI reads this). */
    internal val playbackQuality: StateFlow<Quality> get() = playbackQualityFlow

    /** Live decoder support mask (bits from the desktop audio probe/wrappers), updated on confirmed runtime loss. */
    internal val decoderMask: StateFlow<Int> get() = decoderMaskFlow

    /**
     * Coherent sanitized folder snapshot: the folder state plus persistence/blocked/notice indicators are published
     * together on a background thread only after folder actions and persistence settle. Main/UI observes this flow
     * instead of reading settings locks during composition.
     */
    private val _folderSnapshot = MutableStateFlow(
        run {
            val publication = downloads.folderPublication.value
            DesktopFolderSnapshot(folder = publication.folder, generation = publication.generation)
        },
    )
    internal val folderSnapshot: StateFlow<DesktopFolderSnapshot> = _folderSnapshot.asStateFlow()

    /** Backwards-compatible sanitized folder state view; the root path is never included. */
    val folderState: StateFlow<FolderState> = _folderSnapshot
        .map { it.folder }
        .distinctUntilChanged()
        .stateIn(graphScope, SharingStarted.Eagerly, _folderSnapshot.value.folder)

    /** Snapshot-backed getters (no settings lock acquisition). */
    val folderSessionOnly: Boolean get() = _folderSnapshot.value.sessionOnly
    /** Test access to configured folder settings seams. */
    internal val folderSettingsForTest: DesktopFolderSettings? get() = folderSettings
    val folderNotice: String? get() = _folderSnapshot.value.notice
    val folderBlocked: Boolean get() = _folderSnapshot.value.blocked

    private val folderCommandLock = Any()
    private val folderPublishLock = Any()
    private val folderCommandSubmitLock = Any()
    private val folderCommandQueue = DesktopFolderCommandQueue()
    private var folderCommandAcceptanceClosed = false
    private var folderCommandConsumerJob: Job? = null
    /** Test seam: runs once on the graph-owned folder command consumer before it drains (to hold it suspended). */
    @Volatile internal var folderCommandConsumerPauseForTest: (suspend () -> Unit)? = null
    @Volatile private var folderSelectionEpoch = 0L
    /** Root generation whose transitional snapshot must not inherit transient flags from the previous folder. */
    @Volatile private var folderTransitionGeneration: Long? = null
    @Volatile private var ignoreInvalidRootNotice = false
    @Volatile private var folderNoticeOverride: String? = null
    @Volatile private var networkFallbackOverride: Boolean? = null
    private var folderObserver: Job? = null

    /** Test seam: pauses a computed snapshot before commit validation (M2 stale-computation regression). */
    @Volatile internal var afterFolderSnapshotComputeForTest: ((DesktopFolderSnapshot) -> Unit)? = null
    /** Test seam: runs before selection completion clears its transitional generation marker. */
    @Volatile internal var beforeFolderTransitionClearForTest: (() -> Unit)? = null
    internal val folderTransitionMarkerForTest: Long?
        get() = synchronized(folderCommandLock) { folderTransitionGeneration }

    /** Invoked exactly once when shutdown starts so owners can dismiss modal picker requests immediately. */
    @Volatile internal var onShutdownStart: (() -> Unit)? = null

    private data class FolderSnapshotInputs(
        val publication: FolderPublication,
        val transitionGeneration: Long?,
        val hasSettings: Boolean,
        val status: FolderSettingsStatus?,
        val ignoreInvalidRootNotice: Boolean,
        val noticeOverride: String?,
        val networkFallbackOverride: Boolean?,
    )

    private fun captureFolderSnapshotInputs(): FolderSnapshotInputs {
        val settings = folderSettings
        return FolderSnapshotInputs(
            publication = downloads.folderPublication.value,
            transitionGeneration = folderTransitionGeneration,
            hasSettings = settings != null,
            // Read the settings' immutable @Volatile status snapshot: never acquire DesktopFolderSettings.lock.
            status = settings?.statusSnapshot,
            ignoreInvalidRootNotice = ignoreInvalidRootNotice,
            noticeOverride = folderNoticeOverride,
            networkFallbackOverride = networkFallbackOverride,
        )
    }

    private fun computeFolderSnapshot(inputs: FolderSnapshotInputs): DesktopFolderSnapshot {
        val state = inputs.publication.folder
        val generation = inputs.publication.generation
        val transitional = inputs.transitionGeneration == generation
        val status = inputs.status
        val sessionOnly = if (transitional) {
            false
        } else {
            status?.sessionOnly == true || (!inputs.hasSettings && state.status != FolderStatus.NONE)
        }
        val blocked = if (transitional) {
            state.status == FolderStatus.BLOCKED
        } else {
            status?.blocked == true || state.status == FolderStatus.BLOCKED
        }
        val notice = if (transitional) {
            null
        } else {
            val lastError = status?.lastError
            inputs.noticeOverride ?: if (inputs.ignoreInvalidRootNotice &&
                lastError == FolderSettingsError.INVALID_ROOT
            ) {
                null
            } else {
                status?.notice
            }
        }
        val fallback = inputs.networkFallbackOverride ?: state.networkFallback
        return DesktopFolderSnapshot(
            folder = state.copy(networkFallback = fallback),
            sessionOnly = sessionOnly,
            notice = notice,
            blocked = blocked,
            generation = generation,
        )
    }

    private fun publishFolderSnapshot() {
        // Version every input (publication, transition marker, settings status and notification overrides) and
        // revalidate the full input set inside the publish lock before committing. A delayed transitional
        // computation therefore cannot overwrite a completed same-generation session-only/notice snapshot.
        repeat(8) {
            val inputs = captureFolderSnapshotInputs()
            val next = runCatching { computeFolderSnapshot(inputs) }.getOrNull() ?: return
            val hook = afterFolderSnapshotComputeForTest
            if (hook != null) {
                try {
                    hook(next)
                } catch (e: Error) {
                    throw e
                } catch (_: Throwable) {
                    return
                }
            }
            val committed = synchronized(folderPublishLock) {
                if (downloads.folderPublication.value != inputs.publication ||
                    captureFolderSnapshotInputs() != inputs
                ) {
                    false
                } else {
                    if (_folderSnapshot.value != next) _folderSnapshot.value = next
                    true
                }
            }
            if (committed) return
        }
        synchronized(folderPublishLock) {
            val inputs = captureFolderSnapshotInputs()
            val next = runCatching { computeFolderSnapshot(inputs) }.getOrNull() ?: return
            if (_folderSnapshot.value != next) _folderSnapshot.value = next
        }
    }

    /** Token for binding a picker selection to the folder-command epoch at the time the dialog opened. */
    internal fun folderSelectionToken(): Long = synchronized(folderCommandLock) { folderSelectionEpoch }

    /** Invalidates every pending folder selection immediately (disconnect/close/shutdown). */
    internal fun invalidateFolderSelection() {
        synchronized(folderCommandLock) { folderSelectionEpoch++ }
    }

    private data class FolderCommandStart(val job: Job?, val startedGen: Long)

    private fun startSelectMusicFolder(
        root: Path,
        expectedGeneration: Long?,
        selectionToken: Long?,
    ): FolderCommandStart? {
        synchronized(folderCommandLock) {
            if (isFolderShutdownGateClosed()) return null
            if (expectedGeneration != null && downloads.folderGeneration != expectedGeneration) return null
            if (selectionToken != null && selectionToken != folderSelectionEpoch) return null
            ignoreInvalidRootNotice = false
            folderNoticeOverride = null
            networkFallbackOverride = null
            val job = downloads.selectMusicFolder(root, expectedGeneration = expectedGeneration)
            val startedGen = downloads.folderGeneration
            if (job == null) return null
            folderTransitionGeneration = startedGen
            return FolderCommandStart(job, startedGen)
        }
    }

    private suspend fun finishSelectMusicFolder(start: FolderCommandStart) {
        start.job?.join()
        beforeFolderTransitionClearForTest?.invoke()
        synchronized(folderCommandLock) {
            if (folderTransitionGeneration == start.startedGen) folderTransitionGeneration = null
        }
        if (downloads.folderGeneration == start.startedGen) {
            ignoreInvalidRootNotice = false
            folderNoticeOverride = null
            networkFallbackOverride = null
        }
        publishFolderSnapshot()
    }

    /**
     * Selects a folder and waits only for its own select+scan job, never for unrelated transfers. The transitional
     * snapshot (new root name/status/generation) is published immediately; [expectedGeneration] and
     * [selectionToken] are validated atomically against the current command state before any mutation.
     */
    suspend fun selectMusicFolder(
        root: Path,
        expectedGeneration: Long? = null,
        selectionToken: Long? = null,
    ) {
        val start = startSelectMusicFolder(root, expectedGeneration, selectionToken) ?: return
        publishFolderSnapshot()
        finishSelectMusicFolder(start)
    }

    /** Non-blocking host dispatch: synchronous command submission, then completion publication off the caller. */
    internal fun submitSelectMusicFolder(
        root: Path,
        expectedGeneration: Long? = null,
        selectionToken: Long? = null,
    ) {
        val start = startSelectMusicFolder(root, expectedGeneration, selectionToken) ?: return
        publishFolderSnapshot()
        graphScope.launch { finishSelectMusicFolder(start) }
    }

    private fun startClearMusicFolder(expectedGeneration: Long?): FolderCommandStart? {
        synchronized(folderCommandLock) {
            if (isFolderShutdownGateClosed()) return null
            // Obsolete disconnect controls are rejected: a stale generation must not clear a newer root.
            if (expectedGeneration != null && downloads.folderGeneration != expectedGeneration) return null
            val beforeGen = downloads.folderGeneration
            ignoreInvalidRootNotice = false
            folderNoticeOverride = null
            networkFallbackOverride = null
            val job = downloads.clearMusicFolder(expectedGeneration = expectedGeneration)
            val startedGen = downloads.folderGeneration
            if (startedGen != beforeGen) folderTransitionGeneration = startedGen
            if (job == null && startedGen == beforeGen) return null
            return FolderCommandStart(job, startedGen)
        }
    }

    private suspend fun finishClearMusicFolder(start: FolderCommandStart) {
        start.job?.join()
        synchronized(folderCommandLock) {
            if (folderTransitionGeneration == start.startedGen) folderTransitionGeneration = null
        }
        if (downloads.folderGeneration == start.startedGen) {
            ignoreInvalidRootNotice = false
            folderNoticeOverride = null
            networkFallbackOverride = null
        }
        publishFolderSnapshot()
    }

    suspend fun clearMusicFolder(expectedGeneration: Long? = null) {
        val start = startClearMusicFolder(expectedGeneration) ?: return
        // Disconnect/revocation becomes visible immediately, before any persistence/other work finishes.
        publishFolderSnapshot()
        finishClearMusicFolder(start)
    }

    internal fun submitClearMusicFolder(expectedGeneration: Long? = null) {
        val start = startClearMusicFolder(expectedGeneration) ?: return
        publishFolderSnapshot()
        graphScope.launch { finishClearMusicFolder(start) }
    }

    private fun startRescanMusicFolder(expectedGeneration: Long?): FolderCommandStart? {
        synchronized(folderCommandLock) {
            if (isFolderShutdownGateClosed()) return null
            if (expectedGeneration != null && downloads.folderGeneration != expectedGeneration) return null
            val job = downloads.rescanMusicFolder(expectedGeneration = expectedGeneration) ?: return null
            return FolderCommandStart(job, downloads.folderGeneration)
        }
    }

    private suspend fun finishRescanMusicFolder(start: FolderCommandStart) {
        start.job?.join()
        if (downloads.folderGeneration == start.startedGen) publishFolderSnapshot()
    }

    suspend fun rescanMusicFolder(expectedGeneration: Long? = null) {
        val start = startRescanMusicFolder(expectedGeneration) ?: return
        publishFolderSnapshot()
        finishRescanMusicFolder(start)
    }

    internal fun submitRescanMusicFolder(expectedGeneration: Long? = null) {
        val start = startRescanMusicFolder(expectedGeneration) ?: return
        publishFolderSnapshot()
        graphScope.launch { finishRescanMusicFolder(start) }
    }

    private fun startSetFolderNetworkFallback(enabled: Boolean, expectedGeneration: Long?): FolderCommandStart? {
        synchronized(folderCommandLock) {
            if (isFolderShutdownGateClosed()) return null
            // Every consent mutation is bound to the displayed root generation; stale controls are rejected.
            if (expectedGeneration != null && downloads.folderGeneration != expectedGeneration) return null
            ignoreInvalidRootNotice = false
            folderNoticeOverride = null
            networkFallbackOverride = null
            val job = downloads.setFolderNetworkFallback(enabled, expectedGeneration = expectedGeneration)
            return FolderCommandStart(job, downloads.folderGeneration)
        }
    }

    private suspend fun finishSetFolderNetworkFallback(start: FolderCommandStart) {
        start.job?.join()
        if (downloads.folderGeneration == start.startedGen) {
            ignoreInvalidRootNotice = false
            folderNoticeOverride = null
            networkFallbackOverride = null
        }
        publishFolderSnapshot()
    }

    suspend fun setFolderNetworkFallback(enabled: Boolean, expectedGeneration: Long? = null) {
        val start = startSetFolderNetworkFallback(enabled, expectedGeneration) ?: return
        // Withdrawal is effective immediately (fail-closed); a grant becomes effective only when the serialized
        // settings job commits it.
        publishFolderSnapshot()
        finishSetFolderNetworkFallback(start)
    }

    internal fun submitSetFolderNetworkFallback(enabled: Boolean, expectedGeneration: Long? = null) {
        val start = startSetFolderNetworkFallback(enabled, expectedGeneration) ?: return
        publishFolderSnapshot()
        graphScope.launch { finishSetFolderNetworkFallback(start) }
    }

    /** Artist summary/preview lookup through the graph's single metadata enricher. */
    internal suspend fun previewArtist(artistId: String): TrackArtist? = metadataEnricher.preview(artistId)

    /** Single owner of global hotkey persistence/registration; created with the graph. */
    internal val hotkeyController: DesktopHotkeyController = DesktopHotkeyController(
        prefs = prefs,
        integration = integration,
        scope = graphScope,
        focusAvailable = { focusHotkeyAvailable() },
        onToggle = { dispatchGlobalToggle(remoteBarrier = false) },
        onNext = { dispatchGlobalNext(remoteBarrier = false) },
        onPrev = { dispatchGlobalPrev(remoteBarrier = false) },
        onInstrumental = { dispatchGlobalInstrumental() },
        onVolumeUp = { dispatchVolumeDelta(0.05f) },
        onVolumeDown = { dispatchVolumeDelta(-0.05f) },
        onAutoToggle = { dispatchGlobalToggle(remoteBarrier = true) },
        onAutoNext = { dispatchGlobalNext(remoteBarrier = true) },
        onAutoPrev = { dispatchGlobalPrev(remoteBarrier = true) },
        loadFromPrefs = !smoke,
    )

    private val shutdownLock = Any()
    private val capabilityPublishLock = Any()
    private val mediaActionLock = Any()
    private val mediaDedup = MediaActionDeduplicator(windowMs = 150L)
    @Volatile private var reopenOnlyError = false
    private var audioSettingsObserver: Job? = null
    private var accountsObserver: Job? = null
    private var sessionObserver: Job? = null
    private var solverFailureObserver: Job? = null
    private var focusLocalObserver: Job? = null
    private var focusHostObserver: Job? = null
    @Volatile private var focusHotkeyAvailableLast: Boolean? = null
    private var reopenRecoveryObserver: Job? = null
    private var decoderReprobeJob: Job? = null
    private val decoderReprobeLock = Any()
    private var decoderReprobeRunning = false
    private var decoderReprobeSampling = false
    private var decoderReprobeRerun = false
    private var decoderReprobeRerunImmediate = false
    /** Deterministic test/diagnostic hook: true while a coalesced capability probe is queued or running. */
    internal val decoderReprobePending: Boolean
        get() = synchronized(decoderReprobeLock) { decoderReprobeRunning || decoderReprobeRerun }
    /** Test seam: widen the debounce window so shutdown can be exercised deterministically during a queued probe. */
    @Volatile internal var decoderReprobeDebounceMs: Long = DECODER_REPROBE_DEBOUNCE_MS
    private var shutdownRequested = false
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
    private var discordObserver: Job? = null
    private var resumeRestoreJob: Job? = null
    private var resumeSaveJob: Job? = null
    private val sleepHeld = AtomicBoolean(false)
    private val powerEventsStarted = AtomicBoolean(false)
    private val suspended = AtomicBoolean(false)
    private val powerResumeCounter = AtomicLong(0L)
    private val mediaSessionBindFailed = AtomicBoolean(false)
    private val visibilityLock = Any()
    private var windowVisible = false
    private val exitLock = Any()
    private var exitRequest: (() -> Unit)? = null
    private var exitRequested = false

    /** Test-only hook awaited at the entry of every periodic resume save task. */
    @Volatile internal var beforePeriodicSave: suspend () -> Unit = {}

    /** Test-only hook awaited immediately before the W3 close/drain call during shutdown. */
    @Volatile internal var beforePersonalizationClose: suspend () -> Unit = {}

    /** Number of accepted power-resume callbacks delivered to this graph (diagnostics/tests). */
    internal val powerResumeCount: Long get() = powerResumeCounter.get()

    /** True once the independent cleanup job has completed (regardless of whether it succeeded). */
    internal val isShutdownFinished: Boolean get() = synchronized(shutdownLock) { shutdownComplete }

    /** True as soon as shutdown has been requested (before cleanup completes). */
    internal val shutdownInProgress: Boolean get() = isShuttingDown()

    init {
        player.onAudioDeviceError = { code -> onAudioDeviceError(code) }
        player.onDecoderFailure = { format -> requestDecoderReprobe(format) }
        if (player.metadataEnricher == null) player.metadataEnricher = metadataEnricher
        val connectUiFlow: StateFlow<ConnectUi> = connect?.ui ?: MutableStateFlow(ConnectUi())
        audioSettings.onNotice = { message -> player.showToast(message) }
        audioSettings.onAudioPathLost = { onAudioPathLostWithoutEvent() }
        accounts?.setNoticeHandler { message -> player.showToast(message) }
        hotkeyController.onNotice = { message -> player.showToast(message) }
        hotkeyController.refreshCapabilities = { refreshIntegrationCapabilities() }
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
        // OFFLINE_DOWNLOADS follows storage initialization, folder availability and real playback availability.
        downloadsObserver = backgroundScope.launch {
            combine(
                downloads.initState,
                folderState.map { it.status }.distinctUntilChanged(),
            ) { _, _ -> Unit }.collect {
                if (!isShuttingDown()) publishCapabilities()
            }
        }
        // Coherent folder snapshot observer: reads only lock-free status snapshots (safe on any thread).
        folderObserver = backgroundScope.launch {
            downloads.folderPublication
                .collect {
                    if (!isShuttingDown()) publishFolderSnapshot()
                }
        }
        // EQUALIZER / device state changes from the serialized audio controller.
        audioSettingsObserver = backgroundScope.launch {
            audioSettings.state.collect {
                if (!isShuttingDown()) publishCapabilities()
            }
        }
        // YOUTUBE_SIGN_IN follows the live account runtime (auth state, Premium flow, Connect UI, solver failure).
        val accountsRuntimeForObserver = accounts
        if (accountsRuntimeForObserver != null) {
            accountsObserver = backgroundScope.launch {
                combine(accountsRuntimeForObserver.accountUi, connectUiFlow) { _, _ -> Unit }.collect {
                    if (!isShuttingDown()) publishCapabilities()
                }
            }
            // Session-generation transitions (including signed-in replacement true->true) invalidate enrichment and
            // retire pending opens, warms, radio and repair work while keeping already open local PCM untouched.
            sessionObserver = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                accountsRuntimeForObserver.accountUi
                    .map { it.sessionGeneration }
                    .distinctUntilChanged()
                    .drop(1)
                    .collect {
                        if (isShuttingDown()) return@collect
                        runCatching { metadataEnricher.invalidate() }
                        runCatching { player.onCatalogSessionChanged() }
                    }
            }
        }
        solverFailure?.let { failureFlow ->
            solverFailureObserver = backgroundScope.launch {
                failureFlow.collect { failed ->
                    if (failed && !isShuttingDown()) publishCapabilities()
                }
            }
        }
        // A failed reopen without an EngineEvent degrades the audio path; only confirmed local playback (engine
        // status PLAYING -> player.ui.playing with no device error) clears it and re-checks the saved EQ.
        reopenRecoveryObserver = backgroundScope.launch {
            player.ui.collect { ui ->
                if (!isShuttingDown() && reopenOnlyError && ui.playing && ui.audioDeviceError == null) {
                    reopenOnlyError = false
                    deviceErrorCode = null
                    capsPlayback.set(engine !is UnavailableAudioEngine)
                    runCatching { connect?.updateCaps() }
                    runCatching { audioSettings.onAudioDeviceError(null) }
                    publishCapabilities()
                }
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
        // Opt-in Discord RPC follows local playback only (same remote guard as SMTC/sleep); no-op service stays idle
        // in smoke/non-Windows. Failures are contained and never touch playback.
        if (discord.runtimeAvailable) {
            discordObserver = backgroundScope.launch {
                combine(player.ui, player.progress, connectUiFlow) { ui, progress, connectUi ->
                    DiscordPlaybackSnapshot(ui = ui, progress = progress, remoteActive = connectUi.remoteActive)
                }.collect { snapshot ->
                    if (isShuttingDown()) return@collect
                    runCatching { discord.onPlaybackState(snapshot) }
                        .onFailure { xlog("desktop: discord playback update failed (${it::class.simpleName})") }
                }
            }
        }
        // Keep CONNECT_SYNC and PERSONALIZATION_SYNC honest from live Connect + committed history status, also
        // in local-only mode so committing history/erase updates the capability without Connect.
        syncStatusObserver = backgroundScope.launch {
            combine(connectUiFlow, personalization.status) { _, _ -> Unit }
                .collect {
                    if (!isShuttingDown()) publishCapabilities()
                }
        }
        // Local/host Focus readiness changes republish capabilities, refresh the broker caps and re-evaluate the
        // Focus-gated Ctrl+Alt+V binding. Local Focus and host work without Connect; updateCaps is a no-op then.
        focusLocal?.let { local ->
            focusLocalObserver = backgroundScope.launch {
                local.capabilityStates.collect {
                    if (isShuttingDown()) return@collect
                    val hot = focusHotkeyAvailable()
                    val previous = focusHotkeyAvailableLast
                    focusHotkeyAvailableLast = hot
                    if (previous != null && previous != hot) {
                        runCatching { hotkeyController.refreshBindings() }
                    }
                    runCatching { connect?.updateCaps(hostTakeover = false) }
                    publishCapabilities()
                }
            }
        }
        focusHost?.let { host ->
            focusHostObserver = backgroundScope.launch {
                combine(host.capsState, host.capabilityState) { _, _ -> Unit }.collect {
                    if (isShuttingDown()) return@collect
                    val hot = focusHotkeyAvailable()
                    val previous = focusHotkeyAvailableLast
                    focusHotkeyAvailableLast = hot
                    if (previous != null && previous != hot) {
                        runCatching { hotkeyController.refreshBindings() }
                    }
                    runCatching { connect?.updateCaps(hostTakeover = false) }
                    publishCapabilities()
                }
            }
        }
        // OS media session (SMTC / Now Playing / MPRIS): media buttons drive the player; the current track + timeline
        // are pushed to the OS and the session is cleared when nothing is loaded or Connect reports remote playback.
        // Bind only for a supported adapter.
        if (integration.mediaSession.isSupported) {
            val bound = runCatching {
                integration.mediaSession.bindButtons(
                    onPlay = { dispatchSmtcPlay() },
                    onPause = { dispatchSmtcPause() },
                    onNext = { dispatchSmtcNext() },
                    onPrev = { dispatchSmtcPrev() },
                    onSeek = { ms -> dispatchSmtcSeek(ms) },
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
                    // Let a freshly created graph park a restored/parked queue before the first empty-state clear.
                    delay(20)
                    combine(player.ui, player.progress, connectUiFlow) { ui, pr, c ->
                        if (c.remoteActive) null else mediaSessionState(ui, pr)
                    }
                        .distinctUntilChanged()
                        .collect { state ->
                            if (isShuttingDown()) return@collect
                            runCatching {
                                if (state == null) integration.mediaSession.clear() else integration.mediaSession.update(state)
                            }.onFailure { xlog("desktop: media session update failed (${it::class.simpleName})") }
                            if (!integration.mediaSession.isSupported && mediaSessionBindFailed.compareAndSet(false, true)) {
                                xlog("desktop: media session bridge failed and is no longer supported")
                                publishCapabilities()
                            }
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
        // Apply the loaded hotkey configuration once (never in smoke; smoke has no OS registration).
        if (!smoke) hotkeyController.start()
        // Initial visible session once (Home foreground session + network refresh).
        onWindowVisible()
        publishCapabilities()
    }

    /** Suspend handler: pauses only local playback (never sends a remote pause) and releases the sleep inhibitor. */
    private fun onPowerSuspend() {
        if (isShuttingDown()) return
        suspended.set(true)
        // Stop local audio and release sleep inhibition first; Discord publication is fenced after local silence.
        runCatching { player.pauseLocal() }
            .onFailure { xlog("desktop: pause on suspend failed (${it::class.simpleName})") }
        if (sleepHeld.compareAndSet(true, false)) {
            runCatching { integration.sleepInhibitor.release() }
                .onFailure { xlog("desktop: sleep release on suspend failed (${it::class.simpleName})") }
        }
        runCatching { discord.onSuspend() }
            .onFailure { xlog("desktop: discord suspend failed (${it::class.simpleName})") }
    }

    /** Resume handler: network/Connect refresh and background output enumeration only (never applies a device). */
    private fun onPowerResume() {
        if (isShuttingDown()) return
        suspended.set(false)
        powerResumeCounter.incrementAndGet()
        runCatching { discord.onResume() }
            .onFailure { xlog("desktop: discord resume failed (${it::class.simpleName})") }
        refreshNetworkAndConnect()
        audioSettings.refreshDevices()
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
        reopenOnlyError = false
        deviceErrorCode = code
        capsPlayback.set(code == null && engine !is UnavailableAudioEngine)
        // Advertised broker capabilities must follow real playback availability.
        runCatching { connect?.updateCaps() }
        // The audio controller owns EQUALIZER: HARDWARE_MISSING on error; on recovery it re-checks the saved EQ
        // instead of publishing Ready on the reset alone.
        runCatching { audioSettings.onAudioDeviceError(code) }
        publishCapabilities()
    }

    /** A failed reopen without an EngineEvent: same downgrade as DeviceError until confirmed local playback. */
    private fun onAudioPathLostWithoutEvent() {
        if (isShuttingDown()) return
        reopenOnlyError = true
        deviceErrorCode = -3
        capsPlayback.set(false)
        runCatching { connect?.updateCaps() }
        runCatching { audioSettings.onAudioDeviceError(-3) }
        publishCapabilities()
    }

    /** Live OFFLINE_DOWNLOADS state: storage initialization + folder availability + playback + decoder snapshot. */
    private fun currentDownloadsState(): FeatureState = downloadsCapabilityState(
        init = downloads.initState.value,
        engineUnavailableReason = (engine as? UnavailableAudioEngine)?.reason,
        deviceErrorCode = deviceErrorCode,
        mask = decoderMaskFlow.value,
        adapterAvailable = decoderAdapterAvailable && engine !is UnavailableAudioEngine,
        folderStatus = _folderSnapshot.value.folder.status,
    )

    /**
     * Coalesced off-UI re-probe after decoder-level failures of any format. The fresh zero-I/O snapshot is
     * authoritative: probe-confirmed loss revokes bits and probe-confirmed recovery restores them; a single
     * corrupt file (or a probe that still reports the bit) never disables the decoder or touches a good row.
     */
    internal fun requestDecoderReprobe(format: AudioFormat) {
        @Suppress("UNUSED_VARIABLE")
        val failedFormat = format
        if (isShuttingDown() || isShutdownComplete()) return
        if (!decoderAdapterAvailable || engine is UnavailableAudioEngine) return
        scheduleDecoderProbe(decoderReprobeDebounceMs, immediate = false)
    }

    /**
     * Explicit refresh path (settings/diagnostics/UI) that re-evaluates the latched capability snapshot and can
     * restore previously revoked bits once the underlying decoder/runtime is proven available again.
     */
    fun refreshDecoderCapabilities() {
        if (isShuttingDown() || isShutdownComplete()) return
        if (!decoderAdapterAvailable || engine is UnavailableAudioEngine) return
        scheduleDecoderProbe(0L, immediate = true)
    }

    private fun scheduleDecoderProbe(delayMs: Long, immediate: Boolean) {
        synchronized(decoderReprobeLock) {
            if (decoderReprobeRunning) {
                if (decoderReprobeSampling) {
                    // Genuinely in-flight provider sample: remember one coalesced follow-up after it completes.
                    decoderReprobeRerun = true
                    if (immediate) decoderReprobeRerunImmediate = true
                }
                // Requests during the queued/debounce phase coalesce into that queued pass; its provider
                // sample will read the latest capability snapshot.
                return
            }
            if (isShuttingDown() || isShutdownComplete()) return
            decoderReprobeRunning = true
            decoderReprobeSampling = false
            decoderReprobeRerun = false
            decoderReprobeRerunImmediate = false
        }
        launchDecoderProbeJob(delayMs)
    }

    private fun launchDecoderProbeJob(delayMs: Long) {
        val job = graphScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            var waitMs = delayMs
            while (true) {
                if (waitMs > 0L) delay(waitMs)
                if (isShuttingDown() || isShutdownComplete()) return@launch
                synchronized(decoderReprobeLock) { decoderReprobeSampling = true }
                val fresh = runCatching { decoderCapabilityProvider(engine) }.getOrNull()
                if (fresh != null && !isShuttingDown() && !isShutdownComplete() &&
                    fresh.mask != decoderMaskFlow.value
                ) {
                    applyDecoderMaskSnapshot(fresh.mask)
                }
                val next = synchronized(decoderReprobeLock) {
                    decoderReprobeSampling = false
                    if (decoderReprobeRerun) {
                        decoderReprobeRerun = false
                        val nextImmediate = decoderReprobeRerunImmediate
                        decoderReprobeRerunImmediate = false
                        if (nextImmediate) 0L else DECODER_REPROBE_DEBOUNCE_MS
                    } else {
                        decoderReprobeRunning = false
                        if (decoderReprobeJob === self) decoderReprobeJob = null
                        null
                    }
                } ?: return@launch
                waitMs = next
            }
        }
        synchronized(decoderReprobeLock) { decoderReprobeJob = job }
        job.invokeOnCompletion {
            val followUp: Long? = synchronized(decoderReprobeLock) {
                if (decoderReprobeJob !== job) return@synchronized null
                decoderReprobeJob = null
                decoderReprobeSampling = false
                if (!decoderReprobeRunning) return@synchronized null
                if (decoderReprobeRerun) {
                    decoderReprobeRerun = false
                    val nextImmediate = decoderReprobeRerunImmediate
                    decoderReprobeRerunImmediate = false
                    if (nextImmediate) 0L else DECODER_REPROBE_DEBOUNCE_MS
                } else {
                    decoderReprobeRunning = false
                    null
                }
            }
            if (followUp != null) {
                if (isShuttingDown() || isShutdownComplete()) {
                    synchronized(decoderReprobeLock) {
                        decoderReprobeRunning = false
                        decoderReprobeSampling = false
                        decoderReprobeRerun = false
                    }
                } else {
                    // Keep decoderReprobeRunning true across the hand-off so pending never flickers false.
                    launchDecoderProbeJob(followUp)
                }
            }
        }
        job.start()
    }

    /** Applies support, downloads availability and capability UI from one decoder mask snapshot. */
    private fun applyDecoderMaskSnapshot(mask: Int) {
        synchronized(capabilityPublishLock) {
            if (isShuttingDown() || isShutdownComplete()) return
            if (decoderMaskFlow.value == mask) return
            decoderMaskFlow.value = mask
            if (decoderAdapterAvailable && engine !is UnavailableAudioEngine) {
                runCatching { yt.setStreamSupport(streamSupportForMask(mask)) }
            }
            runCatching { downloads.refreshDecoderAvailability(mask) }
            publishCapabilities()
        }
    }

    /** True while the graph is running with a real (non-fallback) xcore engine; false after shutdown. */
    val audioEngineAvailable: Boolean get() = !isShutdownComplete() && engine !is UnavailableAudioEngine

    /** Current `AUDIO_ENGINE` capability state (Ready while running with a real engine, Unknown after shutdown). */
    val audioEngineState: FeatureState get() = capabilities.get(FeatureKey.AUDIO_ENGINE)

    private fun mediaSessionUnavailableState(): FeatureState = FeatureState.Unavailable(
        ReasonCode.ADAPTER_NOT_WIRED,
        if (Lang.isRu) "Системная медиасессия (SMTC/Now Playing/MPRIS) не подключена"
        else "OS media session bridge (SMTC/Now Playing/MPRIS) is not wired",
    )

    private fun currentEngineState(): FeatureState {
        val error = deviceErrorCode
        return when {
            engine is UnavailableAudioEngine -> FeatureState.Unavailable(
                ReasonCode.RUNTIME_MISSING,
                audioEngineUnavailableMessage(engine.reason),
            )
            error != null -> FeatureState.Unavailable(ReasonCode.HARDWARE_MISSING, audioEngineDeviceErrorMessage(error))
            else -> FeatureState.Ready(engine.version)
        }
    }

    private fun youtubeNotWiredState(): FeatureState = FeatureState.Unavailable(
        ReasonCode.ADAPTER_NOT_WIRED,
        tr(
            "Вход в YouTube Music недоступен в этом режиме — каталог и поиск работают без аккаунта",
            "YouTube Music sign-in is unavailable in this mode — catalog and search work without an account",
        ),
    )

    /**
     * Single serialized publisher of the whole capability table. Reads live runtime state under one lock so a
     * language refresh or an observer can never overwrite a fresher device/EQ/account/hotkey error with an old snapshot.
     */
    private fun publishCapabilities() {
        if (isShuttingDown() || isShutdownComplete()) return
        synchronized(capabilityPublishLock) {
            if (isShuttingDown() || isShutdownComplete()) return
            runCatching {
                val connectState = connectCapabilityState(connectConfig, connect?.ui?.value, connectPersistent)
                val personalizationState = personalizationSyncStateFor(personalization.status.value, connect?.ui?.value)
                val eqState = audioSettings.localizedEqState()
                val youtubeState = accounts?.youtubeCapability() ?: youtubeNotWiredState()
                val states = desktopCapabilities(
                    currentEngineState(),
                    integration,
                    connectState,
                    currentDownloadsState(),
                    personalizationState,
                    eqState,
                    youtubeState,
                    focusLocalStates = focusLocal?.capabilityStates?.value,
                    focusHostState = focusHost?.capabilityState?.value,
                ).toMutableMap()
                states[FeatureKey.GLOBAL_HOTKEYS] = runCatching {
                    hotkeyController.adjustCapability(states[FeatureKey.GLOBAL_HOTKEYS] ?: FeatureState.Unknown)
                }.getOrDefault(states[FeatureKey.GLOBAL_HOTKEYS] ?: FeatureState.Unknown)
                if (mediaSessionBindFailed.get()) {
                    states[FeatureKey.MEDIA_SESSION] = mediaSessionUnavailableState()
                }
                states[FeatureKey.UPDATES] = updater.capabilityState()
                capabilities.setAll(states)
            }.onFailure { xlog("desktop: capability publish failed (${it::class.simpleName})") }
        }
    }

    /** Re-publishes localized capability descriptions after a runtime language switch (no restart required). */
    fun refreshCapabilitiesForLanguage() {
        if (isShuttingDown() || isShutdownComplete()) return
        publishCapabilities()
    }

    /** Re-publishes OS integration capability states after a tray/hotkey adapter was installed or removed. */
    fun refreshIntegrationCapabilities() {
        if (isShuttingDown() || isShutdownComplete()) return
        publishCapabilities()
    }

    /** Re-publishes `PERSONALIZATION_SYNC` after the history switch was toggled in Settings. */
    fun refreshPersonalizationCapability() {
        if (isShuttingDown() || isShutdownComplete()) return
        publishCapabilities()
    }

    /** True when Ctrl+Alt+V can toggle the local Focus mode (local or host path ready). */
    internal fun focusHotkeyAvailable(): Boolean {
        val local = focusLocal?.capabilityStates?.value?.get(FeatureKey.FOCUS_LOCAL)
        if (local is FeatureState.Ready || local is FeatureState.Degraded) return true
        val host = focusHost?.capabilityState?.value
        return host is FeatureState.Ready || host is FeatureState.Degraded
    }

    /** Effective Focus configuration (persisted keys `focus.*`, legacy fallbacks accepted). */
    val focusConfig: DesktopFocusConfig
        get() = focusLocal?.config ?: DesktopFocusConfigStore.load(prefs)

    /** Updates Focus preset/device/low-load/instrumental and persists them; the controller reloads lazily. */
    fun updateFocusConfig(config: DesktopFocusConfig) {
        if (isShuttingDown() || isShutdownComplete()) return
        if (focusLocal != null) {
            focusLocal.config = config
        } else {
            DesktopFocusConfigStore.save(prefs, config)
        }
        publishCapabilities()
    }

    /** Turns local Focus mode on/off (also persists the instrumental preference). */
    fun setInstrumentalPreference(on: Boolean) {
        if (isShuttingDown() || isShutdownComplete()) return
        DesktopFocusConfigStore.saveInstrumental(prefs, on)
        focusLocal?.let { local ->
            if (local.config.instrumental != on) local.config = local.config.copy(instrumental = on)
        }
        val ui = player.ui.value
        if (ui.vocalOff != on) player.toggleVocal()
    }

    /** Actionable model consent offer for the UI, or null when local Focus has no pending request. */
    val focusModelOffer: StateFlow<win.milmanart.xmusic.offload.FocusModelOffer?>? = focusLocal?.let { local ->
        local.state
            .map { (it as? win.milmanart.xmusic.offload.LocalFocusState.NeedsConsent)?.offer }
            .stateIn(
                graphScope,
                SharingStarted.Eagerly,
                (local.state.value as? win.milmanart.xmusic.offload.LocalFocusState.NeedsConsent)?.offer,
            )
    }

    /** Path-free combined Focus diagnostics for the developer settings view/clipboard copy. */
    fun focusDiagnosticsLines(): List<String> = buildList {
        focusLocal?.let { addAll(it.diagnostics.value.lines()) }
        focusHost?.let { addAll(it.diagnostics.value.lines()) }
    }

    /** Single-line-friendly path-free Focus diagnostics report for the developer clipboard action. */
    fun focusDiagnosticsReport(): String = focusDiagnosticsLines().joinToString("\n")

    /** Host switch shown in Settings (supported/enabled/otherHostName). */
    val focusHostUi: StateFlow<win.milmanart.xmusic.ui.FocusHostUi>?
        get() = focusHost?.ui

    /** Enables/disables the account's Focus host role (asks the broker for takeover when enabling). */
    fun setFocusHostEnabled(on: Boolean) {
        if (isShuttingDown() || isShutdownComplete()) return
        val host = focusHost ?: return
        if (on) host.enable(byUser = true) else host.disable(byUser = true)
    }

    // ---- Media actions: one ordered path for SMTC + global hotkeys with one 150 ms deduplicator ----------------

    private fun isRemoteActive(): Boolean =
        player.ui.value.remoteDevice != null || connect?.ui?.value?.remoteActive == true

    private fun dispatchSmtcPlay() {
        synchronized(mediaActionLock) {
            if (isShuttingDown() || isRemoteActive()) return
            val ui = player.ui.value
            if (ui.current == null || ui.wantPlay) return
            if (!mediaDedup.shouldRun("play_pause")) return
            runCatching { player.play() }
        }
    }

    private fun dispatchSmtcPause() {
        synchronized(mediaActionLock) {
            if (isShuttingDown() || isRemoteActive()) return
            val ui = player.ui.value
            if (ui.current == null || !ui.wantPlay) return
            if (!mediaDedup.shouldRun("play_pause")) return
            runCatching { player.pause() }
        }
    }

    private fun dispatchSmtcNext() {
        synchronized(mediaActionLock) {
            if (isShuttingDown() || isRemoteActive()) return
            val ui = player.ui.value
            if (ui.current == null || !canGoNext(ui)) return
            if (!mediaDedup.shouldRun("next")) return
            runCatching { player.next() }
        }
    }

    private fun dispatchSmtcPrev() {
        synchronized(mediaActionLock) {
            if (isShuttingDown() || isRemoteActive()) return
            val ui = player.ui.value
            if (ui.current == null) return
            if (!mediaDedup.shouldRun("prev")) return
            runCatching { player.prev() }
        }
    }

    private fun dispatchSmtcSeek(ms: Long) {
        synchronized(mediaActionLock) {
            if (isShuttingDown() || isRemoteActive()) return
            runCatching { player.seekTo(ms.coerceAtLeast(0L)) }
        }
    }

    private fun dispatchGlobalToggle(remoteBarrier: Boolean) {
        synchronized(mediaActionLock) {
            if (isShuttingDown()) return
            if (remoteBarrier && isRemoteActive()) return
            val ui = player.ui.value
            if (ui.current == null) return
            if (!mediaDedup.shouldRun("play_pause")) return
            runCatching { player.toggle() }
        }
    }

    private fun dispatchGlobalNext(remoteBarrier: Boolean) {
        synchronized(mediaActionLock) {
            if (isShuttingDown()) return
            if (remoteBarrier && isRemoteActive()) return
            val ui = player.ui.value
            if (ui.current == null || !canGoNext(ui)) return
            if (!mediaDedup.shouldRun("next")) return
            runCatching { player.next() }
        }
    }

    private fun dispatchGlobalPrev(remoteBarrier: Boolean) {
        synchronized(mediaActionLock) {
            if (isShuttingDown()) return
            if (remoteBarrier && isRemoteActive()) return
            val ui = player.ui.value
            if (ui.current == null) return
            if (!mediaDedup.shouldRun("prev")) return
            runCatching { player.prev() }
        }
    }

    private fun dispatchGlobalInstrumental() {
        synchronized(mediaActionLock) {
            if (isShuttingDown()) return
            runCatching { player.toggleVocal() }
        }
    }

    private fun dispatchVolumeDelta(delta: Float) {
        synchronized(mediaActionLock) {
            if (isShuttingDown()) return
            val target = (player.ui.value.volume + delta).coerceIn(0f, 1f)
            runCatching { player.setVolume(target, commit = true) }
        }
    }

    internal fun trayTogglePlay() {
        synchronized(mediaActionLock) {
            if (isShuttingDown()) return
            if (player.ui.value.current == null) return
            runCatching { player.toggle() }
        }
    }

    internal fun trayNext() {
        synchronized(mediaActionLock) {
            if (isShuttingDown()) return
            val ui = player.ui.value
            if (ui.current == null || !canGoNext(ui)) return
            runCatching { player.next() }
        }
    }

    internal fun trayPrev() {
        synchronized(mediaActionLock) {
            if (isShuttingDown()) return
            if (player.ui.value.current == null) return
            runCatching { player.prev() }
        }
    }

    /**
     * Installs (or clears) the callback that ends the Compose application after an updater/restart flow. A request
     * arriving before the UI is ready is remembered and replayed once the handler is registered.
     */
    internal fun setExitRequest(action: (() -> Unit)?) {
        var replay: (() -> Unit)? = null
        synchronized(exitLock) {
            exitRequest = action
            if (action != null && exitRequested) {
                exitRequested = false
                replay = action
            }
        }
        val captured = replay
        if (captured != null) {
            runCatching { captured() }.onFailure {
                xlog("desktop: exit request replay failed (${it::class.simpleName})")
            }
        }
    }

    /** Asks the UI/application to exit cleanly (used by the updater after a successful relaunch). */
    internal fun requestExit() {
        val handler: (() -> Unit)?
        synchronized(exitLock) {
            handler = exitRequest
            if (handler == null) exitRequested = true
        }
        val captured = handler
        if (captured != null) {
            runCatching { captured() }.onFailure {
                xlog("desktop: exit request failed (${it::class.simpleName})")
            }
        }
    }

    /**
     * Called on ordinary window focus/foreground: refreshes network state and lets an opt-in Connect session probe
     * its socket/reconnect. Never forces paused playback to start and never starts a new Home session.
     */
    fun onForeground() {
        if (isShuttingDown()) return
        refreshNetworkAndConnect()
        runCatching { updater.onForeground() }
            .onFailure { xlog("desktop: updater foreground trigger failed (${it::class.simpleName})") }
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
        runCatching { updater.onForeground() }
            .onFailure { xlog("desktop: updater foreground trigger failed (${it::class.simpleName})") }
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
            shutdownRequested = true
            shutdownLaunchOnce.compareAndSet(false, true)
        }
        if (!launch) return
        synchronized(folderCommandSubmitLock) {
            folderCommandAcceptanceClosed = true
            folderCommandQueue.close()
        }
        runCatching { onShutdownStart?.invoke() }
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val ok = try {
                withContext(NonCancellable) {
                    // Accepted folder commands are graph-owned: drain them before shutdown begins rejecting
                    // folder submissions, even if the Compose UI consumer was disposed.
                    folderCommandQueue.drainPendingUntilEmpty { queued ->
                        withContext(Dispatchers.IO) { runCatching { queued() } }
                    }
                    synchronized(shutdownLock) { shutdownStarted = true }
                    runCleanup()
                }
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

        // 0. Stop updater scheduling/install work before touching shared player/prefs/version resources.
        val updaterClosed = try {
            updater.closeAndJoin(BACKGROUND_SHUTDOWN_TIMEOUT_MS)
        } catch (t: Throwable) {
            recordFailure("updater close", t)
            false
        }
        if (!updaterClosed) {
            ok = false
            xlog("desktop: updater shutdown incomplete")
        }

        // 1. Fence and join all observation jobs before touching shared resources.
        // Fence Discord first so a stalled publisher handshake cannot delay shutdown or lifecycle invalidation.
        try {
            discord.fenceShutdown()
        } catch (t: Throwable) {
            recordFailure("discord fence", t)
        }
        joinObserver("media_session_observer", mediaSessionObserver)
        mediaSessionObserver = null
        joinObserver("discord_observer", discordObserver)
        discordObserver = null
        joinObserver("sleep_observer", sleepObserver)
        sleepObserver = null
        joinObserver("downloads_observer", downloadsObserver)
        downloadsObserver = null
        joinObserver("folder_observer", folderObserver)
        folderObserver = null
        joinObserver("sync_status_observer", syncStatusObserver)
        syncStatusObserver = null
        joinObserver("audio_settings_observer", audioSettingsObserver)
        audioSettingsObserver = null
        joinObserver("accounts_observer", accountsObserver)
        accountsObserver = null
        joinObserver("session_observer", sessionObserver)
        sessionObserver = null
        val reprobe = synchronized(decoderReprobeLock) {
            // Reset scheduler ownership and flags together before cancel/join: completion cleanup skips its
            // identity-guarded flag reset once decoderReprobeJob is cleared, so a queued debounce must not stay pending.
            decoderReprobeRunning = false
            decoderReprobeSampling = false
            decoderReprobeRerun = false
            decoderReprobeRerunImmediate = false
            decoderReprobeJob.also { decoderReprobeJob = null }
        }
        joinObserver("decoder_reprobe", reprobe)
        joinObserver("solver_failure_observer", solverFailureObserver)
        solverFailureObserver = null
        joinObserver("focus_local_observer", focusLocalObserver)
        focusLocalObserver = null
        joinObserver("focus_host_observer", focusHostObserver)
        focusHostObserver = null
        joinObserver("reopen_recovery_observer", reopenRecoveryObserver)
        reopenRecoveryObserver = null
        joinObserver("resume_restore", resumeRestoreJob)
        resumeRestoreJob = null
        joinObserver("resume_save", resumeSaveJob)
        resumeSaveJob = null

        // Gate is closed: detach every callback owned by the graph before stopping runtime controllers.
        runCatching { player.streamWarmer = null }
        runCatching { player.metadataEnricher = null }
        runCatching { player.onDecoderFailure = null }
        runCatching { yt.onUnauthorized = null }
        accounts?.let { a ->
            runCatching { a.auth.onNotice = null }
            runCatching { a.setNoticeHandler(null) }
        }
        runCatching { connect?.onYtSyncRequest = null }
        runCatching { connect?.onYtSyncAck = null }
        runCatching { focusHost?.detachConnect(connect) }
        runCatching { audioSettings.onNotice = null }
        runCatching { audioSettings.onAudioPathLost = null }
        runCatching { hotkeyController.onNotice = null }
        runCatching { hotkeyController.refreshCapabilities = null }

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

        // 3b. Stop runtime controllers and account work; flush pending EQ edits before the engine closes.
        val accountsRuntime = accounts
        if (accountsRuntime != null) {
            try {
                withTimeoutOrNull(CONTROLLER_SHUTDOWN_TIMEOUT_MS) { accountsRuntime.stopAndJoin() }
            } catch (t: Throwable) {
                recordFailure("account runtime stop", t)
            }
        }
        try {
            withTimeoutOrNull(CONTROLLER_SHUTDOWN_TIMEOUT_MS) { audioSettings.closeAndDrain() }
        } catch (t: Throwable) {
            recordFailure("audio settings close", t)
        }
        try {
            withTimeoutOrNull(CONTROLLER_SHUTDOWN_TIMEOUT_MS) { hotkeyController.stopAndJoin() }
        } catch (t: Throwable) {
            recordFailure("hotkey controller stop", t)
        }
        // Run Discord close on an independent IO job: a blocked JVM call cannot be interrupted by coroutine
        // timeout cancellation alone, so the cleanup budget must not depend on interrupting it. The service's
        // finally still guarantees publisher shutdown once the call returns.
        val discordCloseFailed = AtomicBoolean(false)
        val discordCloseJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                discord.close()
            } catch (t: Throwable) {
                discordCloseFailed.set(true)
                xlog("desktop: discord close failed (${t::class.simpleName})")
            }
        }
        val discordClosed = try {
            withTimeoutOrNull(CONTROLLER_SHUTDOWN_TIMEOUT_MS) {
                discordCloseJob.join()
                true
            } ?: false
        } catch (t: Throwable) {
            recordFailure("discord close", t)
            false
        }
        if (!discordClosed) {
            ok = false
            xlog("desktop: discord close timed out after $CONTROLLER_SHUTDOWN_TIMEOUT_MS ms")
        } else if (discordCloseFailed.get()) {
            ok = false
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
            val offloadClosed = withTimeoutOrNull(CONTROLLER_SHUTDOWN_TIMEOUT_MS) { focusOffload?.close(); Unit }
            if (offloadClosed == null) {
                ok = false
                xlog("desktop: Focus offload shutdown timed out after $CONTROLLER_SHUTDOWN_TIMEOUT_MS ms")
            }
        } catch (t: Throwable) {
            recordFailure("Focus offload close", t)
        }
        try {
            focusHost?.close()
        } catch (t: Throwable) {
            recordFailure("Focus host close", t)
        }
        try {
            val focusClosed = withTimeoutOrNull(CONTROLLER_SHUTDOWN_TIMEOUT_MS) { focusLocal?.close(); Unit }
            if (focusClosed == null) {
                ok = false
                xlog("desktop: local Focus shutdown timed out after $CONTROLLER_SHUTDOWN_TIMEOUT_MS ms")
            }
        } catch (t: Throwable) {
            recordFailure("local Focus close", t)
        }
        try {
            val enricherResult = withTimeoutOrNull(CONTROLLER_SHUTDOWN_TIMEOUT_MS) {
                metadataEnricher.closeAndJoin()
            }
            if (enricherResult == null) {
                ok = false
                xlog("desktop: metadata enricher close timed out after $CONTROLLER_SHUTDOWN_TIMEOUT_MS ms")
            }
        } catch (t: Throwable) {
            recordFailure("metadata enricher close", t)
        }
        try {
            val downloadsResult = withTimeoutOrNull(DOWNLOADS_SHUTDOWN_TIMEOUT_MS) {
                downloads.closeAndJoin(DOWNLOADS_SHUTDOWN_TIMEOUT_MS)
            }
            if (downloadsResult == null) {
                ok = false
                xlog("desktop: downloads shutdown timed out after $DOWNLOADS_SHUTDOWN_TIMEOUT_MS ms")
            } else if (!downloadsResult) {
                ok = false
                xlog("desktop: downloads shutdown incomplete (unfinished revocation or worker timeout)")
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
        graphScope.cancel()
        try {
            val joined = withTimeoutOrNull(BACKGROUND_SHUTDOWN_TIMEOUT_MS) { graphJob.cancelAndJoin() }
            if (joined == null) {
                ok = false
                xlog("desktop: graph scope shutdown timed out after $BACKGROUND_SHUTDOWN_TIMEOUT_MS ms")
            }
        } catch (t: Throwable) {
            recordFailure("graph scope shutdown", t)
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
        // Connect session close already closed its endpoint store; close the graph-owned store only for RAM/session-less.
        if (session == null) {
            try {
                secrets.close()
            } catch (t: Throwable) {
                recordFailure("secrets close", t)
            }
        }
        // Stop every remaining consumer before closing the JS solver and the YouTube secret store.
        solver?.let { s ->
            try {
                s.close()
            } catch (t: Throwable) {
                recordFailure("js solver close", t)
            }
        }
        youtubeSecrets?.let { store ->
            try {
                store.close()
            } catch (t: Throwable) {
                recordFailure("youtube secrets close", t)
            }
        }
        // Runtime-backed capabilities are no longer live after shutdown; do not keep stale Ready/Unavailable states.
        try {
            capabilities.setAll(
                listOf(
                    FeatureKey.AUDIO_ENGINE, FeatureKey.OFFLINE_DOWNLOADS, FeatureKey.CONNECT_SYNC,
                    FeatureKey.PERSONALIZATION_SYNC, FeatureKey.EQUALIZER, FeatureKey.YOUTUBE_SIGN_IN,
                    FeatureKey.SYSTEM_TRAY, FeatureKey.GLOBAL_HOTKEYS, FeatureKey.MEDIA_SESSION, FeatureKey.SLEEP_INHIBIT,
                    FeatureKey.FOCUS_LOCAL, FeatureKey.FOCUS_GPU, FeatureKey.FOCUS_NPU, FeatureKey.FOCUS_HOST,
                ).associateWith { FeatureState.Unknown },
            )
        } catch (t: Throwable) {
            recordFailure("capabilities reset", t)
        }
        try {
            if (ownsHttpClientLease) releaseHttpClient() else http.close()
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

    private fun isShuttingDown(): Boolean =
        synchronized(shutdownLock) { shutdownRequested || shutdownStarted || shutdownComplete }

    /** Accepted folder commands continue during the short pre-shutdown drain, then this gate closes. */
    private fun isFolderShutdownGateClosed(): Boolean =
        synchronized(shutdownLock) { shutdownStarted || shutdownComplete }

    /** Graph-owned ordered folder command submission (survives Compose disposal; drained by shutdown). */
    internal fun enqueueFolderCommand(command: () -> Unit): Boolean = synchronized(folderCommandSubmitLock) {
        if (folderCommandAcceptanceClosed || isShuttingDown()) return false
        val accepted = folderCommandQueue.enqueue(command)
        if (accepted && folderCommandConsumerJob == null) {
            folderCommandConsumerJob = graphScope.launch {
                folderCommandConsumerPauseForTest?.invoke()
                folderCommandQueue.drain { queued ->
                    withContext(Dispatchers.IO) { runCatching { queued() } }
                }
            }
        }
        accepted
    }

    override fun close() {
        shutdownBlocking()
    }

    companion object {
        /** Display/version string of the unified desktop slice. */
        const val APP_VERSION = "0.6.0"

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

        /** Upper bound for stopping audio/account/hotkey controllers during shutdown. */
        const val CONTROLLER_SHUTDOWN_TIMEOUT_MS = 3_000L

        /** Default bound for the whole blocking/suspending shutdown (player wait + engine + HTTP + prefs). */
        const val DEFAULT_SHUTDOWN_TIMEOUT_MS = 8_000L

        /** Small coalescing window for decoder failure re-probes (off UI, only confirmed lost bits revoke). */
        internal const val DECODER_REPROBE_DEBOUNCE_MS = 50L

        const val PREF_AUDIO_VOLUME = "audio.volume"
        const val PREF_AUDIO_QUALITY = "audio.quality"

        /** Default local output volume when `audio.volume` is absent/invalid (matches the Python desktop). */
        const val DEFAULT_VOLUME = 0.8f

        /**
         * Builds the graph. Performs no network requests by itself; a fresh profile never touches the Python
         * profile or any production broker/update endpoint except the Windows release image's configured default
         * after smoke checks. Connect opens a socket only when [connectConfig], the profile/env configuration or
         * [releaseMode] resolves to a validated broker URL; smoke always disables it.
         *
         * @param profileDir isolated profile directory; defaults to [DesktopProfile.resolveProfileDir].
         * @param audioEngineFactory engine factory, injectable for tests; defaults to the native xcore factory.
         * @param connectConfig explicit Connect configuration override (tests, smoke mode); null resolves prefs/env.
         * @param connectHttpFactory WebSocket HTTP client factory for Connect; injectable for tests.
         * @param connectSecretsFactory endpoint-scoped secret store factory for Connect; injectable for tests.
         * @param releaseMode Windows release defaults (production broker and close-to-tray); false for dev/tests.
         */
        internal fun create(
            profileDir: Path = DesktopProfile.resolveProfileDir(),
            audioEngineFactory: () -> AudioEngine = { createAudioEngine() },
            connectConfig: DesktopConnectConfig? = null,
            connectHttpFactory: () -> HttpClient = { connectHttpClient() },
            connectSecretsFactory: (Path, String) -> DesktopSecretStore = { dir, endpointId ->
                DesktopSecretStores.connectToken(dir, endpointId)
            },
            integrationFactory: () -> DesktopIntegration = { DesktopIntegration.noop() },
            restoreResume: Boolean = true,
            smoke: Boolean = false,
            releaseMode: Boolean = DesktopReleaseDefaults.isEnabled(),
            solverFactory: () -> DesktopJsSolver = { DesktopJsSolver() },
            youtubeSecretsFactory: (Path) -> DesktopSecretStore = { DesktopSecretStores.youtubeSession(it) },
            innerTubeFactory: ((HttpClient, Prefs, JsChallengeSolver?) -> InnerTube)? = null,
            decoderMaskProvider: ((AudioEngine) -> Int)? = null,
            decoderAdapterAvailable: ((AudioEngine) -> Boolean)? = null,
            decoderCapabilityProvider: ((AudioEngine) -> DecoderCapabilitySnapshot)? = null,
            folderSecretProtector: SecretProtector? = null,
            folderScanner: DesktopMusicFolderScanner? = null,
            folderFileSystem: MusicFileSystem = WindowsMusicFileAccess(),
            folderRevocationPersistence: FolderRevocationPersistence = PreferencesFolderRevocationPersistence(),
            httpClientFactory: (() -> HttpClient)? = null,
            playerConfigurator: ((Player) -> Unit)? = null,
            discordOs: DesktopOs = DesktopOs.current(),
            discordServiceFactory: ((DesktopDiscordServiceEnv) -> DesktopDiscordController)? = null,
            discordSecretProtector: SecretProtector? = null,
            discordFolderPicker: ((String) -> Path?)? = null,
            afterUpdate: Boolean = false,
            installRoot: Path? = null,
            runningVersion: String? = null,
            focusBridge: WindowsDirectMlBridge = UnwiredWindowsDirectMlBridge,
            focusCatalog: DesktopFocusModelCatalog? = null,
            focusLocalFactory: ((CoroutineScope, Prefs, DesktopFocusModelCatalog, WindowsDirectMlBridge) -> DesktopLocalFocus)? = null,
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
            // Persistent music-folder settings use the same prefs file with a DPAPI-protected root. Smoke never
            // constructs the production protector or an injected one: it stays session-only and offline.
            val folderSettings: DesktopFolderSettings? = if (smoke) {
                null
            } else {
                try {
                    DesktopFolderSettings(
                        prefs,
                        folderSecretProtector ?: DpapiSecretProtector,
                        independentRevocation = folderRevocationPersistence,
                        access = folderFileSystem,
                    )
                } catch (t: Throwable) {
                    xlog("desktop: music folder settings unavailable (${t::class.simpleName}); session-only")
                    null
                }
            }
            if (!smoke) scrubDownloadsArtworkFromPendingResume(prefs)
            // Smoke never opens a broker socket, even if a profile/env/release default configures one.
            val resolvedConnect = if (smoke) {
                DesktopConnectConfig.Disabled
            } else {
                connectConfig ?: DesktopConnectConfig.resolve(prefs, releaseMode = releaseMode)
            }
            val capabilities = CapabilityRegistry()
            // Exactly one zero-I/O capability snapshot per refresh; injected test seams keep their previous semantics.
            val capabilityProvider: (AudioEngine) -> DecoderCapabilitySnapshot = when {
                decoderCapabilityProvider != null -> decoderCapabilityProvider
                decoderMaskProvider != null || decoderAdapterAvailable != null -> { engineArg ->
                    val maskFn = decoderMaskProvider
                    val adapterFn = decoderAdapterAvailable
                    val fallback = if (maskFn == null || adapterFn == null) {
                        probeDesktopDecoderCapability(engineArg)
                    } else null
                    val mask = runCatching { maskFn?.invoke(engineArg) ?: fallback?.mask ?: 0 }.getOrDefault(0)
                    val adapter = runCatching {
                        adapterFn?.invoke(engineArg) ?: fallback?.adapterAvailable ?: false
                    }.getOrDefault(false)
                    DecoderCapabilitySnapshot(mask, adapter)
                }
                else -> { engineArg -> probeDesktopDecoderCapability(engineArg) }
            }

            // Shared OkHttp client (no disk cache) with owner reference counting; released on shutdown. Tests may
            // inject a guarded/counting client through httpClientFactory; the graph then owns/closes that client.
            val http = if (httpClientFactory != null) httpClientFactory.invoke() else acquireHttpClient()
            val ownsHttpClientLease = httpClientFactory == null
            var createdEngine: AudioEngine? = null
            var createdSession: DesktopConnectSession? = null
            var createdDownloads: DesktopDownloads? = null
            var createdPlayer: Player? = null
            var createdIntegration: DesktopIntegration? = null
            var createdPersonalization: DesktopPersonalizationService? = null
            var createdSolver: DesktopJsSolver? = null
            var createdYoutubeSecrets: DesktopSecretStore? = null
            var createdAudioSettings: DesktopAudioSettings? = null
            var createdAccounts: DesktopAccountRuntime? = null
            var createdRamSecrets: DesktopSecretStore? = null
            var createdEnricher: DesktopTrackEnricher? = null
            var createdDiscord: DesktopDiscordController? = null
            var createdUpdater: DesktopUpdater? = null
            var createdFocusLocal: DesktopLocalFocus? = null
            var createdFocusHost: DesktopFocusHostController? = null
            var createdFocusOffload: OffloadClient? = null
            var graphForDecoderFailures: DesktopGraph? = null
            val graphHolder = AtomicReference<DesktopGraph?>(null)
            val graphJob = SupervisorJob()
            val graphScope = CoroutineScope(graphJob + Dispatchers.Default)
            try {
                // Discord is constructed off-UI and strictly no-op in smoke / non-Windows: zero Discord fs, process,
                // pipe or OS secret access at startup and shutdown. The production factory is only invoked on Windows.
                val discord: DesktopDiscordController = if (smoke || discordOs != DesktopOs.WINDOWS) {
                    NoopDesktopDiscordService(
                        if (smoke) DesktopDiscordAvailability.SMOKE
                        else DesktopDiscordAvailability.UNSUPPORTED_PLATFORM,
                    )
                } else {
                    try {
                        val picker: (String) -> Path? = discordFolderPicker ?: { _ -> null }
                        val pickerAsync: DesktopFolderPicker? =
                            if (discordFolderPicker != null) null else sharedDesktopFolderPicker
                        val env = DesktopDiscordServiceEnv(
                            profileDir = dir,
                            prefs = prefs,
                            picker = picker,
                            protector = discordSecretProtector ?: DpapiSecretProtector,
                            folderPicker = pickerAsync,
                        )
                        discordServiceFactory?.invoke(env) ?: DesktopDiscordService.createWindows(
                            profileDir = dir,
                            prefs = prefs,
                            picker = picker,
                            protector = env.protector,
                            folderPicker = pickerAsync,
                        )
                    } catch (t: Throwable) {
                        xlog("desktop: discord service unavailable (${t::class.simpleName}); disabled")
                        NoopDesktopDiscordService(DesktopDiscordAvailability.UNAVAILABLE)
                    }
                }
                createdDiscord = discord
                // One optional solver and one isolated YouTube secret store. Smoke never probes Deno, OS secrets,
                // network or auth; without a solver InnerTube gets null and the basic path keeps working.
                var observedSolver: ObservedJsChallengeSolver? = null
                if (!smoke) {
                    val solver = try {
                        solverFactory()
                    } catch (t: Throwable) {
                        xlog("desktop: JS solver creation failed (${t::class.simpleName}); using limited mode")
                        try {
                            DesktopJsSolver(denoPath = null)
                        } catch (fallback: Throwable) {
                            xlog("desktop: JS solver fallback failed (${fallback::class.simpleName})")
                            null
                        }
                    }
                    createdSolver = solver
                    if (solver != null && solver.isAvailable) {
                        observedSolver = ObservedJsChallengeSolver(solver)
                    }
                }
                val youtubeSecrets: DesktopSecretStore? = if (smoke) {
                    null
                } else {
                    try {
                        youtubeSecretsFactory(dir).also { createdYoutubeSecrets = it }
                    } catch (t: Throwable) {
                        xlog("desktop: YouTube secret store unavailable (${t::class.simpleName}); session-only mode")
                        InMemorySecretStore().also { createdYoutubeSecrets = it }
                    }
                }
                val solverObject = createdSolver
                // One InnerTube for Player, DesktopDownloads and YouTube auth. Smoke builds the plain guest instance
                // directly and never touches the injectable solver/secret/InnerTube factories.
                val httpNoRedirect = if (httpClientFactory != null) http else noRedirectHttpClient()
                val yt = if (smoke) {
                    InnerTube(http, prefs, null, httpNoRedirect = httpNoRedirect)
                } else if (innerTubeFactory != null) {
                    innerTubeFactory.invoke(http, prefs, observedSolver)
                } else {
                    InnerTube(http, prefs, observedSolver, httpNoRedirect = httpNoRedirect)
                }

                val engineAttempt = runCatching { audioEngineFactory() }
                val engineFailure = engineAttempt.exceptionOrNull()
                val engine: AudioEngine
                if (engineFailure == null) {
                    engine = engineAttempt.getOrThrow()
                } else {
                    val reason = describeEngineFailure(engineFailure)
                    xlog("desktop: xcore audio engine unavailable: $reason")
                    engine = UnavailableAudioEngine(reason, engineFailure)
                }

                createdEngine = engine
                // Snapshot the decoder probe once on a worker before downloads/warm/player/restore exist. Missing/old
                // adapters, unsupported hosts, smoke, test wrappers and an unavailable engine are deterministic; an
                // unavailable engine always yields mask 0 (never A's WebM fallback for unknown wrappers).
                val initialMask: Int
                val adapterAvailable: Boolean
                if (engine is UnavailableAudioEngine) {
                    initialMask = 0
                    adapterAvailable = false
                } else if (smoke) {
                    initialMask = WEBM_OPUS
                    adapterAvailable = false
                } else {
                    val probed = runBlocking(Dispatchers.IO) {
                        val snapshot = runCatching { capabilityProvider(engine) }
                            .getOrDefault(DecoderCapabilitySnapshot(0, adapterAvailable = false))
                        snapshot
                    }
                    initialMask = probed.mask
                    adapterAvailable = probed.adapterAvailable
                }
                val decoderMaskFlow = MutableStateFlow(initialMask)
                // Audio settings are restored on a worker thread before the player exists (smoke skips enumeration).
                val audioSettings = DesktopAudioSettings(
                    engine = engine,
                    prefs = prefs,
                    scope = graphScope,
                    engineFailure = engineFailure,
                    enumerateDevices = !smoke,
                )
                createdAudioSettings = audioSettings
                runBlocking(Dispatchers.IO) { audioSettings.restore() }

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
                    maskProvider = { decoderMaskFlow.value },
                    onDecoderRuntimeFailure = { format -> graphForDecoderFailures?.requestDecoderReprobe(format) },
                    // Unknown/test-double and smoke hosts keep the legacy WebM-only validation seam; the real
                    // native engine (including an old/mixed DLL with confirmed missing symbols) uses the pinned
                    // native probe with trusted-root structural fallback.
                    legacyWebmOnly = !adapterAvailable && engine !is UnavailableAudioEngine &&
                        (smoke || !isNativeDecoderEngine(engine)),
                    folderSettings = folderSettings,
                    scanner = folderScanner ?: DesktopMusicFolderScanner(fs = folderFileSystem),
                    consentHttp = httpNoRedirect,
                )
                createdDownloads = downloads

                val restoredQuality = prefs.get(PREF_AUDIO_QUALITY)
                    ?.trim()
                    ?.let { runCatching { Quality.valueOf(it) }.getOrNull() }
                    ?: Quality.AUTO
                val restoredVolume = prefs.get(PREF_AUDIO_VOLUME)
                    ?.trim()
                    ?.toFloatOrNull()
                    ?.takeIf { it.isFinite() }
                    ?.coerceIn(0f, 1f)
                    ?: DEFAULT_VOLUME
                val playbackQualityFlow = MutableStateFlow(restoredQuality)
                val player = Player(yt, http, engine, hostDeviceKind = HostDeviceKind.PC).also { p ->
                    // Offload/RTC stays unwired; Connect is attached below when explicitly opted in.
                    p.downloads = downloads
                    p.streamWarmer = { vid, q, tier -> yt.warm(vid, q, tier) }
                    p.quality = restoredQuality
                    p.restoreVolume(restoredVolume)
                    // Persist later user changes through the same atomic prefs file; quality flow is ordered.
                    p.onVolumeChanged = { v -> prefs.put(PREF_AUDIO_VOLUME, v.toString()) }
                    p.onQualityChanged = { q ->
                        playbackQualityFlow.value = q
                        prefs.put(PREF_AUDIO_QUALITY, q.name)
                    }
                    createdPlayer = p
                }
                playerConfigurator?.invoke(player)
                // Local Focus first: the installed model catalog feeds W4a-W's separator provider; the shared
                // OffloadClient routes host transport (WebM/Opus) and local PCM separation separately.
                val focusCatalogResolved = focusCatalog ?: DesktopFocusModelCatalog(
                    packs = emptyList(),
                    storeRoot = dir.resolve("focus-models"),
                )
                val localFocus = focusLocalFactory?.invoke(graphScope, prefs, focusCatalogResolved, focusBridge)
                    ?: DesktopLocalFocus(
                        scope = graphScope,
                        prefs = prefs,
                        catalog = focusCatalogResolved,
                        bridge = focusBridge,
                        runLoop = !smoke,
                    )
                createdFocusLocal = localFocus
                val offload = OffloadClient(connect = { createdSession?.client }, localFocus = localFocus)
                createdFocusOffload = offload
                player.attachOffload(offload)
                player.onVocalModeChanged = { on ->
                    DesktopFocusConfigStore.saveInstrumental(prefs, on)
                }
                runBlocking(Dispatchers.IO) {
                    runCatching { localFocus.refreshCapability() }
                        .onFailure { xlog("desktop: local Focus probe failed (${it::class.simpleName})") }
                }
                // One metadata enricher wired to the shared catalog/session; attached before the first open/restore.
                val enricher = DesktopTrackEnricher(
                    scope = graphScope,
                    generation = { yt.catalogGeneration },
                    language = { Lang.current },
                    lookup = { videoId -> yt.lookupTrack(videoId) },
                    artist = { artistId -> yt.trackArtist(artistId) },
                    findArtist = { name -> yt.findTrackArtist(name) },
                    nowMs = { Platform.monoMs() },
                    boundLookup = { videoId, generation, language ->
                        yt.lookupTrack(videoId, expectedGeneration = generation, language = language)
                    },
                    boundArtist = { artistId, generation, language ->
                        yt.trackArtist(artistId, expectedGeneration = generation, language = language)
                    },
                    boundFindArtist = { name, generation, language ->
                        yt.findTrackArtist(name, expectedGeneration = generation, language = language)
                    },
                )
                createdEnricher = enricher
                player.metadataEnricher = enricher
                // Bind the current tracker and every rotated boundary tracker to the player.
                personalization.bindTracker { tracker -> createdPlayer?.attachChoiceTracker(tracker) }

                // Production passes DesktopIntegration.forCurrentOs(); tests/smoke default to honest no-ops.
                val integration = integrationFactory()
                createdIntegration = integration

                // Desktop updater/relaunch: installed-layout detection and profile feed override, created before
                // later fallible steps so create-failure unwind closes the updater too. Start happens only after
                // the graph is constructed and ready (off UI via the updater's own IO scope).
                val detectedTarget = if (smoke) {
                    null
                } else if (installRoot != null && runningVersion != null) {
                    val normalizedRoot = installRoot.toAbsolutePath().normalize()
                    val versionCandidate = runningVersion.trim()
                    if (UpdateRuntime.isInstalledLayout(normalizedRoot, versionCandidate)) {
                        UpdateInstalledTarget(normalizedRoot, versionCandidate)
                    } else {
                        UpdateRuntime.detectInstalledTarget()
                    }
                } else {
                    UpdateRuntime.detectInstalledTarget()
                }
                val relaunch = DesktopRelaunch(
                    prefs = prefs,
                    player = player,
                    installRoot = detectedTarget?.root ?: installRoot?.toAbsolutePath()?.normalize(),
                    runningVersion = detectedTarget?.runningVersion ?: runningVersion,
                )
                val updater = DesktopUpdater(
                    profileDir = dir,
                    prefs = prefs,
                    currentVersion = APP_VERSION,
                    installedTarget = if (smoke) null else detectedTarget,
                    relaunch = relaunch,
                    shutdown = { graphHolder.get()?.shutdownBlocking() ?: false },
                    exitApp = { graphHolder.get()?.requestExit() },
                    smoke = smoke,
                    afterUpdate = afterUpdate,
                )
                createdUpdater = updater

                // Advertised playback capability follows the real engine (updated on device errors/recovery).
                val capsPlayback = AtomicBoolean(engine !is UnavailableAudioEngine)
                val hostController = DesktopFocusHostController(
                    scope = graphScope,
                    prefs = prefs,
                    backend = localFocus,
                    connectProvider = { createdSession?.client },
                    playerProvider = { createdPlayer },
                    clock = { Platform.monoMs() },
                    log = { xlog("focusHost: $it") },
                )
                hostController.playbackAvailable = { capsPlayback.get() }
                createdFocusHost = hostController

                // Account runtime factory: called from the Connect attach callback for Configured, or once with a null
                // client for Disabled/Invalid. Never captures the unfinished DesktopGraph.
                fun buildAccountRuntime(client: ConnectClient?): DesktopAccountRuntime? {
                    val secretsStore = youtubeSecrets ?: return null
                    return DesktopAccountRuntime(
                        yt = yt,
                        youtubeSecrets = secretsStore,
                        solver = solverObject,
                        scope = graphScope,
                        prefs = prefs,
                        connect = client,
                        connectConfigured = resolvedConnect is DesktopConnectConfig.Configured,
                        connectCapability = {
                            connectCapabilityState(
                                resolvedConnect,
                                client?.ui?.value,
                                createdSession?.isPersistent == true,
                            )
                        },
                        solverRuntimeFailed = { observedSolver?.failed?.value == true },
                    )
                }

                if (resolvedConnect is DesktopConnectConfig.Configured) {
                    createdSession = createDesktopConnectSession(
                        config = resolvedConnect,
                        profileDir = dir,
                        prefs = prefs,
                        version = APP_VERSION,
                        capsProvider = { hostController.capsJson() },
                        attach = { client ->
                            player.attachConnect(client)
                            personalization.attachSession(client)
                            hostController.attachConnect(client)
                            if (!smoke) {
                                val runtime = buildAccountRuntime(client)
                                createdAccounts = runtime
                                runtime?.host?.start()
                            }
                        },
                        httpFactory = connectHttpFactory,
                        secretsFactory = connectSecretsFactory,
                    )
                }
                val session = createdSession
                hostController.start()
                if (!smoke && DesktopFocusConfigStore.loadInstrumental(prefs)) {
                    player.restoreVocalMode(true)
                }
                if (!smoke && createdAccounts == null) {
                    createdAccounts = buildAccountRuntime(null)
                }
                val accountsRuntime = createdAccounts
                // Local YouTube restore once on IO before the first Home session / resume restore (no network wait).
                if (accountsRuntime != null) {
                    runBlocking(Dispatchers.IO) { accountsRuntime.restoreOnce() }
                }
                val secrets: DesktopSecretStore = session?.secrets ?: InMemorySecretStore().also {
                    createdRamSecrets = it
                }
                // Last activation: publish stream support only after writer/reader/store wiring exists. Mask off /
                // legacy seam / unavailable engine keep false/false so streams stay on WebM/Opus.
                val initialSupport = if (adapterAvailable && engine !is UnavailableAudioEngine) {
                    streamSupportForMask(initialMask)
                } else {
                    StreamSupport(aacLc = false, heAac = false)
                }
                runCatching { yt.setStreamSupport(initialSupport) }
                val graph = DesktopGraph(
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
                    audioSettings = audioSettings,
                    accounts = accountsRuntime,
                    playbackQualityFlow = playbackQualityFlow,
                    solver = solverObject,
                    youtubeSecrets = youtubeSecrets,
                    graphJob = graphJob,
                    graphScope = graphScope,
                    smoke = smoke,
                    releaseMode = releaseMode,
                    solverFailure = observedSolver?.failed,
                    decoderMaskFlow = decoderMaskFlow,
                    decoderAdapterAvailable = adapterAvailable,
                    decoderCapabilityProvider = capabilityProvider,
                    metadataEnricher = enricher,
                    folderSettings = folderSettings,
                    ownsHttpClientLease = ownsHttpClientLease,
                    discord = discord,
                    updater = updater,
                    relaunch = relaunch,
                    focusLocal = localFocus,
                    focusHost = hostController,
                    focusOffload = offload,
                )
                graphForDecoderFailures = graph
                graphHolder.set(graph)
                updater.start()
                return graph
            } catch (t: Throwable) {
                // Same ownership ordering as normal shutdown, mirrored for partially created owners.
                runCatching {
                    runBlocking(Dispatchers.IO) {
                        withContext(NonCancellable) {
                            val updater = createdUpdater
                            if (updater != null) {
                                runCatching {
                                    withTimeoutOrNull(CONTROLLER_SHUTDOWN_TIMEOUT_MS) {
                                        updater.closeAndJoin(CONTROLLER_SHUTDOWN_TIMEOUT_MS)
                                    }
                                }
                            }
                            runCatching { createdPlayer?.streamWarmer = null }
                            runCatching { createdPlayer?.metadataEnricher = null }
                            runCatching { createdPlayer?.onDecoderFailure = null }
                            runCatching { createdAccounts?.let { a ->
                                a.auth.onNotice = null
                                a.setNoticeHandler(null)
                            } }
                            val accounts = createdAccounts
                            if (accounts != null) {
                                runCatching { withTimeoutOrNull(CONTROLLER_SHUTDOWN_TIMEOUT_MS) { accounts.stopAndJoin() } }
                            }
                            val audio = createdAudioSettings
                            if (audio != null) {
                                runCatching { withTimeoutOrNull(CONTROLLER_SHUTDOWN_TIMEOUT_MS) { audio.closeAndDrain() } }
                            }
                            val discord = createdDiscord
                            if (discord != null) {
                                runCatching { discord.fenceShutdown() }
                                val closeJob = CoroutineScope(Dispatchers.IO).launch {
                                    runCatching { discord.close() }
                                }
                                withTimeoutOrNull(CONTROLLER_SHUTDOWN_TIMEOUT_MS) { closeJob.join() }
                            }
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
                            runCatching {
                                withTimeoutOrNull(CONTROLLER_SHUTDOWN_TIMEOUT_MS) { createdFocusOffload?.close(); Unit }
                            }
                            runCatching { createdFocusHost?.close() }
                            runCatching {
                                withTimeoutOrNull(CONTROLLER_SHUTDOWN_TIMEOUT_MS) { createdFocusLocal?.close(); Unit }
                            }
                            val enricher = createdEnricher
                            if (enricher != null) {
                                runCatching {
                                    withTimeoutOrNull(CONTROLLER_SHUTDOWN_TIMEOUT_MS) { enricher.closeAndJoin() }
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
                            runCatching { graphScope.cancel(); withTimeoutOrNull(BACKGROUND_SHUTDOWN_TIMEOUT_MS) { graphJob.cancelAndJoin() } }
                            if (personalization != null) {
                                runCatching { personalization.closeAndDrain() }
                            }
                            val engine = createdEngine
                            if (engine != null) runCatching { engine.close() }
                            if (session == null) runCatching { createdRamSecrets?.close() }
                            runCatching { createdSolver?.close() }
                            runCatching { createdYoutubeSecrets?.close() }
                        }
                    }
                }
                if (ownsHttpClientLease) runCatching { releaseHttpClient() } else runCatching { http.close() }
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
            eqState: FeatureState = FeatureState.Unavailable(
                ReasonCode.ADAPTER_NOT_WIRED,
                if (Lang.isRu) "Эквалайзер ещё не подключён" else "Equalizer is not wired yet",
            ),
            youtubeState: FeatureState = FeatureState.Unavailable(
                ReasonCode.ADAPTER_NOT_WIRED,
                if (Lang.isRu) "Вход в YouTube Music ещё не подключён" else "YouTube Music sign-in is not wired yet",
            ),
            focusLocalStates: Map<FeatureKey, FeatureState>? = null,
            focusHostState: FeatureState? = null,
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
            states[FeatureKey.EQUALIZER] = eqState
            if (focusLocalStates != null) {
                val fallbackLocal = unavailable(
                    ReasonCode.ADAPTER_NOT_WIRED,
                    "Режим Focus на компьютере пока недоступен",
                    "On-device Focus mode is not available on desktop yet",
                )
                states[FeatureKey.FOCUS_LOCAL] = focusLocalStates[FeatureKey.FOCUS_LOCAL] ?: fallbackLocal
                states[FeatureKey.FOCUS_GPU] = focusLocalStates[FeatureKey.FOCUS_GPU] ?: unavailable(
                    ReasonCode.ADAPTER_NOT_WIRED,
                    "Ускорение GPU пока недоступно на компьютере",
                    "GPU acceleration is not available on desktop yet",
                )
                states[FeatureKey.FOCUS_NPU] = focusLocalStates[FeatureKey.FOCUS_NPU] ?: unavailable(
                    ReasonCode.ADAPTER_NOT_WIRED,
                    "Ускорение NPU пока недоступно на компьютере",
                    "NPU acceleration is not available on desktop yet",
                )
            } else {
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
            }
            states[FeatureKey.FOCUS_HOST] = focusHostState ?: unavailable(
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
            states[FeatureKey.YOUTUBE_SIGN_IN] = youtubeState
            states[FeatureKey.OFFLINE_DOWNLOADS] = downloadsState
            states[FeatureKey.TRACK_VIDEO] = if (DesktopVideoRuntime.available) {
                FeatureState.Ready("Media Foundation")
            } else {
                unavailable(
                    ReasonCode.NOT_IMPLEMENTED,
                    "Видеоклипы треков пока недоступны на компьютере",
                    "Track music videos are not available on desktop yet",
                )
            }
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
            mask: Int = WEBM_OPUS,
            adapterAvailable: Boolean = false,
            folderStatus: FolderStatus = FolderStatus.NONE,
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
                folderStatus == FolderStatus.UNAVAILABLE || folderStatus == FolderStatus.BLOCKED ||
                    folderStatus == FolderStatus.PARTIAL -> {
                    val detail = if (!adapterAvailable) {
                        "Local WebM/Opus"
                    } else {
                        desktopSupportedDetail(mask).ifBlank {
                            tr("Нет поддерживаемых форматов", "No supported formats")
                        }
                    }
                    FeatureState.Degraded(
                        reasonCode = ReasonCode.IO_ERROR,
                        message = if (folderStatus == FolderStatus.PARTIAL) {
                            if (ru) {
                                "Поиск в папке музыки не завершён; сохранённые копии остаются доступны"
                            } else {
                                "Music folder scan is incomplete; saved copies remain available"
                            }
                        } else if (ru) {
                            "Папка музыки недоступна; сохранённые копии остаются доступны"
                        } else {
                            "Music folder is unavailable; saved copies remain available"
                        },
                        fallbackDetail = detail,
                    )
                }
                !adapterAvailable -> FeatureState.Ready("Local WebM/Opus")
                desktopBaselineComplete(mask) -> FeatureState.Ready(desktopSupportedDetail(mask))
                else -> {
                    val fallback = desktopSupportedDetail(mask).ifBlank {
                        tr("Нет поддерживаемых форматов", "No supported formats")
                    }
                    FeatureState.Degraded(
                        reasonCode = ReasonCode.RUNTIME_MISSING,
                        message = desktopFormatNotice(mask, adapterAvailable = true)
                            ?: tr("Недоступные форматы", "Unavailable formats"),
                        fallbackDetail = fallback,
                    )
                }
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
