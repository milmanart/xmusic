package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.ml.Accelerator
import win.milmanart.xmusic.ml.AudioSpec
import win.milmanart.xmusic.ml.Backend
import win.milmanart.xmusic.ml.ComputeDevice
import win.milmanart.xmusic.ml.DesktopFocusModelCatalog
import win.milmanart.xmusic.ml.DirectMlAdapterStatus
import win.milmanart.xmusic.ml.ExecutionMode
import win.milmanart.xmusic.ml.FocusModelConsentView
import win.milmanart.xmusic.ml.FocusModelResolveOutcome
import win.milmanart.xmusic.ml.FocusWorkerLimits
import win.milmanart.xmusic.ml.LoadOptions
import win.milmanart.xmusic.ml.MlErrorCode
import win.milmanart.xmusic.ml.MlException
import win.milmanart.xmusic.ml.MlVersion
import win.milmanart.xmusic.ml.PlacementStatus
import win.milmanart.xmusic.ml.SeparationReasons
import win.milmanart.xmusic.ml.SeparationResult
import win.milmanart.xmusic.ml.SeparatorDeviceDescriptor
import win.milmanart.xmusic.ml.SeparatorOpenOptions
import win.milmanart.xmusic.ml.SeparatorSession
import win.milmanart.xmusic.ml.SeparatorStft
import win.milmanart.xmusic.ml.UnwiredWindowsDirectMlBridge
import win.milmanart.xmusic.ml.VerifiedModel
import win.milmanart.xmusic.ml.WindowsDirectMlBridge
import win.milmanart.xmusic.ml.WindowsMdxGrid
import win.milmanart.xmusic.ml.WindowsMdxNativeStft
import win.milmanart.xmusic.ml.WindowsSeparatorProvider
import win.milmanart.xmusic.offload.DesktopLocalFocusControl
import win.milmanart.xmusic.offload.FocusModelOffer
import win.milmanart.xmusic.offload.FocusOfferKind
import win.milmanart.xmusic.offload.LocalFocusState
import win.milmanart.xmusic.offload.OffloadNow
import win.milmanart.xmusic.offload.OffloadStatus
import win.milmanart.xmusic.tr
import kotlin.math.roundToLong

/** Legacy desktop vocal-removal presets (`light`, `balanced`, `max`) persisted as plain strings. */
enum class DesktopFocusPreset(val value: String, val lookaheadSegments: Int) {
    LIGHT("light", 1),
    BALANCED("balanced", 2),
    MAX("max", 4),
    ;

    companion object {
        fun from(raw: String?): DesktopFocusPreset = when (raw?.trim()?.lowercase()) {
            "light" -> LIGHT
            "max" -> MAX
            "balanced" -> BALANCED
            else -> BALANCED
        }
    }
}

/** Device preference for local Focus; `gpu` is accepted as the legacy alias of `dml`. */
enum class DesktopFocusDevice(val value: String) {
    AUTO("auto"),
    DML("dml"),
    CPU("cpu"),
    ;

    companion object {
        fun from(raw: String?): DesktopFocusDevice = when (raw?.trim()?.lowercase()) {
            "dml", "gpu" -> DML
            "cpu" -> CPU
            "auto" -> AUTO
            else -> AUTO
        }
    }
}

/** Persisted Focus configuration; [offGraceMs] is the legacy 1.25 s vocal-fade grace. */
data class DesktopFocusConfig(
    val preset: DesktopFocusPreset = DesktopFocusPreset.BALANCED,
    val device: DesktopFocusDevice = DesktopFocusDevice.AUTO,
    val lowLoad: Boolean = false,
    val instrumental: Boolean = false,
    val offGraceMs: Long = DEFAULT_OFF_GRACE_MS,
) {
    companion object {
        /** Legacy player.py `threading.Timer(1.25, ...)`: keep the renderer alive for one vocal fade. */
        const val DEFAULT_OFF_GRACE_MS = 1_250L
        const val IDLE_UNLOAD_MS = 300_000L
    }
}

/** Pref keys (new `focus.*` namespace, with legacy settings.json names accepted as load fallbacks). */
object DesktopFocusConfigStore {
    const val PREF_PRESET = "focus.preset"
    const val PREF_DEVICE = "focus.device"
    const val PREF_LOW_LOAD = "focus.low_load"
    const val PREF_INSTRUMENTAL = "focus.instrumental"

    const val LEGACY_PRESET = "quality"
    const val LEGACY_DEVICE = "device"
    const val LEGACY_LOW_LOAD = "low_load"
    const val LEGACY_INSTRUMENTAL = "instrumental"
    const val LEGACY_FOCUS_ON = "focus.on"

    fun load(prefs: Prefs): DesktopFocusConfig {
        val preset = DesktopFocusPreset.from(prefs.get(PREF_PRESET) ?: prefs.get(LEGACY_PRESET))
        val device = DesktopFocusDevice.from(prefs.get(PREF_DEVICE) ?: prefs.get(LEGACY_DEVICE))
        // Focus preparation/render always runs at full speed by default. Older persisted low-load values came
        // from the previous gentle default and must not throttle users; clear them and ignore any dev toggle on
        // the next launch. Developer mode may still exercise low-load pacing in-session.
        if (prefs.get(PREF_LOW_LOAD) != null || prefs.get(LEGACY_LOW_LOAD) != null) {
            runCatching {
                prefs.put(PREF_LOW_LOAD, null)
                prefs.put(LEGACY_LOW_LOAD, null)
            }
        }
        val instrumental = parseBool(
            prefs.get(PREF_INSTRUMENTAL) ?: prefs.get(LEGACY_FOCUS_ON) ?: prefs.get(LEGACY_INSTRUMENTAL),
        )
        return DesktopFocusConfig(preset = preset, device = device, lowLoad = false, instrumental = instrumental)
    }

    fun save(prefs: Prefs, config: DesktopFocusConfig) {
        prefs.put(PREF_PRESET, config.preset.value)
        prefs.put(PREF_DEVICE, config.device.value)
        // low-load is a developer/diagnostic in-session option only, never persisted as a user preference.
        prefs.put(PREF_LOW_LOAD, null)
        prefs.put(LEGACY_LOW_LOAD, null)
        prefs.put(PREF_INSTRUMENTAL, if (config.instrumental) "1" else "0")
    }

    fun loadInstrumental(prefs: Prefs): Boolean = parseBool(
        prefs.get(PREF_INSTRUMENTAL) ?: prefs.get(LEGACY_FOCUS_ON) ?: prefs.get(LEGACY_INSTRUMENTAL),
    )

    fun saveInstrumental(prefs: Prefs, on: Boolean) {
        prefs.put(PREF_INSTRUMENTAL, if (on) "1" else "0")
    }

    private fun parseBool(raw: String?): Boolean =
        raw?.trim()?.lowercase()?.let { it == "1" || it == "true" } ?: false
}

/** Pure scheduling policy (legacy render.py `URGENT_LEAD_S=4`, `PACING=2`). */
internal object DesktopFocusPolicy {
    const val URGENT_LEAD_SAMPLES = 4L * 48_000L
    const val PACING = 2.0

    fun urgent(readyAheadSamples: Long): Boolean = readyAheadSamples < URGENT_LEAD_SAMPLES

    /** Low-load mode paces non-urgent background windows; urgent fast-start never sleeps. */
    fun pacingDelayMs(lowLoad: Boolean, urgent: Boolean, lastWindowMs: Long): Long {
        if (!lowLoad || urgent || lastWindowMs <= 0L) return 0L
        return (lastWindowMs * PACING).roundToLong().coerceAtLeast(0L)
    }
}

/** Path-free diagnostics snapshot of local Focus (no filesystem paths, tokens or audio bytes). */
data class DesktopFocusDiagnostics(
    val state: String = "idle",
    val backend: String = "",
    val preset: String = DesktopFocusPreset.BALANCED.value,
    val devicePreference: String = DesktopFocusDevice.AUTO.value,
    val lowLoad: Boolean = false,
    val modelId: String = "",
    val modelVersion: String = "",
    val modelVerified: Boolean = false,
    val fallbackActive: Boolean = false,
    val fallbackReason: String = "",
    val lastWindowMs: Long = 0L,
    val lastErrorReason: String = "",
    val active: Boolean = false,
    val graceRemainingMs: Long = 0L,
    val sessionOpen: Boolean = false,
    val urgent: Boolean = false,
    val paced: Boolean = false,
    val failureCount: Int = 0,
) {
    fun lines(): List<String> = listOf(
        "Focus local: state=$state backend=${backend.ifBlank { "none" }} active=$active " +
            "preset=$preset devicePreference=$devicePreference lowLoad=$lowLoad " +
            "fallback=$fallbackActive${if (fallbackReason.isNotBlank()) "($fallbackReason)" else ""} " +
            "sessionOpen=$sessionOpen urgent=$urgent paced=$paced " +
            "model=${modelId.ifBlank { "none" }}@${modelVersion.ifBlank { "none" }} verified=$modelVerified " +
            "lastWindowMs=$lastWindowMs lastError=${lastErrorReason.ifBlank { "none" }} failures=$failureCount " +
            "graceRemainingMs=$graceRemainingMs",
    )
}

/** Injectable model resolution seam; production wraps the installed [DesktopFocusModelCatalog]. */
interface DesktopFocusModelSource {
    suspend fun capabilityStates(device: ComputeDevice?): Map<FeatureKey, FeatureState>
    suspend fun activeModel(device: ComputeDevice): VerifiedModel?
    suspend fun consentOffer(device: ComputeDevice): FocusModelConsentView?
}

class CatalogFocusModelSource(private val catalog: DesktopFocusModelCatalog?) : DesktopFocusModelSource {
    override suspend fun capabilityStates(device: ComputeDevice?): Map<FeatureKey, FeatureState> {
        val c = catalog ?: return missingCapabilities()
        return c.capabilityStates(device)
    }

    override suspend fun activeModel(device: ComputeDevice): VerifiedModel? {
        val c = catalog ?: return null
        val inv = c.inventory(device)
        val id = inv.activeModelId ?: return null
        return when (val resolved = c.resolve(id)) {
            is FocusModelResolveOutcome.Ready -> resolved.model
            is FocusModelResolveOutcome.FellBack -> resolved.model
            else -> null
        }
    }

    override suspend fun consentOffer(device: ComputeDevice): FocusModelConsentView? {
        val c = catalog ?: return null
        val inv = c.inventory(device)
        return inv.compatibleConsentCandidates()
            .sortedWith { a, b -> MlVersion.compare(a.version, b.version) }
            .lastOrNull()
            ?.consent
    }

    companion object {
        fun missingCapabilities(): Map<FeatureKey, FeatureState> = linkedMapOf(
            FeatureKey.FOCUS_LOCAL to FeatureState.Unavailable(
                ReasonCode.MODEL_MISSING,
                "Focus model catalog is not configured",
            ),
            FeatureKey.FOCUS_GPU to FeatureState.Unavailable(
                ReasonCode.RUNTIME_MISSING,
                "DirectML runtime is not available",
            ),
            FeatureKey.FOCUS_NPU to FeatureState.Unavailable(
                ReasonCode.PLATFORM_UNSUPPORTED,
                "NPU acceleration is not part of the Windows DirectML adapter",
            ),
        )
    }
}

/**
 * Desktop local Focus controller: resolves the installed verified model from [DesktopFocusModelCatalog], loads the
 * W4a-W [WindowsSeparatorProvider] over an injectable [WindowsDirectMlBridge], separates decoded 48 kHz PCM from
 * [AudioTrack.origRead] on the MDX grid and writes instrumental PCM through [AudioTrack.instWrite]. Failures leave
 * the caller's output untouched (dry-audio fallback), DirectML failures fall back to CPU, non-urgent windows are
 * paced in low-load mode, and turning Focus off keeps the renderer alive for the legacy 1.25-second fade grace.
 * The model session itself is unloaded after 300 s by W4a-W's session watchdog when no work arrives.
 */
class DesktopLocalFocus(
    private val scope: CoroutineScope,
    private val prefs: Prefs,
    catalog: DesktopFocusModelCatalog? = null,
    private val bridge: WindowsDirectMlBridge = UnwiredWindowsDirectMlBridge,
    private val clock: () -> Long = { Platform.monoMs() },
    private val stft: SeparatorStft = WindowsMdxNativeStft,
    private val idleUnloadMs: Long = DesktopFocusConfig.IDLE_UNLOAD_MS,
    private val runLoop: Boolean = true,
    private val modelSource: DesktopFocusModelSource = CatalogFocusModelSource(catalog),
) : DesktopLocalFocusControl, DesktopFocusHostBackend {
    private val mutex = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    private val _state = MutableStateFlow<LocalFocusState>(LocalFocusState.Idle)
    override val state: StateFlow<LocalFocusState> = _state.asStateFlow()

    private val _capabilities = MutableStateFlow(defaultCapabilities())
    override val capabilityStates: StateFlow<Map<FeatureKey, FeatureState>> = _capabilities.asStateFlow()

    private val _diagnostics = MutableStateFlow(
        DesktopFocusDiagnostics(
            preset = DesktopFocusConfigStore.load(prefs).preset.value,
            devicePreference = DesktopFocusConfigStore.load(prefs).device.value,
            lowLoad = DesktopFocusConfigStore.load(prefs).lowLoad,
        ),
    )
    val diagnostics: StateFlow<DesktopFocusDiagnostics> = _diagnostics.asStateFlow()

    @Volatile private var configValue: DesktopFocusConfig = DesktopFocusConfigStore.load(prefs)
    var config: DesktopFocusConfig
        get() = configValue
        set(value) = updateConfig(value)

    @Volatile private var closed = false
    @Volatile private var wantsActive = false
    @Volatile private var graceUntil = 0L
    @Volatile private var nowProvider: (() -> OffloadNow?)? = null
    @Volatile private var session: SeparatorSession? = null
    private var provider: WindowsSeparatorProvider? = null
    private var sessionConfigKey = ""
    @Volatile private var selectedDevice: ComputeDevice? = null
    @Volatile private var probeModel: VerifiedModel? = null
    @Volatile private var probeStatus: DirectMlAdapterStatus? = null
    @Volatile private var probeDevices: List<ComputeDevice> = emptyList()
    @Volatile private var probeCpuDevice: ComputeDevice? = null
    @Volatile private var probeGpuDevice: ComputeDevice? = null
    @Volatile private var probedOnce = false
    @Volatile private var fallbackActive = false
    @Volatile private var fallbackReason = ""
    @Volatile private var preferCpuFallback = false
    @Volatile private var lastBackend = ""
    @Volatile private var lastWindowMs = 0L
    @Volatile private var lastErrorReason = ""
    @Volatile private var failureCount = 0
    @Volatile private var lastUrgent = false
    @Volatile private var lastPaced = false
    @Volatile private var lastPacingDelayMs = 0L
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var currentTrackId = -1L
    @Volatile private var trackEpoch = 0
    @Volatile private var streamEpoch = 1L
    @Volatile private var offerDeclined = false
    private val epochLock = Any()

    override val backendLabel: String
        get() = lastBackend.ifBlank {
            when (configValue.device) {
                DesktopFocusDevice.CPU -> "CPU (ONNX Runtime)"
                DesktopFocusDevice.DML -> "GPU (DirectML)"
                DesktopFocusDevice.AUTO -> probeGpuDevice?.let { "GPU (DirectML)" }
                    ?: probeCpuDevice?.let { "CPU (ONNX Runtime)" }
                    ?: "Focus"
            }
        }

    override fun transientBadge(state: LocalFocusState): String? {
        val label = lastBackend.ifBlank { backendLabel }
        if (label.isBlank() || label == "Focus") return null
        return when (state) {
            is LocalFocusState.Downloading -> tr("$label · ${state.pct}%", "$label · ${state.pct}%")
            LocalFocusState.Loading -> tr("$label…", "$label…")
            LocalFocusState.Compiling -> tr("$label: подготовка…", "$label: preparation…")
            else -> null
        }
    }

    // ---- DesktopFocusHostBackend ---------------------------------------------------------------------------------

    override val hostModelReady: Boolean
        get() = probeModel != null && probeStatus?.ortAvailable == true
    override val hostModelId: String
        get() = probeModel?.modelId ?: "inst_hq_4"
    override val hostModelVersion: String
        get() = probeModel?.version.orEmpty()
    override val hostBackendLabel: String
        get() = backendLabel

    override suspend fun refreshCapability() {
        mutex.withLock {
            if (!closed) refreshCapabilityLocked()
        }
    }

    override suspend fun separateForHost(window: ShortArray, out: ShortArray, ahead: () -> Long): Boolean =
        mutex.withLock {
            if (closed) return@withLock false
            if (!probedOnce) refreshCapabilityLocked()
            val s = ensureSessionLocked() ?: return@withLock false
            val started = clock()
            val result = try {
                s.separate(window, out, ahead, epoch = null)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                SeparationResult.Failed(SeparationReasons.BACKEND_FAILED, t::class.simpleName ?: "error")
            }
            when (result) {
                is SeparationResult.Separated -> {
                    lastWindowMs = (clock() - started).coerceAtLeast(0L)
                    lastErrorReason = ""
                    failureCount = 0
                    lastBackend = s.device.label
                    updateDiagnostics(stateName = "active", sessionOpen = !s.isClosed)
                    true
                }
                is SeparationResult.Cancelled -> false
                is SeparationResult.Failed -> {
                    lastWindowMs = (clock() - started).coerceAtLeast(0L)
                    lastErrorReason = result.reasonCode
                    onSeparationFailureLocked(s, result.reasonCode)
                    false
                }
            }
        }

    // ---- LocalFocus ----------------------------------------------------------------------------------------------

    override fun setActive(active: Boolean, now: () -> OffloadNow?) {
        nowProvider = now
        if (closed) return
        if (active) {
            offerDeclined = false
            synchronized(epochLock) {
                if (graceUntil != 0L) graceUntil = 0L
                if (!wantsActive) {
                    wantsActive = true
                    updateDiagnostics(active = true)
                }
            }
        } else {
            // Repeated setActive(false) calls must not restart the legacy 1.25 s fade grace.
            synchronized(epochLock) {
                if (wantsActive) {
                    wantsActive = false
                    graceUntil = clock() + configValue.offGraceMs.coerceAtLeast(0L)
                    updateDiagnostics(active = true)
                } else if (graceUntil == 0L) {
                    updateDiagnostics(active = false)
                }
            }
        }
        wake.trySend(Unit)
    }

    override fun onSeek() {
        val track = nowProvider?.invoke()?.track ?: activeTrack
        resetStream(track, resetTrack = true)
    }

    override fun onTrackChanged() {
        val track = nowProvider?.invoke()?.track
        activeTrack = track
        currentTrackId = track?.id ?: -1L
        resetStream(track, resetTrack = true)
    }

    override fun answerModelOffer(accept: Boolean) {
        offerDeclined = !accept
        scope.launch {
            mutex.withLock {
                if (closed) return@withLock
                val message = if (accept) {
                    "Focus model consent recorded; configure an approved model source to install it"
                } else {
                    "Focus model download was declined"
                }
                _state.value = LocalFocusState.Unavailable(
                    reason = if (accept) "model_source_missing" else "consent_declined",
                    hint = if (accept) tr("Нужна установка модели Focus", "The Focus model needs to be installed")
                    else tr("Загрузка модели Focus отклонена", "Focus model download was declined"),
                )
                _capabilities.value = _capabilities.value + (FeatureKey.FOCUS_LOCAL to FeatureState.Unavailable(
                    ReasonCode.MODEL_MISSING,
                    message,
                ))
                updateDiagnostics(stateName = "unavailable", lastError = if (accept) "model_source_missing" else "consent_declined")
            }
        }
    }

    suspend fun close() {
        var loop: Job? = null
        var s: SeparatorSession? = null
        mutex.withLock {
            if (!closed) {
                closed = true
                wantsActive = false
                graceUntil = 0L
                loop = loopJob
                s = session
                session = null
                provider = null
                selectedDevice = null
                _state.value = LocalFocusState.Idle
                updateDiagnostics(stateName = "closed", active = false, sessionOpen = false)
            }
        }
        loop?.cancel()
        runCatching { s?.release() }
    }

    /**
     * Processes at most one MDX segment. Production runs this from a background loop; tests disable the loop and
     * drive it deterministically with a fake clock and fake bridge/session.
     */
    internal suspend fun pumpOnce(): Boolean = mutex.withLock {
        if (closed) return@withLock false
        expireGraceLocked()
        if (!effectiveActiveLocked()) return@withLock false
        pumpLocked()
    }

    internal fun expireGraceIfDue() {
        synchronized(epochLock) {
            val now = clock()
            if (graceUntil != 0L && now >= graceUntil) {
                graceUntil = 0L
                if (!wantsActive) {
                    if (_state.value is LocalFocusState.Active) _state.value = LocalFocusState.Idle
                    updateDiagnostics(stateName = "idle", active = false)
                }
            }
        }
    }

    internal fun lastPacingDelayMsForTest(): Long = lastPacingDelayMs

    internal fun sessionForTest(): SeparatorSession? = session

    private val loopJob: Job? = if (runLoop) {
        scope.launch {
            while (isActive && !closed) {
                val waitMs = try {
                    val didWork = pumpOnce()
                    when {
                        didWork -> lastPacingDelayMs.coerceIn(MIN_TICK_MS, MAX_LOOP_WAIT_MS)
                        wantsActive || graceUntil != 0L -> TICK_MS
                        else -> IDLE_TICK_MS
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    TICK_MS
                }
                withTimeoutOrNull(waitMs) { wake.receive() }
            }
        }
    } else null

    private fun resetStream(track: AudioTrack?, resetTrack: Boolean) {
        synchronized(epochLock) {
            if (track != null) {
                activeTrack = track
                if (resetTrack) {
                    val ep = runCatching { track.instReset(false) }.getOrDefault(trackEpoch + 1)
                    trackEpoch = ep
                }
            }
            streamEpoch += 1
            val nextEpoch = streamEpoch
            val s = session
            if (s != null) {
                runCatching { if (nextEpoch > s.epoch) s.advanceEpoch(nextEpoch) }
            }
            lastErrorReason = ""
        }
        wake.trySend(Unit)
    }

    private fun expireGraceLocked() {
        expireGraceIfDue()
    }

    private fun effectiveActiveLocked(): Boolean {
        val now = clock()
        return wantsActive || (graceUntil != 0L && now < graceUntil)
    }

    private fun updateConfig(next: DesktopFocusConfig) {
        val normalized = next.copy(offGraceMs = next.offGraceMs.coerceAtLeast(0L))
        synchronized(epochLock) {
            if (configValue == normalized) return
            val deviceOrPresetChanged = configValue.preset != normalized.preset || configValue.device != normalized.device
            configValue = normalized
            if (deviceOrPresetChanged) {
                preferCpuFallback = false
                fallbackActive = false
                fallbackReason = ""
                failureCount = 0
                sessionConfigKey = ""
            }
        }
        DesktopFocusConfigStore.save(prefs, normalized)
        updateDiagnostics()
        wake.trySend(Unit)
    }

    private fun updateDiagnostics(
        stateName: String? = null,
        lastError: String? = null,
        active: Boolean = wantsActive || (graceUntil != 0L && clock() < graceUntil),
        sessionOpen: Boolean = session?.let { !it.isClosed } == true,
    ) {
        val cfg = configValue
        val now = clock()
        val graceLeft = if (graceUntil != 0L && !wantsActive) (graceUntil - now).coerceAtLeast(0L) else 0L
        val current = _diagnostics.value
        _diagnostics.value = current.copy(
            state = stateName ?: current.state,
            backend = lastBackend.ifBlank { backendLabel },
            preset = cfg.preset.value,
            devicePreference = cfg.device.value,
            lowLoad = cfg.lowLoad,
            modelId = probeModel?.modelId.orEmpty(),
            modelVersion = probeModel?.version.orEmpty(),
            modelVerified = probeModel != null,
            fallbackActive = fallbackActive,
            fallbackReason = sanitizePublicMessage(fallbackReason),
            lastWindowMs = lastWindowMs,
            lastErrorReason = sanitizePublicMessage(lastError ?: lastErrorReason),
            active = active,
            graceRemainingMs = graceLeft,
            sessionOpen = sessionOpen,
            urgent = lastUrgent,
            paced = lastPaced,
            failureCount = failureCount,
        )
    }

    private fun defaultCapabilities(): Map<FeatureKey, FeatureState> = linkedMapOf(
        FeatureKey.FOCUS_LOCAL to FeatureState.Unavailable(
            ReasonCode.MODEL_MISSING,
            "Focus model is not installed",
        ),
        FeatureKey.FOCUS_GPU to FeatureState.Unavailable(
            ReasonCode.RUNTIME_MISSING,
            "DirectML runtime is not available",
        ),
        FeatureKey.FOCUS_NPU to FeatureState.Unavailable(
            ReasonCode.PLATFORM_UNSUPPORTED,
            "NPU acceleration is not part of the Windows DirectML adapter",
        ),
    )

    // ---- capability probe ----------------------------------------------------------------------------------------

    private suspend fun refreshCapabilityLocked() {
        val cfg = configValue
        val status = try {
            bridge.adapterStatus()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            DirectMlAdapterStatus(
                wired = false,
                ortAvailable = false,
                directMlProviderAvailable = false,
                reasonCode = ReasonCode.PROBE_FAILED,
                message = "Focus runtime probe failed",
            )
        }
        val devices = try {
            bridge.devices()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
        probeStatus = status
        probeDevices = devices
        val gpu = devices.firstOrNull { it.accelerator == Accelerator.GPU && it.backend == Backend.ORT_DML }
            ?: devices.firstOrNull { it.accelerator == Accelerator.GPU }
        val cpu = devices.firstOrNull { it.accelerator == Accelerator.CPU }
        probeGpuDevice = gpu
        probeCpuDevice = cpu

        val runtimeReady = status.wired && status.ortAvailable && devices.isNotEmpty()
        if (!runtimeReady) {
            val reason = status.reasonCode ?: if (!status.wired) ReasonCode.ADAPTER_NOT_WIRED else ReasonCode.RUNTIME_MISSING
            val message = sanitizePublicMessage(status.message.ifBlank { "Focus runtime is unavailable" })
            probeModel = null
            val local = FeatureState.Unavailable(reason, message)
            val gpuState = FeatureState.Unavailable(
                if (status.directMlProviderAvailable) ReasonCode.RUNTIME_MISSING else ReasonCode.HARDWARE_MISSING,
                "DirectML GPU runtime is unavailable",
            )
            val npuState = FeatureState.Unavailable(
                ReasonCode.PLATFORM_UNSUPPORTED,
                "NPU acceleration is not part of the Windows DirectML adapter",
            )
            publishProbeCapabilities(local, gpuState, npuState)
            if (!wantsActive && graceUntil == 0L && session == null) {
                _state.value = LocalFocusState.Unavailable(
                    reason = "runtime_unavailable:${reason.value}",
                    hint = tr("Движок Focus недоступен", "Focus engine is unavailable"),
                )
            }
            probedOnce = true
            updateDiagnostics(stateName = if (_state.value is LocalFocusState.Unavailable) "unavailable" else null,
                lastError = reason.value)
            return
        }

        val preferred = when (cfg.device) {
            DesktopFocusDevice.CPU -> cpu
            DesktopFocusDevice.DML -> gpu
            DesktopFocusDevice.AUTO -> gpu ?: cpu
        }
        if (preferred == null) {
            val reason = if (cfg.device == DesktopFocusDevice.CPU || cfg.device == DesktopFocusDevice.DML) {
                ReasonCode.HARDWARE_MISSING
            } else {
                ReasonCode.HARDWARE_MISSING
            }
            val message = when (cfg.device) {
                DesktopFocusDevice.CPU -> "No CPU ONNX Runtime device is available for Focus"
                DesktopFocusDevice.DML -> "No DirectML GPU device is available for Focus"
                DesktopFocusDevice.AUTO -> "No supported compute device is available for Focus"
            }
            probeModel = null
            publishProbeCapabilities(
                FeatureState.Unavailable(reason, message),
                gpuCapability(gpu, verified = false),
                FeatureState.Unavailable(ReasonCode.PLATFORM_UNSUPPORTED, "NPU acceleration is not part of the Windows DirectML adapter"),
            )
            if (!wantsActive && graceUntil == 0L && session == null) {
                _state.value = LocalFocusState.Unavailable("no_device", tr("Нет подходящего устройства для Focus", "No supported device for Focus"))
            }
            probedOnce = true
            updateDiagnostics(stateName = "unavailable", lastError = reason.value)
            return
        }

        val model = modelSource.activeModel(preferred)
            ?: cpu?.takeIf { it.id != preferred.id }?.let { modelSource.activeModel(it) }
        probeModel = model
        if (model != null) {
            val label = deviceLabel(preferred)
            val local = localCapabilityFromProbe(label)
            publishProbeCapabilities(local, gpuCapability(gpu, verified = false), npuCapability())
            if (!wantsActive && graceUntil == 0L && session == null && _state.value !is LocalFocusState.Active) {
                _state.value = LocalFocusState.Idle
            }
            probedOnce = true
            updateDiagnostics(stateName = if (wantsActive) "loading" else null)
            return
        }

        val consent = modelSource.consentOffer(preferred)
            ?: cpu?.takeIf { it.id != preferred.id }?.let { modelSource.consentOffer(it) }
        val base = try {
            modelSource.capabilityStates(preferred)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyMap()
        }
        if (consent != null && !offerDeclined) {
            val offer = FocusModelOffer(
                downloadBytes = consent.requiredBytes,
                kind = when (preferred.accelerator) {
                    Accelerator.GPU -> FocusOfferKind.GPU
                    Accelerator.NPU -> FocusOfferKind.NPU
                    Accelerator.CPU -> FocusOfferKind.CPU
                },
                chip = "",
                weakCpu = preferred.accelerator == Accelerator.CPU,
            )
            publishProbeCapabilities(
                FeatureState.NeedsConsent(consent.summary),
                gpuCapability(gpu, verified = false),
                npuCapability(),
            )
            if (!wantsActive && graceUntil == 0L && session == null) {
                _state.value = LocalFocusState.NeedsConsent(offer)
            }
            probedOnce = true
            updateDiagnostics(stateName = "needs_consent")
            return
        }
        val baseLocal = base[FeatureKey.FOCUS_LOCAL] as? FeatureState.Unavailable
        val local = baseLocal ?: FeatureState.Unavailable(ReasonCode.MODEL_MISSING, "No verified Focus model is available")
        publishProbeCapabilities(local, gpuCapability(gpu, verified = false), npuCapability())
        if (!wantsActive && graceUntil == 0L && session == null) {
            _state.value = LocalFocusState.Unavailable(
                reason = "model_unavailable:${local.reasonCode.value}",
                hint = localizedFocusHint(local.reasonCode),
            )
        }
        probedOnce = true
        updateDiagnostics(stateName = "unavailable", lastError = local.reasonCode.value)
    }

    private fun publishProbeCapabilities(local: FeatureState, gpu: FeatureState, npu: FeatureState) {
        _capabilities.value = linkedMapOf(
            FeatureKey.FOCUS_LOCAL to local,
            FeatureKey.FOCUS_GPU to gpu,
            FeatureKey.FOCUS_NPU to npu,
        )
    }

    private fun localCapabilityFromProbe(label: String): FeatureState {
        if (fallbackActive) {
            return FeatureState.Degraded(
                reasonCode = ReasonCode.FALLBACK_ACTIVE,
                message = "DirectML failed; Focus is running on CPU",
                fallbackDetail = label,
            )
        }
        return FeatureState.Degraded(
            reasonCode = ReasonCode.BENCHMARK_PENDING,
            message = "Focus model is installed and verified; runtime proof is pending",
            fallbackDetail = label,
        )
    }

    private fun gpuCapability(gpu: ComputeDevice?, verified: Boolean): FeatureState {
        if (gpu == null) {
            return FeatureState.Unavailable(
                ReasonCode.HARDWARE_MISSING,
                "No DirectML GPU device is available for Focus",
            )
        }
        return if (verified) {
            FeatureState.Ready("GPU (DirectML)")
        } else {
            FeatureState.Degraded(
                reasonCode = ReasonCode.PLACEMENT_UNVERIFIED,
                message = "GPU placement is verified after actual inference",
                fallbackDetail = "GPU (DirectML)",
            )
        }
    }

    private fun npuCapability(): FeatureState = FeatureState.Unavailable(
        ReasonCode.PLATFORM_UNSUPPORTED,
        "NPU acceleration is not part of the Windows DirectML adapter",
    )

    private fun localizedFocusHint(reason: ReasonCode): String? = when (reason) {
        ReasonCode.CONSENT_REQUIRED -> tr("Нужно разрешение на модель Focus", "Focus model consent is required")
        ReasonCode.MODEL_MISSING -> tr("Модель Focus не установлена", "Focus model is not installed")
        ReasonCode.ARTIFACT_CORRUPT -> tr("Файл модели Focus повреждён", "Focus model is corrupted")
        ReasonCode.ABI_INCOMPATIBLE -> tr("Модель Focus несовместима с устройством", "Focus model is incompatible")
        ReasonCode.BENCHMARK_PENDING -> null
        else -> tr("Режим Focus недоступен", "Focus is unavailable")
    }

    // ---- session/separation --------------------------------------------------------------------------------------

    private fun deviceLabel(device: ComputeDevice): String = when {
        device.accelerator == Accelerator.GPU && device.backend == Backend.ORT_DML -> "GPU (DirectML)"
        device.accelerator == Accelerator.CPU -> "CPU (ONNX Runtime)"
        else -> "${device.accelerator} (${device.backend.displayName})"
    }

    private suspend fun ensureSessionLocked(): SeparatorSession? {
        val cfg = configValue
        val key = "${cfg.preset.value}|${cfg.device.value}|${probeModel?.modelId}@${probeModel?.version}"
        val existing = session
        if (existing != null && !existing.isClosed && sessionConfigKey == key) {
            if (streamEpoch < existing.epoch) streamEpoch = existing.epoch
            return existing
        }
        if (existing != null) {
            runCatching { existing.release() }
            session = null
            provider = null
            sessionConfigKey = ""
        }
        if (!probedOnce) refreshCapabilityLocked()
        val model = probeModel ?: return null
        val gpu = probeGpuDevice
        val cpu = probeCpuDevice
        val primary = when {
            preferCpuFallback -> cpu ?: gpu
            cfg.device == DesktopFocusDevice.CPU -> cpu
            cfg.device == DesktopFocusDevice.DML -> gpu
            else -> gpu ?: cpu
        } ?: return null
        val candidates = ArrayList<ComputeDevice>(2)
        if (cfg.device == DesktopFocusDevice.CPU || preferCpuFallback) {
            candidates.add(primary)
        } else {
            candidates.add(primary)
            if (primary.accelerator != Accelerator.CPU) {
                cpu?.takeIf { it.id != primary.id }?.let { candidates.add(it) }
            }
        }
        var lastFailure = "load_failed"
        var attemptedGpu = false
        for (device in candidates) {
            if (closed) return null
            if (device.accelerator == Accelerator.GPU) attemptedGpu = true
            _state.value = LocalFocusState.Loading
            updateDiagnostics(stateName = "loading", sessionOpen = false)
            val options = LoadOptions(
                backend = if (device.backend == Backend.ORT_DML) Backend.ORT_DML else null,
                executionMode = if (device.accelerator == Accelerator.CPU) ExecutionMode.CPU_ONLY else ExecutionMode.HYBRID,
                metadata = mapOf(
                    "preset" to cfg.preset.value,
                    "denoise" to if (cfg.preset != DesktopFocusPreset.LIGHT) "1" else "0",
                ),
            )
            val newProvider = WindowsSeparatorProvider(
                bridge = bridge,
                model = model,
                computeDevice = device,
                options = options,
                stft = stft,
                clock = clock,
                idleUnloadMs = idleUnloadMs,
                watchdogScope = scope,
            )
            try {
                val opened = newProvider.openSession(SeparatorOpenOptions(initialEpoch = streamEpoch))
                provider = newProvider
                session = opened
                selectedDevice = device
                sessionConfigKey = key
                if (opened.epoch > streamEpoch) streamEpoch = opened.epoch
                lastBackend = opened.device.label.ifBlank { deviceLabel(device) }
                if ((attemptedGpu || preferCpuFallback) && device.accelerator == Accelerator.CPU) {
                    fallbackActive = true
                    if (fallbackReason.isBlank()) fallbackReason = lastFailure
                    preferCpuFallback = true
                } else if (device.accelerator == Accelerator.GPU) {
                    fallbackActive = false
                }
                lastErrorReason = ""
                failureCount = 0
                _state.value = LocalFocusState.Active(lastBackend, npu = false)
                updateDiagnostics(stateName = "active", sessionOpen = true)
                return opened
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                lastFailure = failureReason(t)
                if (device.accelerator == Accelerator.GPU) {
                    fallbackReason = lastFailure
                }
            }
        }
        lastErrorReason = lastFailure
        failureCount++
        session = null
        provider = null
        selectedDevice = null
        sessionConfigKey = ""
        if (attemptedGpu && cpu != null) {
            // Next pump retries on the CPU-only candidate list.
            preferCpuFallback = true
        }
        _state.value = LocalFocusState.Unavailable(
            reason = lastFailure,
            hint = tr("Не удалось запустить Focus", "Focus engine failed to start"),
        )
        updateCapabilitiesAfterFailure(lastFailure, sessionAvailable = false)
        updateDiagnostics(stateName = "unavailable", lastError = lastFailure, sessionOpen = false)
        return null
    }

    private suspend fun pumpLocked(): Boolean {
        if (wantsActive && !probedOnce) refreshCapabilityLocked()
        if (probeModel == null) return false
        val n = nowProvider?.invoke() ?: return false
        val track = n.track
        if (track.id != currentTrackId) {
            currentTrackId = track.id
            activeTrack = track
            resetStream(track, resetTrack = true)
        }
        val cfg = configValue
        val info = try {
            track.info()
        } catch (_: Throwable) {
            return false
        }
        if (!info.headerReady) return false
        val duration = if (n.durationSamples > 0L) n.durationSamples else info.durationSamples
        if (duration <= 0L) return false
        val cursor = n.cursor.coerceIn(0L, duration)
        val readyAhead = (track.instReadyUntil(cursor, false) - cursor).coerceAtLeast(0L)
        val urgent = DesktopFocusPolicy.urgent(readyAhead)
        val step = WindowsMdxGrid.STEP_48.toLong()
        val firstSeg = (cursor / step).toInt()
        val lastSeg = minOf(((duration - 1L) / step).toInt(), firstSeg + cfg.preset.lookaheadSegments - 1)
        var chosen = -1
        for (k in firstSeg..lastSeg) {
            val start = k.toLong() * step
            val end = minOf(start + step, duration)
            if (end <= start) continue
            val readyEnd = track.instReadyUntil(start, false)
            if (readyEnd >= end) continue
            chosen = k
            break
        }
        if (chosen < 0) return false
        val s = ensureSessionLocked() ?: return false
        if (s.isClosed) {
            session = null
            provider = null
            sessionConfigKey = ""
            return false
        }
        val requestEpoch = synchronized(epochLock) { streamEpoch }
        if (s.epoch < requestEpoch) runCatching { s.advanceEpoch(requestEpoch) }
        if (s.epoch != requestEpoch) {
            synchronized(epochLock) { streamEpoch = s.epoch }
        }
        val segStart = chosen.toLong() * step
        val segEnd = minOf(segStart + step, duration)
        val frames = (segEnd - segStart).toInt()
        val windowFrames = WindowsMdxGrid.CHUNK_48
        val winStart = segStart - WindowsMdxGrid.TRIM_48
        val a = maxOf(0L, winStart)
        val b = minOf(duration, winStart + windowFrames)
        if (b <= a) return false
        val requestedFrames = (b - a).toInt()
        val tmp = ShortArray(requestedFrames * 2)
        val got = try {
            track.origRead(a, tmp, requestedFrames)
        } catch (_: Throwable) {
            0
        }
        if (got < requestedFrames) {
            // Original PCM is not decoded yet (or the media is unsupported): dry audio stays untouched.
            lastErrorReason = ""
            return false
        }
        val window = ShortArray(windowFrames * 2)
        val offFrames = (a - winStart).toInt()
        tmp.copyInto(window, offFrames * 2, 0, requestedFrames * 2)
        val started = clock()
        val out = ShortArray(WindowsMdxGrid.STEP_48 * 2)
        val result = try {
            s.separate(
                window = window,
                out = out,
                ahead = { (track.instReadyUntil(cursor, false) - cursor).coerceAtLeast(0L) },
                epoch = synchronized(epochLock) { streamEpoch },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            SeparationResult.Failed(SeparationReasons.BACKEND_FAILED, t::class.simpleName ?: "error")
        }
        lastWindowMs = (clock() - started).coerceAtLeast(0L)
        lastUrgent = urgent
        return when (result) {
            is SeparationResult.Separated -> {
                val written = try {
                    track.instWrite(trackEpoch, segStart, out, frames, host = false)
                } catch (_: Throwable) {
                    false
                }
                if (!written) {
                    lastErrorReason = "write_rejected"
                    updateDiagnostics(stateName = "active", sessionOpen = true)
                    false
                } else {
                    failureCount = 0
                    lastErrorReason = ""
                    lastBackend = s.device.label
                    lastPaced = cfg.lowLoad && !urgent
                    lastPacingDelayMs = DesktopFocusPolicy.pacingDelayMs(cfg.lowLoad, urgent, lastWindowMs)
                    _state.value = LocalFocusState.Active(lastBackend, npu = false)
                    updateCapabilitiesAfterSuccess(s.device, probeModel)
                    updateDiagnostics(stateName = "active", sessionOpen = true)
                    true
                }
            }
            is SeparationResult.Cancelled -> {
                updateDiagnostics(sessionOpen = !s.isClosed)
                false
            }
            is SeparationResult.Failed -> {
                lastErrorReason = result.reasonCode
                failureCount++
                lastPaced = false
                lastPacingDelayMs = 0L
                onSeparationFailureLocked(s, result.reasonCode)
                false
            }
        }
    }

    private suspend fun onSeparationFailureLocked(s: SeparatorSession, reason: String) {
        val gpu = selectedDevice?.accelerator == Accelerator.GPU
        if (gpu && failureCount >= 2) {
            preferCpuFallback = true
            fallbackReason = reason
            session = null
            provider = null
            selectedDevice = null
            sessionConfigKey = ""
            runCatching { s.release() }
            _state.value = LocalFocusState.Loading
            updateCapabilitiesAfterFailure(reason, sessionAvailable = true)
            updateDiagnostics(stateName = "loading", lastError = reason, sessionOpen = false)
            return
        }
        _state.value = LocalFocusState.Unavailable(
            reason = reason,
            hint = tr("Focus недоступен: звук без разделения", "Focus unavailable: playing original audio"),
        )
        updateCapabilitiesAfterFailure(reason, sessionAvailable = !s.isClosed)
        updateDiagnostics(stateName = "unavailable", lastError = reason, sessionOpen = !s.isClosed)
    }

    private fun updateCapabilitiesAfterSuccess(device: SeparatorDeviceDescriptor, model: VerifiedModel?) {
        val verifiedGpu = device.accelerator == Accelerator.GPU &&
            device.placement?.status == PlacementStatus.Verified
        val verified = verifiedGpu || device.accelerator == Accelerator.CPU
        val label = device.label
        val local: FeatureState = when {
            fallbackActive -> FeatureState.Degraded(
                reasonCode = ReasonCode.FALLBACK_ACTIVE,
                message = "DirectML failed; Focus is running on CPU",
                fallbackDetail = label,
            )
            device.accelerator == Accelerator.GPU && !verifiedGpu -> FeatureState.Degraded(
                reasonCode = ReasonCode.PLACEMENT_UNVERIFIED,
                message = "GPU placement is not verified",
                fallbackDetail = label,
            )
            else -> if (verified) FeatureState.Ready(label) else FeatureState.Degraded(
                reasonCode = ReasonCode.PLACEMENT_UNVERIFIED,
                message = "Accelerator placement is not verified",
                fallbackDetail = label,
            )
        }
        val gpuState = if (verifiedGpu) FeatureState.Ready("GPU (DirectML)") else gpuCapability(probeGpuDevice, verifiedGpu)
        _capabilities.value = linkedMapOf(
            FeatureKey.FOCUS_LOCAL to local,
            FeatureKey.FOCUS_GPU to gpuState,
            FeatureKey.FOCUS_NPU to npuCapability(),
        )
        if (model != null) {
            // Model identity is reflected in diagnostics; no path ever leaves this controller.
            probeModel = model
        }
    }

    private fun updateCapabilitiesAfterFailure(reason: String, sessionAvailable: Boolean) {
        val local = if (fallbackActive) {
            FeatureState.Degraded(
                reasonCode = ReasonCode.FALLBACK_ACTIVE,
                message = "DirectML failed; Focus is running on CPU",
                fallbackDetail = "CPU (ONNX Runtime)",
            )
        } else {
            FeatureState.Unavailable(
                ReasonCode.PROBE_FAILED,
                "Focus window failed: ${sanitizePublicMessage(reason)}",
            )
        }
        _capabilities.value = linkedMapOf(
            FeatureKey.FOCUS_LOCAL to local,
            FeatureKey.FOCUS_GPU to gpuCapability(probeGpuDevice, verified = false),
            FeatureKey.FOCUS_NPU to npuCapability(),
        )
    }

    private fun failureReason(t: Throwable): String = when (t) {
        is MlException -> when (t.code) {
            MlErrorCode.RUNTIME_UNAVAILABLE -> "runtime_unavailable"
            MlErrorCode.INCOMPATIBLE_DEVICE -> "incompatible_device"
            MlErrorCode.NOT_SUPPORTED -> "not_supported"
            MlErrorCode.RESOURCE_BUSY -> "resource_busy"
            MlErrorCode.LOAD_FAILED -> "model_load_failed"
            else -> t.code.name.lowercase()
        }
        else -> t::class.simpleName?.lowercase()?.take(32) ?: "load_failed"
    }

    /** Keeps diagnostics path-free: strips path-like tokens and caps length. */
    private fun sanitizePublicMessage(raw: String): String {
        val tokens = raw.trim().split(Regex("\\s+"))
        return tokens.map { token ->
            val pathLike = token.contains('/') || token.contains('\\') ||
                (token.length >= 2 && token[1] == ':' && token[0].isLetter()) ||
                token.contains(".onnx", ignoreCase = true)
            if (pathLike) "[redacted]" else token.filter { it.code in 0x20..0x7e && it != '/' && it != '\\' }
        }.filter { it.isNotEmpty() }.joinToString(" ").take(160)
    }

    companion object {
        private const val TICK_MS = 50L
        private const val IDLE_TICK_MS = 1_000L
        private const val MIN_TICK_MS = 25L
        private const val MAX_LOOP_WAIT_MS = 10_000L
    }
}
