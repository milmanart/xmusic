package win.milmanart.xmusic.desktop.workers

import win.milmanart.xmusic.ml.Sha256
import java.nio.file.Files
import java.nio.file.Path

object WorkerTestFixtures {
    val artifactSha: String = Sha256.hex("worker-model".toByteArray(Charsets.UTF_8))

    fun artifact(id: String = "focus-model", version: String = "1.0.0"): WorkerArtifact =
        WorkerArtifact(id, version, artifactSha)

    fun expectations(
        role: WorkerRole = WorkerRole.FOCUS_SEPARATION,
        nonce: String = "nonce-1",
        limits: WorkerLimits = WorkerLimits(),
        requiredFeatures: Set<String> = setOf("separate"),
        supportedFeatures: Set<String> = setOf("separate", "cancel", "progress"),
        sampleLayout: SampleLayout = SampleLayout(48_000, 2, 1024, "f32le"),
        artifact: WorkerArtifact = artifact(),
        minMinor: Int = 1,
        maxMinor: Int = 3,
    ): WorkerHostExpectation = WorkerHostExpectation(
        protocolMajor = WORKER_PROTOCOL_MAJOR,
        minMinor = minMinor,
        maxMinor = maxMinor,
        role = role,
        appBuild = "xmusic-test-build",
        platform = "windows",
        arch = "x86_64",
        runtimeAbi = "xmusic-abi-1",
        modelSchema = "mdx-v1",
        requiredFeatures = requiredFeatures,
        supportedFeatures = supportedFeatures,
        sampleLayout = sampleLayout,
        artifact = artifact,
        limits = limits,
        nonce = nonce,
    )

    fun effectiveOffer(expectation: WorkerHostExpectation, nonce: String = expectation.nonce): WorkerHostExpectation =
        WorkerRolePolicy.applyTo(expectation.copy(nonce = nonce), expectation.role)

    fun hello(
        offer: WorkerHostExpectation,
        minor: Int = 2,
        limits: WorkerLimits = offer.limits,
        supportedFeatures: Set<String> = offer.supportedFeatures + setOf("worker-extra"),
        requiredFeatures: Set<String> = emptySet(),
        sampleLayout: SampleLayout = offer.sampleLayout,
        artifact: WorkerArtifact = offer.artifact,
        nonce: String = offer.nonce,
        role: WorkerRole = offer.role,
        protocolMajor: Int = offer.protocolMajor,
        platform: String = offer.platform,
        arch: String = offer.arch,
        runtimeAbi: String = offer.runtimeAbi,
        modelSchema: String = offer.modelSchema,
        appBuild: String = offer.appBuild,
    ): WorkerHello = WorkerHello(
        protocolMajor = protocolMajor,
        minor = minor,
        role = role,
        appBuild = appBuild,
        platform = platform,
        arch = arch,
        runtimeAbi = runtimeAbi,
        modelSchema = modelSchema,
        limits = limits,
        nonce = nonce,
        supportedFeatures = supportedFeatures,
        requiredFeatures = requiredFeatures,
        sampleLayout = sampleLayout,
        artifact = artifact,
    )

    fun accepted(
        chosenMinor: Int = 2,
        features: Set<String> = setOf("separate"),
        limits: WorkerLimits = WorkerLimits(),
    ): WorkerAccepted = WorkerAccepted(chosenMinor, features, limits)

    fun controlFrame(control: WorkerControl, limits: WorkerLimits): ByteArray =
        WorkerCodec(limits).encodeFrame(WorkerFrame.Control(control))

    fun tensorFrame(tensor: WorkerTensorFrame, limits: WorkerLimits): ByteArray =
        WorkerCodec(limits).encodeFrame(WorkerFrame.Tensor(tensor))

    fun decodeFrames(child: FakeChild, limits: WorkerLimits): List<WorkerFrame> =
        child.sent.map { WorkerCodec(limits).decodeFrame(it) }

    fun jobSpec(
        deadlineMonoMs: Long,
        expectedDims: List<Int> = listOf(1, 2, 4),
        artifactSha: String = WorkerTestFixtures.artifactSha,
        sessionId: String = "session-1",
        trackEpoch: Long = 7L,
        generation: Long = 3L,
        sampleStart: Long = 0L,
        sampleCount: Int = 1024,
    ): WorkerJobSpec = WorkerJobSpec(
        sessionId = sessionId,
        trackEpoch = trackEpoch,
        generation = generation,
        deadlineMonoMs = deadlineMonoMs,
        sampleStart = sampleStart,
        sampleCount = sampleCount,
        expectedDims = expectedDims,
        artifactSha256 = artifactSha,
    )

    fun tensorData(dims: List<Int>): ByteArray {
        val bytes = tensorByteCount(dims) ?: error("invalid dims $dims")
        return ByteArray(bytes.toInt()) { index -> (index % 251).toByte() }
    }

    fun tempFile(prefix: String = "xmusic-worker-test-", content: String = "worker-binary"): Path {
        val dir = Files.createTempDirectory(prefix)
        val file = dir.resolve("xmusic-worker.exe")
        Files.writeString(file, content)
        return file
    }

    fun sha256(bytes: ByteArray): String = Sha256.hex(bytes)

    fun deleteTree(path: Path) {
        runCatching {
            Files.walk(path).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { p -> runCatching { Files.deleteIfExists(p) } }
            }
        }
    }
}

class FakeJobObject(
    val name: String,
    var assignResult: Boolean = true,
) : WorkerJobObject {
    var assignedPid: Long? = null
    var assignCalls: Int = 0
    var terminateCalls: Int = 0
    var closeCalls: Int = 0
    private var closed = false

    override fun assign(pid: Long): Boolean {
        assignCalls++
        assignedPid = pid
        return assignResult
    }

    override fun terminate() {
        terminateCalls++
    }

    override fun close() {
        closeCalls++
        closed = true
    }

    override fun isClosed(): Boolean = closed
}

class FakeJobObjectPort(var assignResult: Boolean = true) : WorkerJobObjectPort {
    val created = ArrayList<FakeJobObject>()

    override fun createKillOnClose(name: String): WorkerJobObject {
        val obj = FakeJobObject(name, assignResult)
        created.add(obj)
        return obj
    }

    fun last(): FakeJobObject = created.last()
}

class FakeChild(override val pid: Long = 4_242L) : WorkerProcessChild {
    val sent = ArrayList<ByteArray>()
    var alive = true
    var closed = false
    var gracefulStops = 0
    var terminateTreeCalls = 0
    var closeCalls = 0
    var sendFailure: Throwable? = null
    var beforeSend: (() -> Unit)? = null
    var beforeGracefulStop: (() -> Unit)? = null

    override fun send(frame: ByteArray) {
        beforeSend?.invoke()
        sendFailure?.let { throw it }
        sent.add(frame.copyOf())
    }

    override fun isAlive(): Boolean = alive && !closed

    override fun requestGracefulStop() {
        beforeGracefulStop?.invoke()
        gracefulStops++
    }

    override fun terminateTree() {
        terminateTreeCalls++
        alive = false
    }

    override fun close() {
        closeCalls++
        closed = true
    }
}

class FakeProcessPort : WorkerProcessPort {
    val launches = ArrayList<WorkerLaunchSpec>()
    val children = ArrayList<FakeChild>()
    private val listeners = ArrayList<WorkerChildListener>()
    var launchFailure: Throwable? = null
    var beforeLaunch: (() -> Unit)? = null

    override fun launch(spec: WorkerLaunchSpec, listener: WorkerChildListener): WorkerProcessChild {
        beforeLaunch?.invoke()
        launches.add(spec)
        launchFailure?.let { throw it }
        val child = FakeChild(pid = 1_000L + launches.size)
        children.add(child)
        listeners.add(listener)
        return child
    }

    fun listener(index: Int = children.lastIndex): WorkerChildListener = listeners[index]

    fun feed(bytes: ByteArray, index: Int = children.lastIndex) {
        listeners[index].onFrame(bytes)
    }

    fun crash(code: Int? = 137, index: Int = children.lastIndex) {
        children[index].alive = false
        listeners[index].onExit(code)
    }

    fun gracefulExit(code: Int? = 0, index: Int = children.lastIndex) {
        children[index].alive = false
        listeners[index].onExit(code)
    }

    fun lastChild(): FakeChild = children.last()
    fun lastLaunch(): WorkerLaunchSpec = launches.last()
}
