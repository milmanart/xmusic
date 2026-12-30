package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.ClusterInfo
import win.milmanart.xmusic.audio.TrackInfo
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.ml.Accelerator
import win.milmanart.xmusic.ml.ActualPlacement
import win.milmanart.xmusic.ml.AudioSpec
import win.milmanart.xmusic.ml.Backend
import win.milmanart.xmusic.ml.BufferLifetime
import win.milmanart.xmusic.ml.BufferSpec
import win.milmanart.xmusic.ml.ComputeDevice
import win.milmanart.xmusic.ml.DataType
import win.milmanart.xmusic.ml.DesktopFocusModelCatalog
import win.milmanart.xmusic.ml.DirectMlAdapterStatus
import win.milmanart.xmusic.ml.FOCUS_WORKER_MODEL_SCHEMA
import win.milmanart.xmusic.ml.FocusModelInstallOutcome
import win.milmanart.xmusic.ml.FocusModelPack
import win.milmanart.xmusic.ml.IoSpec
import win.milmanart.xmusic.ml.LoadOptions
import win.milmanart.xmusic.ml.MapArtifactSource
import win.milmanart.xmusic.ml.MlErrorCode
import win.milmanart.xmusic.ml.MlException
import win.milmanart.xmusic.ml.MlSession
import win.milmanart.xmusic.ml.ModelDescriptor
import win.milmanart.xmusic.ml.ModelFormat
import win.milmanart.xmusic.ml.ModelManifest
import win.milmanart.xmusic.ml.ModelTask
import win.milmanart.xmusic.ml.PlacementEvidence
import win.milmanart.xmusic.ml.PlacementEvidenceKind
import win.milmanart.xmusic.ml.PlacementReport
import win.milmanart.xmusic.ml.Precision
import win.milmanart.xmusic.ml.ProviderAssignment
import win.milmanart.xmusic.ml.RequestedPlacement
import win.milmanart.xmusic.ml.RunReport
import win.milmanart.xmusic.ml.RuntimeProbe
import win.milmanart.xmusic.ml.RuntimeSupport
import win.milmanart.xmusic.ml.SeparatorStft
import win.milmanart.xmusic.ml.Sha256
import win.milmanart.xmusic.ml.TensorDirection
import win.milmanart.xmusic.ml.TensorLayout
import win.milmanart.xmusic.ml.TensorSpec
import win.milmanart.xmusic.ml.VerifiedModel
import win.milmanart.xmusic.ml.WindowsDirectMlBridge
import win.milmanart.xmusic.ml.WindowsMdxGrid
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.Volatile

internal class FocusTestPrefs(initial: Map<String, String> = emptyMap()) : Prefs {
    private val values = LinkedHashMap(initial)
    @Synchronized override fun get(key: String): String? = values[key]
    @Synchronized override fun put(key: String, value: String?) {
        if (value == null) values.remove(key) else values[key] = value
    }
    @Synchronized fun snapshot(): Map<String, String> = LinkedHashMap(values)
}

internal fun focusCpuDevice(): ComputeDevice = ComputeDevice(
    id = "test:cpu:0",
    vendor = "Test",
    arch = "x86_64",
    os = "windows-11",
    driverVersion = "1.0.0",
    runtimeVersion = "1.0.0",
    supportedPrecisions = setOf(Precision.FP32, Precision.FP16),
    supportedFormats = setOf(ModelFormat.ONNX),
    backend = Backend.ORT_CPU,
    accelerator = Accelerator.CPU,
    memoryLimitBytes = 2L * 1024 * 1024 * 1024,
    fingerprint = "fp-cpu",
)

internal fun focusGpuDevice(): ComputeDevice = ComputeDevice(
    id = "test:gpu:0",
    vendor = "Test",
    arch = "x86_64",
    os = "windows-11",
    driverVersion = "1.0.0",
    runtimeVersion = "1.0.0",
    supportedPrecisions = setOf(Precision.FP32, Precision.FP16),
    supportedFormats = setOf(ModelFormat.ONNX),
    backend = Backend.ORT_DML,
    accelerator = Accelerator.GPU,
    memoryLimitBytes = 4L * 1024 * 1024 * 1024,
    fingerprint = "fp-gpu",
)

internal fun focusDescriptor(bytes: ByteArray = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)): ModelDescriptor {
    val spec = listOf(1, 4, 2560, 256)
    return ModelDescriptor(
        id = "focus-mdx",
        version = "1.0.0",
        task = ModelTask.VOCAL_SEPARATION,
        format = ModelFormat.ONNX,
        precision = Precision.FP32,
        sizeBytes = bytes.size.toLong(),
        sha256 = Sha256.hex(bytes),
        allowedAccelerators = setOf(Accelerator.CPU, Accelerator.GPU),
        io = IoSpec(
            inputs = listOf(TensorSpec("input", DataType.FLOAT32, spec, TensorLayout.NCHW)),
            outputs = listOf(TensorSpec("output", DataType.FLOAT32, spec, TensorLayout.NCHW)),
        ),
        preprocessingVersion = "prep-1",
        audio = AudioSpec.Mdx48k,
        metadata = mapOf("modelSchema" to FOCUS_WORKER_MODEL_SCHEMA),
    )
}

internal fun installFocusModel(root: Path, device: ComputeDevice = focusCpuDevice()): DesktopFocusModelCatalog {
    val bytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
    val descriptor = focusDescriptor(bytes)
    val catalog = DesktopFocusModelCatalog(
        packs = listOf(FocusModelPack("focus-pack", "1.0.0", ModelManifest(models = listOf(descriptor)))),
        storeRoot = root,
    )
    val result = runBlocking {
        catalog.install(
            descriptor.id,
            descriptor.version,
            device,
            consent = true,
            source = MapArtifactSource(mapOf(ModelFormat.ONNX.defaultFileName to bytes)),
        )
    }
    check(result is FocusModelInstallOutcome.Installed) { "test model install failed: $result" }
    return catalog
}

internal fun focusVerifiedPlacement(requested: RequestedPlacement): PlacementReport {
    val gpu = requested.accelerator == Accelerator.GPU
    return PlacementReport.assess(
        requested = requested,
        actual = ActualPlacement(
            listOf(
                ProviderAssignment(
                    provider = if (gpu) "DmlExecutionProvider" else "CPUExecutionProvider",
                    accelerator = if (gpu) Accelerator.GPU else Accelerator.CPU,
                    nodeCount = 12,
                ),
            ),
        ),
        evidence = listOf(
            PlacementEvidence(
                if (gpu) PlacementEvidenceKind.PROFILER_NODE_ASSIGNMENT else PlacementEvidenceKind.LOAD_SUCCEEDED,
                "test placement",
            ),
        ),
    )
}

internal class FakeFocusStft : SeparatorStft {
    var forwardCalls = 0
    var inverseCalls = 0

    override fun forward(pcm48: ShortArray, frames: Int, specOut: FloatArray): Boolean {
        forwardCalls++
        specOut[0] = pcm48[0].toFloat()
        specOut[1] = pcm48[1].toFloat()
        return true
    }

    override fun inverse(specIn: FloatArray, compensate: Float, pcm48Out: ShortArray, framesOut: Int): Boolean {
        inverseCalls++
        pcm48Out[0] = specIn[0].toInt().toShort()
        pcm48Out[1] = specIn[1].toInt().toShort()
        return true
    }
}

internal class FakeFocusMlSession(
    override val requested: RequestedPlacement,
    private val verifyPlacement: Boolean = true,
    private val failRun: () -> Boolean = { false },
    private val onRun: (() -> Unit)? = null,
) : MlSession {
    override val modelId: String = "focus-mdx"
    override val modelVersion: String = "1.0.0"

    @Volatile override var placement: PlacementReport = PlacementReport.assess(
        requested,
        ActualPlacement(),
        listOf(PlacementEvidence(PlacementEvidenceKind.NONE)),
    )

    override val buffers: List<BufferSpec> = listOf(
        BufferSpec(
            name = "input",
            direction = TensorDirection.INPUT,
            dtype = DataType.FLOAT32,
            shape = listOf(1, 4, 2560, 256),
            layout = TensorLayout.NCHW,
            capacityElements = WindowsMdxGrid.SPEC_FLOATS,
            lifetime = BufferLifetime.PER_CALL,
        ),
        BufferSpec(
            name = "output",
            direction = TensorDirection.OUTPUT,
            dtype = DataType.FLOAT32,
            shape = listOf(1, 4, 2560, 256),
            layout = TensorLayout.NCHW,
            capacityElements = WindowsMdxGrid.SPEC_FLOATS,
            lifetime = BufferLifetime.PER_CALL,
        ),
    )

    @Volatile private var epochValue = 0L
    @Volatile private var closed = false
    @Volatile private var running = 0

    override val epoch: Long get() = epochValue
    override val activeRuns: Int get() = running
    override val isClosed: Boolean get() = closed
    override val isReleasing: Boolean get() = false

    override suspend fun run(
        inputs: Map<String, FloatArray>,
        outputs: Map<String, FloatArray>,
        epoch: Long?,
        deadlineMonoMs: Long?,
    ): RunReport {
        if (closed) throw MlException(MlErrorCode.SESSION_CLOSED, "closed")
        if (epoch != null && epoch != epochValue) throw MlException(MlErrorCode.STALE_EPOCH, "stale epoch")
        running++
        try {
            if (failRun()) throw MlException(MlErrorCode.RUN_FAILED, "fake focus window failure")
            onRun?.invoke()
            val src = inputs["input"] ?: throw MlException(MlErrorCode.INVALID_INPUT, "missing input")
            val dst = outputs["output"] ?: throw MlException(MlErrorCode.INVALID_OUTPUT, "missing output")
            dst[0] = src[0]
            dst[1] = src[1]
            if (verifyPlacement) placement = focusVerifiedPlacement(requested)
            return RunReport(modelId, modelVersion, epochValue, 0L, 1L)
        } finally {
            running--
        }
    }

    override fun advanceEpoch(newEpoch: Long) {
        if (closed) throw MlException(MlErrorCode.SESSION_CLOSED, "closed")
        if (newEpoch <= epochValue) throw MlException(MlErrorCode.INVALID_EPOCH, "epoch $newEpoch <= $epochValue")
        epochValue = newEpoch
    }

    override suspend fun cancel() = Unit

    override suspend fun release() {
        closed = true
    }
}

internal class FakeFocusBridge(
    private val testDevices: List<ComputeDevice>,
    var failGpuLoad: Boolean = false,
    var failAllLoad: Boolean = false,
    var failGpuRuns: Boolean = false,
    var verifyPlacement: Boolean = true,
    var beforeRun: (() -> Unit)? = null,
) : WindowsDirectMlBridge {
    override val id: String = "fake-focus-bridge"
    override val version: String = "1.0.0"
    val loadCalls = AtomicInteger()
    var failRunsOnce: Boolean = false

    override suspend fun adapterStatus(): DirectMlAdapterStatus = DirectMlAdapterStatus(
        wired = true,
        ortAvailable = true,
        directMlProviderAvailable = testDevices.any { it.backend == Backend.ORT_DML },
        runtimeVersion = "1.0.0",
        message = "",
    )

    override suspend fun devices(): List<ComputeDevice> = testDevices

    override suspend fun probe(): RuntimeProbe = RuntimeProbe(
        runtimeId = id,
        runtimeVersion = version,
        available = true,
        devices = testDevices,
        detail = "fake bridge",
    )

    override fun supports(model: ModelDescriptor, device: ComputeDevice): RuntimeSupport =
        RuntimeSupport.Supported(device.backend, device.accelerator)

    override suspend fun load(model: VerifiedModel, device: ComputeDevice, options: LoadOptions): MlSession {
        loadCalls.incrementAndGet()
        if (failAllLoad) throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "fake runtime unavailable")
        if (device.accelerator == Accelerator.GPU && failGpuLoad) {
            throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "fake DirectML unavailable")
        }
        val requested = options.requestedPlacement(device)
        return FakeFocusMlSession(
            requested = requested,
            verifyPlacement = verifyPlacement,
            failRun = {
                if (device.accelerator == Accelerator.GPU && failGpuRuns) true
                else if (failRunsOnce) {
                    failRunsOnce = false
                    true
                } else false
            },
            onRun = beforeRun,
        )
    }

    override fun capabilityStates(): Map<FeatureKey, FeatureState> = linkedMapOf(
        FeatureKey.FOCUS_LOCAL to FeatureState.Unavailable(ReasonCode.MODEL_MISSING, "fake bridge catalog"),
    )
}

internal class FakeFocusTrack(
    override val id: Long = 1L,
    private val duration: Long = WindowsMdxGrid.STEP_48.toLong() * 2L,
    var pcmReady: Boolean = true,
) : AudioTrack {
    @Volatile private var instEpoch = 0
    private val lock = Any()
    private val ranges = ArrayList<LongRange>()
    val writes = ArrayList<Triple<Long, Int, Boolean>>()

    override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Int = 0
    override fun nextFetch(maxLen: Int): LongRange? = null
    override fun setFetchLimitMs(ms: Long) = Unit
    override fun info(): TrackInfo = TrackInfo(
        headerReady = true,
        error = false,
        sampleRate = 48_000,
        channels = 2,
        preSkip = 0,
        clusters = 1,
        durationSamples = duration,
        contentLength = 1_000_000L,
        bytesResident = 1_000_000L,
        pcmBytes = 0L,
        decodedUntil = duration,
    )
    override fun release() = Unit
    override fun readBytes(offset: Long, dst: ByteArray, len: Int): Int = 0
    override fun clusterAt(sample: Long): ClusterInfo? = null

    override fun instWrite(epoch: Int, firstSample: Long, pcm: ShortArray, frames: Int, host: Boolean): Boolean {
        if (host) return false
        synchronized(lock) {
            if (epoch != instEpoch) return false
            writes.add(Triple(firstSample, frames, host))
            val range = firstSample until (firstSample + frames)
            val all = ArrayList<LongRange>(ranges.size + 1)
            all.addAll(ranges)
            all.add(range)
            all.sortBy { it.start }
            val merged = ArrayList<LongRange>()
            for (r in all) {
                val last = merged.lastOrNull()
                if (last != null && r.start <= last.endInclusive + 1) {
                    merged[merged.lastIndex] = last.start..maxOf(last.endInclusive, r.endInclusive)
                } else {
                    merged.add(r)
                }
            }
            ranges.clear()
            ranges.addAll(merged)
            return true
        }
    }

    override fun instReset(host: Boolean): Int = synchronized(lock) {
        instEpoch++
        if (!host) ranges.clear()
        instEpoch
    }

    override fun instReadyUntil(from: Long, host: Boolean): Long = synchronized(lock) {
        if (host) return from
        val r = ranges.firstOrNull { from >= it.start && from <= it.endInclusive } ?: return from
        r.endInclusive + 1
    }

    override fun hostInstSelected(): Boolean = false

    override fun origRead(firstSample: Long, dst: ShortArray, frames: Int): Int {
        if (!pcmReady || frames <= 0) return 0
        val a = maxOf(0L, firstSample)
        val b = minOf(duration, firstSample + frames)
        if (b <= a) return 0
        if (firstSample < 0 || firstSample + frames > duration) {
            // The controller only asks for in-range blocks.
            if (b - a <= 0) return 0
        }
        for (i in 0 until frames) {
            val v = ((((firstSample + i) % 1000) + 1000) % 1000).toInt()
            dst[2 * i] = (v + 1).toShort()
            dst[2 * i + 1] = (-v).toShort()
        }
        return frames
    }
}
