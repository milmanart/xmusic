package win.milmanart.xmusic.ml

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.platformLocked

/**
 * Minimal multiplatform bridge to execute suspend test blocks from synchronous `commonTest`
 * functions without `runBlocking` (JVM-only) or `kotlinx-coroutines-test` (not a dependency).
 * Runs the block on `Dispatchers.Default` (real worker threads on JVM/Android host, so the busy
 * test thread does not block it) and waits with a wall-clock (`Platform.nowMs`) deadline.
 *
 * Note: uses `Platform.nowMs` (wall clock), not `monoMs`, because Android host tests return 0 for
 * `SystemClock.elapsedRealtime()`.
 */
internal fun runSuspend(timeoutMs: Long = 20_000, block: suspend CoroutineScope.() -> Unit) {
    val lock = Any()
    var done = false
    var failure: Throwable? = null
    val job = CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
        try {
            block()
            platformLocked(lock) { done = true }
        } catch (t: Throwable) {
            platformLocked(lock) {
                failure = t
                done = true
            }
        }
    }
    val deadline = Platform.nowMs() + timeoutMs
    while (true) {
        var finished = false
        var error: Throwable? = null
        platformLocked(lock) {
            if (done) {
                finished = true
                error = failure
            }
        }
        if (finished) {
            error?.let { throw it }
            return
        }
        if (Platform.nowMs() >= deadline) {
            job.cancel()
            throw AssertionError("runSuspend timed out after ${timeoutMs}ms")
        }
    }
}

internal fun testDevice(
    id: String = "test:cpu:0",
    accelerator: Accelerator = Accelerator.CPU,
    backend: Backend = Backend.ORT_XNNPACK,
    arch: String = "x86_64",
    os: String = "windows-11",
    driverVersion: String = "1.0.0",
    runtimeVersion: String = "1.0.0",
    precisions: Set<Precision> = setOf(Precision.FP32, Precision.FP16),
    formats: Set<ModelFormat> = setOf(ModelFormat.ONNX, ModelFormat.TFLITE),
    memoryLimitBytes: Long? = 2L * 1024 * 1024 * 1024,
    dedicatedMemoryBytes: Long? = null,
    vendor: String = "TestVendor",
    socModel: String = "",
    npuArch: String? = null,
    fingerprint: String = "fp-$id",
): ComputeDevice = ComputeDevice(
    id = id,
    vendor = vendor,
    arch = arch,
    os = os,
    driverVersion = driverVersion,
    runtimeVersion = runtimeVersion,
    supportedPrecisions = precisions,
    supportedFormats = formats,
    backend = backend,
    accelerator = accelerator,
    memoryLimitBytes = memoryLimitBytes,
    dedicatedMemoryBytes = dedicatedMemoryBytes,
    socModel = socModel,
    fingerprint = fingerprint,
    extra = if (npuArch != null) mapOf(ComputeDevice.NPU_ARCH_KEY to npuArch) else emptyMap(),
)

internal val TEST_INPUT_SPEC = TensorSpec("input", DataType.FLOAT32, listOf(1, 4, 8, 8), TensorLayout.NCHW)
internal val TEST_OUTPUT_SPEC = TensorSpec("output", DataType.FLOAT32, listOf(1, 4, 8, 8), TensorLayout.NCHW)
internal const val TEST_ELEMENTS = 1 * 4 * 8 * 8

internal fun testIo(): IoSpec = IoSpec(inputs = listOf(TEST_INPUT_SPEC), outputs = listOf(TEST_OUTPUT_SPEC))

internal fun testDescriptor(
    id: String = "focus-mdx",
    version: String = "1.0.0",
    bytes: ByteArray = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8),
    format: ModelFormat = ModelFormat.ONNX,
    fileName: String = format.defaultFileName,
    precision: Precision = Precision.FP32,
    extraFiles: List<ModelFile> = emptyList(),
    constraints: RuntimeConstraints = RuntimeConstraints(),
    allowedAccelerators: Set<Accelerator> = setOf(Accelerator.CPU, Accelerator.GPU, Accelerator.NPU),
    allowedBackends: Set<Backend> = emptySet(),
    allowedDevices: Set<String> = emptySet(),
    io: IoSpec = testIo(),
    preprocessingVersion: String = "prep-1",
    dependencies: List<String> = emptyList(),
    task: ModelTask = ModelTask.VOCAL_SEPARATION,
    audio: AudioSpec? = null,
    metadata: Map<String, String> = emptyMap(),
): ModelDescriptor {
    val primary = ModelFile(
        name = fileName,
        role = ArtifactRole.MODEL,
        sizeBytes = bytes.size.toLong(),
        sha256 = Sha256.hex(bytes),
    )
    return ModelDescriptor(
        id = id,
        version = version,
        task = task,
        format = format,
        precision = precision,
        sizeBytes = bytes.size.toLong(),
        sha256 = Sha256.hex(bytes),
        files = listOf(primary) + extraFiles,
        dependencies = dependencies,
        runtimeConstraints = constraints,
        allowedAccelerators = allowedAccelerators,
        allowedBackends = allowedBackends,
        allowedDevices = allowedDevices,
        io = io,
        preprocessingVersion = preprocessingVersion,
        audio = audio,
        metadata = metadata,
    )
}

internal class CountingStore(val memory: InMemoryArtifactStore = InMemoryArtifactStore()) : ArtifactStore {
    private val lock = Any()
    private var writes = 0
    private var commits = 0
    private var aborts = 0
    private var lists = 0
    private var reads = 0
    private var deletes = 0

    val writeCalls: Int get() = platformLocked(lock) { writes }
    val commitCalls: Int get() = platformLocked(lock) { commits }
    val abortCalls: Int get() = platformLocked(lock) { aborts }
    val listCalls: Int get() = platformLocked(lock) { lists }
    val readCalls: Int get() = platformLocked(lock) { reads }
    val totalCalls: Int get() = platformLocked(lock) { writes + commits + aborts + lists + reads + deletes }

    override suspend fun writeStaged(modelId: String, version: String, stagingId: String, name: String, bytes: ByteArray) {
        platformLocked(lock) { writes++ }
        memory.writeStaged(modelId, version, stagingId, name, bytes)
    }

    override suspend fun commitStaged(modelId: String, version: String, stagingId: String) {
        platformLocked(lock) { commits++ }
        memory.commitStaged(modelId, version, stagingId)
    }

    override suspend fun abortStaged(modelId: String, version: String, stagingId: String) {
        platformLocked(lock) { aborts++ }
        memory.abortStaged(modelId, version, stagingId)
    }

    override suspend fun listInstalled(modelId: String, version: String): List<String> {
        platformLocked(lock) { lists++ }
        return memory.listInstalled(modelId, version)
    }

    override suspend fun readInstalled(modelId: String, version: String, name: String): ByteArray? {
        platformLocked(lock) { reads++ }
        return memory.readInstalled(modelId, version, name)
    }

    override suspend fun deleteInstalled(modelId: String, version: String) {
        platformLocked(lock) { deletes++ }
        memory.deleteInstalled(modelId, version)
    }

    override suspend fun writeReceipt(modelId: String, version: String, receipt: String) {
        memory.writeReceipt(modelId, version, receipt)
    }

    override suspend fun readReceipt(modelId: String, version: String): String? =
        memory.readReceipt(modelId, version)

    override suspend fun commitStagedWithReceipt(
        modelId: String,
        version: String,
        stagingId: String,
        receipt: String,
    ) {
        platformLocked(lock) { commits++ }
        memory.commitStagedWithReceipt(modelId, version, stagingId, receipt)
    }
}

internal class CountingSource(private val files: Map<String, ByteArray>) : ArtifactSource {
    private val lock = Any()
    private var opens = 0
    val openCalls: Int get() = platformLocked(lock) { opens }

    override suspend fun open(descriptor: ModelDescriptor, file: ModelFile): ArtifactStream {
        platformLocked(lock) { opens++ }
        val bytes = files[file.name]
            ?: throw MlArtifactException("no payload for ${file.name}")
        return ByteArrayArtifactStream(bytes)
    }
}

internal class FailingCommitStore(private val delegate: ArtifactStore = InMemoryArtifactStore()) : ArtifactStore by delegate {
    var abortCalls: Int = 0
        private set

    override suspend fun commitStaged(modelId: String, version: String, stagingId: String) {
        throw MlArtifactException("simulated commit failure")
    }

    override suspend fun commitStagedWithReceipt(
        modelId: String,
        version: String,
        stagingId: String,
        receipt: String,
    ) {
        throw MlArtifactException("simulated commit failure")
    }

    override suspend fun abortStaged(modelId: String, version: String, stagingId: String) {
        abortCalls++
        delegate.abortStaged(modelId, version, stagingId)
    }
}

internal fun sampleBenchmark(
    rtf: Double,
    audioMs: Double = 5805.0,
    sampleMs: List<Long>? = null,
    errors: List<String> = emptyList(),
    coldCompileMs: Long? = null,
    warmupMs: List<Long> = emptyList(),
    memoryBytes: Long? = null,
    modelId: String = "focus-mdx",
    deviceId: String = "dev",
    backend: Backend = Backend.ORT_XNNPACK,
): BenchmarkResult {
    val ms = sampleMs ?: List(5) { kotlin.math.round(rtf * audioMs).toLong() }
    return BenchmarkResult(
        modelId = modelId,
        modelVersion = "1.0.0",
        deviceId = deviceId,
        backend = backend,
        coldCompileMs = coldCompileMs,
        warmupMs = warmupMs,
        sampleMs = ms,
        audioMs = audioMs,
        memoryBytes = memoryBytes,
        errors = errors,
    )
}
