package win.milmanart.xmusic.ml

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.platformLocked

/** Monotonic millisecond clock; injectable for deterministic tests. */
typealias MonoClock = () -> Long

/** Explicit runtime/session error codes (also used in [MlException.code]). */
enum class MlErrorCode {
    RUNTIME_UNAVAILABLE,
    NOT_SUPPORTED,
    INCOMPATIBLE_DEVICE,
    RESOURCE_BUSY,
    LOAD_FAILED,
    SESSION_CLOSED,
    INVALID_INPUT,
    INVALID_OUTPUT,
    DEADLINE_EXCEEDED,
    CANCELLED,
    STALE_EPOCH,
    INVALID_EPOCH,
    NON_FINITE_OUTPUT,
    RUN_FAILED,
}

/** Explicit ML runtime/session failure carrying a stable [code]. */
class MlException(val code: MlErrorCode, message: String, cause: Throwable? = null) :
    Exception("[${code.name}] $message", cause)

/** Result of [MlRuntime.probe]. Unavailable runtimes report [available] = false with [unavailableReason]. */
data class RuntimeProbe(
    val runtimeId: String,
    val runtimeVersion: String,
    val available: Boolean,
    val devices: List<ComputeDevice> = emptyList(),
    val detail: String = "",
    val unavailableReason: String = "",
)

/** Result of [MlRuntime.supports]. */
sealed interface RuntimeSupport {
    data class Supported(
        val backend: Backend,
        val accelerator: Accelerator,
        val warnings: List<String> = emptyList(),
    ) : RuntimeSupport

    data class Unsupported(val reasonCode: String, val message: String) : RuntimeSupport
}

/**
 * How strictly the requested accelerator must be honored.
 *
 * - [STRICT_ACCELERATOR]: CPU fallback disabled; only valid placement evidence can mark the run Verified.
 * - [HYBRID]: accelerator requested; runtime may silently place unsupported nodes on CPU (mixed placement must be reported as Mixed, never Verified without profiler evidence).
 * - [CPU_ONLY]: explicitly request CPU execution.
 */
enum class ExecutionMode { STRICT_ACCELERATOR, HYBRID, CPU_ONLY }

/**
 * Options for [MlRuntime.load]. Requested placement is derived from [device] plus these options and
 * kept separate from actual placement in [PlacementReport].
 */
data class LoadOptions(
    /** Override the device's declared backend (e.g. force XNNPACK on an ORT device). */
    val backend: Backend? = null,
    val executionMode: ExecutionMode = ExecutionMode.HYBRID,
    /** Serialize concurrent [MlSession.run] calls (required by single-context backends like LiteRT GPU/QNN). */
    val serializedAccess: Boolean = true,
    val threadCount: Int? = null,
    /** If true, outputs containing NaN/Inf fail the run with [MlErrorCode.NON_FINITE_OUTPUT]. */
    val validateFiniteOutputs: Boolean = false,
    val metadata: Map<String, String> = emptyMap(),
) {
    /** Computes the requested placement for [device]; never represents actual placement. */
    fun requestedPlacement(device: ComputeDevice): RequestedPlacement {
        val chosenBackend = backend ?: device.backend
        val accelerator = when (executionMode) {
            ExecutionMode.CPU_ONLY -> Accelerator.CPU
            ExecutionMode.STRICT_ACCELERATOR, ExecutionMode.HYBRID ->
                if (backend != null) chosenBackend.accelerator else device.accelerator
        }
        return RequestedPlacement(
            deviceId = device.id,
            accelerator = accelerator,
            backend = chosenBackend,
            provider = chosenBackend.provider,
            strict = executionMode == ExecutionMode.STRICT_ACCELERATOR && accelerator != Accelerator.CPU,
        )
    }
}

/** Direction of a reusable tensor buffer. */
enum class TensorDirection { INPUT, OUTPUT }

/** Lifetime hint for reusable buffers: per inference call, per stream epoch, or per session. */
enum class BufferLifetime { PER_CALL, PER_EPOCH, PER_SESSION }

/**
 * Metadata of one reusable tensor buffer exposed by a session: name, direction, dtype, shape,
 * layout, capacity in elements ([capacityElements] is null for dynamic `-1` shapes) and lifetime.
 */
data class BufferSpec(
    val name: String,
    val direction: TensorDirection,
    val dtype: DataType,
    val shape: List<Int>,
    val layout: TensorLayout,
    val capacityElements: Int?,
    val lifetime: BufferLifetime,
)

/** Report of one completed [MlSession.run] call (monotonic milliseconds). */
data class RunReport(
    val modelId: String,
    val modelVersion: String,
    val epoch: Long,
    val startedMonoMs: Long,
    val finishedMonoMs: Long,
) {
    val elapsedMs: Long get() = finishedMonoMs - startedMonoMs
}

/**
 * A loaded, single-model inference session owning native resources.
 *
 * Concurrency and lifecycle contract:
 * - [run] validates inputs/outputs against the model I/O spec, checks [epoch]/[MlSession.deadlineMonoMs]
 *   before work, and respects the session's serialized-access policy.
 * - Passing an [epoch] different from [epoch] throws [MlErrorCode.STALE_EPOCH] without touching outputs.
 * - [advanceEpoch] increments the stream epoch (e.g. on seek) and cancels in-flight runs started in
 *   older epochs; those runs fail with [MlErrorCode.STALE_EPOCH] and must not be retried as new work.
 * - [cancel] cancels in-flight runs (they fail with [MlErrorCode.CANCELLED]) and waits for them to
 *   unwind; the session remains usable for a later epoch.
 * - [release] stops accepting new runs immediately, waits for active runs to finish normally, then
 *   frees resources. It is idempotent; any later [run] throws [MlErrorCode.SESSION_CLOSED].
 * - A backend may reject a second concurrent session on the same exclusive resource with
 *   [MlErrorCode.RESOURCE_BUSY] in [MlRuntime.load].
 */
interface MlSession {
    val modelId: String
    val modelVersion: String

    /** Requested placement used when loading this session. */
    val requested: RequestedPlacement

    /** Latest placement report (assessment may be Unknown if no strong evidence exists). */
    val placement: PlacementReport

    /** Reusable buffer metadata (inputs/outputs and internal buffers), with type/shape/capacity/lifetime. */
    val buffers: List<BufferSpec>

    /** Current stream epoch. */
    val epoch: Long

    /** Number of runs currently executing. */
    val activeRuns: Int

    /** True after [release] finished (or began and completed). */
    val isClosed: Boolean

    /** True while [release] is waiting for active runs to finish. */
    val isReleasing: Boolean

    /**
     * Runs one inference, writing results into reusable [outputs] arrays keyed by tensor name.
     *
     * @param epoch when non-null must equal the current [epoch], otherwise [MlErrorCode.STALE_EPOCH].
     * @param deadlineMonoMs absolute deadline on the runtime's [MonoClock]; exceeding it throws
     *   [MlErrorCode.DEADLINE_EXCEEDED] (before work or after the run completes).
     * @throws MlException on closed session, stale epoch, deadline, invalid I/O, cancellation or backend failure.
     */
    suspend fun run(
        inputs: Map<String, FloatArray>,
        outputs: Map<String, FloatArray>,
        epoch: Long? = null,
        deadlineMonoMs: Long? = null,
    ): RunReport

    /**
     * Advances the stream epoch. Must be strictly greater than the current epoch, otherwise
     * [MlErrorCode.INVALID_EPOCH] is thrown. In-flight runs of older epochs are cancelled and fail
     * with [MlErrorCode.STALE_EPOCH]. Pending (queued, not yet started) runs of older epochs fail
     * the same way when they reach the front of the queue.
     */
    fun advanceEpoch(newEpoch: Long = epoch + 1)

    /** Cancels in-flight runs and waits until they finish unwinding; the session stays usable. */
    suspend fun cancel()

    /** Rejects new runs, waits for active runs to complete, then releases resources. Idempotent. */
    suspend fun release()
}

/**
 * Runtime adapter contract (ONNX Runtime / LiteRT / Core ML / CPU fake).
 *
 * Implementations live in platform source sets or adapter modules; `:ml` itself contains no native
 * runtime dependency. [load] receives a [VerifiedModel] from [MlModelRegistry] and must re-check
 * compatibility before creating native resources.
 */
interface MlRuntime {
    val id: String
    val version: String

    /** Probes runtime availability and devices; never throws for an unavailable runtime. */
    suspend fun probe(): RuntimeProbe

    /** Pure support check for a model descriptor on a device (no I/O). */
    fun supports(model: ModelDescriptor, device: ComputeDevice): RuntimeSupport

    /**
     * Loads a verified model on [device]. May throw [MlException] with [MlErrorCode.RUNTIME_UNAVAILABLE],
     * [MlErrorCode.INCOMPATIBLE_DEVICE], [MlErrorCode.NOT_SUPPORTED], [MlErrorCode.RESOURCE_BUSY] or
     * [MlErrorCode.LOAD_FAILED].
     */
    suspend fun load(model: VerifiedModel, device: ComputeDevice, options: LoadOptions = LoadOptions()): MlSession
}

/**
 * Exclusive lease table for accelerator resources (e.g. one NPU context / one DirectML device).
 * Fake runtimes and platform adapters can use it to reject a second concurrent session with
 * [MlErrorCode.RESOURCE_BUSY] until the first one is released.
 */
class ResourceSessionGate {
    private val lock = Any()
    private val held = LinkedHashSet<String>()

    /** Acquires [key]; returns false if already held. */
    fun tryAcquire(key: String): Boolean = platformLocked(lock) { held.add(key) }

    fun release(key: String) {
        platformLocked(lock) { held.remove(key); Unit }
    }

    fun isHeld(key: String): Boolean = platformLocked(lock) { key in held }

    fun heldKeys(): Set<String> = platformLocked(lock) { held.toSet() }
}

/** Context passed to [FakeMlRuntime.runHook]; lets tests simulate slow work, failures and clock jumps. */
class FakeRunContext internal constructor(
    val session: MlSession,
    val callIndex: Int,
    val inputs: Map<String, FloatArray>,
    val outputs: Map<String, FloatArray>,
    val epoch: Long,
    val deadlineMonoMs: Long?,
    val runtime: FakeMlRuntime,
)

/**
 * Deterministic in-memory [MlRuntime] for tests and contract fakes (no native libraries).
 *
 * Defaults are honest: a successful load reports only [PlacementEvidenceKind.LOAD_SUCCEEDED], which
 * [PlacementReport.assess] classifies as [PlacementStatus.Unknown] for NPU/GPU requests. Tests that
 * want to simulate verified placement supply [placementProvider] with profiler/strict evidence.
 *
 * Hooks:
 * - [available]/[unavailableReason]: probe/load availability;
 * - [loadFailure]: throw a specific [MlException] from [load];
 * - [singleSessionPerDevice]: enforce [ResourceSessionGate] per device/accelerator/provider;
 * - [placementProvider]: custom placement evidence assessment;
 * - [runFailure]: throw a specific [MlException] inside every run;
 * - [runHook]: suspendable hook (simulate slow work, await gates, advance a test clock var);
 * - [outputGenerator]: custom output fill; default copies the first input into every output.
 */
class FakeMlRuntime(
    override val id: String = "fake-runtime",
    override val version: String = "1.0.0",
    val probeDevices: List<ComputeDevice> = listOf(defaultFakeDevice()),
    clock: MonoClock = { Platform.monoMs() },
    singleSessionPerDevice: Boolean = false,
) : MlRuntime {
    var clock: MonoClock = clock
    var available: Boolean = true
    var probeDetail: String = "fake runtime"
    var unavailableReason: String = ""
    var loadFailure: MlException? = null
    var singleSessionPerDevice: Boolean = singleSessionPerDevice
    var placementProvider: ((VerifiedModel, ComputeDevice, LoadOptions) -> PlacementReport)? = null
    var runFailure: MlException? = null
    var runHook: (suspend (FakeRunContext) -> Unit)? = null
    var outputGenerator: ((Map<String, FloatArray>, Map<String, FloatArray>) -> Unit)? = null

    private val lock = Any()
    private val gate = ResourceSessionGate()
    private var loadCounter = 0
    private var callCounter = 0

    /** Number of [load] calls (including rejected ones). */
    val loadCount: Int get() = platformLocked(lock) { loadCounter }

    /** Number of runs started (call index source for [FakeRunContext.callIndex]). */
    val runCount: Int get() = platformLocked(lock) { callCounter }

    /** Resources currently held by open exclusive sessions. */
    fun heldResources(): Set<String> = gate.heldKeys()

    override suspend fun probe(): RuntimeProbe = RuntimeProbe(
        runtimeId = id,
        runtimeVersion = version,
        available = available,
        devices = if (available) probeDevices else emptyList(),
        detail = probeDetail,
        unavailableReason = if (available) "" else unavailableReason,
    )

    override fun supports(model: ModelDescriptor, device: ComputeDevice): RuntimeSupport {
        if (!available) {
            return RuntimeSupport.Unsupported("runtime_unavailable", "runtime $id is unavailable${if (unavailableReason.isNotBlank()) ": $unavailableReason" else ""}")
        }
        val compat = MlCompatibility.check(model, device)
        if (!compat.compatible) return RuntimeSupport.Unsupported("incompatible", compat.summary())
        return RuntimeSupport.Supported(device.backend, device.accelerator)
    }

    override suspend fun load(model: VerifiedModel, device: ComputeDevice, options: LoadOptions): MlSession {
        platformLocked(lock) { loadCounter++ }
        if (!available) {
            throw MlException(
                MlErrorCode.RUNTIME_UNAVAILABLE,
                "runtime $id is unavailable${if (unavailableReason.isNotBlank()) ": $unavailableReason" else ""}",
            )
        }
        loadFailure?.let { throw it }
        val compat = MlCompatibility.check(model.descriptor, device)
        if (!compat.compatible) throw MlException(MlErrorCode.INCOMPATIBLE_DEVICE, compat.summary())
        val support = supports(model.descriptor, device)
        if (support is RuntimeSupport.Unsupported) throw MlException(MlErrorCode.NOT_SUPPORTED, support.message)
        val requested = options.requestedPlacement(device)
        val key = "${device.id}|${requested.accelerator.name}|${requested.provider}"
        if (singleSessionPerDevice && !gate.tryAcquire(key)) {
            throw MlException(MlErrorCode.RESOURCE_BUSY, "device resource '$key' is already held by another session")
        }
        val placement = try {
            placementProvider?.invoke(model, device, options) ?: PlacementReport.assess(
                requested = requested,
                actual = ActualPlacement(),
                evidence = listOf(PlacementEvidence(PlacementEvidenceKind.LOAD_SUCCEEDED, "fake runtime loaded session")),
            )
        } catch (t: Throwable) {
            if (singleSessionPerDevice) gate.release(key)
            throw t
        }
        return FakeMlSession(
            runtime = this,
            model = model,
            device = device,
            options = options,
            requested = requested,
            placement = placement,
            resourceKey = if (singleSessionPerDevice) key else null,
        )
    }

    internal fun nextCallIndex(): Int = platformLocked(lock) { callCounter++ }

    internal fun releaseResource(key: String?) {
        if (key != null) gate.release(key)
    }

    companion object {
        /** Default fake CPU device (Windows x86_64, ORT XNNPACK, FP32/FP16, ONNX/TFLITE). */
        fun defaultFakeDevice(id: String = "fake:cpu:0"): ComputeDevice = ComputeDevice(
            id = id,
            vendor = "Fake",
            arch = "x86_64",
            os = "windows-11",
            driverVersion = "1.0.0",
            runtimeVersion = "1.0.0",
            supportedPrecisions = setOf(Precision.FP32, Precision.FP16),
            supportedFormats = setOf(ModelFormat.ONNX, ModelFormat.TFLITE),
            backend = Backend.ORT_XNNPACK,
            accelerator = Accelerator.CPU,
            memoryLimitBytes = 2L * 1024 * 1024 * 1024,
            fingerprint = "fake-device-1",
        )
    }
}

/** Session produced by [FakeMlRuntime]; implements epoch/cancel/serialization/release semantics deterministically. */
class FakeMlSession internal constructor(
    private val runtime: FakeMlRuntime,
    private val model: VerifiedModel,
    private val device: ComputeDevice,
    private val options: LoadOptions,
    override val requested: RequestedPlacement,
    override val placement: PlacementReport,
    private val resourceKey: String?,
) : MlSession {
    override val modelId: String = model.modelId
    override val modelVersion: String = model.version
    override val buffers: List<BufferSpec> = buildBuffers(model.descriptor.io)

    private class ActiveRun(var epoch: Long, val deadlineMonoMs: Long?) {
        var job: Job? = null
        var abortCode: MlErrorCode? = null
    }

    private val lock = Any()
    private var epochValue = 0L
    private var closed = false
    private var releasing = false
    private var activeCount = 0
    private var idleSignal: CompletableDeferred<Unit>? = null
    private val runs = ArrayList<ActiveRun>()
    private val serialMutex = Mutex()

    override val epoch: Long get() = platformLocked(lock) { epochValue }
    override val activeRuns: Int get() = platformLocked(lock) { activeCount }
    override val isClosed: Boolean get() = platformLocked(lock) { closed }
    override val isReleasing: Boolean get() = platformLocked(lock) { releasing }

    override suspend fun run(
        inputs: Map<String, FloatArray>,
        outputs: Map<String, FloatArray>,
        epoch: Long?,
        deadlineMonoMs: Long?,
    ): RunReport {
        platformLocked(lock) {
            if (closed || releasing) throw MlException(MlErrorCode.SESSION_CLOSED, "session $modelId@$modelVersion is closed")
        }
        validateIo(inputs, outputs)
        return if (options.serializedAccess) {
            serialMutex.withLock { executeRun(inputs, outputs, epoch, deadlineMonoMs) }
        } else {
            executeRun(inputs, outputs, epoch, deadlineMonoMs)
        }
    }

    override fun advanceEpoch(newEpoch: Long) {
        platformLocked(lock) {
            if (closed) throw MlException(MlErrorCode.SESSION_CLOSED, "session $modelId@$modelVersion is closed")
            if (newEpoch <= epochValue) {
                throw MlException(MlErrorCode.INVALID_EPOCH, "new epoch $newEpoch must be greater than current epoch $epochValue")
            }
            epochValue = newEpoch
            for (r in runs) {
                if (r.epoch < newEpoch && r.abortCode == null) {
                    r.abortCode = MlErrorCode.STALE_EPOCH
                    r.job?.cancel()
                }
            }
        }
    }

    override suspend fun cancel() {
        val signal: CompletableDeferred<Unit>? = platformLocked(lock) {
            for (r in runs) {
                if (r.abortCode == null) {
                    r.abortCode = MlErrorCode.CANCELLED
                    r.job?.cancel()
                }
            }
            if (activeCount == 0) null else (idleSignal ?: CompletableDeferred<Unit>().also { idleSignal = it })
        }
        signal?.await()
    }

    override suspend fun release() {
        var alreadyReleased = false
        var signal: CompletableDeferred<Unit>? = null
        platformLocked(lock) {
            if (closed) {
                alreadyReleased = true
                return@platformLocked
            }
            releasing = true
            signal = if (activeCount == 0) null else (idleSignal ?: CompletableDeferred<Unit>().also { idleSignal = it })
        }
        if (alreadyReleased) return
        signal?.await()
        var doRelease = false
        platformLocked(lock) {
            if (!closed) {
                closed = true
                releasing = false
                doRelease = true
            }
        }
        if (doRelease) runtime.releaseResource(resourceKey)
    }

    private suspend fun executeRun(
        inputs: Map<String, FloatArray>,
        outputs: Map<String, FloatArray>,
        requestedEpoch: Long?,
        deadlineMonoMs: Long?,
    ): RunReport {
        val activeRun = ActiveRun(0L, deadlineMonoMs)
        var startedAt = 0L
        platformLocked(lock) {
            if (closed || releasing) throw MlException(MlErrorCode.SESSION_CLOSED, "session $modelId@$modelVersion is closed")
            val current = epochValue
            if (requestedEpoch != null && requestedEpoch != current) {
                throw MlException(MlErrorCode.STALE_EPOCH, "run requested for epoch $requestedEpoch, current epoch is $current")
            }
            val now = runtime.clock()
            if (deadlineMonoMs != null && now >= deadlineMonoMs) {
                throw MlException(MlErrorCode.DEADLINE_EXCEEDED, "deadline $deadlineMonoMs already passed at $now")
            }
            activeRun.epoch = current
            startedAt = now
            runs.add(activeRun)
            activeCount++
        }
        try {
            coroutineScope {
                val job = launch {
                    runtime.runFailure?.let { throw it }
                    val callIndex = runtime.nextCallIndex()
                    val ctx = FakeRunContext(
                        session = this@FakeMlSession,
                        callIndex = callIndex,
                        inputs = inputs,
                        outputs = outputs,
                        epoch = activeRun.epoch,
                        deadlineMonoMs = deadlineMonoMs,
                        runtime = runtime,
                    )
                    runtime.runHook?.invoke(ctx)
                    val generator = runtime.outputGenerator
                    if (generator != null) generator(inputs, outputs) else defaultOutput(inputs, outputs)
                }
                val cancelNow = platformLocked(lock) {
                    activeRun.job = job
                    if (activeRun.abortCode != null) {
                        true
                    } else if (epochValue != activeRun.epoch) {
                        activeRun.abortCode = MlErrorCode.STALE_EPOCH
                        true
                    } else {
                        false
                    }
                }
                if (cancelNow) job.cancel()
                job.join()
            }
            val abort = platformLocked(lock) { activeRun.abortCode }
            if (abort != null) {
                throw MlException(abort, abortMessage(abort, activeRun.epoch))
            }
            val currentEpoch = platformLocked(lock) { epochValue }
            if (currentEpoch != activeRun.epoch) {
                throw MlException(MlErrorCode.STALE_EPOCH, "epoch advanced from ${activeRun.epoch} to $currentEpoch during run")
            }
            val now = runtime.clock()
            if (deadlineMonoMs != null && now > deadlineMonoMs) {
                throw MlException(MlErrorCode.DEADLINE_EXCEEDED, "run finished at $now after deadline $deadlineMonoMs")
            }
            if (options.validateFiniteOutputs) validateFiniteOutputs(outputs)
            return RunReport(
                modelId = modelId,
                modelVersion = modelVersion,
                epoch = activeRun.epoch,
                startedMonoMs = startedAt,
                finishedMonoMs = now,
            )
        } catch (e: MlException) {
            throw e
        } catch (e: CancellationException) {
            val abort = platformLocked(lock) { activeRun.abortCode }
            if (abort != null) throw MlException(abort, abortMessage(abort, activeRun.epoch))
            throw e
        } catch (t: Throwable) {
            throw MlException(MlErrorCode.RUN_FAILED, "run failed: ${t.message ?: t::class.simpleName}", t)
        } finally {
            platformLocked(lock) {
                runs.remove(activeRun)
                activeCount--
                if (activeCount == 0) {
                    val signal = idleSignal
                    idleSignal = null
                    signal?.complete(Unit)
                }
            }
        }
    }

    private fun abortMessage(code: MlErrorCode, epoch: Long): String = when (code) {
        MlErrorCode.STALE_EPOCH -> "run from epoch $epoch was cancelled because the stream epoch advanced"
        MlErrorCode.CANCELLED -> "run from epoch $epoch was cancelled"
        else -> "run from epoch $epoch aborted with $code"
    }

    private fun validateIo(inputs: Map<String, FloatArray>, outputs: Map<String, FloatArray>) {
        val io = model.descriptor.io
        for (spec in io.inputs) {
            val data = inputs[spec.name] ?: throw MlException(MlErrorCode.INVALID_INPUT, "missing input tensor '${spec.name}'")
            checkTensor(spec, data, MlErrorCode.INVALID_INPUT, "input")
        }
        for (spec in io.outputs) {
            val data = outputs[spec.name] ?: throw MlException(MlErrorCode.INVALID_OUTPUT, "missing output tensor '${spec.name}'")
            checkTensor(spec, data, MlErrorCode.INVALID_OUTPUT, "output")
        }
        val inputNames = io.inputs.map { it.name }.toSet()
        val extraInput = inputs.keys.firstOrNull { it !in inputNames }
        if (extraInput != null) throw MlException(MlErrorCode.INVALID_INPUT, "unknown input tensor '$extraInput'")
        val outputNames = io.outputs.map { it.name }.toSet()
        val extraOutput = outputs.keys.firstOrNull { it !in outputNames }
        if (extraOutput != null) throw MlException(MlErrorCode.INVALID_OUTPUT, "unknown output tensor '$extraOutput'")
    }

    private fun checkTensor(spec: TensorSpec, data: FloatArray, code: MlErrorCode, label: String) {
        if (spec.dtype != DataType.FLOAT32) {
            throw MlException(code, "$label '${spec.name}' expects ${spec.dtype}, fake runtime buffers are FLOAT32")
        }
        val expected = spec.elementCountOrNull()
        if (expected != null) {
            if (data.size != expected) {
                throw MlException(code, "$label '${spec.name}' expected $expected floats for shape ${spec.shape}, got ${data.size}")
            }
        } else if (data.isEmpty()) {
            throw MlException(code, "$label '${spec.name}' has dynamic shape ${spec.shape} but the buffer is empty")
        }
    }

    private fun validateFiniteOutputs(outputs: Map<String, FloatArray>) {
        for ((name, data) in outputs) {
            for (v in data) {
                if (!v.isFinite()) {
                    throw MlException(MlErrorCode.NON_FINITE_OUTPUT, "output '$name' contains non-finite value $v")
                }
            }
        }
    }

    private fun defaultOutput(inputs: Map<String, FloatArray>, outputs: Map<String, FloatArray>) {
        val source = inputs.values.firstOrNull() ?: FloatArray(0)
        for (out in outputs.values) {
            for (i in out.indices) out[i] = if (i < source.size) source[i] else 0f
        }
    }

    companion object {
        private fun buildBuffers(io: IoSpec): List<BufferSpec> {
            val result = ArrayList<BufferSpec>(io.inputs.size + io.outputs.size)
            for (spec in io.inputs) {
                result.add(
                    BufferSpec(
                        name = spec.name,
                        direction = TensorDirection.INPUT,
                        dtype = spec.dtype,
                        shape = spec.shape,
                        layout = spec.layout,
                        capacityElements = spec.elementCountOrNull(),
                        lifetime = BufferLifetime.PER_CALL,
                    )
                )
            }
            for (spec in io.outputs) {
                result.add(
                    BufferSpec(
                        name = spec.name,
                        direction = TensorDirection.OUTPUT,
                        dtype = spec.dtype,
                        shape = spec.shape,
                        layout = spec.layout,
                        capacityElements = spec.elementCountOrNull(),
                        lifetime = BufferLifetime.PER_CALL,
                    )
                )
            }
            return result
        }
    }
}
