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
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audio.MdxNative
import win.milmanart.xmusic.crashLogger
import win.milmanart.xmusic.offload.FocusModelOffer
import win.milmanart.xmusic.offload.FocusOfferKind
import win.milmanart.xmusic.offload.LocalFocus
import win.milmanart.xmusic.offload.LocalFocusState
import win.milmanart.xmusic.offload.OffloadNow
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog
import kotlin.math.max
import kotlin.math.min

/**
 * On-device MDX-Net Inst HQ 4 vocal remover (phase M4): fallback when Focus mode is enabled without a
 * reachable PC GPU host. Model weights download once to app storage with SHA-256 verification; decoded
 * and separated audio stay strictly in RAM via xcore.
 */
class LocalFocusEngine(
    private val context: Context,
    private val http: HttpClient,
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

    @Volatile private var active = false
    private var nowProvider: (() -> OffloadNow?)? = null
    private var workerJob: Job? = null
    private val workerLock = Mutex()
    @Volatile private var retryAt = 0L
    private var idleUnloadJob: Job? = null

    @Volatile
    private var seekVersion = 0L

    @Volatile
    private var trackVersion = 0L

    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    // LiteRT (GPU on any chip, NPU on listed MediaTek): the accelerator path when the Qualcomm QNN path does not apply.
    private var lite: LiteRtFocus? = null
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
    private val diagnostics = FocusDiagnostics(REALTIME_DEMOTE_MS)
    private var firstChunkForSession = true
    private var candidateProfile: OrtSession? = null
    private var candidateProfileBlocks = 0
    @Volatile private var backendTier = 0  // 0 = QNN HTP (strict), 1 = QNN GPU, 2 = QNN HTP (hybrid), 3 = NNAPI FP16, 4 = XNNPACK CPU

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

    /** True once the ONNX session can run (the host caps must not promise a model that is not loaded yet). */
    val hostModelReady: Boolean get() = sessionReady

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

    /** Shows the download question (the app renders [LocalFocusState.NeedsConsent]) and waits for the answer. */
    private suspend fun askOffer(offer: FocusModelOffer): Boolean {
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
            if (workerJob?.isActive != true) startWorker()
        } else if (!active) {
            stopWorker()
            _state.value = LocalFocusState.Idle
            scheduleIdleUnload()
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
                } catch (t: Throwable) {
                    val msg = "${t::class.simpleName}: ${t.message ?: "error"}"
                    diagnostic(msg)
                    closeSession()
                    retryAt = Platform.monoMs() + ERROR_RETRY_MS
                    if (active) _state.value = LocalFocusState.Unavailable(msg)
                    // Host jobs must not hang on an engine that could not load: they fail fast until a session exists.
                    hostFailed = true
                    failHostQueue()
                }
            }
        }
    }

    private fun stopWorker() {
        workerJob?.cancel()
    }

    private fun scheduleIdleUnload() {
        idleUnloadJob?.cancel()
        idleUnloadJob = scope.launch {
            delay(IDLE_UNLOAD_MS)
            workerLock.withLock {
                // Hosting alone keeps the model: the next host job must not pay for a reload.
                if (!active && !hostEnabled) closeSession()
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
        return staticModel
    }

    private suspend fun runLoop() {
        // An NPU phone runs the quantized model of the Focus pack: the 59 MB FP32 download (and its static copy) is
        // skipped and only fetched (after asking) if the NPU path ever fails.
        ensureSession()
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
                if (backendTier < 4 && backendName != QNN_PORTABLE_BACKEND) {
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
                // A broken accelerator must not loop: this process goes on with the ONNX CPU path.
                diagnostic("${l.label} failed (${e.message}), switching to the CPU model")
                liteBroken = true
                closeSession()
                val ortEnv = env ?: OrtEnvironment.getEnvironment().also { env = it }
                backendTier = 4
                openTierSession(ortEnv, cpuModel(FocusOfferKind.CPU_AFTER_NPU_FAIL))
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
                    sess.run(mapOf(inputName to tensor)).use { result ->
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
                if (backendTier < 4 && attempt < 4) {
                    val failedContext = backendName == QNN_PORTABLE_BACKEND && e.code == OrtException.OrtErrorCode.ORT_EP_FAIL
                    diagnostic("$backendName failed (${e.message}), demoting tier")
                    demoteBackend(ortEnv)
                    if (failedContext) rebuildFailedQnnContext(ortEnv)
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
            target
        } catch (t: Throwable) {
            part.delete()
            throw t
        }
    }

    private suspend fun ensureStaticModel(rawModelFile: File): File = withContext(Dispatchers.IO) {
        val dir = rawModelFile.parentFile ?: File(context.filesDir, "models").apply { mkdirs() }
        val target = File(dir, STATIC_MODEL_FILE)
        val expectedSize = rawModelFile.length() - 20L
        if (target.isFile && (target.length() == expectedSize || target.length() == rawModelFile.length())) {
            return@withContext target
        }
        val t0 = Platform.monoMs()
        val patched = runCatching { OnnxStaticPatcher.freezeBatchSize(rawModelFile, target) }
            .onFailure {
                target.delete()
                xlog("localFocus: static model patch failed (${it.message})")
            }
            .getOrDefault(false)
        if (patched && target.isFile) {
            xlog("localFocus: static model ready (${target.length()} B) in ${Platform.monoMs() - t0}ms")
            target
        } else {
            rawModelFile
        }
    }

    private suspend fun ensureSession() = withContext(Dispatchers.IO) {
        if (session != null || lite != null) return@withContext
        if (active) _state.value = LocalFocusState.Loading
        diagnostic("initializing ONNX Runtime")
        val ortEnv = env ?: OrtEnvironment.getEnvironment().also { env = it }
        synchronized(qnnLock) {
            qnnDevices ?: discoverQnnDevices(ortEnv).also { qnnDevices = it }
        }
        diagnostic("device: ${device.label.ifBlank { "unknown SoC" }}, ${device.cores} cores, " +
            "${device.maxFreqMhz} MHz, ${device.ramMb} MB RAM${if (device.weakCpu) ", weak CPU" else ""}")
        if (npuCandidate()) {
            backendTier = 4
            ensurePack()
            if (active) _state.value = LocalFocusState.Loading
            if (qnnDevice(OrtHardwareDeviceType.NPU) == null) {
                refreshQnnDevices(ortEnv)
                // Not the CPU model on top of the pack just downloaded: the next start sees the NPU with its skels.
                if (qnnDevice(OrtHardwareDeviceType.NPU) == null) throw NpuNeedsRestart()
            }
            if (candidateContext.isFile) maybeUsePreparedQnn()
            if (session == null && !candidateContext.isFile && !candidateRejected) {
                // First start on this firmware: wait for the NPU compilation instead of fetching the CPU model.
                if (active) _state.value = LocalFocusState.Compiling
                prepareQnnContext(ortEnv)
                candidatePreparation?.join()
                maybeUsePreparedQnn()
            }
            if (session == null) createCpuSession(ortEnv, cpuModel(FocusOfferKind.CPU_AFTER_NPU_FAIL))
        } else {
            if (liteCandidate()) openLite()
            if (lite == null) openTierSession(ortEnv, cpuModel(FocusOfferKind.CPU))
        }
    }

    private fun liteCandidate(): Boolean =
        !liteBroken && pack.liteModel != null && Build.SUPPORTED_ABIS.firstOrNull() in setOf("arm64-v8a", "x86_64")

    /**
     * The LiteRT model (FP16 TFLite, ~half the CPU model): asks before the download, then opens it on the MediaTek
     * NPU or the GPU. Any failure leaves [lite] null and the caller falls back to the ONNX CPU path.
     */
    private suspend fun openLite() {
        val entry = pack.liteModel ?: return
        val npu = LiteRtFocus.mediatekNpu(device)
        if (!pack.isInstalled(entry)) {
            val kind = if (npu) FocusOfferKind.NPU else FocusOfferKind.GPU
            if (!askOffer(FocusModelOffer(entry.gzSize, kind, device.label, device.weakCpu))) throw OfferDeclined()
            var lastPct = -1
            if (active) _state.value = LocalFocusState.Downloading(0, 0L, entry.size)
            pack.download(listOf(entry)) { done, total ->
                val pct = if (total > 0) ((done * 100L) / total).toInt().coerceIn(0, 100) else 0
                if (pct != lastPct) {
                    lastPct = pct
                    if (active) _state.value = LocalFocusState.Downloading(pct, done, total)
                }
            }
            if (active) _state.value = LocalFocusState.Loading
        }
        val t0 = Platform.monoMs()
        try {
            val opened = LiteRtFocus.open(context, pack.fileFor(entry), File(context.filesDir, "litert-cache"), npu)
            lite = opened
            backendTier = 4
            backendName = opened.label
            sessionReady = true
            hostFailed = false
            hostWake.trySend(Unit)
            diagnostic("LiteRT ready in ${Platform.monoMs() - t0}ms (${opened.label})")
        } catch (e: CancellationException) {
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

    /** Asks QNN for its devices again (the skels have just arrived); the NPU may need an app restart otherwise. */
    private fun refreshQnnDevices(ortEnv: OrtEnvironment) {
        val epName = runCatching { getEpName() }.getOrNull() ?: return
        val devices = runCatching { ortEnv.epDevices.filter { it.epName == epName } }.getOrNull() ?: return
        synchronized(qnnLock) { qnnDevices = devices }
        _npuAvailable.value = devices.any { it.device.type == OrtHardwareDeviceType.NPU }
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
        val wasPortableQnn = backendName == QNN_PORTABLE_BACKEND
        if (wasPortableQnn) rejectCandidate()
        closeSession()
        backendTier = if (wasPortableQnn) 4 else (backendTier + 1).coerceAtMost(4)
        // The FP32 model may have been dropped once the NPU worked: fetch it again for the fallback.
        openTierSession(ortEnv, cpuModel())
    }

    private fun rebuildFailedQnnContext(ortEnv: OrtEnvironment) {
        if (candidateContext.exists() && !candidateContext.delete()) {
            diagnostic("QNN U16/U8 failed context could not be removed")
            return
        }
        if (candidateRecoveryAttempted) return
        candidateRecoveryAttempted = true
        candidatePreparation = null
        candidateRejected = false
        diagnostic("Rebuilding failed QNN U16/U8 context once in the background")
        prepareQnnContext(ortEnv)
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
                    if (!acceleratorStarting.compareAndSet(false, true)) {
                        continuation.resumeWithException(AcceleratorStartDeferred("previous accelerator startup still running"))
                    } else {
                        scope.launch(Dispatchers.IO) {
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
        candidatePreparation = scope.launch(Dispatchers.IO) {
            val temp = File(candidateContext.parentFile, "${candidateContext.name}.part")
            try {
                diagnostic("preparing portable QNN U16/U8 model")
                val entry = pack.model ?: return@launch
                val model = pack.fileFor(entry).takeIf { pack.isInstalled(entry) } ?: return@launch
                if (!pack.preload()) diagnostic("QNN compiler library not loaded, compiling anyway")
                createAcceleratedSession("QNN U16/U8 device compilation", QNN_COMPILE_MS) {
                    temp.delete()
                    try {
                        OrtSession.SessionOptions().use { opts ->
                            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                            opts.addConfigEntry("session.disable_cpu_ep_fallback", "1")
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
                        }.also {
                            if (temp.isFile && temp.length() > 1024L && temp.renameTo(candidateContext)) {
                                diagnostic("QNN U16/U8 context saved")
                            } else {
                                diagnostic("QNN U16/U8 context was not saved")
                            }
                        }
                    } finally {
                        temp.delete()
                    }
                }.use { /* The context loads into a separate inference session. */ }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                diagnostic("QNN U16/U8 compilation unavailable (${e.message})")
            } catch (e: LinkageError) {
                diagnostic("QNN U16/U8 compilation unavailable (${e.message})")
            }
        }
    }

    /** Leaves the NPU for now; [maybeUsePreparedQnn] tries the cached context again later unless it is broken. */
    private fun rejectCandidate(broken: Boolean = false) {
        candidateRejected = true
        if (broken) npuBroken = true
        npuRetryAt = Platform.monoMs() + NPU_RETRY_MS * (npuRetries + 1)
    }

    private suspend fun maybeUsePreparedQnn() {
        if (candidateRejected && !npuBroken && npuRetries < NPU_MAX_RETRIES && Platform.monoMs() >= npuRetryAt &&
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
            createAcceleratedSession("cached QNN U16/U8") {
                OrtSession.SessionOptions().use { opts ->
                    opts.addConfigEntry("session.disable_cpu_ep_fallback", "1")
                    opts.enableProfiling(profile.absolutePath)
                    opts.addQnnDevice(OrtHardwareDeviceType.NPU, mapOf(
                        "backend_type" to "htp",
                        "htp_performance_mode" to HTP_PERFORMANCE_MODE,
                    ))
                    ortEnv.createSession(candidateContext.absolutePath, opts)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diagnostic("QNN U16/U8 cache unavailable (${e.message})")
            if (e is AcceleratorStartDeferred) {
                rejectCandidate()
            } else {
                candidateContext.delete()
                if (candidatePreparation != null) rejectCandidate() else prepareQnnContext(ortEnv)
            }
            return
        } catch (e: LinkageError) {
            rejectCandidate(broken = true)
            diagnostic("QNN U16/U8 cache unavailable (${e.message})")
            return
        }
        closeSession()
        useSession(prepared, QNN_PORTABLE_BACKEND)
        backendTier = 0
        candidateProfile = prepared
        candidateProfileBlocks = 0
        diagnostic("QNN U16/U8 ready from device context")
        publishLocalActive()
        scope.launch(Dispatchers.IO) { trimAfterNpuReady() }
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
        runCatching {
            val models = File(context.filesDir, "models")
            var freed = 0L
            // The quantized model stays (15 MB): a firmware update needs it to compile a new context.
            for (name in listOf(MODEL_FILE, STATIC_MODEL_FILE)) {
                val f = File(models, name)
                if (f.isFile) { freed += f.length(); f.delete() }
            }
            activeModelFile = null
            if (freed > 0) diagnostic("NPU in use: ${freed / 1_048_576} MB of CPU-path models removed")
        }.onFailure { diagnostic("model trim failed (${it.message})") }
    }

    private suspend fun openTierSession(ortEnv: OrtEnvironment, modelFile: File) {
        try {
            if (!acceleratorStartTimedOut && openAcceleratedTier(ortEnv, modelFile)) return
        } catch (e: AcceleratorStartDeferred) {
            if (e.timedOut) acceleratorStartTimedOut = true
            diagnostic("${e.message}, falling back to CPU")
        }
        backendTier = 4
        diagnostic("starting CPU session")
        createCpuSession(ortEnv, modelFile)
    }

    private suspend fun openAcceleratedTier(
        ortEnv: OrtEnvironment,
        modelFile: File,
    ): Boolean {
        if (backendTier == 0 && qnnDevice(OrtHardwareDeviceType.NPU) == null) backendTier = 1
        pack.preload()
        if (backendTier == 0) {
            val ctxFile = File(modelFile.parentFile, CTX_CACHE_FILE)
            if (ctxFile.isFile && ctxFile.length() > 1024L) {
                try {
                    val t0 = Platform.monoMs()
                    val cached = createAcceleratedSession("cached QNN HTP FP16") {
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
                val compiled = createAcceleratedSession("QNN HTP FP16 compile") {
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
        firstChunkForSession = true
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
                val keep = setOf(MODEL_FILE, STATIC_MODEL_FILE, CTX_CACHE_FILE, "inst_hq_4_qnn_u16u8.qa.onnx",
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
        private const val CTX_CACHE_FILE = "inst_hq_4_qnn_htp_qairt252.ctx.onnx"
        private const val QNN_CONTEXT_CACHE_PREFIX = "inst_hq_4_qnn_u16u8_qairt252_v1_"
        private const val QNN_PORTABLE_BACKEND = "QNN HTP U16/U8"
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
