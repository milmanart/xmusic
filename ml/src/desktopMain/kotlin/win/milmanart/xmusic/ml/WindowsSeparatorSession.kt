package win.milmanart.xmusic.ml

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.platformLocked
import java.lang.reflect.Method

/** Stable local reason codes for separator outcomes not represented in [SeparationReasons]. */
object WindowsSeparatorReasons {
    const val DEADLINE_EXCEEDED = "deadline_exceeded"
    const val QUEUE_FULL = "queue_full"
    const val STFT_FAILED = "stft_failed"
    const val NON_FINITE_SPECTRUM = "non_finite_spectrum"
    const val SESSION_UNLOADED = "session_unloaded"
}

/** MDX 48 kHz grid constants mirrored in `:ml` so the separator contract stays audio-module free. */
object WindowsMdxGrid {
    const val TRIM_48: Int = 2_787
    const val STEP_48: Int = 278_640
    const val CHUNK_48: Int = STEP_48 + 2 * TRIM_48
    const val SPEC_FLOATS: Int = 4 * 2560 * 256
    const val COMPENSATE: Float = 1.019f
    const val INPUT_NAME_FALLBACK: String = "input"
    const val OUTPUT_NAME_FALLBACK: String = "output"
}

/**
 * xcore MDX STFT/iSTFT transform injection point. Production desktop hosts wire [MdxNative]
 * (`audio` module) through the reflective default below because `:ml` has no compile-time
 * dependency on `:audio` (module boundary; no Gradle dependency was added in Wave 4a-W). Tests
 * inject a deterministic fake.
 */
interface SeparatorStft {
    fun forward(pcm48: ShortArray, frames: Int, specOut: FloatArray): Boolean
    fun inverse(specIn: FloatArray, compensate: Float, pcm48Out: ShortArray, framesOut: Int): Boolean
}

/**
 * Default desktop STFT adapter resolving `win.milmanart.xmusic.audio.MdxNative` at runtime.
 * Returns false (dry fallback) when the audio bridge is absent or rejects the transform.
 */
object WindowsMdxNativeStft : SeparatorStft {
    private val lock = Any()
    private var resolved = false
    private var targetInstance: Any? = null
    private var forwardMethod: Method? = null
    private var inverseMethod: Method? = null

    private fun ensureResolved() {
        synchronized(lock) {
            if (resolved) return
            resolved = true
            runCatching {
                val cls = Class.forName("win.milmanart.xmusic.audio.MdxNative")
                val fwd = cls.getMethod(
                    "forward",
                    ShortArray::class.java,
                    java.lang.Integer.TYPE,
                    FloatArray::class.java,
                )
                val inv = cls.getMethod(
                    "inverse",
                    FloatArray::class.java,
                    java.lang.Float.TYPE,
                    ShortArray::class.java,
                    java.lang.Integer.TYPE,
                )
                targetInstance = runCatching { cls.getField("INSTANCE").get(null) }.getOrNull()
                forwardMethod = fwd
                inverseMethod = inv
            }
        }
    }

    override fun forward(pcm48: ShortArray, frames: Int, specOut: FloatArray): Boolean {
        ensureResolved()
        val method = forwardMethod ?: return false
        return try {
            val receiver = if (java.lang.reflect.Modifier.isStatic(method.modifiers)) null else targetInstance
            method.invoke(receiver, pcm48, frames, specOut) as? Boolean ?: false
        } catch (_: Throwable) {
            false
        }
    }

    override fun inverse(specIn: FloatArray, compensate: Float, pcm48Out: ShortArray, framesOut: Int): Boolean {
        ensureResolved()
        val method = inverseMethod ?: return false
        return try {
            val receiver = if (java.lang.reflect.Modifier.isStatic(method.modifiers)) null else targetInstance
            method.invoke(receiver, specIn, compensate, pcm48Out, framesOut) as? Boolean ?: false
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Long-lived Windows Focus separator session over a loaded [MlSession] and MDX STFT/iSTFT.
 *
 * Semantics:
 * - standard 48 kHz grid (`CHUNK_48` window, `STEP_48` useful output, `TRIM_48` per side);
 * - output is produced in reusable bounded scratch buffers and copied into the caller's `out`
 *   only after an epoch/cancel/deadline check, so stale seek output is always rejected;
 * - `ahead()` scheduling priority: concurrent calls are queued in a bounded pending list and the
 *   smallest `ahead` runs next; inference/STFT run on [Dispatchers.Default], never on the caller's
 *   audio thread;
 * - cancel/advanceEpoch abort in-flight ML work via [MlSession.cancel]/[MlSession.advanceEpoch] and
 *   return [SeparationResult.Cancelled] without touching `out`;
 * - idle unload: [checkIdle] (optionally driven by a watchdog [watchdogScope]) cancels and releases
 *   the ML session after [idleUnloadMs] (default 300 seconds); later calls return
 *   `Failed(SESSION_CLOSED)` and the provider reloads on its next `openSession`.
 */
class WindowsSeparatorSession(
    private val session: MlSession,
    private val stft: SeparatorStft = WindowsMdxNativeStft,
    private val clock: MonoClock = { Platform.monoMs() },
    override val grid: AudioSpec = AudioSpec.Mdx48k,
    private val compensate: Float = WindowsMdxGrid.COMPENSATE,
    private val idleUnloadMs: Long = 300_000L,
    initialEpoch: Long = 0L,
    private val maxPendingCalls: Int = 8,
    private val watchdogScope: CoroutineScope? = null,
    private val watchdogIntervalMs: Long = 1_000L,
    private val onPlacementChanged: ((SeparatorDeviceDescriptor) -> Unit)? = null,
    private val onReleased: (() -> Unit)? = null,
) : SeparatorSession {
    init {
        require(grid == AudioSpec.Mdx48k) {
            "WindowsSeparatorSession supports only the standard MDX 48k grid (CHUNK_48/STEP_48/TRIM_48)"
        }
        require(initialEpoch >= 0) { "initialEpoch must not be negative" }
        require(compensate.isFinite()) { "compensate must be finite" }
        require(idleUnloadMs >= 0) { "idleUnloadMs must not be negative" }
        require(maxPendingCalls > 0) { "maxPendingCalls must be positive" }
        if (initialEpoch > 0 && session.epoch < initialEpoch) {
            session.advanceEpoch(initialEpoch)
        }
    }

    override val modelId: String = session.modelId

    private val inputBufferName: String =
        session.buffers.firstOrNull { it.direction == TensorDirection.INPUT }?.name
            ?: WindowsMdxGrid.INPUT_NAME_FALLBACK
    private val outputBufferName: String =
        session.buffers.firstOrNull { it.direction == TensorDirection.OUTPUT }?.name
            ?: WindowsMdxGrid.OUTPUT_NAME_FALLBACK

    private class PendingCall(
        val requestEpoch: Long,
        val ahead: Long,
        val seq: Long,
        val window: ShortArray,
        val out: ShortArray,
        val deadlineMonoMs: Long?,
        val cancelToken: Long,
        val deferred: CompletableDeferred<SeparationResult> = CompletableDeferred(),
    ) {
        var started: Boolean = false
    }

    private class WorkBuffers(
        val specIn: FloatArray = FloatArray(WindowsMdxGrid.SPEC_FLOATS),
        val specOut: FloatArray = FloatArray(WindowsMdxGrid.SPEC_FLOATS),
        val pcmOut: ShortArray = ShortArray(WindowsMdxGrid.STEP_48 * AudioSpec.Mdx48k.channels),
    )

    private val lock = Any()
    private val wakeLock = Any()
    private val releaseMutex = Mutex()
    private var epochValue: Long = initialEpoch
    private var closed: Boolean = false
    private var mlReleased: Boolean = false
    private var cancelCounter: Long = 0L
    private var sequence: Long = 0L
    private var activeCall: PendingCall? = null
    private val pending = ArrayList<PendingCall>()
    private var wakeSignal: CompletableDeferred<Unit> = CompletableDeferred()
    private var idleSignal: CompletableDeferred<Unit>? = null
    private var work: WorkBuffers? = null
    private var lastActivityMonoMs: Long = clock()
    @Volatile private var watchdogJob: Job? = null

    override val device: SeparatorDeviceDescriptor
        get() = descriptorFor(session.placement)

    override val epoch: Long get() = platformLocked(lock) { epochValue }

    override val isClosed: Boolean get() = platformLocked(lock) { closed }

    override val activeCalls: Int get() = platformLocked(lock) { if (activeCall != null) 1 else 0 }

    init {
        if (watchdogScope != null && idleUnloadMs > 0) {
            val interval = minOf(watchdogIntervalMs.coerceAtLeast(1L), idleUnloadMs.coerceAtLeast(1L))
            watchdogJob = watchdogScope.launch {
                while (isActive) {
                    delay(interval)
                    if (isClosed) break
                    checkIdle()
                }
            }
        }
    }

    override suspend fun separate(
        window: ShortArray,
        out: ShortArray,
        ahead: () -> Long,
        epoch: Long?,
        deadlineMonoMs: Long?,
    ): SeparationResult {
        val bufferProblem = SeparatorGrid.checkBuffers(grid, window, out)
        val aheadValue = try {
            ahead().coerceAtLeast(0L)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            Long.MAX_VALUE
        }
        val observedEpoch = epoch ?: platformLocked(lock) { epochValue }
        var earlyResult: SeparationResult? = null
        var registered: PendingCall? = null
        platformLocked(lock) {
            if (closed) {
                earlyResult = SeparationResult.Failed(SeparationReasons.SESSION_CLOSED, "separator session is released")
                return@platformLocked
            }
            val current = epochValue
            if (epoch != null && epoch != current) {
                earlyResult = SeparationResult.Cancelled(epoch, SeparationReasons.STALE_EPOCH, "requested epoch $epoch != current epoch $current")
                return@platformLocked
            }
            if (bufferProblem != null) {
                earlyResult = SeparationResult.Failed(SeparationReasons.INVALID_BUFFER, bufferProblem)
                return@platformLocked
            }
            if (deadlineMonoMs != null && clock() >= deadlineMonoMs) {
                earlyResult = SeparationResult.Failed(WindowsSeparatorReasons.DEADLINE_EXCEEDED, "deadline $deadlineMonoMs already passed")
                return@platformLocked
            }
            val inFlight = pending.size + (if (activeCall != null) 1 else 0)
            if (inFlight >= maxPendingCalls) {
                earlyResult = SeparationResult.Failed(WindowsSeparatorReasons.QUEUE_FULL, "separator queue is full (limit $maxPendingCalls)")
                return@platformLocked
            }
            val seq = sequence++
            val newCall = PendingCall(
                requestEpoch = observedEpoch,
                ahead = aheadValue,
                seq = seq,
                window = window,
                out = out,
                deadlineMonoMs = deadlineMonoMs,
                cancelToken = cancelCounter,
            )
            pending.add(newCall)
            lastActivityMonoMs = clock()
            registered = newCall
        }
        val early = earlyResult
        if (early != null) return early
        val call = registered ?: return SeparationResult.Failed(SeparationReasons.BACKEND_FAILED, "separator call was not queued")
        return try {
            pumpAndAwait(call)
        } catch (e: CancellationException) {
            platformLocked(lock) {
                pending.remove(call)
                if (activeCall === call && !call.deferred.isCompleted) {
                    call.deferred.complete(
                        SeparationResult.Cancelled(call.requestEpoch, SeparationReasons.CANCELLED, "caller cancelled"),
                    )
                }
                signalWakeLocked()
            }
            throw e
        }
    }

    private suspend fun pumpAndAwait(call: PendingCall): SeparationResult {
        while (true) {
            var toRun: PendingCall? = null
            var signal: CompletableDeferred<Unit>? = null
            val alreadyDone: Boolean = platformLocked(lock) {
                if (call.deferred.isCompleted) return@platformLocked true
                if (activeCall == null) {
                    val next = pending.minWithOrNull(
                        compareBy<PendingCall> { it.ahead }.thenBy { it.seq },
                    )
                    if (next != null) {
                        pending.remove(next)
                        next.started = true
                        activeCall = next
                        toRun = next
                    }
                }
                if (toRun == null) signal = wakeSignal
                false
            }
            if (alreadyDone) return call.deferred.await()
            val run = toRun
            if (run != null) {
                var result: SeparationResult? = null
                try {
                    result = withContext(Dispatchers.Default) { executeCall(run) }
                } catch (e: CancellationException) {
                    completeCall(run, SeparationResult.Cancelled(run.requestEpoch, SeparationReasons.CANCELLED, "caller cancelled"))
                    throw e
                } catch (t: Throwable) {
                    result = SeparationResult.Failed(
                        SeparationReasons.BACKEND_FAILED,
                        "separator failure: ${t.message ?: t::class.simpleName ?: "error"}",
                    )
                }
                if (result != null) completeCall(run, result)
                if (run === call && call.deferred.isCompleted) return call.deferred.await()
            } else {
                val waitOn = signal
                if (waitOn != null) {
                    // Wake on completion/cancellation of the active call. Cancelling this wait must
                    // not strand the pending call; the outer catch removes it.
                    waitOn.await()
                }
                if (call.deferred.isCompleted) return call.deferred.await()
            }
        }
    }

    private fun completeCall(call: PendingCall, result: SeparationResult) {
        platformLocked(lock) {
            if (activeCall === call) activeCall = null
            if (!call.deferred.isCompleted) call.deferred.complete(result)
            lastActivityMonoMs = clock()
            signalWakeLocked()
            if (activeCall == null && pending.isEmpty()) {
                val signal = idleSignal
                idleSignal = null
                signal?.complete(Unit)
            }
        }
    }

    /** Must be called while holding [lock]. */
    private fun signalWakeLocked() {
        synchronized(wakeLock) {
            val old = wakeSignal
            wakeSignal = CompletableDeferred()
            old.complete(Unit)
        }
    }

    private suspend fun executeCall(call: PendingCall): SeparationResult {
        val early = stateProblem(call)
        if (early != null) return early
        val buffers: WorkBuffers = platformLocked(lock) {
            if (closed) null else {
                val existing = work
                if (existing != null) {
                    existing
                } else {
                    WorkBuffers().also { work = it }
                }
            }
        } ?: return SeparationResult.Failed(SeparationReasons.SESSION_CLOSED, "separator session is released")
        val specIn = buffers.specIn
        val specOut = buffers.specOut
        val pcmOut = buffers.pcmOut
        specIn.fill(0f)
        val forwardOk = try {
            stft.forward(call.window, grid.windowFrames, specIn)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
        if (!forwardOk) return SeparationResult.Failed(WindowsSeparatorReasons.STFT_FAILED, "MDX STFT forward failed")
        if (!allFinite(specIn)) {
            return SeparationResult.Failed(WindowsSeparatorReasons.NON_FINITE_SPECTRUM, "STFT produced non-finite spectrum values")
        }
        stateProblem(call)?.let { return it }
        specOut.fill(0f)
        val runReport = try {
            session.run(
                inputs = mapOf(inputBufferName to specIn),
                outputs = mapOf(outputBufferName to specOut),
                epoch = null,
                deadlineMonoMs = call.deadlineMonoMs,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: MlException) {
            return when (e.code) {
                MlErrorCode.STALE_EPOCH -> SeparationResult.Cancelled(call.requestEpoch, SeparationReasons.STALE_EPOCH, e.message ?: "")
                MlErrorCode.CANCELLED -> SeparationResult.Cancelled(call.requestEpoch, SeparationReasons.CANCELLED, e.message ?: "")
                MlErrorCode.DEADLINE_EXCEEDED -> SeparationResult.Failed(WindowsSeparatorReasons.DEADLINE_EXCEEDED, e.message ?: "")
                MlErrorCode.SESSION_CLOSED -> SeparationResult.Failed(SeparationReasons.SESSION_CLOSED, e.message ?: "")
                else -> SeparationResult.Failed(SeparationReasons.BACKEND_FAILED, e.message ?: "ML run failed")
            }
        } catch (t: Throwable) {
            return SeparationResult.Failed(
                SeparationReasons.BACKEND_FAILED,
                "ML run failed: ${t.message ?: t::class.simpleName ?: "error"}",
            )
        }
        if (specOut.size != WindowsMdxGrid.SPEC_FLOATS) {
            return SeparationResult.Failed(SeparationReasons.INVALID_BUFFER, "ML output spectrum has unexpected size ${specOut.size}")
        }
        if (!allFinite(specOut)) {
            return SeparationResult.Failed(WindowsSeparatorReasons.NON_FINITE_SPECTRUM, "ML output spectrum contains non-finite values")
        }
        if (runReport.epoch < 0) {
            return SeparationResult.Failed(SeparationReasons.BACKEND_FAILED, "ML run reported an invalid epoch")
        }
        stateProblem(call)?.let { return it }
        pcmOut.fill(0)
        val inverseOk = try {
            stft.inverse(specOut, compensate, pcmOut, grid.stepFrames)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
        if (!inverseOk) return SeparationResult.Failed(WindowsSeparatorReasons.STFT_FAILED, "MDX iSTFT inverse failed")
        val expectedOut = SeparatorGrid.expectedOutputSamples(grid)
        if (pcmOut.size != expectedOut) {
            return SeparationResult.Failed(SeparationReasons.INVALID_BUFFER, "temporary PCM buffer size mismatch")
        }
        // Final atomic stale-output check + copy: advanceEpoch/cancel cannot interleave here.
        val result: SeparationResult = platformLocked(lock) {
            val problem = stateProblemLocked(call)
            if (problem != null) {
                problem
            } else {
                if (call.out.size != expectedOut) {
                    SeparationResult.Failed(SeparationReasons.INVALID_BUFFER, "output buffer size changed")
                } else {
                    System.arraycopy(pcmOut, 0, call.out, 0, expectedOut)
                    lastActivityMonoMs = clock()
                    val descriptor = descriptorFor(session.placement)
                    onPlacementChanged?.invoke(descriptor)
                    SeparationResult.Separated(call.requestEpoch, grid.stepFrames)
                }
            }
        }
        return result
    }

    private fun stateProblem(call: PendingCall): SeparationResult? =
        platformLocked(lock) { stateProblemLocked(call) }

    /** Must be called while holding [lock]. */
    private fun stateProblemLocked(call: PendingCall): SeparationResult? {
        if (closed) {
            return SeparationResult.Failed(SeparationReasons.SESSION_CLOSED, "separator session is released")
        }
        if (epochValue != call.requestEpoch) {
            return SeparationResult.Cancelled(
                call.requestEpoch,
                SeparationReasons.STALE_EPOCH,
                "epoch advanced from ${call.requestEpoch} to $epochValue",
            )
        }
        if (call.cancelToken != cancelCounter) {
            return SeparationResult.Cancelled(call.requestEpoch, SeparationReasons.CANCELLED, "separator call was cancelled")
        }
        val now = clock()
        if (call.deadlineMonoMs != null && now > call.deadlineMonoMs) {
            return SeparationResult.Failed(
                WindowsSeparatorReasons.DEADLINE_EXCEEDED,
                "separator deadline $call.deadlineMonoMs exceeded at $now",
            )
        }
        return null
    }

    private fun allFinite(data: FloatArray): Boolean {
        for (v in data) if (!v.isFinite()) return false
        return true
    }

    override fun advanceEpoch(newEpoch: Long) {
        val pendingToCancel = ArrayList<PendingCall>()
        platformLocked(lock) {
            if (closed) throw MlException(MlErrorCode.SESSION_CLOSED, "separator session is released")
            if (newEpoch <= epochValue) {
                throw MlException(MlErrorCode.INVALID_EPOCH, "new epoch $newEpoch must be greater than current epoch $epochValue")
            }
            epochValue = newEpoch
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val call = iterator.next()
                if (call.requestEpoch < newEpoch) {
                    iterator.remove()
                    pendingToCancel.add(call)
                }
            }
            lastActivityMonoMs = clock()
            signalWakeLocked()
        }
        for (call in pendingToCancel) {
            if (!call.deferred.isCompleted) {
                call.deferred.complete(
                    SeparationResult.Cancelled(call.requestEpoch, SeparationReasons.STALE_EPOCH, "epoch advanced to $newEpoch"),
                )
            }
        }
        if (newEpoch > session.epoch) {
            runCatching { session.advanceEpoch(newEpoch) }
        }
        // Active call notices epochValue in stateProblemLocked and is cancelled via ML session
        // advanceEpoch; nothing to join here.
    }

    override suspend fun cancel() {
        val pendingToCancel = ArrayList<PendingCall>()
        var signal: CompletableDeferred<Unit>? = null
        platformLocked(lock) {
            cancelCounter++
            pendingToCancel.addAll(pending)
            pending.clear()
            if (activeCall != null) {
                signal = idleSignal ?: CompletableDeferred<Unit>().also { idleSignal = it }
            }
            lastActivityMonoMs = clock()
            signalWakeLocked()
        }
        for (call in pendingToCancel) {
            if (!call.deferred.isCompleted) {
                call.deferred.complete(
                    SeparationResult.Cancelled(call.requestEpoch, SeparationReasons.CANCELLED, "separator session cancelled"),
                )
            }
        }
        runCatching { session.cancel() }
        signal?.await()
    }

    override suspend fun release() {
        val pendingToFail = ArrayList<PendingCall>()
        var signal: CompletableDeferred<Unit>? = null
        platformLocked(lock) {
            if (closed) return@platformLocked
            closed = true
            pendingToFail.addAll(pending)
            pending.clear()
            if (activeCall != null) {
                signal = idleSignal ?: CompletableDeferred<Unit>().also { idleSignal = it }
            }
            signalWakeLocked()
        }
        for (call in pendingToFail) {
            if (!call.deferred.isCompleted) {
                call.deferred.complete(
                    SeparationResult.Failed(SeparationReasons.SESSION_CLOSED, "separator session is released"),
                )
            }
        }
        signal?.await()
        ensureMlReleased()
    }

    /**
     * Idle unload (default 300s): cancels and releases the ML session when there is no active or
     * pending work. Returns true when this call performed the idle release. Safe to call
     * periodically from a host lifecycle tick or the optional watchdog scope.
     */
    suspend fun checkIdle(nowMonoMs: Long = clock()): Boolean {
        if (idleUnloadMs <= 0) return false
        val shouldRelease = platformLocked(lock) {
            if (closed || activeCall != null || pending.isNotEmpty()) return@platformLocked false
            if (nowMonoMs - lastActivityMonoMs < idleUnloadMs) return@platformLocked false
            closed = true
            signalWakeLocked()
            true
        }
        if (!shouldRelease) return false
        runCatching { session.cancel() }
        ensureMlReleased()
        return true
    }

    private suspend fun ensureMlReleased() {
        releaseMutex.withLock {
            var doRelease = false
            platformLocked(lock) {
                if (!mlReleased) {
                    mlReleased = true
                    doRelease = true
                    work = null
                }
            }
            if (doRelease) {
                watchdogJob?.cancel()
                runCatching { session.release() }
                runCatching { onReleased?.invoke() }
            }
        }
    }

    private fun descriptorFor(placement: PlacementReport): SeparatorDeviceDescriptor {
        val requested = placement.requested
        val label = when (requested.backend) {
            Backend.ORT_DML -> "GPU (DirectML)"
            Backend.ORT_CPU, Backend.ORT_XNNPACK, Backend.CPU -> "CPU (ONNX Runtime)"
            Backend.ORT_QNN_HTP, Backend.ORT_QNN_GPU -> "NPU (QNN)"
            Backend.ORT_NNAPI -> "NPU (NNAPI)"
            Backend.LITERT_GPU -> "GPU (LiteRT)"
            Backend.LITERT_CPU -> "CPU (LiteRT)"
            Backend.LITERT_NPU_MEDIATEK -> "NPU (LiteRT)"
            Backend.COREML_NEURAL_ENGINE -> "NPU (Core ML)"
            Backend.COREML_GPU -> "GPU (Core ML)"
            Backend.COREML_CPU -> "CPU (Core ML)"
            Backend.UNKNOWN -> "Unknown (${requested.accelerator})"
        }
        return SeparatorDeviceDescriptor(
            deviceId = requested.deviceId,
            label = label,
            accelerator = requested.accelerator,
            backend = requested.backend,
            placement = placement,
            slowMode = false,
        )
    }
}

/**
 * Provider over the wired [WindowsDirectMlBridge] and xcore MDX STFT/iSTFT. Loads a verified Focus
 * model on demand (explicit bridge/model injection; never downloads), returns
 * [WindowsSeparatorSession] instances, and implements dry-audio fallback on failures: the caller's
 * output buffer is left untouched and `separate` returns false.
 */
class WindowsSeparatorProvider(
    private val bridge: WindowsDirectMlBridge,
    private val model: VerifiedModel?,
    private val computeDevice: ComputeDevice,
    private val options: LoadOptions = LoadOptions(),
    private val stft: SeparatorStft = WindowsMdxNativeStft,
    private val clock: MonoClock = { Platform.monoMs() },
    private val idleUnloadMs: Long = 300_000L,
    private val maxPendingCalls: Int = 8,
    private val watchdogScope: CoroutineScope? = null,
    private val compensate: Float = WindowsMdxGrid.COMPENSATE,
) : SeparatorProvider {
    override val providerId: String = "windows-focus-worker"
    override val modelId: String = model?.modelId ?: "focus-mdx"
    override val grid: AudioSpec = AudioSpec.Mdx48k

    private val lock = Any()
    private var availability: Boolean = false
    private var activeSessions: Int = 0
    private var lastDevice: SeparatorDeviceDescriptor = SeparatorDeviceDescriptor(
        deviceId = computeDevice.id,
        label = labelFor(computeDevice),
        accelerator = computeDevice.accelerator,
        backend = computeDevice.backend,
        placement = null,
        slowMode = false,
    )

    override val device: SeparatorDeviceDescriptor
        get() = platformLocked(lock) { lastDevice }

    override val available: Boolean
        get() = platformLocked(lock) { availability }

    /** Re-probes the bridge adapter status and support; never claims availability from mere DLL presence. */
    suspend fun refreshAvailability(): Boolean {
        val configured = model
        if (configured == null) {
            platformLocked(lock) { availability = false }
            return false
        }
        val status = try {
            bridge.adapterStatus()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            platformLocked(lock) { availability = false }
            return false
        }
        val supported = bridge.supports(configured.descriptor, computeDevice) is RuntimeSupport.Supported
        val usable = status.ortAvailable && supported
        platformLocked(lock) { availability = usable }
        return usable
    }

    override suspend fun openSession(options: SeparatorOpenOptions): SeparatorSession {
        val configured = model ?: throw MlException(
            MlErrorCode.LOAD_FAILED,
            "no verified Focus model is configured for the Windows separator provider",
        )
        val ml = try {
            bridge.load(configured, computeDevice, this.options)
        } catch (e: CancellationException) {
            throw e
        } catch (e: MlException) {
            if (e.code == MlErrorCode.RUNTIME_UNAVAILABLE || e.code == MlErrorCode.INCOMPATIBLE_DEVICE ||
                e.code == MlErrorCode.NOT_SUPPORTED || e.code == MlErrorCode.RESOURCE_BUSY
            ) {
                platformLocked(lock) { availability = false }
            }
            throw e
        }
        platformLocked(lock) { activeSessions++ }
        val session = WindowsSeparatorSession(
            session = ml,
            stft = stft,
            clock = clock,
            grid = AudioSpec.Mdx48k,
            compensate = compensate,
            idleUnloadMs = idleUnloadMs,
            initialEpoch = options.initialEpoch,
            maxPendingCalls = maxPendingCalls,
            watchdogScope = watchdogScope,
            onPlacementChanged = { descriptor ->
                platformLocked(lock) { lastDevice = descriptor }
            },
            onReleased = {
                platformLocked(lock) {
                    if (activeSessions > 0) activeSessions--
                    if (activeSessions == 0) {
                        // Session-scoped placement evidence is revoked on unload; availability
                        // remains true if the bridge/model were last known loadable (a new session
                        // reloads on demand and re-proves placement).
                        lastDevice = SeparatorDeviceDescriptor(
                            deviceId = computeDevice.id,
                            label = labelFor(computeDevice),
                            accelerator = computeDevice.accelerator,
                            backend = computeDevice.backend,
                            placement = null,
                            slowMode = false,
                        )
                    }
                }
            },
        )
        platformLocked(lock) {
            availability = true
            lastDevice = session.device
        }
        return session
    }

    override suspend fun separate(window: ShortArray, out: ShortArray, ahead: () -> Long): Boolean {
        val session = try {
            openSession()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return false
        }
        return try {
            session.separate(window, out, ahead) is SeparationResult.Separated
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { session.release() }
        }
    }

    private fun labelFor(compute: ComputeDevice): String = when {
        compute.accelerator == Accelerator.GPU && compute.backend == Backend.ORT_DML -> "GPU (DirectML)"
        compute.accelerator == Accelerator.CPU -> "CPU (ONNX Runtime)"
        else -> "${compute.accelerator} (${compute.backend.displayName})"
    }
}
