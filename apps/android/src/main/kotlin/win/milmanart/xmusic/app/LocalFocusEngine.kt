package win.milmanart.xmusic.app

import android.content.Context
import android.os.Build
import android.system.Os
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtEpDevice
import ai.onnxruntime.OrtHardwareDevice.OrtHardwareDeviceType
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import ai.onnxruntime.qnnpluginep.getEpName
import ai.onnxruntime.qnnpluginep.getLibraryPath
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.EnumSet
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.BuildConfig
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.personalization.Telemetry
import win.milmanart.xmusic.audio.MdxNative
import win.milmanart.xmusic.crashLogger
import win.milmanart.xmusic.diagnostics.DiagCode
import win.milmanart.xmusic.diagnostics.DiagSeverity
import win.milmanart.xmusic.diagnostics.StructuredLog
import win.milmanart.xmusic.offload.FocusModelOffer
import win.milmanart.xmusic.offload.FocusOfferKind
import win.milmanart.xmusic.offload.LocalFocus
import win.milmanart.xmusic.offload.LocalFocusState
import win.milmanart.xmusic.offload.OffloadNow
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog
import kotlin.math.max
import kotlin.math.min

/** Cached, checked engine facts used by the capability publisher (no hashing on UI or every emission). */
internal data class FocusRuntime(
    val pin: String? = null,
    val checked: Boolean = false,
    val installed: Boolean = false,
    val benchmarking: Boolean = false,
    val sessionReady: Boolean = false,
    val hostFailed: Boolean = false,
    val device: String? = null,
)

/**
 * Pure per-pin artifact requirement check. [compatible] already carries fingerprint validity and candidate
 * membership; [lite] = LiteRT model installed + supported ABI; [cpu] = raw CPU source verified by size/SHA;
 * [qnnRuntime] = usable Qualcomm plugin + NPU discovery + required prepare/skels installed (model excluded);
 * [quantized] = quantized pack model installed.
 */
internal fun pinnedArtifactsReady(
    pin: String?,
    compatible: Boolean,
    lite: Boolean,
    cpu: Boolean,
    qnnRuntime: Boolean,
    quantized: Boolean,
): Boolean {
    if (!compatible) return false
    return when (pin) {
        LocalFocusEngine.PIN_LITE_NPU, LocalFocusEngine.PIN_LITE_GPU -> lite
        LocalFocusEngine.PIN_CPU -> cpu
        LocalFocusEngine.PIN_U16U8 -> qnnRuntime && quantized
        LocalFocusEngine.PIN_HTP_FP16, LocalFocusEngine.PIN_HYBRID -> cpu && qnnRuntime
        else -> false
    }
}

/**
 * On-device MDX-Net Inst HQ 4 vocal remover (phase M4): fallback when Focus mode is enabled without a
 * reachable PC GPU host. Model weights download once to app storage with SHA-256 verification; decoded
 * and separated audio stay strictly in RAM via xcore.
 */
class LocalFocusEngine(
    private val context: Context,
    private val http: HttpClient,
    private val prefs: win.milmanart.xmusic.innertube.Prefs,
) : LocalFocus {
    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default.limitedParallelism(1) + crashLogger("localFocus"),
    )

    private val _state = MutableStateFlow<LocalFocusState>(LocalFocusState.Idle)
    override val state: StateFlow<LocalFocusState> = _state.asStateFlow()
    // The Snapdragon NPU payload (compiler, DSP skel of this phone, quantized model) is not in the APK: it comes as
    // the Focus pack on first use, after the user agreed to the download (see askOffer).
    private val pack = FocusPack(context, http)
    private val device: FocusDevice by lazy { FocusDevice.detect(context) }
    private val hasPortableQnn: Boolean by lazy { supportsQnnPlugin() && pack.model != null }

    // The download question (spec AC7): one open question at a time; a «No» holds until Focus is switched on again.
    @Volatile private var offerAnswer: CompletableDeferred<Boolean>? = null
    @Volatile private var offerDeclined = false

    private class OfferDeclined : Exception("model download declined")
    private class NpuNeedsRestart : Exception("the NPU appears after an app restart")

    private val _moduleChoice = MutableStateFlow(prefs.get(MODULE_KEY))
    /** Persisted module answer: null = undecided/setup, "0" = off, "1" = on. */
    val moduleChoice: StateFlow<String?> = _moduleChoice.asStateFlow()

    /** The backend the one-time benchmark pinned; null until it ran, and then never switched. */
    @Volatile private var pinned: String? = prefs.get(PIN_KEY)?.takeIf { it.isNotBlank() }
    /** The benchmark runs without dialogs: the module question at install already answered them. */
    @Volatile private var noQuestions = false

    @Volatile private var active = false
    @Volatile private var backendTier = 0  // 0 = QNN HTP (strict), 1 = QNN GPU, 2 = QNN HTP (hybrid), 3 = NNAPI FP16, 4 = XNNPACK CPU
    private var nowProvider: (() -> OffloadNow?)? = null
    private var workerJob: Job? = null
    private val workerLock = Mutex()
    /** Serializes the one-time benchmark with the worker: Focus waits for the pin instead of using a fallback chain. */
    private val benchmarkLock = Mutex()
    private var benchmarkJob: Job? = null
    /** True while a candidate is being measured: no tier fallback may happen behind the benchmark's back. */
    @Volatile private var benchmarking = false
    @Volatile private var retryAt = 0L
    private var idleUnloadJob: Job? = null
    @Volatile private var prewarmForeground = false
    @Volatile private var speculativeSession = false
    private var lastPrewarmAttemptMs: Long? = null
    private var balancedCachedSession = false

    @Volatile
    private var seekVersion = 0L

    @Volatile
    private var trackVersion = 0L

    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    // LiteRT (GPU on any chip, NPU on listed MediaTek): the accelerator path when the Qualcomm QNN path does not apply.
    @Volatile private var lite: LiteRtFocus? = null
    private var liteBroken = false
    private val acceleratorStarting = AtomicBoolean()
    private var acceleratorStartTimedOut = false
    private var qnnDevices: List<OrtEpDevice>? = null
    private var candidatePreparation: Job? = null
    private var candidateRejected = false
    private var candidateRecoveryAttempted = false
    // A transient NPU failure (slow start while the phone is busy, e.g. right after taking playback over from the PC)
    // must not pin the process to the CPU: the cached context is tried again after 1, 2 and 3 minutes.
    private var npuRetryAt = 0L
    private var npuRetries = 0
    private var npuBroken = false
    /** The NPU tiers are restarted from the top once per activation, not after every demotion. */
    private var tierRestartUsed = false
    @Volatile private var activeModelFile: File? = null
    private val candidateContext by lazy {
        // In files/, not cache/: Android clears the cache under storage pressure, and a lost context means minutes
        // of CPU while it recompiles (and, once the NPU trimmed it, the 59 MB FP32 download first).
        val file = File(context.filesDir, "models/${candidateContextName()}")
        val legacy = File(context.cacheDir, candidateContextName())
        if (!file.isFile && legacy.isFile) {
            file.parentFile?.mkdirs()
            if (!legacy.renameTo(file)) legacy.delete()
        }
        file
    }
    private var inputName: String = "input"
    @Volatile private var backendName: String = ""
    private val diagnostics = FocusDiagnostics(
        blockMs = REALTIME_DEMOTE_MS,
        prefs = prefs,
        contextProvider = { readThermalAndSaver() },
    )
    private fun readThermalAndSaver(): Pair<Int, Boolean> {
        val pm = runCatching { context.getSystemService(android.os.PowerManager::class.java) }.getOrNull()
        val thermal = if (Build.VERSION.SDK_INT >= 29) runCatching { pm?.currentThermalStatus ?: -1 }.getOrDefault(-1) else -1
        val saver = runCatching { pm?.isPowerSaveMode == true }.getOrDefault(false)
        return thermal to saver
    }
    private fun currentPinFingerprint(candidates: List<String>): String =
        computeFocusPinFingerprint(pack.manifest, candidates, Build.FINGERPRINT.orEmpty())
    private fun verifyPinFingerprint(candidates: List<String>) {
        val curPin = pinned ?: return
        val expected = currentPinFingerprint(candidates)
        val stored = prefs.get(PIN_FINGERPRINT_KEY)
        if (stored != expected) {
            pinned = null
            prefs.put(PIN_KEY, null)
            prefs.put(PIN_FINGERPRINT_KEY, null)
            invalidateArtifacts()
            diagnostic("pin invalidated ($curPin): fingerprint changed")
            StructuredLog.record(
                code = DiagCode.FOCUS_PIN_INVALIDATED,
                severity = DiagSeverity.INFO,
                params = mapOf("old_pin" to curPin, "reason" to if (stored == null) "unversioned" else "fingerprint_changed"),
                monoMs = Platform.monoMs(),
                utcMs = Platform.nowMs(),
            )
        }
    }
    private var firstChunkForSession = true
    private var candidateProfile: OrtSession? = null
    private var candidateProfileBlocks = 0

    // ---- Focus host (spec B4) ------------------------------------------------------------------------------------
    // There is one model and one worker for both local playback and the account's Focus host. Host requests are
    // scheduled by how much instrumental the client already has ahead of its playhead, so neither path starves.
    private val hostQueue = ConcurrentLinkedQueue<HostRequest>()
    private val hostWake = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var hostEnabled = false
    @Volatile private var hostFailed = false
    @Volatile private var sessionReady = false
    @Volatile private var localGen = 0L
    private val qnnLock = Any()

    /** Debug builds only: the separator answers 0.5 × the window centre without the model (`focus_host_mock=1`). */
    @Volatile
    var focusHostMock: Boolean = false

    private val _npuAvailable = MutableStateFlow<Boolean?>(null)
    /** QNN HTP availability, `null` until the one-off probe on [Dispatchers.IO] finishes. */
    val npuAvailableFlow: StateFlow<Boolean?> = _npuAvailable.asStateFlow()
    val npuAvailable: Boolean get() = _npuAvailable.value == true
    private val npuProbeStarted = AtomicBoolean()

    private val runtimeLock = Any()
    private val runtimeVersion = AtomicLong()
    @Volatile private var runtimeCheckJob: Job? = null
    @Volatile private var artifactsChecked = false
    @Volatile private var artifactsReady = false
    private val _runtime = MutableStateFlow(FocusRuntime(pin = pinned, checked = false, installed = false))
    /** Checked cached runtime facts for capability publication; updated on IO, never hashing on UI reads. */
    internal val runtime: StateFlow<FocusRuntime> = _runtime.asStateFlow()

    init {
        refreshRuntime()
    }

    private class HostRequest(
        val window: ShortArray,
        val out: ShortArray,
        val ahead: () -> Long,
        val result: CompletableDeferred<Boolean>,
    )

    /** The label the host reports in `job.ack`: the same silicon the local Focus path uses. */
    val hostDevice: String
        get() = when {
            focusHostMock -> "Mock"
            backendTier == 0 || backendTier == 2 -> "NPU (QNN)"
            else -> shortBackendName()
        }

    /** True once a real, non-benchmark session can run (the host caps must not promise a model that is not loaded). */
    val hostModelReady: Boolean get() = sessionReady && !benchmarking && _moduleChoice.value == "1" && !hostFailed

    /** True when the checked cached pinned-backend artifacts are complete (never hashes on UI reads). */
    val isFocusModelInstalled: Boolean
        get() = runtime.value.checked && runtime.value.installed

    internal val moduleEnabledForHost: Boolean get() = _moduleChoice.value == "1"

    /** True while the user enabled the account Focus host role on this phone. */
    val isHostEnabled: Boolean get() = hostEnabled

    private fun publishRuntimeLocked() {
        val ready = sessionReady
        _runtime.value = FocusRuntime(
            pin = pinned,
            checked = artifactsChecked,
            installed = artifactsReady,
            benchmarking = benchmarking,
            sessionReady = ready,
            hostFailed = hostFailed,
            device = if (ready) runCatching { hostDevice }.getOrNull()?.takeIf { it.isNotBlank() } else null,
        )
    }

    private fun publishRuntime() {
        synchronized(runtimeLock) { publishRuntimeLocked() }
    }

    private fun invalidateArtifacts(checked: Boolean = false) {
        runtimeVersion.incrementAndGet()
        runtimeCheckJob?.cancel()
        runtimeCheckJob = null
        synchronized(runtimeLock) {
            artifactsChecked = checked
            artifactsReady = false
            publishRuntimeLocked()
        }
    }

    /**
     * Recomputes the cached pinned-artifact facts on IO. Requests are versioned so a late result cannot overwrite a
     * newer module answer or pin. A capability read never hashes, downloads, opens a model or benchmarks.
     */
    internal fun refreshRuntime() {
        val version = runtimeVersion.incrementAndGet()
        runtimeCheckJob?.cancel()
        runtimeCheckJob = null
        val moduleOn = _moduleChoice.value == "1"
        val pinSnapshot = pinned
        if (!moduleOn || pinSnapshot == null) {
            synchronized(runtimeLock) {
                artifactsChecked = true
                artifactsReady = false
                publishRuntimeLocked()
            }
            return
        }
        synchronized(runtimeLock) {
            artifactsChecked = false
            artifactsReady = false
            publishRuntimeLocked()
        }
        val job = scope.launch(Dispatchers.IO) {
            val ready = computePinnedArtifacts(pinSnapshot)
            synchronized(runtimeLock) {
                if (runtimeVersion.get() == version && pinned == pinSnapshot && _moduleChoice.value == "1") {
                    artifactsChecked = true
                    artifactsReady = ready
                    publishRuntimeLocked()
                }
            }
        }
        runtimeCheckJob = job
    }

    private fun computePinnedArtifacts(pin: String): Boolean {
        ensureQnnDiscoveredForCheck()
        val candidates = benchmarkCandidates()
        val stored = prefs.get(PIN_FINGERPRINT_KEY)
        val expected = currentPinFingerprint(candidates)
        val legacyPin = stored != expected && FOCUS_RUNTIME_VERSION == LEGACY_QNN_RUNTIME &&
            pack.manifest?.qnn == "2.52.0" && stored == computeFocusPinFingerprint(
                pack.manifest, candidates, Build.FINGERPRINT.orEmpty(), LEGACY_PIN_FINGERPRINT_RUNTIME,
            )
        val compatible = pin in candidates && (stored == expected || legacyPin)
        val lite = pack.liteModel?.let(pack::isInstalled) == true &&
            Build.SUPPORTED_ABIS.firstOrNull() in LITE_ABIS
        val cpu = cpuSourceReady()
        val requiredAll = pack.required(htpArch())
        val runtimeFiles = requiredAll.filterNot { it == pack.model }
        val qualcommPlugin = device.vendor == SocVendor.QUALCOMM && supportsQnnPlugin()
        val npuEvidence = qnnDevice(OrtHardwareDeviceType.NPU) != null || _npuAvailable.value == true
        val qnnRuntime = qualcommPlugin && npuEvidence && runtimeFiles.isNotEmpty() &&
            runtimeFiles.any { it.kind == KIND_PREPARE } && runtimeFiles.any { it.kind == KIND_SKEL } &&
            pack.missing(runtimeFiles).isEmpty()
        val quantized = pack.model?.let(pack::isInstalled) == true
        return pinnedArtifactsReady(pin, compatible, lite, cpu, qnnRuntime, quantized)
    }

    private fun cpuSourceReady(): Boolean {
        val raw = File(context.filesDir, "models/$MODEL_FILE")
        if (!raw.isFile || raw.length() != MODEL_SIZE) return false
        return runCatching { sha256Hex(raw) == MODEL_SHA256 }.getOrDefault(false)
    }

    private fun ensureQnnDiscoveredForCheck() {
        if (qnnDevices != null || !hasPortableQnn || !supportsQnnPlugin()) return
        val ortEnv = runCatching { env ?: OrtEnvironment.getEnvironment().also { env = it } }.getOrNull() ?: return
        synchronized(qnnLock) {
            if (qnnDevices == null) {
                qnnDevices = runCatching { discoverQnnDevices(ortEnv) }.getOrDefault(emptyList())
            }
        }
    }

    // Reusable work buffers kept off-GC between chunks inside the single worker coroutine.
    private var pcm48Buf: ShortArray? = null
    private var readBuf: ShortArray? = null
    private var pcmOutBuf: ShortArray? = null
    private var specArray: FloatArray? = null
    private var outSpecArray: FloatArray? = null
    private var directSpecBuf: FloatBuffer? = null

    fun diagnosticsReport(version: String, source: String?): String =
        diagnostics.report(version, android.os.Build.MODEL, android.os.Build.VERSION.SDK_INT, source)

    private fun diagnostic(message: String) {
        diagnostics.event(message)
        xlog("localFocus: $message")
    }

    override fun answerModelOffer(accept: Boolean) {
        offerAnswer?.complete(accept)
    }

    /**
     * The user's choice of the noise-cancelling module (first-run dialog or Settings). Off persists the refusal and
     * stops any running probe/session; turning it back on runs the one-time benchmark if no model is pinned yet.
     */
    fun setModuleEnabled(on: Boolean) {
        prefs.put(MODULE_KEY, if (on) "1" else "0")
        _moduleChoice.value = if (on) "1" else "0"
        if (on) {
            offerDeclined = false
            hostFailed = false
            refreshRuntime()
            if (pinned == null) startBenchmark()
            scope.launch {
                if (active || hostEnabled) {
                    stopWorker()
                    startWorker()
                }
                if (active && session == null && lite == null) _state.value = LocalFocusState.Loading
                else if (!active && !hostEnabled && _state.value is LocalFocusState.Unavailable) _state.value = LocalFocusState.Idle
                publishRuntime()
            }
        } else {
            offerDeclined = true
            offerAnswer?.let { if (!it.isCompleted) it.complete(false) }
            benchmarkJob?.cancel()
            benchmarkJob = null
            noQuestions = false
            invalidateArtifacts(checked = true)
            scope.launch {
                if (prefs.get(MODULE_KEY) != "0") return@launch
                stopWorker()
                workerLock.withLock {
                    if (prefs.get(MODULE_KEY) != "0") return@withLock
                    closeSession()
                    hostFailed = true
                    failHostQueue()
                    _state.value = LocalFocusState.Unavailable(
                        "module off",
                        tr("Модуль шумоподавления не подключён", "The noise-cancelling module is not enabled"),
                    )
                    publishRuntime()
                }
            }
        }
    }

    /** Shows the download question (the app renders [LocalFocusState.NeedsConsent]) and waits for the answer. */
    private suspend fun askOffer(offer: FocusModelOffer): Boolean {
        if (noQuestions) {
            diagnostic("download auto-accepted (the module was enabled at install)")
            return true
        }
        val answer = CompletableDeferred<Boolean>()
        offerAnswer?.cancel()
        offerAnswer = answer
        // Host jobs must not wait for a dialog nobody may be looking at: they fail until the answer is in.
        failHostQueue()
        _state.value = LocalFocusState.NeedsConsent(offer)
        diagnostic("asking to download ${offer.downloadBytes / 1_048_576} MB (${offer.kind}, ${offer.chip.ifBlank { "unknown chip" }})")
        return try {
            answer.await().also { diagnostic(if (it) "download accepted" else "download declined") }
        } finally {
            if (offerAnswer === answer) offerAnswer = null
            // The dialog closes on any state change; a host-only engine (Focus itself off) shows nothing.
            if (_state.value is LocalFocusState.NeedsConsent) {
                _state.value = if (active) LocalFocusState.Loading else LocalFocusState.Idle
            }
        }
    }

    override fun setActive(active: Boolean, now: () -> OffloadNow?) {
        scope.launch {
            nowProvider = now
            if (this@LocalFocusEngine.active == active) {
                if (active && workerJob?.isActive != true && Platform.monoMs() >= retryAt && !offerDeclined) startWorker()
                return@launch
            }
            this@LocalFocusEngine.active = active
            if (active) {
                offerDeclined = false
                localGen += 1L
                idleUnloadJob?.cancel()
                idleUnloadJob = null
                retryAt = 0L
                if (workerJob?.isActive != true) startWorker()
            } else {
                // The host keeps the one worker alive: only a fully idle engine stops it and may unload.
                if (!hostEnabled) stopWorker()
                _state.value = LocalFocusState.Idle
                if (!hostEnabled) scheduleIdleUnload()
            }
        }
    }

    override fun onSeek() {
        seekVersion += 1L
    }

    override fun onTrackChanged() {
        trackVersion += 1L
    }

    // ---- Focus host (spec B4) ------------------------------------------------------------------------------------

    /** Turns the account's Focus host on or off. On: the one worker starts and warms the model; off: queued jobs fail. */
    fun setHostEnabled(on: Boolean) {
        // Visible to separateForHost at once; the worker lifecycle stays on the engine's serial lane.
        hostEnabled = on
        if (!on) failHostQueue()
        scope.launch { applyHostEnabled(on) }
    }

    private fun applyHostEnabled(on: Boolean) {
        if (on) {
            offerDeclined = false
            hostFailed = false
            idleUnloadJob?.cancel()
            idleUnloadJob = null
            retryAt = 0L
            publishRuntime()
            if (workerJob?.isActive != true) startWorker()
        } else if (!active) {
            stopWorker()
            _state.value = LocalFocusState.Idle
            scheduleIdleUnload()
            publishRuntime()
        }
    }

    /**
     * One host job: the caller's [window] (CHUNK_48 frames) separated into the caller's [out] (STEP_48 frames), on the
     * same worker that serves local playback. Higher priority = smaller [ahead] (samples ready in front of the client's
     * playhead). Never touches the model from the calling thread.
     */
    suspend fun separateForHost(window: ShortArray, out: ShortArray, ahead: () -> Long): Boolean {
        if (window.size < MdxNative.CHUNK_48 * 2 || out.size < MdxNative.STEP_48 * 2) return false
        if (focusHostMock) {
            mockSeparate(window, out)
            return true
        }
        if (!hostEnabled || offerDeclined || offerAnswer != null) return false
        if (hostFailed) {
            // The worker died (model load/run error). Hosting alone restarts nothing else, so retry after the pause.
            if (Platform.monoMs() < retryAt) return false
            hostFailed = false
            publishRuntime()
            scope.launch { if (hostEnabled && workerJob?.isActive != true) startWorker() }
        }
        val request = HostRequest(window, out, ahead, CompletableDeferred())
        hostQueue.add(request)
        hostWake.trySend(Unit)
        return try {
            // A job that never gets the model must not hold the caller (the client's queue) forever.
            withTimeoutOrNull(HOST_JOB_TIMEOUT_MS) { request.result.await() } ?: run {
                hostQueue.remove(request)
                request.result.complete(false)
                hostFailed = true
                publishRuntime()
                retryAt = Platform.monoMs() + ERROR_RETRY_MS
                diagnostic("host job timed out")
                false
            }
        } catch (e: CancellationException) {
            request.result.cancel(e)
            hostQueue.remove(request)
            throw e
        }
    }

    /** Debug/QA only (`focus_host_mock=1`): no model, exactly 0.5 × the window centre the client will compare against. */
    private fun mockSeparate(window: ShortArray, out: ShortArray) {
        val off = MdxNative.TRIM_48 * 2
        for (i in 0 until MdxNative.STEP_48 * 2) {
            out[i] = (window[off + i].toInt() / 2).toShort()
        }
    }

    /**
     * Probes QNN HTP once on [Dispatchers.IO] and caches the answer: the caps must not run the plugin from the UI thread
     * (and the broker wants `npu` to be exactly "this phone can compute on its NPU").
     */
    fun probeNpu() {
        if (!npuProbeStarted.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            val available = runCatching {
                if (!hasPortableQnn) return@runCatching false
                val devices = synchronized(qnnLock) {
                    qnnDevices ?: discoverQnnDevices(OrtEnvironment.getEnvironment()).also { qnnDevices = it }
                }
                devices.any { it.device.type == OrtHardwareDeviceType.NPU } ||
                    (device.vendor == SocVendor.QUALCOMM && device.htpArch != null &&
                        pack.missing(pack.required(device.htpArch)).isNotEmpty())
            }.getOrDefault(false)
            _npuAvailable.value = available
            refreshRuntime()
            xlog("localFocus: NPU ${if (available) "available" else "unavailable"}")
        }
    }

    /** Completes every waiting host job with false (host off, model unavailable, worker restarted). */
    private fun failHostQueue() {
        while (true) {
            val request = hostQueue.poll() ?: return
            request.result.complete(false)
        }
    }

    private fun startWorker() {
        workerJob?.cancel()
        workerJob = scope.launch {
            workerLock.withLock {
                try {
                    runLoop()
                } catch (e: CancellationException) {
                    // The worker is going away: nobody may keep waiting on a job it will never serve.
                    failHostQueue()
                    throw e
                } catch (_: NpuNeedsRestart) {
                    offerDeclined = true
                    closeSession()
                    if (active) {
                        _state.value = LocalFocusState.Unavailable(
                            "NPU needs an app restart",
                            tr("Перезапустите приложение, чтобы включить NPU", "Restart the app to turn the NPU on"),
                        )
                    }
                    hostFailed = true
                    failHostQueue()
                    publishRuntime()
                } catch (_: OfferDeclined) {
                    // No download, no retries: asked again only when Focus (or the host) is switched on again.
                    offerDeclined = true
                    closeSession()
                    if (active) {
                        _state.value = LocalFocusState.Unavailable(
                            "model download declined",
                            tr("Фокус: модель не скачана", "Focus: model not downloaded"),
                        )
                    }
                    hostFailed = true
                    failHostQueue()
                    publishRuntime()
                } catch (t: Throwable) {
                    val msg = "${t::class.simpleName}: ${t.message ?: "error"}"
                    diagnostic(msg)
                    closeSession()
                    retryAt = Platform.monoMs() + ERROR_RETRY_MS
                    if (active) _state.value = LocalFocusState.Unavailable(msg)
                    // Host jobs must not hang on an engine that could not load: they fail fast until a session exists.
                    hostFailed = true
                    failHostQueue()
                    publishRuntime()
                }
            }
        }
    }

    private fun stopWorker() {
        workerJob?.cancel()
    }

    private fun scheduleIdleUnload(timeoutMs: Long = IDLE_UNLOAD_MS, speculativeOnly: Boolean = false) {
        idleUnloadJob?.cancel()
        idleUnloadJob = scope.launch {
            delay(timeoutMs)
            workerLock.withLock {
                // Hosting alone keeps the model: the next host job must not pay for a reload.
                if (!active && !hostEnabled && (!speculativeOnly || (speculativeSession && !prewarmForeground))) {
                    closeSession()
                }
            }
        }
    }

    /**
     * The FP32 model for the CPU/NNAPI paths, downloaded only when one of them is really needed, and only after the
     * user agreed ([kind] picks the wording: no supported NPU, or the NPU failed).
     */
    private suspend fun cpuModel(kind: FocusOfferKind = FocusOfferKind.CPU_AFTER_NPU_FAIL): File {
        activeModelFile?.takeIf { it.isFile }?.let { return it }
        val raw = File(context.filesDir, "models/$MODEL_FILE")
        if (!(raw.isFile && raw.length() == MODEL_SIZE)) {
            if (!askOffer(FocusModelOffer(MODEL_SIZE, kind, device.label, device.weakCpu))) throw OfferDeclined()
        }
        val staticModel = ensureStaticModel(ensureModel())
        activeModelFile = staticModel
        if (active) _state.value = LocalFocusState.Loading
        return staticModel
    }

    fun setPrewarmForeground(visible: Boolean) {
        prewarmForeground = visible
        if (!visible && speculativeSession) scope.launch {
            if (!prewarmForeground && speculativeSession && !active && !hostEnabled) {
                scheduleIdleUnload(PREWARM_IDLE_MS, speculativeOnly = true)
            }
        }
    }

    /**
     * Speculatively open a verified Snapdragon context and prime it with one synthetic block.
     * The playback mode and queues stay untouched. There is no download or benchmark here.
     */
    suspend fun prewarmCachedFocus(stillUseful: () -> Boolean) = withContext(Dispatchers.IO) {
        if (!prewarmForeground || !stillUseful() || !workerLock.tryLock()) return@withContext
        try {
            val now = Platform.monoMs()
            if (lastPrewarmAttemptMs?.let { now - it < PREWARM_IDLE_MS } == true ||
                active || hostEnabled || sessionReady || prefs.get(MODULE_KEY) != "1" || pinned != PIN_U16U8 ||
                device.vendor != SocVendor.QUALCOMM || !supportsQnnPlugin() ||
                !candidateContext.isFile || workerJob?.isActive == true || !benchmarkLock.tryLock()
            ) return@withContext
            try {
                val (thermal, saver) = readThermalAndSaver()
                if (saver || thermal >= android.os.PowerManager.THERMAL_STATUS_MODERATE) return@withContext
                val candidates = benchmarkCandidates()
                val fingerprint = currentPinFingerprint(candidates)
                val stored = prefs.get(PIN_FINGERPRINT_KEY)
                val legacyPin = stored != fingerprint && FOCUS_RUNTIME_VERSION == LEGACY_QNN_RUNTIME &&
                    pack.manifest?.qnn == "2.52.0" && stored == computeFocusPinFingerprint(
                        pack.manifest, candidates, Build.FINGERPRINT.orEmpty(), LEGACY_PIN_FINGERPRINT_RUNTIME,
                    )
                if (stored != fingerprint && !legacyPin) return@withContext
                // The compiled context embeds the model. The raw quantized weights may have been trimmed.
                val runtimeFiles = pack.required(htpArch()).filterNot { it == pack.model }
                if (runtimeFiles.isEmpty() || pack.missing(runtimeFiles).isNotEmpty() ||
                    !prewarmForeground || !stillUseful()
                ) return@withContext
                lastPrewarmAttemptMs = now
                val at = Platform.monoMs()
                var openedMs: Long? = null
                var firstRunMs: Long? = null
                try {
                    val ortEnv = env ?: OrtEnvironment.getEnvironment().also { env = it }
                    synchronized(qnnLock) {
                        qnnDevices ?: discoverQnnDevices(ortEnv).also { qnnDevices = it }
                    }
                    if (!prewarmForeground || !stillUseful()) return@withContext
                    backendTier = 4
                    maybeUsePreparedQnn(cacheOnly = true)
                    val warmed = session ?: return@withContext
                    openedMs = Platform.monoMs() - at
                    speculativeSession = !active && !hostEnabled
                    if (speculativeSession && prewarmForeground && prefs.get(MODULE_KEY) == "1" && stillUseful()) {
                        val runAt = Platform.monoMs()
                        val silence = ByteBuffer.allocateDirect(MdxNative.SPEC_FLOATS * Float.SIZE_BYTES)
                            .order(ByteOrder.nativeOrder()).asFloatBuffer()
                        OnnxTensor.createTensor(ortEnv, silence, INPUT_SHAPE).use { tensor ->
                            warmed.run(mapOf(inputName to tensor)).use { /* Discard the synthetic output. */ }
                        }
                        directSpecBuf = silence
                        firstRunMs = Platform.monoMs() - runAt
                        // Migrate only the known QNN runtime combination, after this actual cached context runs.
                        if (legacyPin && pinned == PIN_U16U8 && prefs.get(PIN_FINGERPRINT_KEY) == stored) {
                            prefs.put(PIN_FINGERPRINT_KEY, fingerprint)
                        }
                    }
                    if (speculativeSession && !prewarmForeground && !active && !hostEnabled) {
                        scheduleIdleUnload(PREWARM_IDLE_MS, speculativeOnly = true)
                    }
                } catch (e: CancellationException) {
                    if (speculativeSession && !active && !hostEnabled) closeSession()
                    throw e
                } catch (_: Exception) {
                    if (speculativeSession) closeSession()
                    diagnostic("optional Focus prewarm failed")
                } catch (_: LinkageError) {
                    if (speculativeSession) closeSession()
                    diagnostic("optional Focus prewarm runtime unavailable")
                } finally {
                    Telemetry.log("focus_prewarm", source = "FOCUS", payload = buildJsonObject {
                        put("elapsedMs", Platform.monoMs() - at)
                        put("openMs", openedMs)
                        put("firstRunMs", firstRunMs)
                        put("ready", sessionReady)
                    })
                }
            } finally {
                benchmarkLock.unlock()
            }
        } finally {
            workerLock.unlock()
        }
    }

    private suspend fun runLoop() {
        // An NPU phone runs the quantized model of the Focus pack: the 59 MB FP32 download (and its static copy) is
        // skipped and only fetched (after asking) if the NPU path ever fails.
        val openedAt = Platform.monoMs()
        val reusedSession = sessionReady
        val prewarmed = speculativeSession
        speculativeSession = false
        try {
            ensureSession()
        } finally {
            if (active) Telemetry.log("focus_session_open", source = "FOCUS", payload = buildJsonObject {
                put("elapsedMs", Platform.monoMs() - openedAt)
                put("reusedSession", reusedSession)
                put("prewarmed", prewarmed)
                put("ready", sessionReady)
                put("backend", shortBackendName())
            })
        }
        val modelReadyAt = Platform.monoMs()
        var loggedFirstLocalBlock = false
        if (!active && !hostEnabled) return
        publishLocalActive()

        var boundTrackId = -1L
        var epoch = 0
        var segStart = 0L
        var lastChunkMs = 0L
        var warmupDone = false
        var slowChunks = 0
        var lastTier = backendTier
        var handledSeek = seekVersion
        var handledTrack = trackVersion
        var handledGen = localGen

        while ((active || hostEnabled) && scope.isActive) {
            maybeUsePreparedQnn()
            if (session == null && lite == null) {
                // No model yet (the NPU is being prepared or retried): never run the STFT without a session behind it.
                waitForWork(120)
                continue
            }
            val n = nowProvider?.invoke()

            // One scheduler for both: serve the queued host job whose client is closer to starving, if it needs the
            // model before the local playhead does ("ahead" = samples already ready in front of the playhead).
            val localAhead = if (!active || n == null) Long.MAX_VALUE else segStart - n.cursor
            if (serveHostIfDue(localAhead)) continue

            if (!active || n == null) {
                if (n == null) boundTrackId = -1L
                waitForWork(120)
                continue
            }
            publishLocalActive()
            if (handledGen != localGen) {
                handledGen = localGen
                boundTrackId = -1L
            }

            val info = n.track.info()
            if (n.track.id != boundTrackId || handledTrack != trackVersion || handledSeek != seekVersion) {
                handledTrack = trackVersion
                handledSeek = seekVersion
                boundTrackId = n.track.id
                epoch = n.track.instReset()
                val leadStart = max(0L, n.cursor + START_LEAD_SAMPLES)
                segStart = if (info.durationSamples > 0L) min(leadStart, info.durationSamples) else leadStart
                xlog("localFocus: track=${boundTrackId} epoch=$epoch start=${segStart / 48}ms ($backendName)")
            }

            if (segStart >= n.cursor + AHEAD_SAMPLES) {
                waitLocal(n, segStart, 120)
                continue
            }

            if (info.durationSamples > 0L && segStart >= info.durationSamples) {
                waitLocal(n, segStart, 250)
                continue
            }

            // Never spend time rendering past audio if a chunk finished slower than real-time.
            val computeLead = lastChunkMs.coerceIn(0L, 5_500L) * 48L
            if (segStart + MdxNative.STEP_48 <= n.cursor + computeLead + START_LEAD_SAMPLES) {
                val jumped = n.cursor + computeLead + START_LEAD_SAMPLES
                if (info.durationSamples <= 0L || jumped < info.durationSamples) {
                    segStart = jumped
                    epoch = n.track.instReset()
                    xlog("localFocus: catch up to ${segStart / 48}ms (chunk=${lastChunkMs}ms)")
                }
            }

            val sv = seekVersion
            val tv = trackVersion
            val padLeft = if (segStart < MdxNative.TRIM_48) (MdxNative.TRIM_48 - segStart).toInt() else 0
            val readFrom = max(0L, segStart - MdxNative.TRIM_48)
            val need = MdxNative.CHUNK_48 - padLeft

            val rBuf = readBuf ?: ShortArray(MdxNative.CHUNK_48 * 2).also { readBuf = it }
            val got = n.track.origRead(readFrom, rBuf, need)
            val atEof = (info.contentLength > 0L && info.bytesResident >= info.contentLength &&
                readFrom + got >= info.decodedUntil) ||
                (info.durationSamples > 0L && readFrom + got >= info.durationSamples)

            if (got < need && !atEof) {
                waitLocal(n, segStart, 80)
                continue
            }
            if (got == 0 && atEof) {
                waitLocal(n, segStart, 250)
                continue
            }

            val pcm48 = pcm48Buf ?: ShortArray(MdxNative.CHUNK_48 * 2).also { pcm48Buf = it }
            pcm48.fill(0)
            if (got > 0) {
                System.arraycopy(rBuf, 0, pcm48, padLeft * 2, got * 2)
            }

            val spec = specArray ?: FloatArray(MdxNative.SPEC_FLOATS).also { specArray = it }
            val pcmOut = pcmOutBuf ?: ShortArray(MdxNative.STEP_48 * 2).also { pcmOutBuf = it }

            val tChunk0 = Platform.monoMs()
            val ok = withContext(Dispatchers.Default) {
                inferChunk(pcm48, spec, pcmOut)
            }
            if (backendTier != lastTier) {
                lastTier = backendTier
                warmupDone = false
                slowChunks = 0
            }
            if (ok) {
                lastChunkMs = Platform.monoMs() - tChunk0
                if (pinned == null && backendTier < 4 && backendName != QNN_PORTABLE_BACKEND) {
                    if (!warmupDone) {
                        warmupDone = true
                        slowChunks = 0
                    } else if (lastChunkMs > REALTIME_DEMOTE_MS) {
                        slowChunks++
                        if (slowChunks >= 2) {
                            diagnostic("$backendName too slow (${lastChunkMs}ms per chunk), demoting")
                            env?.let { ortEnv ->
                                demoteBackend(ortEnv)
                                publishLocalActive()
                            }
                            lastTier = backendTier
                            warmupDone = false
                            slowChunks = 0
                        }
                    } else {
                        slowChunks = 0
                    }
                }
            }
            if (!ok) {
                waitLocal(n, segStart, 100)
                continue
            }
            if (candidateProfile != null && ++candidateProfileBlocks >= 3) finishCandidateProfile()
            if (!active || sv != seekVersion || tv != trackVersion) continue
            val afterNow = nowProvider?.invoke()
            if (afterNow == null || afterNow.track.id != boundTrackId) continue

            val validEnd = if (atEof && info.decodedUntil > segStart) {
                min(MdxNative.STEP_48.toLong(), info.decodedUntil - segStart).toInt()
            } else {
                MdxNative.STEP_48
            }
            if (validEnd > 0) {
                if (!afterNow.track.instWrite(epoch, segStart, pcmOut, validEnd)) {
                    // Epoch superseded elsewhere (e.g. PC WebRTC link became OPEN or seek raced).
                    boundTrackId = -1L
                    continue
                }
            }
            if (validEnd > 0 && !loggedFirstLocalBlock) {
                loggedFirstLocalBlock = true
                Telemetry.log("focus_first_block", source = "FOCUS", payload = buildJsonObject {
                    put("modelOpenMs", modelReadyAt - openedAt)
                    put("afterModelReadyMs", (tChunk0 - modelReadyAt).coerceAtLeast(0L))
                    put("processBlockMs", lastChunkMs)
                    put("totalMs", Platform.monoMs() - openedAt)
                    put("backend", shortBackendName())
                })
            }
            segStart += MdxNative.STEP_48
        }
    }

    /** The local Focus badge only: hosting alone must not make this phone look like it plays with a local model. */
    private fun publishLocalActive() {
        if (!active || !sessionReady) return
        if (_state.value is LocalFocusState.Unavailable) return
        _state.value = LocalFocusState.Active(shortBackendName(), npu = backendTier == 0 || backendTier == 2 || lite?.npu == true)
    }

    /**
     * Serves at most one queued host job, and only when its client has less ready instrumental than the local playhead
     * ([localAhead]). Picks the smallest `ahead` first, so the most urgent job of either path runs next.
     */
    private suspend fun serveHostIfDue(localAhead: Long): Boolean {
        if (!hostEnabled) return false
        var best: HostRequest? = null
        var bestAhead = Long.MAX_VALUE
        val iterator = hostQueue.iterator()
        while (iterator.hasNext()) {
            val request = iterator.next()
            if (request.result.isCompleted) {
                hostQueue.remove(request)
                continue
            }
            val ahead = try {
                request.ahead()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                continue
            }
            if (ahead < bestAhead) {
                bestAhead = ahead
                best = request
            }
        }
        val request = best ?: return false
        if (bestAhead >= localAhead) return false
        if (!hostQueue.remove(request)) return false
        if (request.result.isCompleted) return true
        if (hostFailed) {
            request.result.complete(false)
            return true
        }
        if (!sessionReady) {
            // The worker is still loading the model: keep the job and let local work proceed meanwhile.
            hostQueue.add(request)
            return false
        }
        val spec = specArray ?: FloatArray(MdxNative.SPEC_FLOATS).also { specArray = it }
        val ok = try {
            withContext(Dispatchers.Default) { inferChunk(request.window, spec, request.out) }
        } catch (e: CancellationException) {
            request.result.complete(false)
            throw e
        } catch (_: Throwable) {
            false
        }
        request.result.complete(ok)
        return true
    }

    /** Serves a due host job, then waits up to [ms] for data/news; the worker stays responsive to both paths. */
    private suspend fun waitLocal(n: OffloadNow?, segStart: Long, ms: Long) {
        val localAhead = if (!active || n == null) Long.MAX_VALUE else segStart - n.cursor
        if (serveHostIfDue(localAhead)) return
        waitForWork(ms)
    }

    /** No work right now: sleep briefly, or until a host job is queued (the short delays stay the upper bound). */
    private suspend fun waitForWork(ms: Long) {
        if (hostEnabled) withTimeoutOrNull(ms) { hostWake.receive() } else delay(ms)
    }

    private suspend fun inferChunk(pcm48: ShortArray, spec: FloatArray, pcmOut: ShortArray): Boolean {
        val t0 = Platform.monoMs()
        if (!MdxNative.forward(pcm48, MdxNative.CHUNK_48, spec)) return false
        val tStft = Platform.monoMs()

        val outSpec = outSpecArray ?: FloatArray(MdxNative.SPEC_FLOATS).also { outSpecArray = it }
        val inRms = sampledRms(spec)

        val buf = directSpecBuf ?: ByteBuffer.allocateDirect(MdxNative.SPEC_FLOATS * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .also { directSpecBuf = it }

        var ok = false
        var inferenceMs = 0L
        lite?.let { l ->
            try {
                val modelStart = Platform.monoMs()
                l.run(spec, outSpec)
                inferenceMs = Platform.monoMs() - modelStart
                val outRms = sampledRms(outSpec)
                if (outRms.isNaN() || outRms.isInfinite() || outRms > inRms * 4f + 1f) {
                    error("invalid output rms=$outRms (in=$inRms)")
                }
                ok = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                diagnostic("${l.label} failed (${e.message})")
                liteBroken = true
                closeSession()
                if (pinned != null || benchmarking) {
                    // A pinned LiteRT model is never swapped for another tier, and a benchmark candidate fails on
                    // its own instead of dragging the ONNX fallback chain into the measurement.
                    if (pinned != null && active) {
                        _state.value = LocalFocusState.Unavailable(
                            "pinned backend failed",
                            tr("Модель Фокуса не отвечает", "The Focus model does not answer"),
                        )
                    }
                    return false
                }
                // Unpinned fallback only (legacy/tests): try the next tier instead of looping on a broken accelerator.
                val ortEnv = env ?: OrtEnvironment.getEnvironment().also { env = it }
                backendTier = 4
                openTierSession(ortEnv) { cpuModel(FocusOfferKind.CPU_AFTER_NPU_FAIL) }
                publishLocalActive()
                return false
            }
        }
        for (attempt in 0..4) {
            if (ok) break
            val ortEnv = env ?: return false
            val sess = session ?: return false
            buf.clear()
            buf.put(spec)
            buf.flip()
            try {
                OnnxTensor.createTensor(ortEnv, buf, INPUT_SHAPE).use { tensor ->
                    val modelStart = Platform.monoMs()
                    val inputs = mapOf(inputName to tensor)
                    val output = if (balancedCachedSession) {
                        OrtSession.RunOptions().use { options ->
                            options.addRunConfigEntry("qnn.perf_mode", HTP_PERFORMANCE_MODE)
                            sess.run(inputs, options)
                        }
                    } else {
                        sess.run(inputs)
                    }
                    output.use { result ->
                        inferenceMs = Platform.monoMs() - modelStart
                        val outTensor = result[0] as? OnnxTensor ?: error("unexpected ORT output type")
                        val outBuf = outTensor.floatBuffer
                        outBuf.rewind()
                        outBuf.get(outSpec)
                        val outRms = sampledRms(outSpec)
                        if (outRms.isNaN() || outRms.isInfinite() || outRms > inRms * 4f + 1f) {
                            throw OrtException("invalid output rms=$outRms (in=$inRms) on $backendName")
                        }
                        ok = true
                    }
                }
                break
            } catch (e: OrtException) {
                if (pinned == null && !benchmarking && backendTier < 4 && attempt < 4) {
                    val failedContext = backendName == QNN_PORTABLE_BACKEND && e.code == OrtException.OrtErrorCode.ORT_EP_FAIL
                    diagnostic("$backendName failed (${e.message}), demoting tier")
                    demoteBackend(ortEnv)
                    if (failedContext) rebuildFailedQnnContext()
                    publishLocalActive()
                } else {
                    throw e
                }
            }
        }
        if (!ok) return false
        val tRun = Platform.monoMs()
        if (!MdxNative.inverse(outSpec, COMPENSATE, pcmOut, MdxNative.STEP_48)) return false
        val tEnd = Platform.monoMs()
        val stftMs = tStft - t0
        val istftMs = tEnd - tRun
        val totalMs = tEnd - t0
        diagnostics.chunk(backendName, firstChunkForSession, stftMs, inferenceMs, istftMs, totalMs)
        xlog("localFocus: chunk stft=${stftMs}ms ort=${inferenceMs}ms istft=${istftMs}ms total=${totalMs}ms " +
            "budget=${REALTIME_DEMOTE_MS}ms warmup=$firstChunkForSession ($backendName)")
        firstChunkForSession = false
        return true
    }

    private fun sampledRms(arr: FloatArray): Float {
        var sum = 0.0
        var count = 0
        var i = 0
        while (i < arr.size) {
            val v = arr[i]
            if (v.isNaN() || v.isInfinite()) return Float.NaN
            sum += v.toDouble() * v.toDouble()
            count++
            i += 16
        }
        return if (count > 0) kotlin.math.sqrt(sum / count).toFloat() else 0f
    }

    private suspend fun ensureModel(): File = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, "models").apply { mkdirs() }
        val target = File(dir, MODEL_FILE)
        if (target.isFile && target.length() == MODEL_SIZE) {
            return@withContext target
        }
        val part = File(dir, "$MODEL_FILE.part")
        part.delete()

        val digest = MessageDigest.getInstance("SHA-256")
        var downloaded = 0L
        var lastPct = -1
        if (active) _state.value = LocalFocusState.Downloading(0, 0L, MODEL_SIZE)
        xlog("localFocus: downloading $MODEL_FILE ($MODEL_SIZE bytes)")

        try {
            http.prepareGet(MODEL_URL) {
                header(HttpHeaders.UserAgent, "xMusic-Android")
            }.execute { resp ->
                if (!resp.status.isSuccess()) {
                    error("model download HTTP ${resp.status.value}")
                }
                val ch = resp.bodyAsChannel()
                val buf = ByteArray(64 * 1024)
                FileOutputStream(part).use { out ->
                    while (true) {
                        val n = ch.readAvailable(buf, 0, buf.size)
                        if (n < 0) break
                        if (n == 0) continue
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        downloaded += n
                        val pct = ((downloaded * 100L) / MODEL_SIZE).toInt().coerceIn(0, 100)
                        if (pct != lastPct) {
                            lastPct = pct
                            if (active) _state.value = LocalFocusState.Downloading(pct, downloaded, MODEL_SIZE)
                        }
                    }
                }
            }
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            if (hex != MODEL_SHA256) {
                error("model SHA-256 mismatch ($hex)")
            }
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
            xlog("localFocus: model ready (${target.length()} bytes)")
            if (active) _state.value = LocalFocusState.Loading
            refreshRuntime()
            target
        } catch (t: Throwable) {
            part.delete()
            throw t
        }
    }

    private suspend fun ensureStaticModel(rawModelFile: File): File = withContext(Dispatchers.IO) {
        val dir = rawModelFile.parentFile ?: File(context.filesDir, "models").apply { mkdirs() }
        val target = File(dir, STATIC_MODEL_FILE)
        val meta = File(dir, "$STATIC_MODEL_FILE.meta")
        val expectedMeta = "v1|${rawModelFile.length()}|$MODEL_SHA256|batch=1"
        if (target.isFile && target.length() > 0L && meta.isFile &&
            runCatching { meta.readText().trim() == expectedMeta }.getOrDefault(false)) {
            return@withContext target
        }
        val t0 = Platform.monoMs()
        val patched = runCatching { OnnxStaticPatcher.freezeBatchSize(rawModelFile, target) }
            .onFailure {
                target.delete()
                meta.delete()
                xlog("localFocus: static model patch failed (${it.message})")
            }
            .getOrDefault(false)
        if (patched && target.isFile) {
            runCatching { meta.writeText(expectedMeta) }
            xlog("localFocus: static model ready (${target.length()} B) in ${Platform.monoMs() - t0}ms")
            target
        } else {
            rawModelFile
        }
    }

    private suspend fun ensureSession() = withContext(Dispatchers.IO) {
        if (session != null || lite != null) return@withContext
        when (prefs.get(MODULE_KEY)) {
            "0" -> {
                _state.value = LocalFocusState.Unavailable(
                    "module off",
                    tr("Модуль шумоподавления не подключён", "The noise-cancelling module is not enabled"),
                )
                return@withContext
            }
            null -> {
                _state.value = LocalFocusState.Unavailable(
                    "module not configured",
                    tr("Модуль шумоподавления не настроен", "The noise-cancelling module is not set up"),
                )
                return@withContext
            }
        }
        acceleratorStartTimedOut = false  // a new activation gets a fresh start
        tierRestartUsed = false
        if (active) _state.value = LocalFocusState.Loading
        diagnostic("initializing ONNX Runtime")
        val ortEnv = env ?: OrtEnvironment.getEnvironment().also { env = it }
        synchronized(qnnLock) {
            qnnDevices ?: discoverQnnDevices(ortEnv).also { qnnDevices = it }
        }
        diagnostic("device: ${device.label.ifBlank { "unknown SoC" }}, ${device.cores} cores, " +
            "${device.maxFreqMhz} MHz, ${device.ramMb} MB RAM${if (device.weakCpu) ", weak CPU" else ""}")
        benchmarkLock.withLock {
            if (prefs.get(MODULE_KEY) != "1") {
                _state.value = LocalFocusState.Unavailable(
                    "module off",
                    tr("Модуль шумоподавления не подключён", "The noise-cancelling module is not enabled"),
                )
                return@withLock
            }
            // Check pin compatibility against pack hashes, runtime/candidates, policy and the OS fingerprint.
            verifyPinFingerprint(benchmarkCandidates())
            // The module is on but the process died during the first probe (or this is a restored older install):
            // finish the one-time probe now. There is no silent fallback to the old multi-tier chain.
            if (pinned == null) {
                if (active) _state.value = LocalFocusState.Loading
                benchmarkLocked(force = false)
            }
            val pin = pinned
            if (pin == null) {
                diagnostic("no pinned Focus model")
                if (active) {
                    _state.value = LocalFocusState.Unavailable(
                        "no working model",
                        tr("Не удалось подобрать модель Фокуса", "Could not pick a Focus model"),
                    )
                }
            } else {
                if (active) _state.value = LocalFocusState.Loading
                // The benchmark already chose this phone's model: it is opened and kept, never switched.
                runCatching { openPinned(pin, ortEnv) }
                    .onFailure { diagnostic("pinned $pin failed (${it.message})") }
                if (session == null && lite == null && active) {
                    _state.value = LocalFocusState.Unavailable(
                        "pinned backend failed",
                        tr("Модель Фокуса не отвечает", "The Focus model does not answer"),
                    )
                }
            }
        }
    }

    /** Opens exactly the backend [pin] names; nothing else is tried. */
    private suspend fun openPinned(pin: String, ortEnv: OrtEnvironment) {
        when (pin) {
            PIN_U16U8 -> {
                check(device.vendor == SocVendor.QUALCOMM && supportsQnnPlugin()) { "QNN is Qualcomm-only" }
                backendTier = 4
                ensurePack()
                if (qnnDevice(OrtHardwareDeviceType.NPU) == null) {
                    refreshQnnDevices(ortEnv)
                    if (qnnDevice(OrtHardwareDeviceType.NPU) == null) throw NpuNeedsRestart()
                }
                if (candidateContext.isFile) maybeUsePreparedQnn()
                if (session == null && !candidateContext.isFile) {
                    if (active) _state.value = LocalFocusState.Compiling
                    prepareQnnContext(ortEnv)
                    candidatePreparation?.join()
                    maybeUsePreparedQnn()
                }
            }
            PIN_HTP_FP16, PIN_HYBRID -> {
                check(device.vendor == SocVendor.QUALCOMM && supportsQnnPlugin()) { "QNN is Qualcomm-only" }
                val tier = if (pin == PIN_HTP_FP16) 0 else 2
                backendTier = tier
                val opened = openAcceleratedTier(ortEnv, cpuModel(FocusOfferKind.CPU_AFTER_NPU_FAIL),
                    allowPartialCpu = true)
                if (opened && backendTier != tier) closeSession()  // it walked on: a pinned model never switches
            }
            PIN_LITE_NPU -> {
                backendTier = 4
                openLitePinned(requireNpu = true, requireGpu = false)
            }
            PIN_LITE_GPU -> {
                backendTier = 4
                openLitePinned(requireNpu = false, requireGpu = true)
            }
            PIN_CPU -> {
                backendTier = 4
                diagnostic("starting CPU session (pinned)")
                createCpuSession(ortEnv, cpuModel(FocusOfferKind.CPU))
            }
            else -> error("unknown Focus model pin: $pin")
        }
    }

    /**
     * The one-time probe after the module is enabled: opens the candidates for this phone in the owner's order
     * (Qualcomm QNN NPU tiers, MediaTek LiteRT NPU, LiteRT GPU on every supported chip, CPU last), measures the
     * real-time factor on a synthetic block and pins the first one that holds real time. Runs in the background;
     * Focus itself uses the pinned model from then on. Serialized by [benchmarkLock] with the worker.
     */
    private suspend fun benchmarkLocked(force: Boolean): String? = withContext(Dispatchers.IO) {
        if (!force && pinned != null) return@withContext pinned
        val oldPin = pinned
        val ortEnv = env ?: OrtEnvironment.getEnvironment().also { env = it }
        synchronized(qnnLock) { qnnDevices ?: discoverQnnDevices(ortEnv).also { qnnDevices = it } }
        val candidates = benchmarkCandidates()
        diagnostic("benchmark candidates: ${candidates.joinToString(" -> ")}")
        val pcm = ShortArray(MdxNative.CHUNK_48 * 2) { kotlin.random.Random.nextInt(-4000, 4000).toShort() }
        val spec = FloatArray(MdxNative.SPEC_FLOATS)
        val out = ShortArray(MdxNative.STEP_48 * 2)
        val speeds = LinkedHashMap<String, Double>()
        // Each candidate is measured as a standalone session: no old pin and no automatic tier fallback behind it.
        pinned = null
        benchmarking = true
        liteBroken = false
        npuBroken = false
        candidateRejected = false
        acceleratorStartTimedOut = false
        tierRestartUsed = false
        noQuestions = true
        invalidateArtifacts()
        try {
            for (pin in candidates) {
                closeSession()
                val opened = runCatching { openPinned(pin, ortEnv) }.isSuccess && (session != null || lite != null)
                if (!opened) {
                    diagnostic("benchmark $pin: could not open")
                    liteBroken = false
                    continue
                }
                try {
                    repeat(2) { if (!inferChunk(pcm, spec, out)) error("warmup failed") }
                    val times = (0 until 5).map {
                        val t0 = Platform.monoMs()
                        if (!inferChunk(pcm, spec, out)) error("run failed")
                        Platform.monoMs() - t0
                    }
                    val median = times.sorted()[times.size / 2].coerceAtLeast(1)
                    val speed = REALTIME_DEMOTE_MS.toDouble() / median
                    speeds[pin] = speed
                    diagnostic("benchmark " + pin + ": " + median + " ms per block, " +
                        String.format(java.util.Locale.ROOT, "%.2f", speed) + "x")
                    // The first candidate that holds real time is the one: nothing slower is downloaded or measured.
                    if (speed >= MIN_BENCHMARK_SPEED) break
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    diagnostic("benchmark $pin failed (${t::class.simpleName}: ${t.message})")
                    liteBroken = false
                }
            }
            val chosen = speeds.entries.firstOrNull { it.value >= MIN_BENCHMARK_SPEED }?.key
                ?: speeds.maxByOrNull { it.value }?.key
            if (chosen != null) {
                prefs.put(PIN_KEY, chosen)
                prefs.put(PIN_FINGERPRINT_KEY, currentPinFingerprint(candidates))
                pinned = chosen
                val chosenSpeed = speeds.getValue(chosen)
                diagnostic("benchmark pinned " + chosen + " (" +
                    String.format(java.util.Locale.ROOT, "%.2f", chosenSpeed) + "x)" +
                    if (chosenSpeed < MIN_BENCHMARK_SPEED) " [below_realtime]" else "")
            } else {
                pinned = oldPin
                diagnostic("benchmark found no working model" + if (oldPin != null) ", keeping $oldPin" else "")
            }
            chosen ?: oldPin
        } catch (e: CancellationException) {
            pinned = oldPin
            throw e
        } finally {
            benchmarking = false
            noQuestions = false
            closeSession()
            if (!active && !hostEnabled) _state.value = LocalFocusState.Idle
            refreshRuntime()
        }
    }

    suspend fun benchmark(): String? = benchmarkLock.withLock { benchmarkLocked(force = false) }

    /** Starts the one-time probe in the background (call it right after the module question is answered «Да»). */
    fun startBenchmark() {
        if (benchmarkJob?.isActive == true) return
        benchmarkJob = scope.launch {
            benchmarkLock.withLock { benchmarkLocked(force = false) }
        }
    }

    /**
     * Developer action: measure again without clearing the current pin until a new winner exists. The normal run
     * measures once per device — the answer to the module question is kept, and [PIN_KEY] survives reboots and app
     * updates, so nothing re-checks on its own.
     */
    fun recheckModel() {
        if (prefs.get(MODULE_KEY) != "1") {
            diagnostic("recheck skipped: module is off")
            return
        }
        if (active || hostEnabled) {
            diagnostic("recheck skipped: Focus is busy")
            return
        }
        if (benchmarkJob?.isActive == true) return
        benchmarkJob = scope.launch {
            benchmarkLock.withLock {
                if (!active && !hostEnabled) benchmarkLocked(force = true)
            }
        }
    }

    private fun benchmarkCandidates(): List<String> {
        val qnnAvailable = device.vendor == SocVendor.QUALCOMM && supportsQnnPlugin() && hasPortableQnn &&
            (qnnDevice(OrtHardwareDeviceType.NPU) != null || device.htpArch != null)
        val liteAvailable = pack.liteModel != null &&
            Build.SUPPORTED_ABIS.firstOrNull() in setOf("arm64-v8a", "x86_64")
        return benchmarkOrder(device.vendor, qnnAvailable, liteAvailable, LiteRtFocus.mediatekNpu(device))
    }

    /** Downloads the LiteRT TFLite model if needed (asks first unless this is the module-install probe). */
    private suspend fun liteModelFile(): File {
        val entry = pack.liteModel ?: error("no LiteRT model in the Focus pack")
        if (!pack.isInstalled(entry)) {
            val npu = LiteRtFocus.mediatekNpu(device)
            val kind = if (npu) FocusOfferKind.NPU else FocusOfferKind.GPU
            if (!askOffer(FocusModelOffer(entry.gzSize, kind, device.label, device.weakCpu))) throw OfferDeclined()
            var lastPct = -1
            if (active) _state.value = LocalFocusState.Downloading(0, 0L, entry.size)
            pack.download(listOf(entry)) { done, total ->
                val pct = if (total > 0) ((done * 100L) / total).toInt().coerceIn(0, 100) else 0
                if (pct != lastPct) {
                    lastPct = pct
                    if (active) _state.value = LocalFocusState.Downloading(pct, done, entry.size)
                }
            }
            if (active) _state.value = LocalFocusState.Loading
            refreshRuntime()
        }
        return pack.fileFor(entry)
    }

    /** Opens the LiteRT TFLite model in the requested mode without silently pinning a different accelerator. */
    private suspend fun openLitePinned(requireNpu: Boolean, requireGpu: Boolean) {
        check(pack.liteModel != null && Build.SUPPORTED_ABIS.firstOrNull() in setOf("arm64-v8a", "x86_64")) {
            "LiteRT is not available on this device"
        }
        val file = liteModelFile()
        val t0 = Platform.monoMs()
        val opened = LiteRtFocus.open(context, file, File(context.filesDir, "litert-cache"), requireNpu)
        if ((requireNpu && !opened.npu) || (requireGpu && !opened.gpu)) {
            runCatching { opened.close() }
            error(if (requireNpu) "MediaTek NPU unavailable" else "LiteRT GPU unavailable")
        }
        lite = opened
        backendTier = 4
        backendName = opened.label
        sessionReady = true
        hostFailed = false
        publishRuntime()
        hostWake.trySend(Unit)
        diagnostic("LiteRT ready in ${Platform.monoMs() - t0}ms (${opened.label})")
    }

    private fun liteCandidate(): Boolean =
        !liteBroken && pack.liteModel != null && Build.SUPPORTED_ABIS.firstOrNull() in setOf("arm64-v8a", "x86_64")

    /**
     * The LiteRT model (FP16 TFLite, ~half the CPU model): asks before the download, then opens it on the MediaTek
     * NPU or the GPU. Any failure leaves [lite] null and the caller falls back to the ONNX CPU path.
     */
    private suspend fun openLite() {
        val npu = LiteRtFocus.mediatekNpu(device)
        try {
            val file = liteModelFile()
            val t0 = Platform.monoMs()
            val opened = LiteRtFocus.open(context, file, File(context.filesDir, "litert-cache"), npu)
            lite = opened
            backendTier = 4
            backendName = opened.label
            sessionReady = true
            hostFailed = false
            publishRuntime()
            hostWake.trySend(Unit)
            diagnostic("LiteRT ready in ${Platform.monoMs() - t0}ms (${opened.label})")
        } catch (e: CancellationException) {
            throw e
        } catch (e: OfferDeclined) {
            throw e
        } catch (t: Throwable) {
            liteBroken = true
            diagnostic("LiteRT unavailable (${t.message}), using the CPU model")
        }
    }

    /**
     * The NPU path is offered when QNN reports an NPU, or (before the pack is here) when the SoC table names a
     * Snapdragon with a Hexagon NPU: QNN may only see its NPU once the DSP skels are on the phone.
     */
    private fun npuCandidate(): Boolean {
        if (!hasPortableQnn || npuBroken) return false
        if (qnnDevice(OrtHardwareDeviceType.NPU) != null) return true
        return device.vendor == SocVendor.QUALCOMM && device.htpArch != null &&
            pack.missing(pack.required(htpArch())).isNotEmpty()
    }

    /**
     * A phone that computes Focus on its NPU never runs the CPU model: it is far slower and would fetch a 56 MB model
     * the NPU does not need (owner's rule, 15.12.2026). The NPU is retried on its schedule instead.
     */
    private fun npuOnly(): Boolean =
        qnnDevice(OrtHardwareDeviceType.NPU) != null || npuAvailable ||
            (pack.liteModel != null && LiteRtFocus.mediatekNpu(device))

    /** Asks QNN for its devices again (the skels have just arrived); the NPU may need an app restart otherwise. */
    private fun refreshQnnDevices(ortEnv: OrtEnvironment) {
        val epName = runCatching { getEpName() }.getOrNull() ?: return
        val devices = runCatching { ortEnv.epDevices.filter { it.epName == epName } }.getOrNull() ?: return
        synchronized(qnnLock) { qnnDevices = devices }
        _npuAvailable.value = devices.any { it.device.type == OrtHardwareDeviceType.NPU }
        refreshRuntime()
        diagnostic("QNN devices after the pack: ${devices.joinToString { it.device.type.name }.ifEmpty { "none" }}" +
            if (_npuAvailable.value == true) "" else " (the NPU is tried again on the next app start)")
    }

    /** The NPU files of the Focus pack for this phone: asks once, then downloads only what is missing. */
    private suspend fun ensurePack() {
        val need = pack.missing(pack.required(htpArch()))
        if (need.isEmpty()) return
        val offer = FocusModelOffer(need.sumOf { it.gzSize }, FocusOfferKind.NPU, device.label, device.weakCpu)
        if (!askOffer(offer)) throw OfferDeclined()
        val t0 = Platform.monoMs()
        var lastPct = -1
        if (active) _state.value = LocalFocusState.Downloading(0, 0L, need.sumOf { it.size })
        pack.download(need) { done, total ->
            val pct = if (total > 0) ((done * 100L) / total).toInt().coerceIn(0, 100) else 0
            if (pct != lastPct) {
                lastPct = pct
                if (active) _state.value = LocalFocusState.Downloading(pct, done, total)
            }
        }
        diagnostic("Focus pack ready: ${need.joinToString { it.name }} in ${(Platform.monoMs() - t0) / 1000}s")
        refreshRuntime()
    }

    /**
     * The Hexagon generation: what an earlier NPU run recorded, else the stub libQnnHtp already loaded, else the SoC
     * table; null means "not known" and the pack brings every skel (the unused ones go once the NPU worked).
     */
    private fun htpArch(): Int? {
        runCatching { File(pack.libDir, ARCH_MARKER).takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() }
            .getOrNull()?.let { return it }
        runCatching {
            File("/proc/self/maps").readLines().mapNotNull { STUB_RE.find(it)?.groupValues?.get(1) }.distinct().singleOrNull()
        }.getOrNull()?.toIntOrNull()?.let { return it }
        return device.htpArch
    }

    private fun supportsQnnPlugin(): Boolean =
        Build.VERSION.SDK_INT >= 27 && Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"

    private fun discoverQnnDevices(ortEnv: OrtEnvironment): List<OrtEpDevice> {
        if (!supportsQnnPlugin()) {
            diagnostic("QNN plugin skipped (API ${Build.VERSION.SDK_INT}, ABI ${Build.SUPPORTED_ABIS.firstOrNull()})")
            return emptyList()
        }
        return try {
            // Let the QNN provider detect the device. Snapdragon firmware can advertise QTI.
            if (Build.VERSION.SDK_INT >= 31) diagnostic("QNN SoC: ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
            // The skels arrive with the Focus pack, possibly after this: FastRPC reads the path when a session opens.
            val qnnDir = pack.libDir.apply { mkdirs() }
            val natDir = context.applicationInfo.nativeLibraryDir
            Os.setenv("ADSP_LIBRARY_PATH", "${qnnDir.absolutePath};$natDir;/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/system/lib/rfsa/adsp", true)
            val epName = getEpName()
            ortEnv.registerExecutionProviderLibrary(epName, getLibraryPath())
            ortEnv.epDevices.filter { it.epName == epName }.also { devices ->
                diagnostic("QNN devices: ${devices.joinToString { it.device.type.name }.ifEmpty { "none" }}")
            }
        } catch (e: Exception) {
            diagnostic("QNN plugin unavailable (${e.message})")
            emptyList()
        } catch (e: LinkageError) {
            diagnostic("QNN plugin unavailable (${e.message})")
            emptyList()
        }
    }

    private fun qnnDevice(type: OrtHardwareDeviceType): OrtEpDevice? =
        qnnDevices?.firstOrNull { it.device.type == type }

    private fun OrtSession.SessionOptions.addQnnDevice(type: OrtHardwareDeviceType, options: Map<String, String>) {
        val device = qnnDevice(type) ?: error("no Qualcomm $type device")
        addExecutionProvider(listOf(device), options)
    }

    private suspend fun demoteBackend(ortEnv: OrtEnvironment) {
        if (pinned != null) {
            // A pinned model is never swapped for another one: it is retried as it is.
            closeSession()
            if (active) {
                _state.value = LocalFocusState.Unavailable(
                    "pinned backend failed",
                    tr("Модель Фокуса не отвечает", "The Focus model does not answer"),
                )
            }
            return
        }
        val wasPortableQnn = backendName == QNN_PORTABLE_BACKEND
        if (wasPortableQnn) rejectCandidate()
        closeSession()
        backendTier = if (wasPortableQnn) 4 else (backendTier + 1).coerceAtMost(4)
        // The FP32 model may have been dropped once the NPU worked: fetch it again for the accelerated tiers
        // (openTierSession keeps the CPU session off on an NPU phone).
        openTierSession(ortEnv) { cpuModel() }
    }

    private fun rebuildFailedQnnContext() {
        // The context compiled and opened; one failed run (a busy DSP, a bad chunk) says nothing about it, and
        // rebuilding it on the spot only fails in turn and leaves the phone without any context. It is kept, so the
        // retry schedule opens it again; maybeUsePreparedQnn rebuilds it only when opening it fails.
        if (candidateRecoveryAttempted) return
        candidateRecoveryAttempted = true
        diagnostic("keeping the QNN U16/U8 context for a later retry")
    }

    private class AcceleratorStartDeferred(message: String, val timedOut: Boolean = false) : Exception(message)

    private suspend fun createAcceleratedSession(
        label: String,
        timeoutMs: Long = ACCELERATOR_INIT_MS,
        initialize: () -> OrtSession,
    ): OrtSession {
        diagnostic("starting $label")
        var opened: OrtSession? = null
        try {
            // QNN can block in JNI. Keep the native call off the playback worker and
            // allow only one such call in flight, even if the caller is cancelled.
            val ready = withTimeoutOrNull(timeoutMs) {
                opened = suspendCancellableCoroutine { continuation ->
                    scope.launch(Dispatchers.IO) {
                        // A start still in flight (a Focus toggle cancelled the previous worker) is waited out, not
                        // rejected: rejecting pinned the NPU off for a minute right after a track change.
                        while (!acceleratorStarting.compareAndSet(false, true)) delay(50)
                        val result = runCatching(initialize)
                        acceleratorStarting.set(false)
                        result.fold(
                            onSuccess = { created ->
                                continuation.resume(created) { _, abandoned, _ -> closeAbandonedSession(abandoned) }
                            },
                            onFailure = continuation::resumeWithException,
                        )
                    }
                }
                true
            }
            if (ready != true) {
                throw AcceleratorStartDeferred("$label startup timed out after ${timeoutMs / 1000}s", timedOut = true)
            }
            return checkNotNull(opened).also { opened = null }
        } finally {
            opened?.let(::closeAbandonedSession)
        }
    }

    private fun closeAbandonedSession(session: OrtSession) {
        scope.launch(Dispatchers.IO) { runCatching { session.close() } }
    }

    private fun prepareQnnContext(ortEnv: OrtEnvironment) {
        if (candidatePreparation != null || candidateContext.isFile) return
        val job = scope.launch(Dispatchers.IO) {
            val compileAt = Platform.monoMs()
            val temp = File(candidateContext.parentFile, "${candidateContext.name}.part")
            try {
                diagnostic("preparing portable QNN U16/U8 model")
                val entry = pack.model ?: return@launch
                val model = pack.fileFor(entry).takeIf { pack.isInstalled(entry) } ?: return@launch
                if (!pack.preload()) diagnostic("QNN compiler library not loaded, compiling anyway")
                createAcceleratedSession("QNN U16/U8 device compilation", QNN_COMPILE_MS) {
                    // Strict first (every node on the NPU). A rebuild after a failed run may not get every node onto
                    // the NPU again; the few it refuses then go to the CPU EP instead of the whole context failing,
                    // which is what used to leave the phone on the CPU model (and its 56 MB download).
                    var opened: OrtSession? = null
                    for (strict in listOf(true, false)) {
                        temp.delete()
                        try {
                            opened = OrtSession.SessionOptions().use { opts ->
                                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                                if (strict) opts.addConfigEntry("session.disable_cpu_ep_fallback", "1")
                                opts.addConfigEntry("ep.context_enable", "1")
                                opts.addConfigEntry("ep.context_embed_mode", "1")
                                opts.addConfigEntry("ep.context_file_path", temp.absolutePath)
                                opts.addConfigEntry("ep.qnnexecutionprovider.enable_htp_prepare_only", "1")
                                opts.addQnnDevice(OrtHardwareDeviceType.NPU, mapOf(
                                    "backend_type" to "htp",
                                    "offload_graph_io_quantization" to "0",
                                    "htp_graph_finalization_optimization_mode" to "1",
                                ))
                                ortEnv.createSession(model.absolutePath, opts)
                            }
                            val saved = temp.isFile && temp.length() > 1024L && temp.renameTo(candidateContext)
                            diagnostic(if (!saved) "QNN U16/U8 context was not saved"
                                else if (strict) "QNN U16/U8 context saved"
                                else "QNN U16/U8 context saved (with CPU fallback)")
                            break
                        } catch (e: Exception) {
                            if (!strict) throw e
                            diagnostic("QNN U16/U8 strict compilation failed (${e.message}), retrying with CPU fallback")
                        } finally {
                            temp.delete()
                        }
                    }
                    opened ?: throw IllegalStateException("QNN U16/U8 compilation produced no session")
                }.use { /* The context loads into a separate inference session. */ }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                diagnostic("QNN U16/U8 compilation unavailable (${e.message})")
            } catch (e: LinkageError) {
                diagnostic("QNN U16/U8 compilation unavailable (${e.message})")
            } finally {
                Telemetry.log("focus_qnn_compile", source = "FOCUS", payload = buildJsonObject {
                    put("elapsedMs", Platform.monoMs() - compileAt)
                    put("cacheReady", candidateContext.isFile)
                })
            }
        }
        candidatePreparation = job
        // A finished or failed preparation must not wedge every later retry for the rest of the process.
        job.invokeOnCompletion { if (candidatePreparation === job) candidatePreparation = null }
    }

    /** Leaves the NPU for now; [maybeUsePreparedQnn] tries the cached context again later unless it is broken. */
    private fun rejectCandidate(broken: Boolean = false) {
        candidateRejected = true
        if (broken) npuBroken = true
        npuRetryAt = Platform.monoMs() + NPU_RETRY_MS * (npuRetries + 1)
    }

    private suspend fun maybeUsePreparedQnn(cacheOnly: Boolean = false) {
        if (!cacheOnly && candidateRejected && !npuBroken &&
            npuRetries < NPU_MAX_RETRIES && Platform.monoMs() >= npuRetryAt &&
            candidateContext.isFile && candidatePreparation?.isActive != true
        ) {
            npuRetries += 1
            candidateRejected = false
            diagnostic("retrying the NPU (attempt $npuRetries of $NPU_MAX_RETRIES)")
        }
        if (!hasPortableQnn || qnnDevice(OrtHardwareDeviceType.NPU) == null || backendTier != 4 || candidateRejected ||
            qnnDevice(OrtHardwareDeviceType.NPU) == null || candidatePreparation?.isActive == true
        ) return
        val ortEnv = env ?: return
        if (!candidateContext.isFile) return
        pack.preload()
        val profile = File(context.cacheDir, "xmusic-qnn-profile-${System.nanoTime()}")
        val prepared = try {
            createAcceleratedSession("cached QNN U16/U8", ACCELERATOR_OPEN_MS) {
                OrtSession.SessionOptions().use { opts ->
                    // No CPU-EP ban here: a context compiled with the fallback carries a few CPU nodes, and banning
                    // them would refuse the whole session. A pure context has none, so this changes nothing for it.
                    if (!cacheOnly) opts.enableProfiling(profile.absolutePath)
                    opts.addQnnDevice(OrtHardwareDeviceType.NPU, mapOf(
                        "backend_type" to "htp",
                        // Use the playback performance mode only on actual audio runs of an early session.
                        "htp_performance_mode" to if (cacheOnly) "balanced" else HTP_PERFORMANCE_MODE,
                    ))
                    ortEnv.createSession(candidateContext.absolutePath, opts)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diagnostic("QNN U16/U8 cache unavailable (${e.message})")
            if (cacheOnly) return
            if (e is AcceleratorStartDeferred) {
                rejectCandidate()
            } else {
                candidateContext.delete()
                if (candidatePreparation != null) rejectCandidate() else prepareQnnContext(ortEnv)
            }
            return
        } catch (e: LinkageError) {
            if (!cacheOnly) rejectCandidate(broken = true)
            diagnostic("QNN U16/U8 cache unavailable (${e.message})")
            return
        }
        closeSession()
        useSession(prepared, QNN_PORTABLE_BACKEND)
        balancedCachedSession = cacheOnly
        backendTier = 0
        candidateProfile = prepared.takeUnless { cacheOnly }
        candidateProfileBlocks = 0
        diagnostic("QNN U16/U8 ready from device context")
        if (!cacheOnly) {
            publishLocalActive()
            scope.launch(Dispatchers.IO) { trimAfterNpuReady() }
        }
    }

    /**
     * The NPU runs from its compiled context: everything only the other paths need can go. The Hexagon stub that
     * libQnnHtp loaded into this process names the DSP generation, so only that skel is kept (the others are
     * ~110 MB); the FP32 model, its static copy and the extracted quantized source are dropped (~130 MB) and come
     * back on demand if the NPU path ever fails.
     */
    private fun trimAfterNpuReady() {
        runCatching {
            val stubs = File("/proc/self/maps").readLines()
                .mapNotNull { STUB_RE.find(it)?.groupValues?.get(1) }
                .distinct()
            val arch = stubs.singleOrNull()
            if (arch == null) {
                diagnostic("QNN skel trim skipped (stubs: ${stubs.joinToString().ifEmpty { "none" }})")
            } else {
                val dir = File(context.filesDir, "qnn")
                File(dir, ARCH_MARKER).writeText(arch)
                val keep = "libQnnHtpV${arch}Skel.so"
                var freed = 0L
                dir.listFiles()?.filter {
                    it.name.startsWith("libQnnHtpV") && it.name != keep && it.name != "$keep.sha" &&
                        (it.name.endsWith("Skel.so") || it.name.endsWith("Skel.so.sha"))
                }?.forEach { freed += it.length(); it.delete() }
                diagnostic("QNN skel V$arch kept, ${freed / 1_048_576} MB of other skels removed")
            }
        }.onFailure { diagnostic("QNN skel trim failed (${it.message})") }
        // The FP32 model and its static copy stay once downloaded: the quantized context can fail later (a busy DSP,
        // a firmware update), and fetching 59 MB again every time is exactly what the owner does not want. Only the
        // redundant skels above are removed.
    }

    private suspend fun openTierSession(ortEnv: OrtEnvironment, provideModel: suspend () -> File) {
        // An NPU phone starts again at the top tier (QNN HTP with the FP32 model, which is what ran before the
        // quantized pack): the CPU session below stays off, the NPU tiers are the only ones tried. Once per
        // activation: restarting after every demotion would recompile and re-measure for ever.
        if (npuOnly() && !tierRestartUsed) {
            backendTier = 0
            tierRestartUsed = true
        }
        try {
            if (!acceleratorStartTimedOut && openAcceleratedTier(ortEnv, provideModel())) return
        } catch (e: AcceleratorStartDeferred) {
            if (e.timedOut) acceleratorStartTimedOut = true
            diagnostic("${e.message}, falling back to CPU")
        } catch (e: OfferDeclined) {
            diagnostic("model download declined; no session")
            return
        }
        if (npuOnly()) {
            diagnostic("no accelerated tier left; this phone keeps the CPU path off")
            return
        }
        backendTier = 4
        diagnostic("starting CPU session")
        createCpuSession(ortEnv, provideModel())
    }

    private suspend fun openAcceleratedTier(
        ortEnv: OrtEnvironment,
        modelFile: File,
        allowPartialCpu: Boolean = false,
    ): Boolean {
        if (backendTier == 0 && qnnDevice(OrtHardwareDeviceType.NPU) == null) backendTier = 1
        pack.preload()
        if (backendTier == 0) {
            val ctxFile = File(modelFile.parentFile, CTX_CACHE_FILE)
            if (ctxFile.isFile && ctxFile.length() > 1024L) {
                try {
                    val t0 = Platform.monoMs()
                    val cached = createAcceleratedSession("cached QNN HTP FP16", ACCELERATOR_OPEN_MS) {
                        OrtSession.SessionOptions().use { opts ->
                            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                            opts.addConfigEntry("session.disable_cpu_ep_fallback", "1")
                            opts.addQnnDevice(OrtHardwareDeviceType.NPU, mapOf(
                                "backend_type" to "htp",
                                "htp_performance_mode" to HTP_PERFORMANCE_MODE,
                                "profiling_level" to "off",
                            ))
                            ortEnv.createSession(ctxFile.absolutePath, opts)
                        }
                    }
                    useSession(cached, "QNN HTP FP16")
                    diagnostic("session loaded from ctx cache in ${Platform.monoMs() - t0}ms ($backendName)")
                    return true
                } catch (t: Throwable) {
                    if (t is CancellationException || t is AcceleratorStartDeferred) throw t
                    diagnostic("QNN ctx cache load failed (${t.message}), rebuilding")
                    ctxFile.delete()
                }
            }
            try {
                val t0 = Platform.monoMs()
                val compiled = createAcceleratedSession("QNN HTP FP16 compile", QNN_COMPILE_MS) {
                    val tmpCtx = File(modelFile.parentFile, "$CTX_CACHE_FILE.tmp").apply { delete() }
                    try {
                        OrtSession.SessionOptions().use { opts ->
                            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                            opts.addConfigEntry("session.disable_cpu_ep_fallback", "1")
                            opts.addConfigEntry("ep.context_enable", "1")
                            opts.addConfigEntry("ep.context_embed_mode", "1")
                            opts.addConfigEntry("ep.context_file_path", tmpCtx.absolutePath)
                            opts.addQnnDevice(OrtHardwareDeviceType.NPU, mapOf(
                                "backend_type" to "htp",
                                "enable_htp_fp16_precision" to "1",
                                "htp_performance_mode" to HTP_PERFORMANCE_MODE,
                                "htp_graph_finalization_optimization_mode" to "1",
                                "profiling_level" to "off",
                            ))
                            ortEnv.createSession(modelFile.absolutePath, opts).also {
                                if (tmpCtx.isFile && tmpCtx.length() > 1024L && !tmpCtx.renameTo(ctxFile)) {
                                    diagnostic("could not save QNN context cache")
                                }
                            }
                        }
                    } finally {
                        tmpCtx.delete()
                    }
                }
                useSession(compiled, "QNN HTP FP16")
                diagnostic("session compiled in ${Platform.monoMs() - t0}ms ($backendName)")
                return true
            } catch (t: Throwable) {
                if (t is CancellationException || t is AcceleratorStartDeferred) throw t
                diagnostic("QNN HTP strict unavailable (${t.message}), trying QNN GPU")
                backendTier = 1
            }
        }
        if (backendTier == 1 && qnnDevice(OrtHardwareDeviceType.GPU) == null) backendTier = 2
        if (backendTier == 1) {
            try {
                val t0 = Platform.monoMs()
                val gpu = createAcceleratedSession("QNN GPU") {
                    OrtSession.SessionOptions().use { opts ->
                        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                        opts.addConfigEntry("session.disable_cpu_ep_fallback", "1")
                        opts.addQnnDevice(OrtHardwareDeviceType.GPU, mapOf(
                            "backend_type" to "gpu",
                            "profiling_level" to "off",
                        ))
                        ortEnv.createSession(modelFile.absolutePath, opts)
                    }
                }
                useSession(gpu, "QNN GPU")
                diagnostic("session loaded in ${Platform.monoMs() - t0}ms ($backendName)")
                return true
            } catch (t: Throwable) {
                if (t is CancellationException || t is AcceleratorStartDeferred) throw t
                diagnostic("QNN GPU unavailable (${t.message}), trying QNN HTP hybrid")
                backendTier = 2
            }
        }
        if (npuOnly() && !allowPartialCpu) {
            // No partial-CPU tiers in the automatic chain on an NPU phone: the hybrid (part of the graph on the CPU)
            // runs at 0.8x and NNAPI is the same story; the NPU-only path is retried instead of sliding into them.
            // The benchmark and a pinned hybrid may still ask for them by name.
            return false
        }
        if (backendTier == 2 && qnnDevice(OrtHardwareDeviceType.NPU) == null) backendTier = 3
        if (backendTier == 2) {
            try {
                val t0 = Platform.monoMs()
                val hybrid = createAcceleratedSession("QNN HTP hybrid") {
                    OrtSession.SessionOptions().use { opts ->
                        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                        opts.addQnnDevice(OrtHardwareDeviceType.NPU, mapOf(
                            "backend_type" to "htp",
                            "enable_htp_fp16_precision" to "1",
                            "htp_performance_mode" to HTP_PERFORMANCE_MODE,
                            "htp_graph_finalization_optimization_mode" to "1",
                            "profiling_level" to "off",
                        ))
                        ortEnv.createSession(modelFile.absolutePath, opts)
                    }
                }
                useSession(hybrid, "QNN HTP*")
                diagnostic("session loaded in ${Platform.monoMs() - t0}ms ($backendName)")
                return true
            } catch (t: Throwable) {
                if (t is CancellationException || t is AcceleratorStartDeferred) throw t
                diagnostic("QNN HTP hybrid unavailable (${t.message}), trying NNAPI FP16")
                backendTier = 3
            }
        }
        if (backendTier == 3) {
            try {
                val t0 = Platform.monoMs()
                val nnapi = createAcceleratedSession("NNAPI FP16") {
                    OrtSession.SessionOptions().use { opts ->
                        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                        opts.addConfigEntry("session.disable_cpu_ep_fallback", "1")
                    opts.addNnapi(EnumSet.of(NNAPIFlags.USE_FP16, NNAPIFlags.CPU_DISABLED))
                        ortEnv.createSession(modelFile.absolutePath, opts)
                    }
                }
                useSession(nnapi, "NNAPI FP16")
                diagnostic("session loaded in ${Platform.monoMs() - t0}ms ($backendName)")
                return true
            } catch (t: Throwable) {
                if (t is CancellationException || t is AcceleratorStartDeferred) throw t
                diagnostic("NNAPI FP16 unavailable (${t.message}), falling back to XNNPACK/CPU")
            }
        }
        return false
    }

    private fun useSession(opened: OrtSession, label: String) {
        inputName = try {
            opened.inputNames.first()
        } catch (t: Throwable) {
            runCatching { opened.close() }
            throw t
        }
        session = opened
        backendName = label
        sessionReady = true
        hostFailed = false
        publishRuntime()
        // Waiting host jobs may have been queued while the model loaded.
        hostWake.trySend(Unit)
    }

    private fun createCpuSession(ortEnv: OrtEnvironment, modelFile: File) {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        fun open(useXnnpack: Boolean): OrtSession = OrtSession.SessionOptions().use { opts ->
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            opts.setIntraOpNumThreads(threads)
            if (useXnnpack) opts.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
            ortEnv.createSession(modelFile.absolutePath, opts)
        }
        val xnn = try {
            open(useXnnpack = true)
        } catch (e: OrtException) {
            diagnostic("XNNPACK unavailable (${e.message}), using CPU")
            null
        }
        useSession(xnn ?: open(useXnnpack = false), if (xnn != null) "XNNPACK ${threads}t" else "CPU ${threads}t")
        diagnostic("session loaded ($backendName)")
    }

    private fun shortBackendName(): String = lite?.let { if (it.npu) tr("НПУ MediaTek", "NPU MediaTek") else it.label }
        ?: when (backendTier) {
        0 -> when (backendName) {
            QNN_PORTABLE_BACKEND -> tr("НПУ QNN U16/U8", "NPU QNN U16/U8")
            else -> tr("НПУ QNN", "NPU QNN")
        }
        1 -> "GPU QNN"
        2 -> tr("НПУ QNN*", "NPU QNN*")
        3 -> tr("НПУ FP16", "NPU FP16")
        else -> "CPU"
    }

    private fun finishCandidateProfile() {
        val profiled = candidateProfile ?: return
        candidateProfile = null
        val path = runCatching { profiled.endProfiling() }
            .onFailure { diagnostic("QNN profile unavailable (${it.message})") }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: return
        val trace = File(path)
        scope.launch(Dispatchers.IO) {
            try {
                summarizeOrtProfile(trace).forEach(::diagnostic)
            } catch (e: Exception) {
                diagnostic("QNN profile could not be read (${e.javaClass.simpleName})")
            } finally {
                trace.delete()
            }
        }
    }

    private fun closeSession() {
        finishCandidateProfile()
        runCatching { session?.close() }
        session = null
        runCatching { lite?.close() }
        lite = null
        sessionReady = false
        speculativeSession = false
        balancedCachedSession = false
        firstChunkForSession = true
        publishRuntime()
    }

    companion object {
        private const val MODEL_URL =
            "https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/UVR-MDX-NET-Inst_HQ_4.onnx"
        /** The compiled QNN context of this firmware: a new Android build (fingerprint) gets a new name. */
        private fun candidateContextName(): String =
            "$QNN_CONTEXT_CACHE_PREFIX${Build.FINGERPRINT.hashCode().toUInt().toString(16)}.onnx"

        /** Files of these families with any other name are leftovers of an older firmware, QAIRT or skel set. */
        private const val QNN_CACHE_FAMILY = "inst_hq_4_qnn_"
        private const val PROFILE_PREFIX = "xmusic-qnn-profile-"
        private const val STALE_TEMP_MS = 10 * 60_000L

        /**
         * Called once at app start (audit, 06.12.2026): removes NPU caches that no current name points to, so a
         * firmware or QAIRT update never leaves ~100 MB behind. Keeps the current context, ctx cache, models and
         * skels; a `.tmp`/`.part` file goes only when it is older than 10 minutes (never one being written).
         */
        fun pruneStaleFiles(context: Context) {
            val now = System.currentTimeMillis()
            fun old(f: File) = now - f.lastModified() > STALE_TEMP_MS
            fun isTemp(name: String) = name.endsWith(".tmp") || name.endsWith(".part")
            var freed = 0L
            fun drop(f: File) {
                val len = f.length()
                if (f.isFile && f.delete()) freed += len
            }
            val current = candidateContextName()
            runCatching {
                for (f in context.cacheDir.listFiles().orEmpty()) {
                    val n = f.name
                    when {
                        // The context lives in files/models now: the current one moves there (no recompile).
                        n == current -> {
                            val moved = File(context.filesDir, "models/$n")
                            moved.parentFile?.mkdirs()
                            if (moved.isFile || !f.renameTo(moved)) drop(f)
                        }
                        n.startsWith(QNN_CACHE_FAMILY) && (!isTemp(n) || old(f)) -> drop(f)
                        n.startsWith(PROFILE_PREFIX) && old(f) -> drop(f)
                    }
                }
            }
            runCatching {
                val keep = setOf(MODEL_FILE, STATIC_MODEL_FILE, "$STATIC_MODEL_FILE.meta", CTX_CACHE_FILE, "inst_hq_4_qnn_u16u8.qa.onnx",
                    "inst_hq_4_qnn_u16u8.qa.onnx.sha", "inst_hq_4_fp16.tflite", "inst_hq_4_fp16.tflite.sha", current)
                for (f in File(context.filesDir, "models").listFiles().orEmpty()) {
                    val n = f.name
                    when {
                        isTemp(n) -> if (old(f)) drop(f)
                        n.endsWith(".ctx.onnx") && n !in keep -> drop(f)
                        n.startsWith(QNN_CACHE_FAMILY) && n !in keep -> drop(f)
                    }
                }
            }
            runCatching {
                // The Focus pack's files (skels, compiler, GPU backend and their .sha markers) stay; only
                // interrupted downloads and the marker of the old APK extraction go.
                for (f in File(context.filesDir, "qnn").listFiles().orEmpty()) {
                    val n = f.name
                    if (n == ".ver" || (isTemp(n) && old(f))) drop(f)
                }
            }
            if (freed > 0) xlog("localFocus: pruned stale NPU caches (${freed / 1_048_576} MB)")
        }

        private const val MODEL_FILE = "UVR-MDX-NET-Inst_HQ_4.onnx"
        private const val STATIC_MODEL_FILE = "UVR-MDX-NET-Inst_HQ_4.static.onnx"
        private const val ARCH_MARKER = ".arch"
        private val STUB_RE = Regex("""libQnnHtpV(\d+)Stub\.so""")
        private const val HTP_PERFORMANCE_MODE = "sustained_high_performance"
        private const val ACCELERATOR_INIT_MS = 20_000L
        private const val ACCELERATOR_OPEN_MS = 60_000L
        private const val CTX_CACHE_FILE = "inst_hq_4_qnn_htp_qairt252.ctx.onnx"
        private const val QNN_CONTEXT_CACHE_PREFIX = "inst_hq_4_qnn_u16u8_qairt252_v1_"
        private const val QNN_PORTABLE_BACKEND = "QNN HTP U16/U8"
        // prefs keys and the pinned backend ids the benchmark chooses between
        private const val MODULE_KEY = "focus.module"
        private const val PIN_KEY = "focus.pinned"
        internal const val PIN_FINGERPRINT_KEY = "focus.pinned.fingerprint"
        internal const val BENCHMARK_POLICY_VERSION = "v1:1.15x"
        internal val FOCUS_RUNTIME_VERSION = BuildConfig.FOCUS_RUNTIME_VERSION
        private const val LEGACY_PIN_FINGERPRINT_RUNTIME = "ort-1.29.0-litert-2.1.2"
        private const val LEGACY_QNN_RUNTIME = "ort=1.29.0|qnn-ep=2.8.0|qnn=2.52.0|litert=2.4.1"
        private const val PREWARM_IDLE_MS = 60_000L

        /** Versioned compatibility fingerprint for a pinned Focus backend. */
        internal fun computeFocusPinFingerprint(
            manifest: FocusPackManifest?,
            candidates: List<String>,
            buildFingerprint: String,
            runtimeVersion: String = FOCUS_RUNTIME_VERSION,
            policyVersion: String = BENCHMARK_POLICY_VERSION,
        ): String {
            val fileSpec = manifest?.files.orEmpty()
                .sortedBy { "${it.kind}:${it.arch ?: -1}:${it.name}" }
                .joinToString(",") { "${it.kind}:${it.arch ?: -1}:${it.sha256}" }
            val raw = listOf(
                "pack=${manifest?.version ?: 0}",
                "qnn=${manifest?.qnn.orEmpty()}",
                "files=$fileSpec",
                "cands=${candidates.joinToString(",")}",
                "policy=$policyVersion",
                "os=$buildFingerprint",
                "runtime=$runtimeVersion",
            ).joinToString("|")
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.encodeToByteArray())
            return digest.joinToString("") { "%02x".format(it) }
        }
        internal const val PIN_U16U8 = "qnn-u16u8"
        internal const val PIN_HTP_FP16 = "qnn-htp-fp16"
        internal const val PIN_HYBRID = "qnn-hybrid"
        internal const val PIN_LITE_NPU = "litert-npu"
        internal const val PIN_LITE_GPU = "litert-gpu"
        internal const val PIN_CPU = "cpu"
        private val LITE_ABIS = setOf("arm64-v8a", "x86_64")

        /**
         * Candidate order: vendor-specific NPU tiers first, MediaTek NPU when supported, the vendor-neutral LiteRT
         * GPU next, CPU last. QNN candidates exist only on Qualcomm, so other phones never download the QNN pack.
         */
        internal fun benchmarkOrder(
            vendor: SocVendor,
            qnnAvailable: Boolean,
            liteAvailable: Boolean,
            mediatekNpu: Boolean,
        ): List<String> = buildList {
            if (vendor == SocVendor.QUALCOMM && qnnAvailable) {
                add(PIN_U16U8)
                add(PIN_HTP_FP16)
                add(PIN_HYBRID)
            }
            if (liteAvailable) {
                if (mediatekNpu) add(PIN_LITE_NPU)
                add(PIN_LITE_GPU)
            }
            add(PIN_CPU)
        }

        // A model must beat real time with headroom, or the next, simpler one is taken.
        private const val MIN_BENCHMARK_SPEED = 1.15
        private const val QNN_COMPILE_MS = 120_000L
        private const val NPU_RETRY_MS = 60_000L
        private const val NPU_MAX_RETRIES = 3
        private const val MODEL_SIZE = 59_074_342L
        private const val MODEL_SHA256 =
            "3c4b5b9b05090fdf238f38ba5046813982d50e2a652e9cb3324ea79720c3c9c8"
        private const val COMPENSATE = 1.019f
        private const val START_LEAD_SAMPLES = 48_000L
        private const val REALTIME_DEMOTE_MS = MdxNative.STEP_48 / 48L
        private const val ERROR_RETRY_MS = 10_000L
        private const val HOST_JOB_TIMEOUT_MS = 30_000L
        private const val AHEAD_SAMPLES = 12L * 48_000L
        private const val IDLE_UNLOAD_MS = 5 * 60_000L
        private val INPUT_SHAPE = longArrayOf(1L, 4L, 2560L, 256L)
    }
}
