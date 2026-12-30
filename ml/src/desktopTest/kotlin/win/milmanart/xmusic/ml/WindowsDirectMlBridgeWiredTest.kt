package win.milmanart.xmusic.ml

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

class WindowsDirectMlBridgeWiredTest {

    private val permissiveLimits = FocusWorkerLimits(
        maxControlFrameBytes = 4 * 1024 * 1024,
        maxBinaryFrameBytes = 64 * 1024 * 1024,
        maxSlots = 64,
        maxTensorBytes = 64 * 1024 * 1024,
        maxQueueDepth = 1024,
        maxLogBytes = 1024 * 1024,
        maxStringLength = 4096,
    )

    private class FakeWorkerBehavior(
        var features: Set<String> = setOf(
            "separate", "cancel", "progress", "placement",
            "provider.cpu", "provider.dml", "runtime.ort.1.20.0-fake",
        ),
        var helloLimits: FocusWorkerLimits = FocusWorkerLimits(),
        var helloNonceOverride: String? = null,
        var failLoad: Boolean = false,
        var failLoadCode: String = "model_load_failed",
        var failLoadMessage: String = "load failed",
        var holdResult: Boolean = false,
        var nonfiniteOutput: Boolean = false,
        var sendPlacementReport: Boolean = true,
        var placementAccelerator: String = "CPU",
        var placementProvider: String = "CPUExecutionProvider",
        var placementNodeCount: Int? = null,
        var placementEvidenceKind: String = "load_succeeded",
        var placementEvidenceDetail: String = "test placement",
        var outputScale: Float = 2f,
        var outputBias: Float = 1f,
        var rejectSubmitCode: String? = null,
    )

    private data class ActiveJob(
        val requestId: Long,
        val slot: Int,
        val epoch: Long,
        val generation: Long,
        val deadlineMonoMs: Long,
        val dims: List<Int>,
        val sequence: Long,
    )

    private class FakeWorkerConnection(
        spec: FocusWorkerLaunchSpec,
        val behavior: FakeWorkerBehavior,
        private val permissive: FocusWorkerLimits,
    ) : FocusWorkerConnection {
        private val args: Map<String, String> = spec.arguments.chunked(2).associate { it[0] to it[1] }
        private val lock = Any()
        private val queue = ArrayList<ByteArray>()
        private var closedFlag = false
        private var acceptedLimits: FocusWorkerLimits = behavior.helloLimits
        private var acceptedFeatures: Set<String> = emptySet()
        var accepted: Boolean = false
            private set
        var loadedArtifactSha: String? = null
            private set
        var activeJob: ActiveJob? = null
            private set
        @Volatile var tensorsReceived: Int = 0
            private set
        var sentControls: MutableList<String> = ArrayList()
            private set
        override val pid: Long = 4242L

        init {
            val hello = buildHello(spec, behavior)
            enqueueLocked(FocusWorkerCodec.encodeControl(hello, behavior.helloLimits))
        }

        private fun arg(key: String, default: String = ""): String = args[key] ?: default

        private fun buildHello(spec: FocusWorkerLaunchSpec, behavior: FakeWorkerBehavior): JsonObject {
            val id = arg("--artifact-id", "focus-mdx")
            val version = arg("--artifact-version", "1.0.0")
            val sha = arg("--artifact-sha256", spec.artifactSha256)
            val nonce = behavior.helloNonceOverride ?: arg("--nonce", spec.nonce)
            return buildJsonObject {
                put("type", "hello")
                put("protocolMajor", 1)
                put("minor", 2)
                put("role", "focus-separation")
                put("appBuild", arg("--app-build", "xmusic"))
                put("platform", arg("--platform", "windows"))
                put("arch", arg("--arch", "x86_64"))
                put("runtimeAbi", arg("--runtime-abi", "xmusic-abi-1"))
                put("modelSchema", arg("--model-schema", "mdx-v1"))
                put("limits", behavior.helloLimits.toJson())
                put("nonce", nonce)
                putJsonArray("supportedFeatures") { behavior.features.sorted().forEach { add(JsonPrimitive(it)) } }
                putJsonArray("requiredFeatures") { add(JsonPrimitive("separate")) }
                put("sampleLayout", FocusWorkerSampleLayout().toJson())
                put("artifact", FocusWorkerArtifact(id, version, sha).toJson())
            }
        }

        private fun enqueueLocked(frame: ByteArray) {
            queue.add(frame)
        }

        private fun currentLimits(): FocusWorkerLimits = synchronized(lock) { acceptedLimits }

        private fun controlFrame(control: JsonObject) {
            val limits = currentLimits()
            synchronized(lock) { enqueueLocked(FocusWorkerCodec.encodeControl(control, limits)) }
        }

        override fun send(frame: ByteArray) {
            val incoming = FocusWorkerCodec.decodeFrame(frame, permissive)
            synchronized(lock) {
                if (closedFlag) return
                if (incoming is FocusWorkerIncoming.Control) {
                    val control = incoming.control
                    val type = (control["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
                    sentControls.add(type)
                    when (type) {
                        "accepted" -> {
                            FocusWorkerJson.requireOnly(control, setOf("type", "chosenMinor", "features", "limits"))
                            val limits = FocusWorkerLimits.parse(control["limits"])
                            acceptedLimits = limits
                            val features = ((control["features"] as? JsonArray)?.mapNotNull { element ->
                                (element as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
                            } ?: emptyList()).toSet()
                            acceptedFeatures = features
                            accepted = true
                        }
                        "loadModel" -> {
                            val sha = (control["artifactSha256"] as? JsonPrimitive)?.content ?: ""
                            if (behavior.failLoad) {
                                controlFrame(
                                    errorControl(null, behavior.failLoadCode, behavior.failLoadMessage),
                                )
                            } else {
                                loadedArtifactSha = sha
                            }
                        }
                        "unloadModel" -> loadedArtifactSha = null
                        "heartbeat" -> {
                            val seq = (control["seq"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
                            val ack = buildJsonObject {
                                put("type", "heartbeatAck")
                                put("seq", seq)
                            }
                            controlFrame(ack)
                        }
                        "submitJob" -> {
                            val reject = behavior.rejectSubmitCode
                            if (reject != null) {
                                val requestId = (control["requestId"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
                                controlFrame(errorControl(requestId, reject, "rejected"))
                            } else {
                                val requestId = (control["requestId"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 1L
                                val epoch = (control["trackEpoch"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
                                val generation = (control["generation"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
                                val deadline = (control["deadlineMonoMs"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
                                val dims = (control["expectedDims"] as? JsonArray)?.mapNotNull { element ->
                                    (element as? JsonPrimitive)?.content?.toIntOrNull()
                                } ?: emptyList()
                                val job = ActiveJob(requestId, 0, epoch, generation, deadline, dims, 0L)
                                activeJob = job
                                val acceptedControl = buildJsonObject {
                                    put("type", "jobAccepted")
                                    put("requestId", requestId)
                                    put("slot", 0)
                                    put("generation", generation)
                                }
                                controlFrame(acceptedControl)
                            }
                        }
                        "cancelJob" -> {
                            val requestId = (control["requestId"] as? JsonPrimitive)?.content?.toLongOrNull()
                            if (activeJob != null && activeJob?.requestId == requestId) activeJob = null
                        }
                        else -> Unit
                    }
                } else if (incoming is FocusWorkerIncoming.Tensor) {
                    tensorsReceived++
                    val job = activeJob
                    if (job != null && job.requestId == incoming.requestId) {
                        if (!behavior.holdResult) {
                            respondToTensor(incoming, job)
                            activeJob = null
                        }
                    }
                }
            }
        }

        private fun respondToTensor(tensor: FocusWorkerIncoming.Tensor, job: ActiveJob) {
            val input = FocusWorkerCodec.bytesToFloatsLe(tensor.data)
            val output = FloatArray(input.size) { index ->
                if (behavior.nonfiniteOutput && index == 0) Float.NaN else input[index] * behavior.outputScale + behavior.outputBias
            }
            val outBytes = FocusWorkerCodec.floatsToBytesLe(output)
            val limits = acceptedLimits
            val progress = buildJsonObject {
                put("type", "jobProgress")
                put("requestId", job.requestId)
                put("slot", job.slot)
                put("epoch", job.epoch)
                put("generation", job.generation)
                put("progressPermille", 1000)
                put("deadlineMonoMs", job.deadlineMonoMs)
            }
            enqueueLocked(FocusWorkerCodec.encodeControl(progress, limits))
            val result = buildJsonObject {
                put("type", "jobResult")
                put("requestId", job.requestId)
                put("slot", job.slot)
                put("epoch", job.epoch)
                put("generation", job.generation)
                put("sequence", tensor.sequence)
                putJsonArray("dims") { job.dims.forEach { add(JsonPrimitive(it)) } }
                put("byteLength", outBytes.size)
            }
            enqueueLocked(FocusWorkerCodec.encodeControl(result, limits))
            enqueueLocked(
                FocusWorkerCodec.encodeTensor(
                    requestId = job.requestId,
                    slot = job.slot,
                    epoch = job.epoch,
                    generation = job.generation,
                    sequence = tensor.sequence,
                    dims = job.dims,
                    data = outBytes,
                    limits = limits,
                ),
            )
            if (behavior.sendPlacementReport && "placement" in acceptedFeatures) {
                val placement = buildJsonObject {
                    put("type", "placementReport")
                    put("generation", job.generation)
                    put("sequence", tensor.sequence)
                    put("requestedAccelerator", behavior.placementAccelerator)
                    put("strict", false)
                    putJsonArray("assignments") {
                        add(
                            buildJsonObject {
                                put("provider", behavior.placementProvider)
                                put("accelerator", behavior.placementAccelerator)
                                behavior.placementNodeCount?.let { put("nodeCount", it) }
                            },
                        )
                    }
                    putJsonArray("evidence") {
                        add(
                            buildJsonObject {
                                put("kind", behavior.placementEvidenceKind)
                                put("detail", behavior.placementEvidenceDetail)
                            },
                        )
                    }
                }
                enqueueLocked(FocusWorkerCodec.encodeControl(placement, limits))
            }
        }

        private fun errorControl(requestId: Long?, code: String, message: String): JsonObject = buildJsonObject {
            put("type", "error")
            if (requestId == null) put("requestId", JsonNull) else put("requestId", requestId)
            put("code", code)
            put("message", message)
        }

        override fun read(timeoutMs: Long): FocusWorkerReadResult {
            synchronized(lock) {
                if (queue.isNotEmpty()) return FocusWorkerReadResult.Frame(queue.removeAt(0))
                if (closedFlag) return FocusWorkerReadResult.Eof
            }
            if (timeoutMs > 0) {
                try {
                    Thread.sleep(minOf(timeoutMs, 2L))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return FocusWorkerReadResult.Failure("interrupted")
                }
            }
            synchronized(lock) {
                if (queue.isNotEmpty()) return FocusWorkerReadResult.Frame(queue.removeAt(0))
                if (closedFlag) return FocusWorkerReadResult.Eof
            }
            return FocusWorkerReadResult.Timeout
        }

        override fun isAlive(): Boolean = synchronized(lock) { !closedFlag }

        override fun close() {
            synchronized(lock) {
                closedFlag = true
                queue.clear()
            }
        }

        override fun destroyForcibly() {
            synchronized(lock) {
                closedFlag = true
                queue.clear()
            }
        }
    }

    private class FakeWorkerLauncher(
        private val behaviorFor: (FocusWorkerLaunchSpec) -> FakeWorkerBehavior,
        private val permissive: FocusWorkerLimits,
    ) : FocusWorkerLauncher {
        val connections = ArrayList<FakeWorkerConnection>()
        override fun launch(spec: FocusWorkerLaunchSpec): FocusWorkerConnection {
            val behavior = behaviorFor(spec)
            val connection = FakeWorkerConnection(spec, behavior, permissive)
            connections.add(connection)
            return connection
        }
    }

    private fun tempRoot(prefix: String = "xmusic-bridge-test-"): Path = Files.createTempDirectory(prefix)

    private fun deleteTree(root: Path) {
        runCatching {
            Files.walk(root).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { p -> runCatching { Files.deleteIfExists(p) } }
            }
        }
    }

    private fun installModel(
        root: Path,
        descriptor: ModelDescriptor = testDescriptor(),
        device: ComputeDevice = testDevice(accelerator = Accelerator.CPU, backend = Backend.ORT_CPU),
    ): VerifiedModel {
        val store = FileArtifactStore(root)
        val registry = MlModelRegistry(ModelManifest(models = listOf(descriptor)), store)
        val bytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val result = runBlocking {
            registry.install(
                descriptor.id,
                descriptor.version,
                device,
                consent = true,
                source = MapArtifactSource(mapOf(descriptor.format.defaultFileName to bytes)),
            )
        }
        return assertIs<InstallResult.Installed>(result).model
    }

    private fun config(
        launcher: FocusWorkerLauncher,
        root: Path,
        clock: () -> Long = { Platform.monoMs() },
        nonce: String = "nonce-test-1",
    ): WindowsDirectMlBridgeConfig = WindowsDirectMlBridgeConfig(
        executable = java.nio.file.Paths.get("xmusic-focus-worker.exe"),
        modelRoot = root.resolve("installed"),
        launcher = launcher,
        platform = "windows",
        arch = "x86_64",
        clock = clock,
        handshakeTimeoutMs = 2_000L,
        loadTimeoutMs = 2_000L,
        requestTimeoutMs = 2_000L,
        placementGraceMs = 20L,
        idleExitMs = 300_000L,
        nonceSource = { nonce },
    )

    private fun cpuDevice(): ComputeDevice = testDevice(
        id = "test:cpu:0", accelerator = Accelerator.CPU, backend = Backend.ORT_CPU,
    )

    private fun dmlDevice(): ComputeDevice = testDevice(
        id = "test:gpu:0",
        accelerator = Accelerator.GPU,
        backend = Backend.ORT_DML,
        precisions = setOf(Precision.FP32, Precision.FP16),
        formats = setOf(ModelFormat.ONNX),
    )

    private fun cpuBehavior() = FakeWorkerBehavior(
        placementAccelerator = "CPU",
        placementProvider = "CPUExecutionProvider",
        placementNodeCount = null,
        placementEvidenceKind = "load_succeeded",
    )

    private fun gpuBehavior() = FakeWorkerBehavior(
        placementAccelerator = "GPU",
        placementProvider = "DmlExecutionProvider",
        placementNodeCount = 42,
        placementEvidenceKind = "profiler_node_assignment",
    )

    private fun newFakeLauncher(
        probe: FakeWorkerBehavior? = null,
        cpu: FakeWorkerBehavior? = null,
        dml: FakeWorkerBehavior? = null,
    ): FakeWorkerLauncher {
        val probeBehavior = probe ?: FakeWorkerBehavior()
        val cpuBehaviorValue = cpu ?: cpuBehavior()
        val dmlBehaviorValue = dml ?: gpuBehavior()
        return FakeWorkerLauncher(
            { spec ->
                when (spec.backend) {
                    "cpu" -> cpuBehaviorValue
                    "dml" -> dmlBehaviorValue
                    else -> probeBehavior
                }
            },
            permissiveLimits,
        )
    }

    @Test
    fun protocolCodecRoundtripAndBounds() {
        val limits = FocusWorkerLimits()
        val control = buildJsonObject {
            put("type", "heartbeat")
            put("seq", 7)
        }
        val encoded = FocusWorkerCodec.encodeControl(control, limits)
        val decoded = FocusWorkerCodec.decodeFrame(encoded, limits)
        val decodedControl = assertIs<FocusWorkerIncoming.Control>(decoded)
        assertEquals("heartbeat", (decodedControl.control["type"] as JsonPrimitive).content)

        val tensor = FocusWorkerCodec.encodeTensor(
            requestId = 1L,
            slot = 0,
            epoch = 2L,
            generation = 3L,
            sequence = 0L,
            dims = listOf(1, 4),
            data = FocusWorkerCodec.floatsToBytesLe(floatArrayOf(1f, -2f, 3.5f, 0f)),
            limits = limits,
        )
        val decodedTensor = assertIs<FocusWorkerIncoming.Tensor>(FocusWorkerCodec.decodeFrame(tensor, limits))
        assertEquals(1L, decodedTensor.requestId)
        assertEquals(listOf(1, 4), decodedTensor.dims)
        val floats = FocusWorkerCodec.bytesToFloatsLe(decodedTensor.data)
        assertEquals(1f, floats[0])
        assertEquals(-2f, floats[1])

        assertEquals(
            "truncated",
            assertFailsWithCode { FocusWorkerCodec.decodeFrame(encoded.copyOf(encoded.size - 1), limits) },
        )
        assertEquals(
            "malformed",
            assertFailsWithCode { FocusWorkerCodec.decodeFrame(encoded + byteArrayOf(0), limits) },
        )
        assertEquals(
            "frame_too_large",
            assertFailsWithCode { FocusWorkerCodec.decodeFrame(byteArrayOf(0x7f, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 1), limits) },
        )
        assertEquals(
            "malformed",
            assertFailsWithCode { FocusWorkerCodec.decodeFrame(byteArrayOf(0, 0, 0, 0), limits) },
        )
        assertEquals(
            "dimension_mismatch",
            assertFailsWithCode {
                FocusWorkerCodec.encodeTensor(1L, 0, 0L, 0L, 0L, listOf(1, 2), ByteArray(4), limits)
            },
        )
        assertFalse(FocusWorkerCodec.safeId("../bad", 128))
        assertTrue(FocusWorkerCodec.safeId("session-1", 128))
    }

    private fun assertFailsWithCode(block: () -> Unit): String {
        try {
            block()
        } catch (e: FocusWorkerProtocolException) {
            return e.code
        } catch (t: Throwable) {
            return "unexpected:${t::class.simpleName}"
        }
        fail("expected FocusWorkerProtocolException")
    }

    @Test
    fun probeDevicesOnlyWhenRuntimeAdvertisedAndCapabilitiesNeverReadyFromDllPresence(): Unit = runBlocking {
        val root = tempRoot()
        try {
            val launcher = newFakeLauncher()
            val bridge = WiredWindowsDirectMlBridge(config(launcher, root))
            val probe = bridge.probe()
            assertTrue(probe.available)
            assertEquals(2, probe.devices.size)
            val cpu = probe.devices.first { it.accelerator == Accelerator.CPU }
            val gpu = probe.devices.first { it.accelerator == Accelerator.GPU }
            assertEquals(Backend.ORT_CPU, cpu.backend)
            assertEquals(Backend.ORT_DML, gpu.backend)
            assertEquals("1.20.0-fake", cpu.runtimeVersion)
            assertTrue(gpu.id.contains("dml"))
            val status = bridge.adapterStatus()
            assertTrue(status.wired)
            assertTrue(status.ortAvailable)
            assertTrue(status.directMlProviderAvailable)
            assertEquals("1.20.0-fake", status.runtimeVersion)
            assertFalse(launcher.connections.any { it.isAlive() }, "probe worker must be closed after handshake")

            // Runtime presence must NOT publish Ready without a verified load + inference.
            val states = bridge.capabilityStates()
            assertEquals(setOf(FeatureKey.FOCUS_LOCAL, FeatureKey.FOCUS_GPU, FeatureKey.FOCUS_NPU), states.keys)
            for ((key, state) in states) {
                assertFalse(state.isReady, "$key must not be Ready from probe alone: $state")
                assertFalse(state.isUsable, "$key must not be usable before verified inference: $state")
            }
            val local = assertIs<FeatureState.Unavailable>(states.getValue(FeatureKey.FOCUS_LOCAL))
            assertEquals(ReasonCode.BENCHMARK_PENDING, local.reasonCode)
            val gpuState = assertIs<FeatureState.Unavailable>(states.getValue(FeatureKey.FOCUS_GPU))
            assertEquals(ReasonCode.PLACEMENT_UNVERIFIED, gpuState.reasonCode)
            val npu = assertIs<FeatureState.Unavailable>(states.getValue(FeatureKey.FOCUS_NPU))
            assertEquals(ReasonCode.PLATFORM_UNSUPPORTED, npu.reasonCode)

            // Runtime absent: no provider features => honest unavailable and no devices.
            val noRuntimeProbe = FakeWorkerBehavior(features = setOf("separate", "cancel", "progress"))
            val noRuntimeLauncher = newFakeLauncher(probe = noRuntimeProbe)
            val noRuntimeBridge = WiredWindowsDirectMlBridge(config(noRuntimeLauncher, root))
            val unavailable = noRuntimeBridge.probe()
            assertFalse(unavailable.available)
            assertTrue(unavailable.devices.isEmpty())
            assertTrue(noRuntimeBridge.devices().isEmpty())
            val unavailableStatus = noRuntimeBridge.adapterStatus()
            assertFalse(unavailableStatus.ortAvailable)
            assertEquals(ReasonCode.RUNTIME_MISSING, unavailableStatus.reasonCode)
            val unavailableLocal = assertIs<FeatureState.Unavailable>(
                noRuntimeBridge.capabilityStates().getValue(FeatureKey.FOCUS_LOCAL),
            )
            assertEquals(ReasonCode.RUNTIME_MISSING, unavailableLocal.reasonCode)

            // Missing executable / launch failure are reported honestly as RUNTIME_MISSING.
            val missingExe = WiredWindowsDirectMlBridge(
                config(launcher, root).copy(executable = null),
            )
            assertFalse(missingExe.probe().available)
            val missingLocal = assertIs<FeatureState.Unavailable>(
                missingExe.capabilityStates().getValue(FeatureKey.FOCUS_LOCAL),
            )
            assertEquals(ReasonCode.RUNTIME_MISSING, missingLocal.reasonCode)

            val throwingLauncher = FocusWorkerLauncher { throw IOException("worker exe missing") }
            val broken = WiredWindowsDirectMlBridge(config(throwingLauncher, root))
            assertFalse(broken.probe().available)
            val brokenStatus = broken.adapterStatus()
            assertEquals(ReasonCode.RUNTIME_MISSING, brokenStatus.reasonCode)
            assertFalse(brokenStatus.ortAvailable)
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun supportsChecksCompatibilityAndBackendClass(): Unit = runBlocking {
        val root = tempRoot()
        try {
            val launcher = newFakeLauncher()
            val bridge = WiredWindowsDirectMlBridge(config(launcher, root))
            bridge.probe()
            val descriptor = testDescriptor()
            assertIs<RuntimeSupport.Supported>(bridge.supports(descriptor, cpuDevice()))
            assertIs<RuntimeSupport.Supported>(bridge.supports(descriptor, dmlDevice()))
            val npu = testDevice(id = "test:npu:0", accelerator = Accelerator.NPU, backend = Backend.ORT_QNN_HTP)
            val npuSupport = assertIs<RuntimeSupport.Unsupported>(bridge.supports(descriptor, npu))
            assertEquals("unsupported_accelerator", npuSupport.reasonCode)
            val wrongBackend = testDevice(id = "test:gpu:1", accelerator = Accelerator.GPU, backend = Backend.LITERT_GPU)
            val wrong = assertIs<RuntimeSupport.Unsupported>(bridge.supports(descriptor, wrongBackend))
            assertEquals("unsupported_backend", wrong.reasonCode)

            val abiRestricted = testDescriptor(
                id = "focus-arm",
                version = "1.0.0",
                constraints = RuntimeConstraints(abis = setOf("arm64")),
            )
            val incompat = assertIs<RuntimeSupport.Unsupported>(bridge.supports(abiRestricted, cpuDevice()))
            assertEquals("incompatible", incompat.reasonCode)

            val precisionRestricted = testDescriptor(
                id = "focus-fp16",
                version = "1.0.0",
                precision = Precision.FP16,
            )
            val cpuOnly = cpuDevice().copy(supportedPrecisions = setOf(Precision.FP32))
            val prec = assertIs<RuntimeSupport.Unsupported>(bridge.supports(precisionRestricted, cpuOnly))
            assertEquals("incompatible", prec.reasonCode)
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun cpuSessionRunValidationCapabilitiesAndResourceGate(): Unit = runBlocking {
        val root = tempRoot()
        try {
            val launcher = newFakeLauncher()
            val bridge = WiredWindowsDirectMlBridge(config(launcher, root))
            bridge.probe()
            val model = installModel(root)
            val device = cpuDevice()
            val session = bridge.load(model, device)
            assertEquals(model.modelId, session.modelId)
            assertEquals(model.version, session.modelVersion)
            assertEquals(Accelerator.CPU, session.requested.accelerator)
            assertEquals(PlacementStatus.Unknown, session.placement.status)

            // Exclusive resource gate rejects a second concurrent session.
            val busy = assertFailsWithMl { bridge.load(model, device) }
            assertEquals(MlErrorCode.RESOURCE_BUSY, busy.code)

            val inputArray = FloatArray(TEST_ELEMENTS) { it * 0.5f }
            val outputArray = FloatArray(TEST_ELEMENTS)
            val report = session.run(
                mapOf("input" to inputArray),
                mapOf("output" to outputArray),
                epoch = 0L,
            )
            assertEquals(model.modelId, report.modelId)
            for (i in outputArray.indices) assertEquals(inputArray[i] * 2f + 1f, outputArray[i])
            assertEquals(PlacementStatus.Verified, session.placement.status)
            val states = bridge.capabilityStates()
            val local = assertIs<FeatureState.Ready>(states.getValue(FeatureKey.FOCUS_LOCAL))
            assertTrue(local.detail.contains("CPU"))
            assertFalse(states.getValue(FeatureKey.FOCUS_GPU).isReady)

            // Stale epoch is rejected without modifying outputs.
            val untouched = FloatArray(TEST_ELEMENTS) { -7f }
            val stale = assertFailsWithMl {
                session.run(mapOf("input" to inputArray), mapOf("output" to untouched), epoch = 5L)
            }
            assertEquals(MlErrorCode.STALE_EPOCH, stale.code)
            assertTrue(untouched.all { it == -7f })

            val badInput = assertFailsWithMl {
                session.run(mapOf("input" to FloatArray(3)), mapOf("output" to FloatArray(TEST_ELEMENTS)))
            }
            assertEquals(MlErrorCode.INVALID_INPUT, badInput.code)
            val badOutput = assertFailsWithMl {
                session.run(mapOf("input" to inputArray), mapOf("output" to FloatArray(3)))
            }
            assertEquals(MlErrorCode.INVALID_OUTPUT, badOutput.code)

            // advanceEpoch rejects non-increasing epochs and invalidates old run epochs.
            session.advanceEpoch(1L)
            assertEquals(1L, session.epoch)
            val invalidEpoch = assertFailsWithMl { session.advanceEpoch(1L) }
            assertEquals(MlErrorCode.INVALID_EPOCH, invalidEpoch.code)

            session.release()
            assertTrue(session.isClosed)
            val closedRun = assertFailsWithMl {
                session.run(mapOf("input" to inputArray), mapOf("output" to outputArray), epoch = 1L)
            }
            assertEquals(MlErrorCode.SESSION_CLOSED, closedRun.code)
            // Capability no longer claims Ready after the verified worker session is unloaded.
            assertFalse(bridge.capabilityStates().getValue(FeatureKey.FOCUS_LOCAL).isReady)

            // Gate released => a new session can load.
            val second = bridge.load(model, device)
            second.release()
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun dmlPlacementVerificationAndUnknownPlacementAreTruthful(): Unit = runBlocking {
        val root = tempRoot()
        try {
            val launcher = newFakeLauncher()
            val bridge = WiredWindowsDirectMlBridge(config(launcher, root))
            bridge.probe()
            val model = installModel(root)
            val device = dmlDevice()
            val session = bridge.load(model, device)
            val inputArray = FloatArray(TEST_ELEMENTS) { 1f }
            val outputArray = FloatArray(TEST_ELEMENTS)
            session.run(mapOf("input" to inputArray), mapOf("output" to outputArray), epoch = 0L)
            assertEquals(PlacementStatus.Verified, session.placement.status)
            val states = bridge.capabilityStates()
            val gpu = assertIs<FeatureState.Ready>(states.getValue(FeatureKey.FOCUS_GPU))
            assertTrue(gpu.detail.contains("DirectML"))
            assertIs<FeatureState.Ready>(states.getValue(FeatureKey.FOCUS_LOCAL))
            session.release()
            assertFalse(bridge.capabilityStates().getValue(FeatureKey.FOCUS_GPU).isReady)

            // DirectML provider present but no profiler/strict evidence: must not publish Ready.
            val weakBehavior = gpuBehavior().apply {
                sendPlacementReport = false
            }
            val weakLauncher = newFakeLauncher(dml = weakBehavior)
            val weakBridge = WiredWindowsDirectMlBridge(config(weakLauncher, root))
            weakBridge.probe()
            val weakSession = weakBridge.load(model, device)
            val weakOutput = FloatArray(TEST_ELEMENTS)
            weakSession.run(mapOf("input" to inputArray), mapOf("output" to weakOutput), epoch = 0L)
            assertEquals(PlacementStatus.Unknown, weakSession.placement.status)
            val weakStates = weakBridge.capabilityStates()
            assertFalse(weakStates.getValue(FeatureKey.FOCUS_GPU).isReady)
            assertFalse(weakStates.getValue(FeatureKey.FOCUS_GPU).isUsable)
            assertFalse(weakStates.getValue(FeatureKey.FOCUS_LOCAL).isReady)
            val weakGpu = assertIs<FeatureState.Unavailable>(weakStates.getValue(FeatureKey.FOCUS_GPU))
            assertEquals(ReasonCode.PLACEMENT_UNVERIFIED, weakGpu.reasonCode)
            assertIs<FeatureState.Degraded>(weakStates.getValue(FeatureKey.FOCUS_LOCAL))
            weakSession.release()
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun loadFailureReleasesGateAndMapsWorkerErrors(): Unit = runBlocking {
        val root = tempRoot()
        try {
            val behavior = cpuBehavior().apply {
                failLoad = true
                failLoadCode = "model_load_failed"
                failLoadMessage = "bad model"
            }
            val launcher = newFakeLauncher(cpu = behavior)
            val bridge = WiredWindowsDirectMlBridge(config(launcher, root))
            val model = installModel(root)
            val error = assertFailsWithMl { bridge.load(model, cpuDevice()) }
            assertEquals(MlErrorCode.LOAD_FAILED, error.code)
            behavior.failLoad = false
            val session = bridge.load(model, cpuDevice())
            session.release()

            val runtimeFail = cpuBehavior().apply {
                failLoad = true
                failLoadCode = "runtime_missing"
                failLoadMessage = "ORT missing"
            }
            val launcher2 = newFakeLauncher(cpu = runtimeFail)
            val bridge2 = WiredWindowsDirectMlBridge(config(launcher2, root))
            val runtimeError = assertFailsWithMl { bridge2.load(model, cpuDevice()) }
            assertEquals(MlErrorCode.RUNTIME_UNAVAILABLE, runtimeError.code)
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun handshakeNonceAndArtifactMismatchesFailLoadAndReleaseGate(): Unit = runBlocking {
        val root = tempRoot()
        try {
            val behavior = cpuBehavior().apply { helloNonceOverride = "wrong-nonce" }
            val bridge = WiredWindowsDirectMlBridge(config(newFakeLauncher(cpu = behavior), root))
            val model = installModel(root)
            val nonceError = assertFailsWithMl { bridge.load(model, cpuDevice()) }
            assertEquals(MlErrorCode.RUNTIME_UNAVAILABLE, nonceError.code)

            // After the failed attempt the resource gate is released; a valid worker can load.
            behavior.helloNonceOverride = null
            val session = bridge.load(model, cpuDevice())
            session.release()
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun runCancellationDeadlineAndNonFiniteValidation(): Unit = runBlocking {
        val root = tempRoot()
        try {
            var clock = 1_000L
            val behavior = cpuBehavior().apply { holdResult = true }
            val launcher = newFakeLauncher(cpu = behavior)
            val bridge = WiredWindowsDirectMlBridge(config(launcher, root, clock = { clock }))
            val model = installModel(root)
            val device = cpuDevice()
            val inputArray = FloatArray(TEST_ELEMENTS) { 2f }
            val outputArray = FloatArray(TEST_ELEMENTS) { -3f }

            val session = bridge.load(model, device)
            // Deadline already passed.
            val pastDeadline = assertFailsWithMl {
                session.run(mapOf("input" to inputArray), mapOf("output" to outputArray), deadlineMonoMs = 500L)
            }
            assertEquals(MlErrorCode.DEADLINE_EXCEEDED, pastDeadline.code)
            assertTrue(outputArray.all { it == -3f })

            // In-flight epoch advance cancels the worker run and rejects stale output.
            var connection = launcher.connections.last()
            val epochRun = async(Dispatchers.Default) {
                assertFailsWithMl {
                    session.run(mapOf("input" to inputArray), mapOf("output" to outputArray), epoch = 0L)
                }
            }
            withTimeout(3_000L) {
                while (connection.tensorsReceived < 1) delay(5L)
            }
            session.advanceEpoch(1L)
            val epochError = withTimeout(3_000L) { epochRun.await() }
            assertEquals(MlErrorCode.STALE_EPOCH, epochError.code)
            assertTrue(outputArray.all { it == -3f })
            assertTrue("cancelJob" in connection.sentControls)

            // Cancel in-flight run.
            val cancelRun = async(Dispatchers.Default) {
                assertFailsWithMl {
                    session.run(mapOf("input" to inputArray), mapOf("output" to outputArray), epoch = 1L)
                }
            }
            val beforeTensors = connection.tensorsReceived
            withTimeout(3_000L) {
                while (connection.tensorsReceived <= beforeTensors) delay(5L)
            }
            session.cancel()
            val cancelError = withTimeout(3_000L) { cancelRun.await() }
            assertEquals(MlErrorCode.CANCELLED, cancelError.code)
            assertTrue(outputArray.all { it == -3f })

            // Deadline during inference.
            clock = 10_000L
            val deadlineRun = async(Dispatchers.Default) {
                assertFailsWithMl {
                    session.run(
                        mapOf("input" to inputArray),
                        mapOf("output" to outputArray),
                        epoch = 1L,
                        deadlineMonoMs = 10_100L,
                    )
                }
            }
            val beforeDeadlineTensors = connection.tensorsReceived
            withTimeout(3_000L) {
                while (connection.tensorsReceived <= beforeDeadlineTensors) delay(5L)
            }
            clock = 10_500L
            val deadlineError = withTimeout(3_000L) { deadlineRun.await() }
            assertEquals(MlErrorCode.DEADLINE_EXCEEDED, deadlineError.code)
            assertTrue(outputArray.all { it == -3f })

            // Session remains usable after cancellation on a later epoch.
            behavior.holdResult = false
            val okOutput = FloatArray(TEST_ELEMENTS)
            session.run(mapOf("input" to inputArray), mapOf("output" to okOutput), epoch = 1L)
            assertTrue(okOutput.all { it == 5f })
            session.release()

            // Non-finite output validation (opt-in flag).
            val nanBehavior = cpuBehavior().apply { nonfiniteOutput = true }
            val nanLauncher = newFakeLauncher(cpu = nanBehavior)
            val nanBridge = WiredWindowsDirectMlBridge(config(nanLauncher, root))
            val nanSession = nanBridge.load(model, device, LoadOptions(validateFiniteOutputs = true))
            val nanOut = FloatArray(TEST_ELEMENTS) { -1f }
            val nanError = assertFailsWithMl {
                nanSession.run(mapOf("input" to inputArray), mapOf("output" to nanOut), epoch = 0L)
            }
            assertEquals(MlErrorCode.NON_FINITE_OUTPUT, nanError.code)
            assertTrue(nanOut.all { it == -1f })
            nanSession.release()
        } finally {
            deleteTree(root)
        }
    }

    private suspend fun assertFailsWithMl(block: suspend () -> Unit): MlException {
        try {
            block()
        } catch (e: MlException) {
            return e
        } catch (t: Throwable) {
            fail("expected MlException, got ${t::class.simpleName}: ${t.message}")
        }
        fail("expected MlException")
    }
}
