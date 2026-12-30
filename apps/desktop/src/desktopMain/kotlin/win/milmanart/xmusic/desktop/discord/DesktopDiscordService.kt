package win.milmanart.xmusic.desktop.discord

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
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
import java.nio.file.Path
import java.util.Base64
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
    val scanning: Boolean = false,
    val rpcStatus: DiscordRpcStatus = DiscordRpcStatus.OFF,
    val rpcPipeIndex: Int? = null,
    val rpcEffectiveClientId: String? = null,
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

    private val _state = MutableStateFlow(DesktopDiscordState())
    override val state: StateFlow<DesktopDiscordState> = _state

    private val serviceJob = SupervisorJob()
    private val ownsScope = externalScope == null
    private val serviceScope = externalScope ?: CoroutineScope(serviceJob + ioDispatcher)
    private val lock = Any()
    private val checkoutLock = Any()
    private val refreshLock = Any()
    private val closed = AtomicBoolean(false)

    private var revision = 0L
    private var checkoutPath: Path? = null
    private var activePickerRequest: DesktopFolderPickerRequest? = null
    private var publisher: DiscordRpcPublisherPort? = null
    private var publisherObserver: Job? = null
    private var pumpJob: Job? = null
    private var refreshDeferred: kotlinx.coroutines.Deferred<DiscordInventory?>? = null
    private var lastObservation: DiscordPlaybackSnapshot? = null
    private var lastMode: PlaybackMode = PlaybackMode.NONE
    private var lastFingerprint: String? = null
    private var suspended = false

    init {
        if (!runtimeAvailable) {
            _state.value = DesktopDiscordState(
                availability = DesktopDiscordAvailability.UNAVAILABLE,
                rpcStatus = DiscordRpcStatus.OFF,
            )
        } else {
            loadState()
            synchronized(lock) {
                val snapshot = _state.value
                if (snapshot.enabled && snapshot.clientIdValid) {
                    ensurePublisherLocked()
                    applyObservationLocked(lastObservation, replay = true)
                }
            }
        }
    }

    private fun loadState() {
        val enabled = prefs.get(KEY_ENABLED) == "1"
        val rawClientId = prefs.get(KEY_CLIENT_ID).orEmpty()
        val validation = DiscordPolicy.validatePrefAppId(rawClientId)
        val effective = if (validation.ok) validation.id else null
        val showInstrumental = prefs.get(KEY_SHOW_INSTRUMENTAL)?.let { it != "0" } ?: true
        val keepCustomStatus = prefs.get(KEY_KEEP_CUSTOM_STATUS)?.let { it != "0" } ?: true
        val vencordDesired = prefs.get(KEY_FILTER_VENCORD) == "1"
        val phoecordDesired = prefs.get(KEY_FILTER_PHOECORD) == "1"

        var blocked = false
        var checkoutError: DiscordCheckoutError? = null
        var lastError: String? = if (!validation.ok) "INVALID_CLIENT_ID" else null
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
        )
    }

    override suspend fun refresh(): DiscordInventory? {
        if (!runtimeAvailable || closed.get()) return null
        val deferred = synchronized(refreshLock) {
            refreshDeferred ?: serviceScope.async { runRefresh() }.also { refreshDeferred = it }
        }
        return try {
            deferred.await()
        } finally {
            synchronized(refreshLock) {
                if (refreshDeferred === deferred) refreshDeferred = null
            }
        }
    }

    private suspend fun runRefresh(): DiscordInventory? {
        if (closed.get()) return null
        _state.update { it.copy(scanning = true, lastError = null) }
        return try {
            val target: Path? = synchronized(checkoutLock) { checkoutPath }
            val inv = withContext(ioDispatcher) {
                scannerProvider(target).scan(++revision)
            }
            val checkout = synchronized(checkoutLock) { checkoutPath }
            val vencordStatus = if (checkout != null) {
                withContext(ioDispatcher) { runCatching { vencordManager.status(checkout) }.getOrNull() }
            } else {
                null
            }
            val phoecordStatus = withContext(ioDispatcher) {
                runCatching { phoecordManager.inspect() }.getOrNull()
            }
            _state.update { current ->
                val invalidReason = when {
                    checkout == null -> null
                    vencordStatus != null && vencordStatus.state == DiscordPluginState.UNKNOWN &&
                        vencordStatus.reason != null -> vencordStatus.reason
                    vencordStatus != null -> null
                    else -> current.checkoutInvalidReason
                }
                current.copy(
                    inventory = inv,
                    scanning = false,
                    vencordStatus = vencordStatus,
                    phoecordStatus = phoecordStatus,
                    checkoutInvalidReason = invalidReason,
                )
            }
            inv
        } catch (ce: CancellationException) {
            _state.update { it.copy(scanning = false) }
            throw ce
        } catch (_: Throwable) {
            _state.update { it.copy(scanning = false, lastError = "SCAN_FAILED") }
            null
        }
    }

    override fun onPlaybackState(snapshot: DiscordPlaybackSnapshot) {
        if (!runtimeAvailable || closed.get()) return
        try {
            synchronized(lock) {
                lastObservation = snapshot
                if (suspended) return
                applyObservationLocked(snapshot, replay = false)
            }
        } catch (_: Throwable) {
            _state.update { it.copy(lastError = "RPC_UPDATE_FAILED") }
        }
    }

    override fun onSuspend() {
        if (!runtimeAvailable || closed.get()) return
        synchronized(lock) {
            suspended = true
            lastMode = PlaybackMode.NONE
            lastFingerprint = null
            val pub = publisher ?: return
            rpcCall("RPC_SUSPEND_FAILED") { pub.onSuspend() }
            syncPublisherStateLocked()
            schedulePumpLocked()
        }
    }

    override fun onResume() {
        if (!runtimeAvailable || closed.get()) return
        synchronized(lock) {
            if (!suspended) return
            suspended = false
            lastMode = PlaybackMode.NONE
            lastFingerprint = null
            val pub = publisher ?: return
            rpcCall("RPC_RESUME_FAILED") { pub.onResume() }
            syncPublisherStateLocked()
            schedulePumpLocked()
            applyObservationLocked(lastObservation, replay = true)
        }
    }

    override fun retryRpc() {
        if (!runtimeAvailable || closed.get()) return
        synchronized(lock) {
            val pub = publisher
            if (pub != null) {
                rpcCall("RPC_RETRY_FAILED") { pub.retry() }
                syncPublisherStateLocked()
                schedulePumpLocked()
                return
            }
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
            ensurePublisherLocked()
            applyObservationLocked(lastObservation, replay = true)
        }
    }

    override fun setEnabled(enabled: Boolean) {
        if (!runtimeAvailable || closed.get()) return
        prefs.put(KEY_ENABLED, if (enabled) "1" else "0")
        synchronized(lock) {
            _state.update { it.copy(enabled = enabled) }
            if (!enabled) {
                releasePublisherLocked(optOut = true, statusAfter = DiscordRpcStatus.OFF)
                return
            }
            val validation = DiscordPolicy.validatePrefAppId(_state.value.clientIdInput)
            if (!validation.ok) {
                releasePublisherLocked(optOut = true, statusAfter = DiscordRpcStatus.INVALID_ID)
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
            ensurePublisherLocked()
            applyObservationLocked(lastObservation, replay = true)
        }
    }

    override fun setClientId(raw: String) {
        if (!runtimeAvailable || closed.get()) return
        val validation = DiscordPolicy.validatePrefAppId(raw)
        if (!validation.ok || validation.id == null) {
            // Fail closed: persist the malformed override (bounded) so restart stays INVALID_ID, block RPC and
            // clear any active publication; policy application never falls back to a stale valid ID.
            val storedInvalid = normalizeClientIdPreference(raw).take(256)
            prefs.put(KEY_CLIENT_ID, storedInvalid)
            synchronized(lock) {
                val status = if (_state.value.enabled) DiscordRpcStatus.INVALID_ID else DiscordRpcStatus.OFF
                releasePublisherLocked(optOut = true, statusAfter = status)
                _state.update {
                    it.copy(
                        clientIdInput = storedInvalid,
                        clientIdValid = false,
                        effectiveClientId = null,
                        rpcEffectiveClientId = null,
                        rpcStatus = status,
                        lastError = "INVALID_CLIENT_ID",
                    )
                }
            }
            return
        }
        val normalized = normalizeClientIdPreference(raw)
        prefs.put(KEY_CLIENT_ID, normalized)
        synchronized(lock) {
            _state.update {
                it.copy(
                    clientIdInput = normalized,
                    clientIdValid = true,
                    effectiveClientId = validation.id,
                    lastError = if (it.lastError == "INVALID_CLIENT_ID") null else it.lastError,
                )
            }
            val pub = publisher
            if (pub != null) {
                rpcCall("RPC_CLIENT_ID_FAILED") { pub.setClientId(normalized) }
                syncPublisherStateLocked()
                schedulePumpLocked()
                lastMode = PlaybackMode.NONE
                lastFingerprint = null
                applyObservationLocked(lastObservation, replay = true)
            } else if (_state.value.enabled) {
                ensurePublisherLocked()
                applyObservationLocked(lastObservation, replay = true)
            } else {
                syncPublisherStateLocked()
            }
        }
    }

    override fun setShowInstrumental(enabled: Boolean) {
        if (!runtimeAvailable || closed.get()) return
        prefs.put(KEY_SHOW_INSTRUMENTAL, if (enabled) "1" else "0")
        _state.update { it.copy(showInstrumental = enabled) }
    }

    override fun setKeepCustomStatus(enabled: Boolean) {
        if (!runtimeAvailable || closed.get()) return
        prefs.put(KEY_KEEP_CUSTOM_STATUS, if (enabled) "1" else "0")
        _state.update { it.copy(keepCustomStatus = enabled) }
    }

    override fun setVencordFilterDesired(enabled: Boolean) {
        if (!runtimeAvailable || closed.get()) return
        // Preference only: never authorizes automatic staging/writes or pnpm/git/CLI execution.
        prefs.put(KEY_FILTER_VENCORD, if (enabled) "1" else "0")
        _state.update { it.copy(vencordFilterDesired = enabled) }
    }

    override fun setPhoecordFilterDesired(enabled: Boolean) {
        if (!runtimeAvailable || closed.get()) return
        // Tier 1 read-only: persists the choice only; xMusic never installs a Gateway-frame filter.
        prefs.put(KEY_FILTER_PHOECORD, if (enabled) "1" else "0")
        _state.update { it.copy(phoecordFilterDesired = enabled) }
    }

    override fun chooseVencordCheckout() {
        if (!runtimeAvailable || closed.get()) return
        val title = tr("Выбрать исходники Vencord", "Choose Vencord source checkout")
        val asyncPicker = folderPicker
        if (asyncPicker != null) {
            var requestRef: DesktopFolderPickerRequest? = null
            requestRef = asyncPicker.open(title) { picked ->
                synchronized(checkoutLock) {
                    if (requestRef != null && activePickerRequest === requestRef) activePickerRequest = null
                }
                if (picked != null && !closed.get()) {
                    serviceScope.launch { applyChosenVencordCheckout(picked) }
                }
            }
            val request = requestRef
            if (request != null) {
                synchronized(checkoutLock) {
                    if (!closed.get() && request.isActive) activePickerRequest = request
                }
            }
            return
        }
        val picked = try {
            picker(title)
        } catch (_: Throwable) {
            null
        } ?: return
        applyChosenVencordCheckout(picked)
    }

    private fun applyChosenVencordCheckout(picked: Path) {
        if (closed.get()) return
        synchronized(checkoutLock) {
            if (closed.get()) return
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
            if (blob == null || blob.isEmpty() || blob.size > MAX_CHECKOUT_BLOB_BYTES) {
                checkoutPath = canonical
                _state.update {
                    it.copy(
                        checkoutDisplayName = displayName(canonical),
                        checkoutBlocked = false,
                        checkoutSessionOnly = true,
                        checkoutError = DiscordCheckoutError.PROTECT_FAILED,
                        checkoutInvalidReason = null,
                        vencordStatus = status,
                        lastError = "VENCORD_CHECKOUT_PROTECT_FAILED",
                    )
                }
                return
            }
            val encoded = Base64.getEncoder().encodeToString(blob)
            if (encoded.length > MAX_CHECKOUT_ENCODED_CHARS) {
                checkoutPath = canonical
                _state.update {
                    it.copy(
                        checkoutDisplayName = displayName(canonical),
                        checkoutBlocked = false,
                        checkoutSessionOnly = true,
                        checkoutError = DiscordCheckoutError.PROTECT_FAILED,
                        checkoutInvalidReason = null,
                        vencordStatus = status,
                        lastError = "VENCORD_CHECKOUT_PROTECT_FAILED",
                    )
                }
                return
            }
            val persisted = prefs.putBatch(mapOf(KEY_VENCORD_CHECKOUT to encoded))
            if (!persisted) {
                checkoutPath = canonical
                _state.update {
                    it.copy(
                        checkoutDisplayName = displayName(canonical),
                        checkoutBlocked = false,
                        checkoutSessionOnly = true,
                        checkoutError = DiscordCheckoutError.WRITE_FAILED,
                        checkoutInvalidReason = null,
                        vencordStatus = status,
                        lastError = "VENCORD_CHECKOUT_WRITE_FAILED",
                    )
                }
                return
            }
            checkoutPath = canonical
            _state.update {
                it.copy(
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
        if (!runtimeAvailable || closed.get()) return
        synchronized(checkoutLock) {
            if (closed.get()) return
            val persisted = prefs.putBatch(mapOf(KEY_VENCORD_CHECKOUT to null))
            if (!persisted) {
                _state.update {
                    it.copy(
                        checkoutError = DiscordCheckoutError.CLEAR_FAILED,
                        lastError = "VENCORD_CHECKOUT_CLEAR_FAILED",
                    )
                }
                return
            }
            checkoutPath = null
            _state.update {
                it.copy(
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

    override suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        val pendingPicker = synchronized(checkoutLock) {
            val pending = activePickerRequest
            activePickerRequest = null
            pending
        }
        runCatching { pendingPicker?.cancel() }
        synchronized(lock) {
            pumpJob?.cancel()
            pumpJob = null
        }
        val pub: DiscordRpcPublisherPort? = synchronized(lock) {
            val current = publisher
            publisher = null
            publisherObserver?.cancel()
            publisherObserver = null
            lastMode = PlaybackMode.NONE
            lastFingerprint = null
            current
        }
        if (pub != null) {
            try {
                withContext(ioDispatcher) { pub.shutdown() }
            } catch (_: Throwable) {
                // RPC teardown failures never escape shutdown; the handle is closed by shutdown().
            }
        }
        synchronized(lock) {
            _state.update { it.copy(rpcStatus = DiscordRpcStatus.OFF, rpcPipeIndex = null) }
        }
        val pending = synchronized(refreshLock) {
            val current = refreshDeferred
            refreshDeferred = null
            current
        }
        pending?.cancel()
        if (ownsScope) {
            serviceJob.cancel()
        }
    }

    private fun ensurePublisherLocked() {
        if (closed.get() || publisher != null) return
        val snapshot = _state.value
        if (!snapshot.enabled) return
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
            return
        }
        val normalized = normalizeClientIdPreference(snapshot.clientIdInput)
        val created = try {
            publisherFactory(
                DiscordPublisherConfig(
                    clientIdPreference = normalized,
                    effectiveClientId = validation.id,
                    focusBadgeRequested = true,
                ),
            )
        } catch (_: Throwable) {
            _state.update { it.copy(rpcStatus = DiscordRpcStatus.OFF, lastError = "RPC_INIT_FAILED") }
            return
        }
        publisher = created
        lastMode = PlaybackMode.NONE
        lastFingerprint = null
        rpcCall("RPC_INIT_FAILED") {
            created.setClientId(normalized)
            created.setFocusBadgeRequested(true)
            created.setOptIn(true)
        }
        syncPublisherStateLocked()
        observePublisherLocked(created)
        schedulePumpLocked()
    }

    private fun observePublisherLocked(target: DiscordRpcPublisherPort) {
        publisherObserver?.cancel()
        publisherObserver = serviceScope.launch {
            try {
                target.state.collect { publisherState ->
                    synchronized(lock) {
                        if (publisher === target && !closed.get()) {
                            _state.update {
                                it.copy(
                                    rpcStatus = publisherState.status,
                                    rpcPipeIndex = publisherState.pipeIndex,
                                    rpcEffectiveClientId = publisherState.effectiveClientId
                                        ?: it.effectiveClientId,
                                )
                            }
                            // A lost session schedules a publisher retry timer; pick up its next wake-up.
                            schedulePumpLocked()
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // A broken publisher state stream must never break playback or shutdown.
            }
        }
    }

    private fun releasePublisherLocked(optOut: Boolean, statusAfter: DiscordRpcStatus) {
        val current = publisher ?: run {
            syncPublisherStateLocked(statusAfter)
            return
        }
        publisher = null
        publisherObserver?.cancel()
        publisherObserver = null
        pumpJob?.cancel()
        pumpJob = null
        lastMode = PlaybackMode.NONE
        lastFingerprint = null
        rpcCall("RPC_SHUTDOWN_FAILED") {
            if (optOut) current.setOptIn(false)
            current.shutdown()
        }
        syncPublisherStateLocked(statusAfter)
    }

    private fun syncPublisherStateLocked(forcedStatus: DiscordRpcStatus? = null) {
        val current = publisher
        val pubState = try {
            current?.state?.value
        } catch (_: Throwable) {
            null
        }
        _state.update { snapshot ->
            if (pubState != null && current != null) {
                snapshot.copy(
                    rpcStatus = pubState.status,
                    rpcPipeIndex = pubState.pipeIndex,
                    rpcEffectiveClientId = pubState.effectiveClientId ?: snapshot.effectiveClientId,
                )
            } else {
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

    private fun schedulePumpLocked() {
        pumpJob?.cancel()
        pumpJob = null
        val pub = publisher ?: return
        val delayMs = try {
            pub.nextWakeDelayMs()
        } catch (_: Throwable) {
            null
        } ?: return
        pumpJob = serviceScope.launch {
            try {
                delay(delayMs.coerceAtLeast(0L))
                synchronized(lock) {
                    if (closed.get() || publisher !== pub) return@launch
                    rpcCall("RPC_PUMP_FAILED") { pub.pump() }
                    syncPublisherStateLocked()
                    pumpJob = null
                    schedulePumpLocked()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Isolated failure; the publisher can still be retried explicitly or on a later transition.
            }
        }
    }

    private fun applyObservationLocked(observation: DiscordPlaybackSnapshot?, replay: Boolean) {
        val pub = publisher ?: return
        val obs = observation ?: return
        if (suspended) return
        val ui = obs.ui
        val remote = obs.remoteActive || ui.remoteDevice != null
        if (remote) {
            if (lastMode != PlaybackMode.REMOTE) {
                if (!replay || lastMode == PlaybackMode.PLAYING || lastMode == PlaybackMode.PAUSED) {
                    rpcCall("RPC_UPDATE_FAILED") { pub.onRemoteTakeover() }
                    syncPublisherStateLocked()
                    schedulePumpLocked()
                }
                lastMode = PlaybackMode.REMOTE
                lastFingerprint = null
            }
            return
        }
        val current = ui.current
        if (current == null) {
            if (lastMode == PlaybackMode.PLAYING || lastMode == PlaybackMode.PAUSED) {
                rpcCall("RPC_UPDATE_FAILED") { pub.onStop() }
                syncPublisherStateLocked()
                schedulePumpLocked()
            }
            lastMode = PlaybackMode.STOPPED
            lastFingerprint = null
            return
        }
        val load = ui.load
        val blockedLoad = ui.audioDeviceError != null ||
            load is Load.Ad ||
            load is Load.Error ||
            load is Load.YouTubeSignInRequired
        if (blockedLoad) {
            if (lastMode == PlaybackMode.PLAYING) {
                rpcCall("RPC_UPDATE_FAILED") { pub.onPause() }
                syncPublisherStateLocked()
                schedulePumpLocked()
                lastMode = PlaybackMode.PAUSED
                lastFingerprint = null
            } else if (lastMode == PlaybackMode.NONE) {
                lastMode = PlaybackMode.PAUSED
            }
            return
        }
        if (!ui.playing || !ui.wantPlay) {
            if (lastMode == PlaybackMode.PLAYING) {
                rpcCall("RPC_UPDATE_FAILED") { pub.onPause() }
                syncPublisherStateLocked()
                schedulePumpLocked()
                lastMode = PlaybackMode.PAUSED
                lastFingerprint = null
            } else if (lastMode == PlaybackMode.NONE) {
                lastMode = PlaybackMode.PAUSED
            }
            return
        }
        val duration = obs.progress.durationMs.takeIf { it > 0L }
            ?: current.durationMs.takeIf { it > 0L }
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
            positionMs = obs.progress.positionMs.coerceAtLeast(0L),
            durationMs = duration,
            playing = true,
            focusActive = ui.focusBadge != null,
            seekRevision = obs.progress.seekRevision,
            playbackKey = current.videoId,
        )
        val fingerprint = buildString {
            append(current.videoId).append('\u0000')
            append(current.title).append('\u0000')
            append(current.artists.joinToString("\u0001")).append('\u0000')
            append(current.album.orEmpty()).append('\u0000')
            append(obs.progress.seekRevision).append('\u0000')
            append(sample.focusActive).append('\u0000')
            append(duration ?: 0L)
        }
        if (lastMode != PlaybackMode.PLAYING || lastFingerprint != fingerprint || replay) {
            rpcCall("RPC_UPDATE_FAILED") { pub.onPlayback(sample) }
            syncPublisherStateLocked()
            lastMode = PlaybackMode.PLAYING
            lastFingerprint = fingerprint
            schedulePumpLocked()
        }
    }

    private inline fun rpcCall(code: String, block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            _state.update { it.copy(lastError = code) }
        }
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
