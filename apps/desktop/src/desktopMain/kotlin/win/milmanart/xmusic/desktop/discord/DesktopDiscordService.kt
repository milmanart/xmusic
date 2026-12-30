package win.milmanart.xmusic.desktop.discord

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import win.milmanart.xmusic.desktop.FilePrefs
import win.milmanart.xmusic.desktop.FolderPathPolicy
import win.milmanart.xmusic.desktop.SecretProtector
import win.milmanart.xmusic.desktop.DesktopFolderPicker
import win.milmanart.xmusic.desktop.DesktopFolderPickerRequest
import win.milmanart.xmusic.desktop.sharedDesktopFolderPicker
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.PlayerUi
import win.milmanart.xmusic.player.Progress
import win.milmanart.xmusic.tr
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Base64
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/** Why the Discord integration is unavailable in this process. */
enum class DesktopDiscordAvailability { AVAILABLE, SMOKE, UNSUPPORTED_PLATFORM, UNAVAILABLE }

/** Persistence outcome for the encrypted Vencord checkout preference. */
enum class DiscordCheckoutError {
    SAVED_BLOB_UNREADABLE,
    INVALID_CHECKOUT,
    PROTECT_FAILED,
    WRITE_FAILED,
    CLEAR_FAILED,
}

/** One playback observation fed by the graph (no IO on progress ticks). */
data class DiscordPlaybackSnapshot(
    val ui: PlayerUi = PlayerUi(),
    val progress: Progress = Progress(),
    val remoteActive: Boolean = false,
)

/** Honest state exposed to [DesktopDiscordCard]; never contains raw checkout paths or secrets. */
data class DesktopDiscordState(
    val availability: DesktopDiscordAvailability = DesktopDiscordAvailability.AVAILABLE,
    val enabled: Boolean = false,
    val clientIdInput: String = "",
    val clientIdValid: Boolean = true,
    val effectiveClientId: String? = DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
    val showInstrumental: Boolean = true,
    val keepCustomStatus: Boolean = true,
    val vencordFilterDesired: Boolean = false,
    val phoecordFilterDesired: Boolean = false,
    val inventory: DiscordInventory? = null,
    val inventoryCheckedAtMonoMs: Long? = null,
    val scanning: Boolean = false,
    val rpcStatus: DiscordRpcStatus = DiscordRpcStatus.OFF,
    val rpcPipeIndex: Int? = null,
    val rpcEffectiveClientId: String? = null,
    val selectedRpcPipeIndex: Int? = null,
    val rpcIdPolicyBlocked: Boolean = false,
    val enabledPersistFailed: Boolean = false,
    val lastError: String? = null,
    val vencordStatus: VencordStatus? = null,
    val phoecordStatus: PhoeCordStatus? = null,
    val checkoutDisplayName: String? = null,
    val checkoutBlocked: Boolean = false,
    val checkoutSessionOnly: Boolean = false,
    val checkoutError: DiscordCheckoutError? = null,
    val checkoutInvalidReason: String? = null,
) {
    val runtimeAvailable: Boolean get() = availability == DesktopDiscordAvailability.AVAILABLE
}

/** Service contract consumed by [win.milmanart.xmusic.desktop.DesktopGraph] and the settings card. */
interface DesktopDiscordController {
    val state: StateFlow<DesktopDiscordState>
    val runtimeAvailable: Boolean get() = state.value.availability == DesktopDiscordAvailability.AVAILABLE

    suspend fun refresh(): DiscordInventory?
    fun onPlaybackState(snapshot: DiscordPlaybackSnapshot)
    fun onSuspend()
    fun onResume()
    fun retryRpc()
    fun selectRpcPipe(index: Int) {}
    fun clearRpcPipeSelection() {}
    fun retryPersist() {}
    /** Stops new publications immediately at the beginning of graph shutdown without blocking teardown. */
    fun fenceShutdown() {}

    fun setEnabled(enabled: Boolean)
    fun setClientId(raw: String)
    fun setShowInstrumental(enabled: Boolean)
    fun setKeepCustomStatus(enabled: Boolean)
    fun setVencordFilterDesired(enabled: Boolean)
    fun setPhoecordFilterDesired(enabled: Boolean)

    fun chooseVencordCheckout()
    fun clearVencordCheckout()

    suspend fun close()
}

/** No-op implementation for smoke runs and non-Windows hosts: zero Discord/OS probes or secret access. */
class NoopDesktopDiscordService(
    private val availability: DesktopDiscordAvailability = DesktopDiscordAvailability.UNAVAILABLE,
) : DesktopDiscordController {
    private val _state = MutableStateFlow(
        DesktopDiscordState(
            availability = availability,
            enabled = false,
            clientIdInput = "",
            clientIdValid = true,
            effectiveClientId = DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            showInstrumental = true,
            keepCustomStatus = true,
            vencordFilterDesired = false,
            phoecordFilterDesired = false,
            rpcStatus = DiscordRpcStatus.OFF,
            rpcEffectiveClientId = null,
        ),
    )
    override val state: StateFlow<DesktopDiscordState> = _state

    override suspend fun refresh(): DiscordInventory? = null
    override fun onPlaybackState(snapshot: DiscordPlaybackSnapshot) = Unit
    override fun onSuspend() = Unit
    override fun onResume() = Unit
    override fun retryRpc() = Unit
    override fun selectRpcPipe(index: Int) = Unit
    override fun clearRpcPipeSelection() = Unit
    override fun retryPersist() = Unit
    override fun fenceShutdown() = Unit
    override fun setEnabled(enabled: Boolean) = Unit
    override fun setClientId(raw: String) = Unit
    override fun setShowInstrumental(enabled: Boolean) = Unit
    override fun setKeepCustomStatus(enabled: Boolean) = Unit
    override fun setVencordFilterDesired(enabled: Boolean) = Unit
    override fun setPhoecordFilterDesired(enabled: Boolean) = Unit
    override fun chooseVencordCheckout() = Unit
    override fun clearVencordCheckout() = Unit
    override suspend fun close() = Unit
}

/** Inventory scanner seam so tests can run the full service without real Discord paths or probes. */
fun interface DiscordScannerPort {
    fun scan(revision: Long): DiscordInventory
}

/** Injectable graph construction environment for the real service (or a test double). */
data class DesktopDiscordServiceEnv(
    val profileDir: Path,
    val prefs: FilePrefs,
    val picker: (String) -> Path?,
    val protector: SecretProtector,
    val folderPicker: DesktopFolderPicker? = null,
)

/** Publisher construction request; the production factory touches Windows pipe/probe defaults only when called. */
data class DiscordPublisherConfig(
    val clientIdPreference: String,
    val effectiveClientId: String,
    val focusBadgeRequested: Boolean = true,
)

/** Narrow seam over [DiscordRpcPublisher] for deterministic service tests. */
interface DiscordRpcPublisherPort {
    val state: StateFlow<DiscordRpcPublisherState>
    fun setOptIn(enabled: Boolean)
    fun setClientId(raw: String?)
    fun setFocusBadgeRequested(enabled: Boolean)
    fun setPipeSelection(selectedPipeIndex: Int?, automaticRoutingConfirmed: Boolean) {}
    fun setSelectedHostInstallPath(path: String?) {}
    fun onPlayback(sample: DiscordPlaybackSample?)
    fun onPause()
    fun onStop()
    fun onRemoteTakeover()
    fun onSuspend()
    fun onResume()
    fun retry()
    fun pump()
    fun nextWakeDelayMs(): Long?
    fun shutdown()
    fun close() = shutdown()
}

class DiscordRpcPublisherAdapter(
    private val delegate: DiscordRpcPublisher,
) : DiscordRpcPublisherPort {
    override val state: StateFlow<DiscordRpcPublisherState> get() = delegate.state
    override fun setOptIn(enabled: Boolean) = delegate.setOptIn(enabled)
    override fun setClientId(raw: String?) = delegate.setClientId(raw)
    override fun setFocusBadgeRequested(enabled: Boolean) = delegate.setFocusBadgeRequested(enabled)
    override fun setPipeSelection(selectedPipeIndex: Int?, automaticRoutingConfirmed: Boolean) =
        delegate.setPipeSelection(selectedPipeIndex, automaticRoutingConfirmed)
    override fun setSelectedHostInstallPath(path: String?) = delegate.setSelectedHostInstallPath(path)
    override fun onPlayback(sample: DiscordPlaybackSample?) = delegate.onPlayback(sample)
    override fun onPause() = delegate.onPause()
    override fun onStop() = delegate.onStop()
    override fun onRemoteTakeover() = delegate.onRemoteTakeover()
    override fun onSuspend() = delegate.onSuspend()
    override fun onResume() = delegate.onResume()
    override fun retry() = delegate.retry()
    override fun pump() = delegate.pump()
    override fun nextWakeDelayMs(): Long? = delegate.nextWakeDelayMs()
    override fun shutdown() = delegate.shutdown()
}

/**
 * Off-UI Discord service: owns read-only inventory refresh, opt-in RPC publisher lifecycle, persistent
 * preferences and the DPAPI-protected Vencord checkout path. Construction is probe-free: the scanner,
 * managers and publisher are only exercised by explicit Refresh, user preference actions, playback
 * observation while opted-in, or shutdown. It never installs plugins, runs git/pnpm/CLI or uses the network.
 */
class DesktopDiscordService(
    private val profileDir: Path,
    private val prefs: FilePrefs,
    private val roots: DiscordRoots,
    private val scannerProvider: (Path?) -> DiscordScannerPort,
    private val vencordManager: DiscordVencordManager,
    private val phoecordManager: DiscordPhoeCordManager,
    private val protector: SecretProtector,
    private val picker: (String) -> Path?,
    private val publisherFactory: (DiscordPublisherConfig) -> DiscordRpcPublisherPort,
    private val clock: DiscordClock = SystemDiscordClock,
    private val fs: DiscordFileSystem = RealDiscordFileSystem(),
    override val runtimeAvailable: Boolean = true,
    private val externalScope: CoroutineScope? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val folderPicker: DesktopFolderPicker? = null,
) : DesktopDiscordController {
    companion object {
        const val KEY_ENABLED = "discord.enabled"
        const val KEY_CLIENT_ID = "discord.client_id"
        const val KEY_SHOW_INSTRUMENTAL = "discord.show_instrumental"
        const val KEY_KEEP_CUSTOM_STATUS = "discord.keep_custom_status"
        const val KEY_FILTER_VENCORD = "discord.filter.vencord.desired"
        const val KEY_FILTER_PHOECORD = "discord.filter.phoecord.desired"
        const val KEY_VENCORD_CHECKOUT = "discord.vencord.checkout.v1"
        const val KEY_PHOECORD_NETWORK_OPT_IN = "discord.phoecord.network_opt_in"
        const val INVALID_CLIENT_ID_MARKER = "!invalid_client_id"
        const val OPT_OUT_PENDING_FILE = "discord.enabled.optout.pending"
        const val CHECKOUT_ENTROPY_TEXT = "xmusic.discord.vencord.checkout.v1"
        const val CHECKOUT_DESCRIPTION = "xMusic Vencord Checkout"
        const val MAX_CHECKOUT_PATH_CHARS = 4096
        const val MAX_CHECKOUT_PATH_BYTES = 8192
        const val MAX_CHECKOUT_BLOB_BYTES = 64 * 1024
        const val MAX_CHECKOUT_ENCODED_CHARS = 96 * 1024
        val CHECKOUT_ENTROPY: ByteArray = CHECKOUT_ENTROPY_TEXT.toByteArray(Charsets.UTF_8)

        /**
         * Production factory for Windows hosts. Uses the existing scanner/manager/publisher implementations and
         * the shared EDT directory picker. Must not be called in smoke or non-Windows runs.
         */
        internal fun createWindows(
            profileDir: Path,
            prefs: FilePrefs,
            picker: (String) -> Path? = { null },
            protector: SecretProtector,
            clock: DiscordClock = SystemDiscordClock,
            fs: DiscordFileSystem = RealDiscordFileSystem(),
            processes: DiscordProcessSource = WindowsDiscordProbes.processSource(),
            pipes: DiscordPipeSource = WindowsDiscordProbes.pipeSource(),
            publisherFactory: ((DiscordPublisherConfig) -> DiscordRpcPublisherPort)? = null,
            externalScope: CoroutineScope? = null,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            folderPicker: DesktopFolderPicker? = sharedDesktopFolderPicker,
        ): DesktopDiscordService {
            val roots = WindowsDiscordRoots.resolve(profileDir)
            val mutex = if (WindowsDiscordProbes.isWindows) WindowsDiscordMutex() else InMemoryDiscordMutex()
            val scannerProvider: (Path?) -> DiscordScannerPort = { checkout ->
                val scanner = DiscordInventoryScanner(
                    roots = roots,
                    fs = fs,
                    processes = processes,
                    pipes = pipes,
                    clock = clock,
                    vencordCheckout = checkout,
                )
                DiscordScannerPort { revision -> scanner.scan(revision) }
            }
            val resolvedPublisherFactory: (DiscordPublisherConfig) -> DiscordRpcPublisherPort = publisherFactory
                ?: { config ->
                    DiscordRpcPublisherAdapter(
                        DiscordRpcPublisher(
                            clock = clock,
                            focusBadgeRequested = config.focusBadgeRequested,
                        ),
                    )
                }
            return DesktopDiscordService(
                profileDir = profileDir,
                prefs = prefs,
                roots = roots,
                scannerProvider = scannerProvider,
                vencordManager = DiscordVencordManager(roots, fs, mutex, clock),
                phoecordManager = DiscordPhoeCordManager(roots, fs, mutex, clock),
                protector = protector,
                picker = picker,
                publisherFactory = resolvedPublisherFactory,
                clock = clock,
                fs = fs,
                runtimeAvailable = true,
                externalScope = externalScope,
                ioDispatcher = ioDispatcher,
                folderPicker = folderPicker,
            )
        }
    }

    private enum class PlaybackMode { NONE, PLAYING, PAUSED, STOPPED, REMOTE }

    private data class BoundPublisher(val port: DiscordRpcPublisherPort, val generation: Long)

    private data class PublisherInit(
        val bound: BoundPublisher,
        val normalizedId: String,
        val focusBadge: Boolean,
        val pipeIndex: Int?,
    )

    private class RefreshHandle {
        var deferred: kotlinx.coroutines.Deferred<DiscordInventory?>? = null
    }

    private val _state = MutableStateFlow(DesktopDiscordState())
    override val state: StateFlow<DesktopDiscordState> = _state

    private val serviceJob = SupervisorJob()
    private val ownsScope = externalScope == null
    private val serviceScope = externalScope ?: CoroutineScope(serviceJob + ioDispatcher)
    private val lock = Any()
    private val checkoutLock = Any()
    private val pickerStartLock = Any()
    private val refreshLock = Any()
    private val closed = AtomicBoolean(false)
    @Volatile private var fenced = false
    private val publicationExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "xmusic-discord-publisher").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    private var revision = 0L
    private var checkoutPath: Path? = null
    private var activePickerRequest: DesktopFolderPickerRequest? = null
    private var checkoutGeneration = 0L
    private var publisher: DiscordRpcPublisherPort? = null
    private var publisherGeneration = 0L
    private var publisherObserver: Job? = null
    private var pumpJob: Job? = null
    private var pumpGeneration = 0L
    private var publicationEpoch = 0L
    private var refreshDeferred: kotlinx.coroutines.Deferred<DiscordInventory?>? = null
    private var lastObservation: DiscordPlaybackSnapshot? = null
    private var hasFreshObservation = true
    private var lastMode: PlaybackMode = PlaybackMode.NONE
    private var lastFingerprint: String? = null
    private var suspended = false
    private var selectedPipeIndex: Int? = null

    init {
        if (!runtimeAvailable) {
            _state.value = DesktopDiscordState(
                availability = DesktopDiscordAvailability.UNAVAILABLE,
                rpcStatus = DiscordRpcStatus.OFF,
            )
        } else {
            loadState()
            var createdInit: PublisherInit? = null
            synchronized(lock) {
                val snapshot = _state.value
                if (snapshot.enabled && snapshot.clientIdValid) {
                    createdInit = ensurePublisherLocked()
                }
            }
            createdInit?.let { startPublisher(it) }
            applyLastObservationIfFresh()
        }
    }

    private fun optOutPendingFile(): Path = profileDir.resolve(OPT_OUT_PENDING_FILE)

    private fun isOptOutPending(): Boolean = try {
        Files.exists(optOutPendingFile())
    } catch (_: Throwable) {
        false
    }

    private fun markOptOutPending() {
        try {
            Files.createDirectories(profileDir)
            Files.writeString(
                optOutPendingFile(),
                "1",
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE,
            )
        } catch (_: Throwable) {
            // If even the sidecar cannot be written the in-memory warning + retry path still applies.
        }
    }

    private fun clearOptOutPending() {
        try {
            Files.deleteIfExists(optOutPendingFile())
        } catch (_: Throwable) {
            // Best effort.
        }
    }

    private fun loadState() {
        val optOutPending = isOptOutPending()
        val enabled = if (optOutPending) false else prefs.get(KEY_ENABLED) == "1"
        val rawClientId = prefs.get(KEY_CLIENT_ID).orEmpty()
        val validation = if (rawClientId == INVALID_CLIENT_ID_MARKER) {
            DiscordPolicy.AppIdValidation(false, null)
        } else {
            DiscordPolicy.validatePrefAppId(rawClientId)
        }
        val effective = if (validation.ok) validation.id else null
        val showInstrumental = prefs.get(KEY_SHOW_INSTRUMENTAL)?.let { it != "0" } ?: true
        val keepCustomStatus = prefs.get(KEY_KEEP_CUSTOM_STATUS)?.let { it != "0" } ?: true
        val vencordDesired = prefs.get(KEY_FILTER_VENCORD) == "1"
        val phoecordDesired = prefs.get(KEY_FILTER_PHOECORD) == "1"

        var blocked = false
        var checkoutError: DiscordCheckoutError? = null
        var lastError: String? = if (!validation.ok) "INVALID_CLIENT_ID" else null
        if (optOutPending) lastError = "DISCORD_ENABLED_NOT_SAVED"
        val rawCheckout = prefs.get(KEY_VENCORD_CHECKOUT)
        if (rawCheckout != null) {
            when (val decoded = decodeCheckoutBlob(rawCheckout)) {
                is CheckoutDecode.Ok -> {
                    checkoutPath = decoded.path
                }
                is CheckoutDecode.Failed -> {
                    blocked = true
                    checkoutError = DiscordCheckoutError.SAVED_BLOB_UNREADABLE
                    lastError = "SAVED_BLOB_UNREADABLE"
                }
            }
        }
        _state.value = DesktopDiscordState(
            availability = DesktopDiscordAvailability.AVAILABLE,
            enabled = enabled,
            clientIdInput = rawClientId,
            clientIdValid = validation.ok,
            effectiveClientId = effective,
            showInstrumental = showInstrumental,
            keepCustomStatus = keepCustomStatus,
            vencordFilterDesired = vencordDesired,
            phoecordFilterDesired = phoecordDesired,
            rpcStatus = if (enabled && !validation.ok) DiscordRpcStatus.INVALID_ID else DiscordRpcStatus.OFF,
            rpcEffectiveClientId = effective,
            lastError = lastError,
            checkoutDisplayName = checkoutPath?.let(::displayName),
            checkoutBlocked = blocked,
            checkoutSessionOnly = false,
            checkoutError = checkoutError,
            checkoutInvalidReason = null,
            enabledPersistFailed = optOutPending,
        )
    }

    override suspend fun refresh(): DiscordInventory? {
        if (!runtimeAvailable || closed.get() || fenced) return null
        val handle = RefreshHandle()
        var deferred: kotlinx.coroutines.Deferred<DiscordInventory?>? = null
        synchronized(refreshLock) {
            if (closed.get() || fenced) return null
            val existing = refreshDeferred
            if (existing != null) {
                deferred = existing
            } else {
                val created = serviceScope.async(start = CoroutineStart.LAZY) {
                    try {
                        runRefresh()
                    } finally {
                        synchronized(refreshLock) {
                            if (refreshDeferred === handle.deferred) refreshDeferred = null
                        }
                    }
                }
                handle.deferred = created
                refreshDeferred = created
                deferred = created
                created.start()
            }
        }
        return deferred?.await()
    }

    private suspend fun runRefresh(): DiscordInventory? {
        if (closed.get() || fenced) return null
        _state.update { it.copy(scanning = true, lastError = null) }
        return try {
            val captured = synchronized(checkoutLock) {
                Triple(checkoutPath, checkoutGeneration, ++revision)
            }
            val target: Path? = captured.first
            val generation: Long = captured.second
            val rev: Long = captured.third
            val raw = withContext(ioDispatcher) {
                blockingIo { scannerProvider(target).scan(rev) }
            }
            if (closed.get() || fenced) return null
            val vencordStatus = withContext(ioDispatcher) {
                runCatching { blockingIo { vencordManager.status(target) } }.getOrNull()
            }
            val phoecordStatus = withContext(ioDispatcher) {
                runCatching { blockingIo { phoecordManager.inspect() } }.getOrNull()
            }
            if (closed.get() || fenced) return null
            val sanitized = sanitizeDiscordInventory(raw)
            val checkedMono = clock.monoMs
            var committed: DiscordInventory? = null
            var initAfter: PublisherInit? = null
            var blockedBound: BoundPublisher? = null
            var replayAfter = false
            synchronized(checkoutLock) {
                if (closed.get() || fenced) return null
                if (checkoutGeneration != generation) {
                    _state.update { it.copy(scanning = false) }
                    return null
                }
                val reconciled = reconcileVencordEvidence(sanitized, target, vencordStatus)
                val invalidReason = when {
                    target == null -> null
                    vencordStatus != null && vencordStatus.state == DiscordPluginState.UNKNOWN &&
                        vencordStatus.reason != null -> vencordStatus.reason
                    vencordStatus != null -> null
                    else -> null
                }
                synchronized(lock) {
                    _state.update { current ->
                        current.copy(
                            inventory = reconciled,
                            inventoryCheckedAtMonoMs = checkedMono,
                            scanning = false,
                            vencordStatus = vencordStatus,
                            phoecordStatus = phoecordStatus,
                            checkoutInvalidReason = invalidReason,
                        )
                    }
                    val snap = _state.value
                    val conflict = isVencordIncompatible(snap.effectiveClientId, vencordStatus)
                    if (conflict) {
                        _state.update { it.copy(rpcIdPolicyBlocked = true, lastError = "VENCORD_ID_MISMATCH") }
                        if (publisher != null) {
                            blockedBound = detachPublisherLocked(DiscordRpcStatus.OFF)
                        }
                    } else if (snap.rpcIdPolicyBlocked) {
                        _state.update { it.copy(rpcIdPolicyBlocked = false) }
                        if (snap.enabled && snap.clientIdValid && publisher == null) {
                            initAfter = ensurePublisherLocked()
                            replayAfter = true
                        }
                    }
                }
                committed = reconciled
            }
            blockedBound?.let { shutdownDetachedPublisher(it, optOut = true) }
            initAfter?.let { init ->
                startPublisher(init)
                if (replayAfter) applyLastObservationIfFresh()
            }
            committed
        } catch (ce: CancellationException) {
            _state.update { it.copy(scanning = false) }
            throw ce
        } catch (_: Throwable) {
            _state.update { it.copy(scanning = false, lastError = "SCAN_FAILED") }
            null
        }
    }

    private suspend fun <T> blockingIo(block: () -> T): T =
        if (ioDispatcher == Dispatchers.Unconfined) block() else runInterruptible { block() }

    private fun reconcileVencordEvidence(
        inventory: DiscordInventory,
        checkout: Path?,
        status: VencordStatus?,
    ): DiscordInventory {
        if (checkout == null || status == null) return inventory
        return inventory.copy(
            bindings = inventory.bindings.map { binding ->
                if (binding.loaderId.startsWith("vencord")) {
                    binding.copy(
                        plugin = status.state,
                        enabled = if (status.enabled != DiscordFact.UNKNOWN) status.enabled else binding.enabled,
                    )
                } else {
                    binding
                }
            },
        )
    }

    override fun onPlaybackState(snapshot: DiscordPlaybackSnapshot) {
        if (!runtimeAvailable || closed.get() || fenced) return
        try {
            synchronized(lock) {
                lastObservation = snapshot
                if (suspended) return
                hasFreshObservation = true
            }
            applyObservation(snapshot)
        } catch (_: Throwable) {
            _state.update { it.copy(lastError = "RPC_UPDATE_FAILED") }
        }
    }

    override fun onSuspend() {
        if (!runtimeAvailable || closed.get() || fenced) return
        var bound: BoundPublisher? = null
        synchronized(lock) {
            suspended = true
            hasFreshObservation = false
            publicationEpoch++
            lastMode = PlaybackMode.NONE
            lastFingerprint = null
            bound = boundLocked()
        }
        bound?.let { b ->
            invokeLifecycle("RPC_SUSPEND_FAILED", b) { it.onSuspend() }
        }
    }

    override fun onResume() {
        if (!runtimeAvailable || closed.get() || fenced) return
        var bound: BoundPublisher? = null
        synchronized(lock) {
            if (!suspended) return
            suspended = false
            hasFreshObservation = false
            publicationEpoch++
            lastMode = PlaybackMode.NONE
            lastFingerprint = null
            bound = boundLocked()
        }
        bound?.let { b ->
            invokeLifecycle("RPC_RESUME_FAILED", b) { it.onResume() }
        }
        // No replay: a fresh eligible observation after suspend is required.
    }

    override fun retryRpc() {
        if (!runtimeAvailable || closed.get() || fenced) return
        var bound: BoundPublisher? = null
        var publisherInit: PublisherInit? = null
        var replay = false
        synchronized(lock) {
            val pub = publisher
            if (pub != null) {
                bound = boundLocked()
            } else {
                val snapshot = _state.value
                if (!snapshot.enabled) return
                if (!DiscordPolicy.validatePrefAppId(snapshot.clientIdInput).ok) {
                    _state.update {
                        it.copy(
                            clientIdValid = false,
                            effectiveClientId = null,
                            rpcEffectiveClientId = null,
                            rpcStatus = DiscordRpcStatus.INVALID_ID,
                            lastError = "INVALID_CLIENT_ID",
                        )
                    }
                    return
                }
                publisherInit = ensurePublisherLocked()
                replay = true
            }
        }
        bound?.let { b ->
            submitPublication("RPC_RETRY_FAILED", b, guardEpoch = null) { it.retry() }
        }
        publisherInit?.let { i ->
            startPublisher(i)
            if (replay) applyLastObservationIfFresh()
        }
    }

    override fun selectRpcPipe(index: Int) {
        if (!runtimeAvailable || closed.get() || fenced) return
        if (index !in 0..999) return
        var bound: BoundPublisher? = null
        synchronized(lock) {
            selectedPipeIndex = index
            _state.update { it.copy(selectedRpcPipeIndex = index) }
            bound = boundLocked()
        }
        bound?.let { b ->
            invokeLifecycle("RPC_PIPE_SELECTION_FAILED", b) { it.setPipeSelection(index, false) }
        }
    }

    override fun clearRpcPipeSelection() {
        if (!runtimeAvailable || closed.get() || fenced) return
        var bound: BoundPublisher? = null
        synchronized(lock) {
            selectedPipeIndex = null
            _state.update { it.copy(selectedRpcPipeIndex = null) }
            bound = boundLocked()
        }
        bound?.let { b ->
            invokeLifecycle("RPC_PIPE_SELECTION_FAILED", b) { it.setPipeSelection(null, false) }
        }
    }

    override fun retryPersist() {
        if (!runtimeAvailable) return
        val pending = synchronized(lock) {
            if (_state.value.enabledPersistFailed) (if (_state.value.enabled) "1" else "0") else null
        }
        val ok = try {
            if (pending != null) prefs.putChecked(KEY_ENABLED, pending) else prefs.flush()
        } catch (_: Throwable) {
            false
        }
        synchronized(lock) {
            if (ok) {
                clearOptOutPending()
                _state.update {
                    it.copy(
                        enabledPersistFailed = false,
                        lastError = if (it.lastError == "DISCORD_ENABLED_NOT_SAVED") null else it.lastError,
                    )
                }
            } else {
                if (!_state.value.enabled) markOptOutPending()
                _state.update { it.copy(enabledPersistFailed = true, lastError = "DISCORD_ENABLED_NOT_SAVED") }
            }
        }
    }

    private fun persistPref(key: String, value: String): Boolean {
        val pendingEnabled = synchronized(lock) {
            if (_state.value.enabledPersistFailed) (if (_state.value.enabled) "1" else "0") else null
        }
        val ok = try {
            if (pendingEnabled != null && key != KEY_ENABLED) {
                prefs.putBatch(mapOf(key to value, KEY_ENABLED to pendingEnabled))
            } else {
                prefs.putChecked(key, value)
            }
        } catch (_: Throwable) {
            false
        }
        if (ok) {
            synchronized(lock) {
                if (_state.value.enabledPersistFailed) {
                    clearOptOutPending()
                    _state.update {
                        it.copy(
                            enabledPersistFailed = false,
                            lastError = if (it.lastError == "DISCORD_ENABLED_NOT_SAVED") null else it.lastError,
                        )
                    }
                }
            }
        }
        return ok
    }

    override fun setEnabled(enabled: Boolean) {
        if (!runtimeAvailable || closed.get() || fenced) return
        if (!enabled) {
            // Stop publishing immediately; persistence is attempted and reported independently.
            var bound: BoundPublisher? = null
            synchronized(lock) {
                _state.update { it.copy(enabled = false) }
                bound = detachPublisherLocked(DiscordRpcStatus.OFF)
            }
            bound?.let { shutdownDetachedPublisher(it, optOut = true) }
            val persisted = try {
                prefs.putChecked(KEY_ENABLED, "0")
            } catch (_: Throwable) {
                false
            }
            if (persisted) clearOptOutPending() else markOptOutPending()
            synchronized(lock) {
                _state.update {
                    it.copy(
                        enabled = false,
                        enabledPersistFailed = !persisted,
                        lastError = if (!persisted) {
                            "DISCORD_ENABLED_NOT_SAVED"
                        } else if (it.lastError == "DISCORD_ENABLED_NOT_SAVED") {
                            null
                        } else {
                            it.lastError
                        },
                    )
                }
            }
            return
        }
        val persisted = try {
            prefs.putChecked(KEY_ENABLED, "1")
        } catch (_: Throwable) {
            false
        }
        if (persisted) clearOptOutPending()
        var bound: BoundPublisher? = null
        var publisherInit: PublisherInit? = null
        var replay = false
        synchronized(lock) {
            _state.update {
                it.copy(
                    enabled = true,
                    enabledPersistFailed = !persisted,
                    lastError = if (!persisted) {
                        "DISCORD_ENABLED_NOT_SAVED"
                    } else if (it.lastError == "DISCORD_ENABLED_NOT_SAVED") {
                        null
                    } else {
                        it.lastError
                    },
                )
            }
            val validation = DiscordPolicy.validatePrefAppId(_state.value.clientIdInput)
            if (!validation.ok) {
                bound = detachPublisherLocked(DiscordRpcStatus.INVALID_ID)
                _state.update {
                    it.copy(
                        clientIdValid = false,
                        effectiveClientId = null,
                        rpcEffectiveClientId = null,
                        rpcStatus = DiscordRpcStatus.INVALID_ID,
                        lastError = "INVALID_CLIENT_ID",
                    )
                }
            } else {
                publisherInit = ensurePublisherLocked()
                replay = true
            }
        }
        bound?.let { shutdownDetachedPublisher(it, optOut = true) }
        publisherInit?.let { i ->
            startPublisher(i)
            if (replay) applyLastObservationIfFresh()
        }
    }

    override fun setClientId(raw: String) {
        if (!runtimeAvailable || closed.get() || fenced) return
        val validation = DiscordPolicy.validatePrefAppId(raw)
        if (!validation.ok || validation.id == null) {
            // Fail closed with a bounded invalid marker: never store arbitrary pasted text that could become a
            // valid canonical ID after truncation/trimming on restart.
            val persisted = persistPref(KEY_CLIENT_ID, INVALID_CLIENT_ID_MARKER)
            var bound: BoundPublisher? = null
            synchronized(lock) {
                val status = if (_state.value.enabled) DiscordRpcStatus.INVALID_ID else DiscordRpcStatus.OFF
                bound = detachPublisherLocked(status)
                _state.update {
                    it.copy(
                        clientIdInput = INVALID_CLIENT_ID_MARKER,
                        clientIdValid = false,
                        effectiveClientId = null,
                        rpcEffectiveClientId = null,
                        rpcStatus = status,
                        rpcIdPolicyBlocked = false,
                        enabledPersistFailed = if (!persisted) true else it.enabledPersistFailed,
                        lastError = if (!persisted) "DISCORD_ENABLED_NOT_SAVED" else "INVALID_CLIENT_ID",
                    )
                }
            }
            bound?.let { shutdownDetachedPublisher(it, optOut = true) }
            return
        }
        val normalized = normalizeClientIdPreference(raw)
        val persisted = persistPref(KEY_CLIENT_ID, normalized)
        var bound: BoundPublisher? = null
        var publisherInit: PublisherInit? = null
        var replay = false
        synchronized(lock) {
            val snap = _state.value
            val incompatible = isVencordIncompatible(validation.id, snap.vencordStatus)
            _state.update {
                it.copy(
                    clientIdInput = normalized,
                    clientIdValid = true,
                    effectiveClientId = validation.id,
                    lastError = when {
                        !persisted -> "DISCORD_ENABLED_NOT_SAVED"
                        incompatible -> "VENCORD_ID_MISMATCH"
                        it.lastError == "INVALID_CLIENT_ID" || it.lastError == "VENCORD_ID_MISMATCH" -> null
                        else -> it.lastError
                    },
                    enabledPersistFailed = if (!persisted) true else it.enabledPersistFailed,
                    rpcIdPolicyBlocked = incompatible,
                )
            }
            if (incompatible) {
                bound = detachPublisherLocked(DiscordRpcStatus.OFF)
                _state.update { it.copy(rpcEffectiveClientId = null, lastError = "VENCORD_ID_MISMATCH") }
            } else {
                val pub = publisher
                if (pub != null) {
                    bound = boundLocked()
                } else if (_state.value.enabled) {
                    publisherInit = ensurePublisherLocked()
                    replay = true
                } else {
                    bound = null
                }
            }
        }
        bound?.let { b ->
            if (_state.value.rpcIdPolicyBlocked) {
                shutdownDetachedPublisher(b, optOut = true)
            } else {
                // Valid ID change drives the publisher's existing desired sample directly; no replay that would
                // reset D2's per-transition retry budget.
                submitPublication("RPC_CLIENT_ID_FAILED", b, guardEpoch = null) { it.setClientId(normalized) }
            }
        }
        publisherInit?.let { i ->
            startPublisher(i)
            if (replay) applyLastObservationIfFresh()
        }
    }

    override fun setShowInstrumental(enabled: Boolean) {
        if (!runtimeAvailable || closed.get() || fenced) return
        persistPref(KEY_SHOW_INSTRUMENTAL, if (enabled) "1" else "0")
        var bound: BoundPublisher? = null
        synchronized(lock) {
            _state.update { it.copy(showInstrumental = enabled) }
            bound = boundLocked()
        }
        bound?.let { b ->
            submitPublication("RPC_FOCUS_PREF_FAILED", b, guardEpoch = null) { it.setFocusBadgeRequested(enabled) }
            applyLastObservationIfFresh()
        }
    }

    override fun setKeepCustomStatus(enabled: Boolean) {
        if (!runtimeAvailable || closed.get() || fenced) return
        persistPref(KEY_KEEP_CUSTOM_STATUS, if (enabled) "1" else "0")
        _state.update { it.copy(keepCustomStatus = enabled) }
    }

    override fun setVencordFilterDesired(enabled: Boolean) {
        if (!runtimeAvailable || closed.get() || fenced) return
        // Preference only: never authorizes automatic staging/writes or pnpm/git/CLI execution.
        persistPref(KEY_FILTER_VENCORD, if (enabled) "1" else "0")
        _state.update { it.copy(vencordFilterDesired = enabled) }
    }

    override fun setPhoecordFilterDesired(enabled: Boolean) {
        if (!runtimeAvailable || closed.get() || fenced) return
        // Tier 1 read-only: persists the choice only; xMusic never installs a Gateway-frame filter.
        persistPref(KEY_FILTER_PHOECORD, if (enabled) "1" else "0")
        _state.update { it.copy(phoecordFilterDesired = enabled) }
    }

    override fun chooseVencordCheckout() {
        if (!runtimeAvailable || closed.get() || fenced) return
        val title = tr("Выбрать исходники Vencord", "Choose Vencord source checkout")
        val asyncPicker = folderPicker
        if (asyncPicker != null) {
            // Serialize picker startup/registration with close(): close must never abandon a request that was
            // already opened but not yet recorded as active.
            synchronized(pickerStartLock) {
                if (closed.get() || fenced) return
                val startGeneration = synchronized(checkoutLock) { checkoutGeneration }
                var requestRef: DesktopFolderPickerRequest? = null
                val request = asyncPicker.open(title) { picked ->
                    synchronized(checkoutLock) {
                        if (requestRef != null && activePickerRequest === requestRef) activePickerRequest = null
                    }
                    if (picked != null && !closed.get() && !fenced) {
                        serviceScope.launch { applyChosenVencordCheckout(picked, startGeneration) }
                    }
                }
                requestRef = request
                if (request == null) return
                var cancelRequest: DesktopFolderPickerRequest? = null
                var previousRequest: DesktopFolderPickerRequest? = null
                synchronized(checkoutLock) {
                    if (closed.get() || fenced) {
                        cancelRequest = request
                    } else if (request.isActive) {
                        val previous = activePickerRequest
                        if (previous != null && previous !== request) previousRequest = previous
                        activePickerRequest = request
                    }
                }
                previousRequest?.let { runCatching { it.cancel() } }
                cancelRequest?.let { runCatching { it.cancel() } }
            }
            return
        }
        val startGeneration = synchronized(checkoutLock) { checkoutGeneration }
        val picked = try {
            picker(title)
        } catch (_: Throwable) {
            null
        } ?: return
        applyChosenVencordCheckout(picked, startGeneration)
    }

    private fun applyChosenVencordCheckout(picked: Path, expectedGeneration: Long? = null) {
        if (closed.get() || fenced) return
        synchronized(checkoutLock) {
            if (closed.get() || fenced) return
            // Generation is validated under the same mutation lock as clear/apply: a delayed picker result must
            // never overwrite a checkout that changed or was cleared after the dialog opened.
            if (expectedGeneration != null && checkoutGeneration != expectedGeneration) return
            val check = try {
                vencordManager.validateCheckout(picked)
            } catch (_: Throwable) {
                null
            }
            val canonical = check?.canonical
            if (check == null || !check.ok || canonical == null) {
                val reason = check?.reason ?: "VALIDATION_FAILED"
                _state.update {
                    it.copy(
                        checkoutInvalidReason = reason,
                        checkoutError = null,
                        lastError = "VENCORD_CHECKOUT_INVALID",
                    )
                }
                return
            }
            val canonicalText = canonical.toString()
            if (canonicalText.length > MAX_CHECKOUT_PATH_CHARS ||
                canonicalText.toByteArray(Charsets.UTF_8).size > MAX_CHECKOUT_PATH_BYTES
            ) {
                _state.update {
                    it.copy(
                        checkoutInvalidReason = "PATH_TOO_LONG",
                        lastError = "VENCORD_CHECKOUT_INVALID",
                    )
                }
                return
            }
            if (closed.get() || fenced) return
            val status = try {
                vencordManager.status(canonical)
            } catch (_: Throwable) {
                null
            }
            val plain = canonicalText.toByteArray(Charsets.UTF_8)
            val blob: ByteArray? = try {
                protector.protect(plain, CHECKOUT_ENTROPY, CHECKOUT_DESCRIPTION)
            } catch (_: Throwable) {
                null
            } finally {
                plain.fill(0)
            }
            if (closed.get() || fenced) return
            fun commitSessionOnly(error: DiscordCheckoutError, lastError: String) {
                checkoutPath = canonical
                checkoutGeneration++
                _state.update {
                    it.copy(
                        inventory = null,
                        inventoryCheckedAtMonoMs = null,
                        checkoutDisplayName = displayName(canonical),
                        checkoutBlocked = false,
                        checkoutSessionOnly = true,
                        checkoutError = error,
                        checkoutInvalidReason = null,
                        vencordStatus = status,
                        lastError = lastError,
                    )
                }
            }
            if (blob == null || blob.isEmpty() || blob.size > MAX_CHECKOUT_BLOB_BYTES) {
                commitSessionOnly(DiscordCheckoutError.PROTECT_FAILED, "VENCORD_CHECKOUT_PROTECT_FAILED")
                return
            }
            val encoded = Base64.getEncoder().encodeToString(blob)
            if (encoded.length > MAX_CHECKOUT_ENCODED_CHARS) {
                commitSessionOnly(DiscordCheckoutError.PROTECT_FAILED, "VENCORD_CHECKOUT_PROTECT_FAILED")
                return
            }
            if (closed.get() || fenced) return
            val persisted = try {
                prefs.putBatchTransactional(mapOf(KEY_VENCORD_CHECKOUT to encoded))
            } catch (_: Throwable) {
                false
            }
            if (!persisted) {
                commitSessionOnly(DiscordCheckoutError.WRITE_FAILED, "VENCORD_CHECKOUT_WRITE_FAILED")
                return
            }
            if (closed.get() || fenced) return
            checkoutPath = canonical
            checkoutGeneration++
            _state.update {
                it.copy(
                    inventory = null,
                    inventoryCheckedAtMonoMs = null,
                    checkoutDisplayName = displayName(canonical),
                    checkoutBlocked = false,
                    checkoutSessionOnly = false,
                    checkoutError = null,
                    checkoutInvalidReason = null,
                    vencordStatus = status,
                    lastError = if (it.lastError?.startsWith("VENCORD_CHECKOUT") == true) null else it.lastError,
                )
            }
        }
    }

    override fun clearVencordCheckout() {
        if (!runtimeAvailable || closed.get() || fenced) return
        synchronized(checkoutLock) {
            if (closed.get() || fenced) return
            val persisted = try {
                prefs.putBatchTransactional(mapOf(KEY_VENCORD_CHECKOUT to null))
            } catch (_: Throwable) {
                false
            }
            if (!persisted) {
                _state.update {
                    it.copy(
                        checkoutError = DiscordCheckoutError.CLEAR_FAILED,
                        lastError = "VENCORD_CHECKOUT_CLEAR_FAILED",
                    )
                }
                return
            }
            if (closed.get() || fenced) return
            checkoutPath = null
            checkoutGeneration++
            _state.update {
                it.copy(
                    inventory = null,
                    inventoryCheckedAtMonoMs = null,
                    checkoutDisplayName = null,
                    checkoutBlocked = false,
                    checkoutSessionOnly = false,
                    checkoutError = null,
                    checkoutInvalidReason = null,
                    vencordStatus = null,
                    lastError = if (it.lastError?.startsWith("VENCORD_CHECKOUT") == true) null else it.lastError,
                )
            }
        }
    }

    override fun fenceShutdown() {
        if (!runtimeAvailable) return
        if (closed.get()) return
        fenced = true
        var bound: BoundPublisher? = null
        synchronized(lock) {
            publicationEpoch++
            pumpGeneration++
            pumpJob?.cancel()
            pumpJob = null
            publisherObserver?.cancel()
            publisherObserver = null
            lastMode = PlaybackMode.NONE
            lastFingerprint = null
            bound = boundLocked()
        }
        bound?.let { b ->
            try {
                b.port.onSuspend()
            } catch (_: Throwable) {
                // Fencing never fails teardown; the publisher is shut down in close().
            }
        }
    }

    override suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        val pendingPicker = synchronized(pickerStartLock) {
            synchronized(checkoutLock) {
                val pending = activePickerRequest
                activePickerRequest = null
                pending
            }
        }
        runCatching { pendingPicker?.cancel() }
        fenced = true
        var pending: kotlinx.coroutines.Deferred<DiscordInventory?>? = null
        var pub: BoundPublisher? = null
        synchronized(lock) {
            publicationEpoch++
            pumpGeneration++
            pumpJob?.cancel()
            pumpJob = null
            publisherObserver?.cancel()
            publisherObserver = null
            pub = publisher?.let { BoundPublisher(it, publisherGeneration) }
            publisher = null
            lastMode = PlaybackMode.NONE
            lastFingerprint = null
            _state.update { it.copy(rpcStatus = DiscordRpcStatus.OFF, rpcPipeIndex = null, scanning = false) }
        }
        synchronized(refreshLock) {
            pending = refreshDeferred
            refreshDeferred = null
        }
        pending?.cancel()
        publicationExecutor.shutdownNow()
        try {
            // Shut the publisher first so a blocked refresh join can never delay clearing Discord presence.
            val p = pub
            if (p != null) {
                try {
                    p.port.setOptIn(false)
                } catch (_: Throwable) {
                    // Opt-out failure must still guarantee shutdown.
                } finally {
                    try {
                        p.port.shutdown()
                    } catch (_: Throwable) {
                        _state.update { it.copy(lastError = "RPC_SHUTDOWN_FAILED") }
                    }
                }
            }
        } finally {
            try {
                pending?.let { p ->
                    try {
                        p.join()
                    } catch (_: Throwable) {
                        // Cancellation/join failures must not escape close.
                    }
                }
            } finally {
                synchronized(lock) { _state.update { it.copy(rpcStatus = DiscordRpcStatus.OFF, rpcPipeIndex = null) } }
                if (_state.value.enabledPersistFailed) {
                    val pendingEnabled = synchronized(lock) { if (_state.value.enabled) "1" else "0" }
                    val flushed = try { prefs.putChecked(KEY_ENABLED, pendingEnabled) } catch (_: Throwable) { false }
                    if (flushed) clearOptOutPending()
                }
                publicationExecutor.shutdownNow()
                if (ownsScope) serviceJob.cancel()
            }
        }
    }

    private fun boundLocked(): BoundPublisher? =
        publisher?.let { BoundPublisher(it, publisherGeneration) }

    private fun ensurePublisherLocked(): PublisherInit? {
        if (closed.get() || fenced || publisher != null) return null
        val snapshot = _state.value
        if (!snapshot.enabled) return null
        val validation = DiscordPolicy.validatePrefAppId(snapshot.clientIdInput)
        if (!validation.ok || validation.id == null) {
            _state.update {
                it.copy(
                    clientIdValid = false,
                    effectiveClientId = null,
                    rpcEffectiveClientId = null,
                    rpcStatus = DiscordRpcStatus.INVALID_ID,
                    lastError = "INVALID_CLIENT_ID",
                )
            }
            return null
        }
        if (isVencordIncompatible(validation.id, snapshot.vencordStatus)) {
            _state.update {
                it.copy(
                    rpcIdPolicyBlocked = true,
                    rpcStatus = DiscordRpcStatus.OFF,
                    rpcPipeIndex = null,
                    rpcEffectiveClientId = null,
                    lastError = "VENCORD_ID_MISMATCH",
                )
            }
            return null
        }
        val normalized = normalizeClientIdPreference(snapshot.clientIdInput)
        val created = try {
            publisherFactory(
                DiscordPublisherConfig(
                    clientIdPreference = normalized,
                    effectiveClientId = validation.id,
                    focusBadgeRequested = snapshot.showInstrumental,
                ),
            )
        } catch (_: Throwable) {
            _state.update { it.copy(rpcStatus = DiscordRpcStatus.OFF, lastError = "RPC_INIT_FAILED") }
            return null
        }
        val gen = ++publisherGeneration
        publisher = created
        lastMode = PlaybackMode.NONE
        lastFingerprint = null
        publicationEpoch++
        val bound = BoundPublisher(created, gen)
        return PublisherInit(
            bound = bound,
            normalizedId = normalized,
            focusBadge = snapshot.showInstrumental,
            pipeIndex = selectedPipeIndex,
        )
    }

    private fun startPublisher(init: PublisherInit) {
        observePublisher(init.bound)
        invokeLifecycle("RPC_INIT_FAILED", init.bound) { pub ->
            pub.setClientId(init.normalizedId)
            pub.setFocusBadgeRequested(init.focusBadge)
            pub.setPipeSelection(init.pipeIndex, false)
            pub.setOptIn(true)
        }
    }

    private fun observePublisher(target: BoundPublisher) {
        val job = serviceScope.launch(start = CoroutineStart.LAZY) {
            try {
                target.port.state.collect { publisherState ->
                    var updated = false
                    synchronized(lock) {
                        if (publisher === target.port && publisherGeneration == target.generation &&
                            !closed.get() && !fenced
                        ) {
                            _state.update {
                                it.copy(
                                    rpcStatus = publisherState.status,
                                    rpcPipeIndex = publisherState.pipeIndex,
                                    rpcEffectiveClientId = publisherState.effectiveClientId
                                        ?: it.effectiveClientId,
                                )
                            }
                            updated = true
                        }
                    }
                    if (updated) requestPumpReschedule()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // A broken publisher state stream must never break playback or shutdown.
            }
        }
        synchronized(lock) {
            publisherObserver?.cancel()
            publisherObserver = job
        }
        job.start()
    }

    private fun detachPublisherLocked(forcedStatus: DiscordRpcStatus): BoundPublisher? {
        val current = publisher
        val bound = current?.let { BoundPublisher(it, publisherGeneration) }
        publisher = null
        publisherObserver?.cancel()
        publisherObserver = null
        pumpGeneration++
        pumpJob?.cancel()
        pumpJob = null
        publicationEpoch++
        lastMode = PlaybackMode.NONE
        lastFingerprint = null
        _state.update { snapshot ->
            snapshot.copy(
                rpcStatus = forcedStatus,
                rpcPipeIndex = null,
                rpcEffectiveClientId = if (snapshot.clientIdValid) snapshot.effectiveClientId else null,
            )
        }
        return bound
    }

    private fun shutdownDetachedPublisher(bound: BoundPublisher, optOut: Boolean) {
        try {
            if (optOut) {
                try {
                    bound.port.setOptIn(false)
                } catch (_: Throwable) {
                    _state.update { it.copy(lastError = "RPC_SHUTDOWN_FAILED") }
                }
            }
        } finally {
            try {
                bound.port.shutdown()
            } catch (_: Throwable) {
                _state.update { it.copy(lastError = "RPC_SHUTDOWN_FAILED") }
            }
        }
    }

    private fun syncPublisherState(forcedStatus: DiscordRpcStatus? = null) {
        val current: Pair<DiscordRpcPublisherPort?, Long> = synchronized(lock) { publisher to publisherGeneration }
        val pub = current.first
        val stateValue = try { pub?.state?.value } catch (_: Throwable) { null }
        synchronized(lock) {
            val snappedPub = publisher
            if (snappedPub != null && snappedPub === pub && publisherGeneration == current.second && stateValue != null) {
                _state.update { snapshot ->
                    snapshot.copy(
                        rpcStatus = stateValue.status,
                        rpcPipeIndex = stateValue.pipeIndex,
                        rpcEffectiveClientId = stateValue.effectiveClientId ?: snapshot.effectiveClientId,
                    )
                }
            } else if (snappedPub == null) {
                _state.update { snapshot ->
                    snapshot.copy(
                        rpcStatus = forcedStatus ?: when {
                            snapshot.enabled && !snapshot.clientIdValid -> DiscordRpcStatus.INVALID_ID
                            else -> DiscordRpcStatus.OFF
                        },
                        rpcPipeIndex = null,
                        rpcEffectiveClientId = if (snapshot.clientIdValid) snapshot.effectiveClientId else null,
                    )
                }
            }
        }
    }

    private fun submitPublication(
        code: String,
        bound: BoundPublisher,
        guardEpoch: Long?,
        block: (DiscordRpcPublisherPort) -> Unit,
    ) {
        if (closed.get() || fenced) return
        try {
            publicationExecutor.execute {
                val valid = synchronized(lock) {
                    if (closed.get() || fenced) {
                        false
                    } else if (publisher !== bound.port || publisherGeneration != bound.generation) {
                        false
                    } else if (guardEpoch != null && publicationEpoch != guardEpoch) {
                        false
                    } else {
                        true
                    }
                }
                if (!valid) return@execute
                try {
                    block(bound.port)
                } catch (_: Throwable) {
                    _state.update { it.copy(lastError = code) }
                }
                syncPublisherState()
                requestPumpReschedule()
            }
        } catch (_: RejectedExecutionException) {
            // Service is closing; shutdown handles the publisher.
        }
    }

    private fun invokeLifecycle(
        code: String,
        bound: BoundPublisher,
        block: (DiscordRpcPublisherPort) -> Unit,
    ) {
        try {
            block(bound.port)
        } catch (_: Throwable) {
            _state.update { it.copy(lastError = code) }
        }
        syncPublisherState()
        requestPumpReschedule()
    }

    private fun requestPumpReschedule() {
        if (!runtimeAvailable || closed.get() || fenced) return
        val token = synchronized(lock) {
            val pub = publisher ?: return
            val gen = publisherGeneration
            val wakeGeneration = ++pumpGeneration
            Triple(BoundPublisher(pub, gen), wakeGeneration, publicationEpoch)
        }
        val delayMs = try {
            token.first.port.nextWakeDelayMs()
        } catch (_: Throwable) {
            null
        }
        synchronized(lock) {
            if (closed.get() || fenced) return
            if (publisher !== token.first.port || publisherGeneration != token.first.generation ||
                pumpGeneration != token.second
            ) {
                return
            }
            pumpJob?.cancel()
            pumpJob = null
            if (delayMs == null) return
            val bound = token.first
            val wakeGeneration = token.second
            val job = serviceScope.launch(start = CoroutineStart.LAZY) {
                try {
                    delay(delayMs.coerceAtLeast(0L))
                    dispatchPump(bound, wakeGeneration)
                } catch (ce: CancellationException) {
                    throw ce
                }
            }
            pumpJob = job
            job.start()
        }
    }

    private fun dispatchPump(bound: BoundPublisher, wakeGeneration: Long) {
        if (closed.get() || fenced) return
        try {
            publicationExecutor.execute {
                val valid = synchronized(lock) {
                    if (closed.get() || fenced || publisher !== bound.port ||
                        publisherGeneration != bound.generation || pumpGeneration != wakeGeneration
                    ) {
                        false
                    } else {
                        pumpJob = null
                        true
                    }
                }
                if (!valid) return@execute
                try {
                    bound.port.pump()
                } catch (_: Throwable) {
                    _state.update { it.copy(lastError = "RPC_PUMP_FAILED") }
                }
                syncPublisherState()
                val reschedule = synchronized(lock) {
                    pumpGeneration == wakeGeneration && !closed.get() && !fenced && pumpJob == null
                }
                if (reschedule) requestPumpReschedule()
            }
        } catch (_: RejectedExecutionException) {
            // Closing.
        }
    }

    private fun applyLastObservationIfFresh() {
        if (suspended || !hasFreshObservation || fenced || closed.get()) return
        applyObservation(lastObservation)
    }

    private fun applyObservation(observation: DiscordPlaybackSnapshot?) {
        if (!runtimeAvailable || closed.get() || fenced || observation == null) return
        var lifecycleBlock: ((DiscordRpcPublisherPort) -> Unit)? = null
        var lifecycleCode = "RPC_UPDATE_FAILED"
        var sampleToSend: DiscordPlaybackSample? = null
        var bound: BoundPublisher? = null
        var taskEpoch = 0L
        synchronized(lock) sync@{
            if (closed.get() || fenced || suspended) return
            val pub = publisher ?: return
            val currentBound = BoundPublisher(pub, publisherGeneration)
            val ui = observation.ui
            val remote = observation.remoteActive || ui.remoteDevice != null
            if (remote) {
                if (lastMode != PlaybackMode.REMOTE) {
                    publicationEpoch++
                    lastMode = PlaybackMode.REMOTE
                    lastFingerprint = null
                    bound = currentBound
                    lifecycleBlock = { it.onRemoteTakeover() }
                }
                return@sync
            }
            val current = ui.current
            if (current == null) {
                if (lastMode == PlaybackMode.PLAYING || lastMode == PlaybackMode.PAUSED) {
                    publicationEpoch++
                    lastMode = PlaybackMode.STOPPED
                    lastFingerprint = null
                    bound = currentBound
                    lifecycleBlock = { it.onStop() }
                } else {
                    lastMode = PlaybackMode.STOPPED
                    lastFingerprint = null
                }
                return@sync
            }
            val load = ui.load
            val blockedLoad = ui.audioDeviceError != null ||
                load !is Load.Idle ||
                ui.remoteDevice != null
            if (blockedLoad) {
                if (lastMode == PlaybackMode.PLAYING) {
                    publicationEpoch++
                    lastMode = PlaybackMode.PAUSED
                    lastFingerprint = null
                    bound = currentBound
                    lifecycleBlock = { it.onPause() }
                } else if (lastMode == PlaybackMode.NONE) {
                    lastMode = PlaybackMode.PAUSED
                }
                return@sync
            }
            if (!ui.playing || !ui.wantPlay) {
                if (lastMode == PlaybackMode.PLAYING) {
                    publicationEpoch++
                    lastMode = PlaybackMode.PAUSED
                    lastFingerprint = null
                    bound = currentBound
                    lifecycleBlock = { it.onPause() }
                } else if (lastMode == PlaybackMode.NONE) {
                    lastMode = PlaybackMode.PAUSED
                }
                return@sync
            }
            val duration = observation.progress.durationMs.takeIf { it > 0L }
                ?: current.durationMs.takeIf { it > 0L }
            val focusActive = _state.value.showInstrumental && ui.vocalOff && ui.vocalReady
            val sample = DiscordPlaybackSample(
                track = DiscordTrackMetadata(
                    title = current.title,
                    artists = current.artists,
                    artistIds = current.artistIds,
                    album = current.album,
                    albumId = current.albumId,
                    videoId = current.videoId,
                    artworkUrl = current.thumb,
                ),
                sampledAtUtcMs = clock.utcMs,
                positionMs = observation.progress.positionMs.coerceAtLeast(0L),
                durationMs = duration,
                playing = true,
                focusActive = focusActive,
                seekRevision = observation.progress.seekRevision,
                playbackKey = current.videoId,
            )
            val fingerprint = buildString {
                append(current.videoId).append('\u0000')
                append(current.title).append('\u0000')
                append(current.artists.joinToString("\u0001")).append('\u0000')
                append(current.artistIds.joinToString("\u0001")).append('\u0000')
                append(current.album.orEmpty()).append('\u0000')
                append(current.albumId.orEmpty()).append('\u0000')
                append(current.thumb.orEmpty()).append('\u0000')
                append(observation.progress.seekRevision).append('\u0000')
                append(sample.focusActive).append('\u0000')
                append(duration ?: 0L)
            }
            if (lastMode != PlaybackMode.PLAYING || lastFingerprint != fingerprint) {
                publicationEpoch++
                taskEpoch = publicationEpoch
                lastMode = PlaybackMode.PLAYING
                lastFingerprint = fingerprint
                bound = currentBound
                sampleToSend = sample
            }
        }
        val b = bound
        val lifecycle = lifecycleBlock
        val sample = sampleToSend
        if (b != null && lifecycle != null) {
            invokeLifecycle(lifecycleCode, b, lifecycle)
        } else if (b != null && sample != null) {
            submitPublication("RPC_UPDATE_FAILED", b, guardEpoch = taskEpoch) { it.onPlayback(sample) }
        }
    }

    private fun isVencordIncompatible(effectiveId: String?, status: VencordStatus?): Boolean {
        if (effectiveId == null || status == null) return false
        if (status.enabled == DiscordFact.NO) return false
        val active = status.state == DiscordPluginState.INSTALLED ||
            (status.state == DiscordPluginState.SOURCE_STAGED && status.enabled == DiscordFact.YES)
        if (!active) return false
        val raw = status.allowedAppId
        if (raw != null) {
            val resolved = DiscordPolicy.resolvePolicy(raw, status.keepCustomStatus ?: true)
            if (!resolved.validId) return true
            if (resolved.effectiveId != effectiveId) return true
        }
        val resolvedDefault = DiscordPolicy.resolvePolicy(raw, status.keepCustomStatus ?: true)
        if (!resolvedDefault.validId) return true
        return resolvedDefault.effectiveId != effectiveId
    }

    private fun normalizeClientIdPreference(raw: String): String {
        val trimmed = asciiTrim(raw)
        return if (trimmed.isEmpty()) "" else trimmed
    }

    private fun asciiTrim(raw: String): String {
        var start = 0
        var end = raw.length
        while (start < end && isAsciiTrim(raw[start])) start++
        while (end > start && isAsciiTrim(raw[end - 1])) end--
        return raw.substring(start, end)
    }

    private fun isAsciiTrim(ch: Char): Boolean = ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n'

    private fun displayName(path: Path): String? {
        val raw = try {
            path.fileName?.toString()
        } catch (_: Throwable) {
            null
        } ?: return null
        val cleaned = raw.filter { it.code >= 0x20 && it.code != 0x7F }.take(120)
        return cleaned.ifBlank { null }
    }

    private sealed interface CheckoutDecode {
        data class Ok(val path: Path) : CheckoutDecode
        data class Failed(val error: DiscordCheckoutError) : CheckoutDecode
    }

    private fun decodeCheckoutBlob(raw: String): CheckoutDecode {
        if (raw.isEmpty() || raw.length > MAX_CHECKOUT_ENCODED_CHARS) {
            return CheckoutDecode.Failed(DiscordCheckoutError.SAVED_BLOB_UNREADABLE)
        }
        val blob = try {
            Base64.getDecoder().decode(raw)
        } catch (_: IllegalArgumentException) {
            return CheckoutDecode.Failed(DiscordCheckoutError.SAVED_BLOB_UNREADABLE)
        }
        if (blob.isEmpty() || blob.size > MAX_CHECKOUT_BLOB_BYTES) {
            return CheckoutDecode.Failed(DiscordCheckoutError.SAVED_BLOB_UNREADABLE)
        }
        val plain = try {
            protector.unprotect(blob, CHECKOUT_ENTROPY)
        } catch (_: Throwable) {
            return CheckoutDecode.Failed(DiscordCheckoutError.SAVED_BLOB_UNREADABLE)
        }
        try {
            if (plain.isEmpty() || plain.size > MAX_CHECKOUT_PATH_BYTES) {
                return CheckoutDecode.Failed(DiscordCheckoutError.SAVED_BLOB_UNREADABLE)
            }
            val text = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(plain))
                    .toString()
            } catch (_: CharacterCodingException) {
                return CheckoutDecode.Failed(DiscordCheckoutError.SAVED_BLOB_UNREADABLE)
            }
            if (text.isEmpty() || text.length > MAX_CHECKOUT_PATH_CHARS || text.isBlank()) {
                return CheckoutDecode.Failed(DiscordCheckoutError.SAVED_BLOB_UNREADABLE)
            }
            val parsed = FolderPathPolicy.parseSafeAbsolutePath(text)
                ?: return CheckoutDecode.Failed(DiscordCheckoutError.SAVED_BLOB_UNREADABLE)
            return CheckoutDecode.Ok(parsed)
        } finally {
            plain.fill(0)
        }
    }
}
