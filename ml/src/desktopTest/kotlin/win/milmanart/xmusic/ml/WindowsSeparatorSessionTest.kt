package win.milmanart.xmusic.ml

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.platformLocked
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

private fun defaultFakeBuffers(): List<BufferSpec> = listOf(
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

class WindowsSeparatorSessionTest {

    private class FakeStft : SeparatorStft {
        var forwardCalls: Int = 0
        var inverseCalls: Int = 0
        var lastForwardFrames: Int = 0
        var lastInverseFrames: Int = 0
        var lastCompensate: Float = 0f
        var forwardResult: Boolean = true
        var inverseResult: Boolean = true
        var nonFiniteForward: Boolean = false

        override fun forward(pcm48: ShortArray, frames: Int, specOut: FloatArray): Boolean {
            forwardCalls++
            lastForwardFrames = frames
            if (!forwardResult) return false
            if (nonFiniteForward) {
                specOut[0] = Float.NaN
                return true
            }
            specOut[0] = pcm48[0].toFloat()
            specOut[1] = pcm48[1].toFloat()
            return true
        }

        override fun inverse(specIn: FloatArray, compensate: Float, pcm48Out: ShortArray, framesOut: Int): Boolean {
            inverseCalls++
            lastCompensate = compensate
            lastInverseFrames = framesOut
            if (!inverseResult) return false
            pcm48Out[0] = specIn[0].toInt().toShort()
            pcm48Out[1] = specIn[1].toInt().toShort()
            return true
        }
    }

    private data class FakeRunState(val epoch: Long, val abortSignal: CompletableDeferred<Unit>?)

    private class FakeSeparatorMlSession(
        override val modelId: String = "focus-mdx",
        override val modelVersion: String = "1.0.0",
        override val requested: RequestedPlacement,
        initialPlacement: PlacementReport = PlacementReport.assess(
            requested,
            ActualPlacement(),
            listOf(PlacementEvidence(PlacementEvidenceKind.NONE)),
        ),
        override val buffers: List<BufferSpec> = defaultFakeBuffers(),
        var placementAfterRun: PlacementReport? = null,
    ) : MlSession {
        @Volatile override var placement: PlacementReport = initialPlacement
        private val lock = Any()
        private var epochValue: Long = 0L
        private var closed: Boolean = false
        private var activeCount: Int = 0
        private var abortCode: MlErrorCode? = null
        private var abortSignal: CompletableDeferred<Unit>? = null
        private var idleSignal: CompletableDeferred<Unit>? = null

        @Volatile var blockRun: Boolean = false
        @Volatile var runStartedCount: Int = 0
        val runMarkers = ArrayList<Int>()
        var throwOnRun: MlException? = null
        var nonfiniteOutput: Boolean = false
        var onRun: (() -> Unit)? = null
        var runCalls: Int = 0
        var cancelCalls: Int = 0
        var releaseCalls: Int = 0
        var advanceEpochCalls: Int = 0

        override val epoch: Long get() = platformLocked(lock) { epochValue }
        override val activeRuns: Int get() = platformLocked(lock) { activeCount }
        override val isClosed: Boolean get() = platformLocked(lock) { closed }
        override val isReleasing: Boolean get() = false

        fun unblock() {
            platformLocked(lock) { abortSignal?.complete(Unit); Unit }
        }

        override suspend fun run(
            inputs: Map<String, FloatArray>,
            outputs: Map<String, FloatArray>,
            epoch: Long?,
            deadlineMonoMs: Long?,
        ): RunReport {
            val input = inputs["input"] ?: throw MlException(MlErrorCode.INVALID_INPUT, "missing input")
            val output = outputs["output"] ?: throw MlException(MlErrorCode.INVALID_OUTPUT, "missing output")
            if (input.size != WindowsMdxGrid.SPEC_FLOATS || output.size != WindowsMdxGrid.SPEC_FLOATS) {
                throw MlException(MlErrorCode.INVALID_INPUT, "unexpected spectrum size ${input.size}/${output.size}")
            }
            if (epoch != null) {
                val expectedEpoch = epoch
                platformLocked(lock) {
                    if (expectedEpoch != epochValue) {
                        throw MlException(MlErrorCode.STALE_EPOCH, "stale epoch $expectedEpoch != $epochValue")
                    }
                }
            }
            val state = platformLocked(lock) {
                if (closed) throw MlException(MlErrorCode.SESSION_CLOSED, "closed")
                runCalls++
                activeCount++
                abortCode = null
                val signal = CompletableDeferred<Unit>()
                abortSignal = signal
                FakeRunState(epochValue, signal)
            }
            runStartedCount = runStartedCount + 1
            onRun?.invoke()
            val marker = input[0].toInt()
            platformLocked(lock) { runMarkers.add(marker); Unit }
            try {
                if (blockRun) {
                    state.abortSignal?.await()
                }
                val abort = platformLocked(lock) { abortCode }
                if (abort != null) throw MlException(abort, "fake ML aborted with $abort")
                throwOnRun?.let { throw it }
                if (nonfiniteOutput) {
                    output[0] = Float.NaN
                } else {
                    output[0] = input[0]
                    output[1] = input[1]
                }
                placementAfterRun?.let { placement = it }
                return RunReport(modelId, modelVersion, state.epoch, 0L, 1L)
            } finally {
                platformLocked(lock) {
                    activeCount--
                    if (activeCount == 0) {
                        val signal = idleSignal
                        idleSignal = null
                        signal?.complete(Unit)
                    }
                }
            }
        }

        override fun advanceEpoch(newEpoch: Long) {
            platformLocked(lock) {
                if (closed) throw MlException(MlErrorCode.SESSION_CLOSED, "closed")
                if (newEpoch <= epochValue) throw MlException(MlErrorCode.INVALID_EPOCH, "invalid epoch $newEpoch")
                epochValue = newEpoch
                advanceEpochCalls++
                if (activeCount > 0 && abortCode == null) {
                    abortCode = MlErrorCode.STALE_EPOCH
                    abortSignal?.complete(Unit)
                }
            }
        }

        override suspend fun cancel() {
            val signal = platformLocked(lock) {
                cancelCalls++
                if (activeCount > 0 && abortCode == null) {
                    abortCode = MlErrorCode.CANCELLED
                    abortSignal?.complete(Unit)
                }
                if (activeCount == 0) null else (idleSignal ?: CompletableDeferred<Unit>().also { idleSignal = it })
            }
            signal?.await()
        }

        override suspend fun release() {
            platformLocked(lock) {
                releaseCalls++
                closed = true
                activeCount = 0
                val signal = idleSignal
                idleSignal = null
                signal?.complete(Unit)
                Unit
            }
        }

    }

    private fun requestedFor(device: ComputeDevice): RequestedPlacement =
        RequestedPlacement(
            deviceId = device.id,
            accelerator = device.accelerator,
            backend = device.backend,
            provider = device.backend.provider,
            strict = false,
        )

    private fun gpuDevice(): ComputeDevice = testDevice(
        id = "test:gpu:0",
        accelerator = Accelerator.GPU,
        backend = Backend.ORT_DML,
        precisions = setOf(Precision.FP32, Precision.FP16),
        formats = setOf(ModelFormat.ONNX),
    )

    private fun verifiedPlacement(requested: RequestedPlacement, accelerator: String): PlacementReport =
        PlacementReport.assess(
            requested = requested,
            actual = ActualPlacement(
                listOf(
                    ProviderAssignment(
                        provider = if (accelerator == "GPU") "DmlExecutionProvider" else "CPUExecutionProvider",
                        accelerator = if (accelerator == "GPU") Accelerator.GPU else Accelerator.CPU,
                        nodeCount = 12,
                    ),
                ),
            ),
            evidence = listOf(
                PlacementEvidence(
                    if (accelerator == "GPU") PlacementEvidenceKind.PROFILER_NODE_ASSIGNMENT
                    else PlacementEvidenceKind.LOAD_SUCCEEDED,
                    "test placement",
                ),
            ),
        )

    private fun window(marker: Int = 250): ShortArray =
        ShortArray(WindowsMdxGrid.CHUNK_48 * 2).also {
            it[0] = marker.toShort()
            it[1] = (-marker).toShort()
        }

    private fun outSentinel(): ShortArray = ShortArray(WindowsMdxGrid.STEP_48 * 2) { (-7).toShort() }

    private fun makeSession(
        stft: FakeStft = FakeStft(),
        ml: FakeSeparatorMlSession? = null,
        device: ComputeDevice? = null,
        clock: MonoClock = { Platform.monoMs() },
        idleUnloadMs: Long = 300_000L,
        maxPendingCalls: Int = 8,
        watchdogScope: CoroutineScope? = null,
        watchdogIntervalMs: Long = 1_000L,
        initialEpoch: Long = 0L,
    ): Pair<WindowsSeparatorSession, FakeSeparatorMlSession> {
        val resolvedDevice = device ?: gpuDevice()
        val fakeMl = ml ?: FakeSeparatorMlSession(requested = requestedFor(resolvedDevice))
        val session = WindowsSeparatorSession(
            session = fakeMl,
            stft = stft,
            clock = clock,
            grid = AudioSpec.Mdx48k,
            idleUnloadMs = idleUnloadMs,
            initialEpoch = initialEpoch,
            maxPendingCalls = maxPendingCalls,
            watchdogScope = watchdogScope,
            watchdogIntervalMs = watchdogIntervalMs,
        )
        return session to fakeMl
    }

    @Test
    fun standardGridCompensationAndPcmConversion(): Unit = runBlocking {
        val stft = FakeStft()
        val device = gpuDevice()
        val requested = requestedFor(device)
        val fakeMl = FakeSeparatorMlSession(
            requested = requested,
            placementAfterRun = verifiedPlacement(requested, "GPU"),
        )
        val (session, _) = makeSession(stft, fakeMl, device)
        val window = window(1234)
        val out = outSentinel()
        val result = session.separate(window, out, ahead = { Long.MAX_VALUE }, epoch = 0L)
        val separated = assertIs<SeparationResult.Separated>(result)
        assertEquals(0L, separated.epoch)
        assertEquals(WindowsMdxGrid.STEP_48, separated.outFrames)
        assertEquals(WindowsMdxGrid.CHUNK_48, stft.lastForwardFrames)
        assertEquals(WindowsMdxGrid.STEP_48, stft.lastInverseFrames)
        assertEquals(WindowsMdxGrid.COMPENSATE, stft.lastCompensate)
        assertEquals(1, stft.forwardCalls)
        assertEquals(1, stft.inverseCalls)
        assertEquals(1, fakeMl.runCalls)
        assertEquals(1234, out[0].toInt())
        assertEquals(-1234, out[1].toInt())
        assertEquals(out.size, WindowsMdxGrid.STEP_48 * 2)
        // Placement reporting comes from the ML session evidence; verified only when report verifies it.
        val descriptor = session.device
        assertEquals(Accelerator.GPU, descriptor.accelerator)
        assertEquals(Backend.ORT_DML, descriptor.backend)
        assertEquals("GPU (DirectML)", descriptor.label)
        assertTrue(descriptor.verifiedAccelerator)
        assertEquals(PlacementStatus.Verified, descriptor.placement?.status)

        // Unverified placement is reported honestly as not verified.
        val weakMl = FakeSeparatorMlSession(requested = requested)
        val (weakSession, _) = makeSession(FakeStft(), weakMl, device)
        val weakOut = outSentinel()
        val weakResult = weakSession.separate(window, weakOut, epoch = 0L)
        assertIs<SeparationResult.Separated>(weakResult)
        assertFalse(weakSession.device.verifiedAccelerator)
        assertEquals(PlacementStatus.Unknown, weakSession.device.placement?.status)
    }

    @Test
    fun bufferBoundsAndFailurePathsLeaveOutputUntouched(): Unit = runBlocking {
        val stft = FakeStft()
        val fakeMl = FakeSeparatorMlSession(requested = requestedFor(gpuDevice()))
        val (session, _) = makeSession(stft, fakeMl)
        val out = outSentinel()
        assertUntouched(out)

        val badWindow = session.separate(ShortArray(10), out, epoch = 0L)
        val badWindowFailure = assertIs<SeparationResult.Failed>(badWindow)
        assertEquals(SeparationReasons.INVALID_BUFFER, badWindowFailure.reasonCode)
        assertUntouched(out)

        val badOut = session.separate(window(5), ShortArray(4), epoch = 0L)
        assertEquals(
            SeparationReasons.INVALID_BUFFER,
            assertIs<SeparationResult.Failed>(badOut).reasonCode,
        )
        assertEquals(0, stft.forwardCalls)
        assertEquals(0, fakeMl.runCalls)

        stft.forwardResult = false
        val fwdFail = session.separate(window(), out, epoch = 0L)
        assertEquals(
            WindowsSeparatorReasons.STFT_FAILED,
            assertIs<SeparationResult.Failed>(fwdFail).reasonCode,
        )
        assertUntouched(out)
        stft.forwardResult = true

        stft.nonFiniteForward = true
        val nonFiniteInput = session.separate(window(), out, epoch = 0L)
        assertEquals(
            WindowsSeparatorReasons.NON_FINITE_SPECTRUM,
            assertIs<SeparationResult.Failed>(nonFiniteInput).reasonCode,
        )
        assertUntouched(out)
        stft.nonFiniteForward = false

        fakeMl.nonfiniteOutput = true
        val nonFiniteOutput = session.separate(window(), out, epoch = 0L)
        assertEquals(
            WindowsSeparatorReasons.NON_FINITE_SPECTRUM,
            assertIs<SeparationResult.Failed>(nonFiniteOutput).reasonCode,
        )
        assertUntouched(out)
        fakeMl.nonfiniteOutput = false

        fakeMl.throwOnRun = MlException(MlErrorCode.RUN_FAILED, "backend boom")
        val backendFail = session.separate(window(), out, epoch = 0L)
        assertEquals(
            SeparationReasons.BACKEND_FAILED,
            assertIs<SeparationResult.Failed>(backendFail).reasonCode,
        )
        assertUntouched(out)
        fakeMl.throwOnRun = null

        stft.inverseResult = false
        val invFail = session.separate(window(), out, epoch = 0L)
        assertEquals(
            WindowsSeparatorReasons.STFT_FAILED,
            assertIs<SeparationResult.Failed>(invFail).reasonCode,
        )
        assertUntouched(out)
        stft.inverseResult = true

        // Successful call after failures still works and updates out.
        val ok = session.separate(window(77), out, epoch = 0L)
        assertIs<SeparationResult.Separated>(ok)
        assertEquals(77, out[0].toInt())
    }

    @Test
    fun staleEpochAdvanceAndCancelRejectStaleOutput(): Unit = runBlocking {
        val device = gpuDevice()
        val stft = FakeStft()
        val fakeMl = FakeSeparatorMlSession(requested = requestedFor(device))
        val (session, _) = makeSession(stft, fakeMl, device)
        val out = outSentinel()
        val stale = session.separate(window(), out, epoch = 3L)
        val staleCancelled = assertIs<SeparationResult.Cancelled>(stale)
        assertEquals(SeparationReasons.STALE_EPOCH, staleCancelled.reasonCode)
        assertEquals(3L, staleCancelled.epoch)
        assertUntouched(out)
        assertEquals(0, stft.forwardCalls)

        // In-flight seek: advanceEpoch cancels the ML run; output is not modified.
        fakeMl.blockRun = true
        val run = async(Dispatchers.Default) { session.separate(window(11), out, epoch = 0L) }
        withTimeout(3_000L) {
            while (fakeMl.runStartedCount < 1) delay(5L)
        }
        session.advanceEpoch(1L)
        val cancelled = withTimeout(3_000L) { run.await() }
        val cancelledResult = assertIs<SeparationResult.Cancelled>(cancelled)
        assertEquals(SeparationReasons.STALE_EPOCH, cancelledResult.reasonCode)
        assertEquals(0L, cancelledResult.epoch)
        assertUntouched(out)
        assertEquals(1, session.epoch)
        assertTrue(fakeMl.advanceEpochCalls >= 1)
        val invalidEpoch = try {
            session.advanceEpoch(1L)
            null
        } catch (e: MlException) {
            e
        }
        assertEquals(MlErrorCode.INVALID_EPOCH, invalidEpoch?.code)

        // Session remains usable on the new epoch.
        fakeMl.blockRun = false
        fakeMl.unblock()
        val ok = session.separate(window(22), out, epoch = 1L)
        assertIs<SeparationResult.Separated>(ok)
        assertEquals(22, out[0].toInt())

        // cancel() cancels in-flight work, returns Cancelled, and leaves the session usable.
        fakeMl.blockRun = true
        val out2 = outSentinel()
        val cancelRun = async(Dispatchers.Default) { session.separate(window(33), out2, epoch = 1L) }
        val startedBefore = fakeMl.runStartedCount
        withTimeout(3_000L) {
            while (fakeMl.runStartedCount <= startedBefore) delay(5L)
        }
        session.cancel()
        val cancelResult = withTimeout(3_000L) { cancelRun.await() }
        val cancelCancelled = assertIs<SeparationResult.Cancelled>(cancelResult)
        assertEquals(SeparationReasons.CANCELLED, cancelCancelled.reasonCode)
        assertUntouched(out2)
        assertTrue(fakeMl.cancelCalls >= 1)
        fakeMl.blockRun = false
        fakeMl.unblock()
        val ok2 = session.separate(window(44), out2, epoch = 1L)
        assertIs<SeparationResult.Separated>(ok2)
        assertEquals(44, out2[0].toInt())
    }

    @Test
    fun deadlineAndPriorityScheduling(): Unit = runBlocking {
        var clock = 1_000L
        val device = gpuDevice()
        val stft = FakeStft()
        val fakeMl = FakeSeparatorMlSession(requested = requestedFor(device))
        val (session, _) = makeSession(stft, fakeMl, device, clock = { clock })
        val out = outSentinel()
        val past = session.separate(window(), out, epoch = 0L, deadlineMonoMs = 500L)
        assertEquals(
            WindowsSeparatorReasons.DEADLINE_EXCEEDED,
            assertIs<SeparationResult.Failed>(past).reasonCode,
        )
        assertUntouched(out)
        assertEquals(0, stft.forwardCalls)

        // Clock advances during inference: result is rejected as deadline exceeded, output untouched.
        fakeMl.onRun = { clock = 2_000L }
        clock = 1_100L
        val during = session.separate(window(), out, epoch = 0L, deadlineMonoMs = 1_500L)
        assertEquals(
            WindowsSeparatorReasons.DEADLINE_EXCEEDED,
            assertIs<SeparationResult.Failed>(during).reasonCode,
        )
        assertUntouched(out)
        fakeMl.onRun = null
        clock = 3_000L

        // ahead() priority: lower ahead runs next after the active call completes.
        fakeMl.runMarkers.clear()
        fakeMl.blockRun = true
        val order = ArrayList<Int>()
        val windows = (1..3).map { window(it) }
        val outputs = (1..3).map { outSentinel() }
        val first = async(Dispatchers.Default) { session.separate(windows[0], outputs[0], ahead = { 100L }, epoch = 0L) }
        withTimeout(3_000L) {
            while (fakeMl.runStartedCount < 1) delay(5L)
        }
        val second = async(Dispatchers.Default) { session.separate(windows[1], outputs[1], ahead = { 50L }, epoch = 0L) }
        val third = async(Dispatchers.Default) { session.separate(windows[2], outputs[2], ahead = { 10L }, epoch = 0L) }
        delay(100L)
        fakeMl.blockRun = false
        fakeMl.unblock()
        assertIs<SeparationResult.Separated>(withTimeout(3_000L) { first.await() })
        assertIs<SeparationResult.Separated>(withTimeout(3_000L) { second.await() })
        assertIs<SeparationResult.Separated>(withTimeout(3_000L) { third.await() })
        order.addAll(fakeMl.runMarkers)
        assertEquals(listOf(1, 3, 2), order)
        assertEquals(1, outputs[0][0].toInt())
        assertEquals(2, outputs[1][0].toInt())
        assertEquals(3, outputs[2][0].toInt())

        // Bounded queue rejects excess pending work honestly.
        val smallMl = FakeSeparatorMlSession(requested = requestedFor(device))
        val (smallSession, _) = makeSession(FakeStft(), smallMl, device, maxPendingCalls = 2)
        smallMl.blockRun = true
        val running = async(Dispatchers.Default) { smallSession.separate(window(1), outSentinel(), epoch = 0L) }
        withTimeout(3_000L) {
            while (smallMl.runStartedCount < 1) delay(5L)
        }
        val queued = async(Dispatchers.Default) { smallSession.separate(window(2), outSentinel(), epoch = 0L) }
        delay(100L)
        val rejectedOut = outSentinel()
        val rejected = smallSession.separate(window(3), rejectedOut, epoch = 0L)
        assertEquals(
            WindowsSeparatorReasons.QUEUE_FULL,
            assertIs<SeparationResult.Failed>(rejected).reasonCode,
        )
        assertUntouched(rejectedOut)
        smallMl.blockRun = false
        smallMl.unblock()
        assertIs<SeparationResult.Separated>(withTimeout(3_000L) { running.await() })
        assertIs<SeparationResult.Separated>(withTimeout(3_000L) { queued.await() })
    }

    @Test
    fun idleUnloadAfter300SecondsAndWatchdog(): Unit = runBlocking {
        var clock = 10_000L
        val device = gpuDevice()
        val stft = FakeStft()
        val requested = requestedFor(device)
        val fakeMl = FakeSeparatorMlSession(
            requested = requested,
            placementAfterRun = verifiedPlacement(requested, "GPU"),
        )
        val (session, _) = makeSession(stft, fakeMl, device, clock = { clock }, idleUnloadMs = 300_000L)
        val out = outSentinel()
        assertIs<SeparationResult.Separated>(session.separate(window(9), out, epoch = 0L))
        assertFalse(session.isClosed)
        clock += 299_999L
        assertFalse(session.checkIdle(clock))
        assertFalse(session.isClosed)
        clock += 1L
        assertTrue(session.checkIdle(clock))
        assertTrue(session.isClosed)
        assertTrue(fakeMl.releaseCalls >= 1)
        assertEquals(1, fakeMl.releaseCalls)
        assertTrue(fakeMl.cancelCalls >= 1)
        val after = outSentinel()
        val closed = session.separate(window(10), after, epoch = 0L)
        assertEquals(
            SeparationReasons.SESSION_CLOSED,
            assertIs<SeparationResult.Failed>(closed).reasonCode,
        )
        assertUntouched(after)
        session.release()
        assertEquals(1, fakeMl.releaseCalls)

        // Automatic watchdog release when a host scope is provided.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val watchMl = FakeSeparatorMlSession(requested = requested)
            val (watchSession, _) = makeSession(
                FakeStft(),
                watchMl,
                device,
                clock = { Platform.monoMs() },
                idleUnloadMs = 60L,
                watchdogScope = scope,
                watchdogIntervalMs = 10L,
            )
            assertIs<SeparationResult.Separated>(watchSession.separate(window(3), outSentinel(), epoch = 0L))
            withTimeout(3_000L) {
                while (!watchSession.isClosed) delay(10L)
            }
            assertTrue(watchMl.releaseCalls >= 1)
            assertTrue(watchSession.isClosed)
        } finally {
            scope.cancel()
        }
    }

    private class FakeWindowsBridge(
        private val device: ComputeDevice,
    ) : WindowsDirectMlBridge {
        override val id: String = "fake-windows-bridge"
        override val version: String = "1.0.0"
        var ortAvailable: Boolean = true
        var support: RuntimeSupport = RuntimeSupport.Supported(device.backend, device.accelerator)
        var loadFailure: MlException? = null
        var loadCalls: Int = 0
        var sessionFactory: () -> MlSession = {
            FakeSeparatorMlSession(
                requested = RequestedPlacement(
                    deviceId = device.id,
                    accelerator = device.accelerator,
                    backend = device.backend,
                    provider = device.backend.provider,
                    strict = false,
                ),
            )
        }

        override suspend fun adapterStatus(): DirectMlAdapterStatus = DirectMlAdapterStatus(
            wired = ortAvailable,
            ortAvailable = ortAvailable,
            directMlProviderAvailable = ortAvailable,
            runtimeVersion = "1.0.0",
            reasonCode = if (ortAvailable) null else ReasonCode.RUNTIME_MISSING,
            message = if (ortAvailable) "" else "ORT missing",
        )

        override suspend fun devices(): List<ComputeDevice> = if (ortAvailable) listOf(device) else emptyList()

        override suspend fun probe(): RuntimeProbe = RuntimeProbe(
            runtimeId = id,
            runtimeVersion = version,
            available = ortAvailable,
            devices = if (ortAvailable) listOf(device) else emptyList(),
            detail = "fake bridge",
            unavailableReason = if (ortAvailable) "" else "ORT missing",
        )

        override fun supports(model: ModelDescriptor, device: ComputeDevice): RuntimeSupport = support

        override suspend fun load(model: VerifiedModel, device: ComputeDevice, options: LoadOptions): MlSession {
            loadCalls++
            loadFailure?.let { throw it }
            return sessionFactory()
        }

        override fun capabilityStates(): Map<FeatureKey, FeatureState> = emptyMap()
    }

    private fun verifiedModelFor(device: ComputeDevice): VerifiedModel {
        val descriptor = testDescriptor()
        val bytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val result = runBlocking {
            MlModelRegistry(ModelManifest(models = listOf(descriptor))).install(
                descriptor.id,
                descriptor.version,
                device,
                consent = true,
                source = MapArtifactSource(mapOf("model.onnx" to bytes)),
            )
        }
        return assertIs<InstallResult.Installed>(result).model
    }

    @Test
    fun providerPlacementDryFallbackAndReloadAfterIdle(): Unit = runBlocking {
        val device = gpuDevice()
        val requested = requestedFor(device)
        val bridge = FakeWindowsBridge(device)
        val model = verifiedModelFor(device)
        var clock = 5_000L
        var lastSession: FakeSeparatorMlSession? = null
        bridge.sessionFactory = {
            FakeSeparatorMlSession(
                requested = requested,
                placementAfterRun = verifiedPlacement(requested, "GPU"),
            ).also { lastSession = it }
        }
        val stft = FakeStft()
        val provider = WindowsSeparatorProvider(
            bridge = bridge,
            model = model,
            computeDevice = device,
            stft = stft,
            clock = { clock },
            idleUnloadMs = 300_000L,
        )
        assertTrue(provider.refreshAvailability())
        assertTrue(provider.available)
        assertEquals("windows-focus-worker", provider.providerId)
        assertEquals("focus-mdx", provider.modelId)
        assertEquals(AudioSpec.Mdx48k, provider.grid)
        assertEquals(WindowsMdxGrid.STEP_48, provider.grid.stepFrames)

        val out = outSentinel()
        val oneShot = provider.separate(window(55), out, ahead = { 0L })
        assertTrue(oneShot)
        assertEquals(55, out[0].toInt())
        assertEquals(1, bridge.loadCalls)
        // After one-shot release the session placement evidence is revoked; provider can reload.
        assertFalse(provider.device.verifiedAccelerator)
        assertTrue(provider.available)

        // Session lifecycle via provider + idle release after 300s.
        val session = provider.openSession(SeparatorOpenOptions(initialEpoch = 0L))
        val sessionOut = outSentinel()
        assertIs<SeparationResult.Separated>(session.separate(window(66), sessionOut, epoch = 0L))
        assertEquals(66, sessionOut[0].toInt())
        assertTrue(session.device.verifiedAccelerator)
        assertEquals("GPU (DirectML)", session.device.label)
        assertTrue(provider.device.verifiedAccelerator)
        assertEquals(2, bridge.loadCalls)
        val fakeSession = lastSession!!
        // Not idle yet.
        clock += 299_999L
        assertFalse((session as WindowsSeparatorSession).checkIdle(clock))
        clock += 1L
        assertTrue((session as WindowsSeparatorSession).checkIdle(clock))
        assertTrue(session.isClosed)
        assertEquals(1, fakeSession.releaseCalls)
        assertTrue(fakeSession.cancelCalls >= 1)
        assertFalse(provider.device.verifiedAccelerator)
        assertTrue(provider.available)
        // Provider reloads a fresh ML session on demand after the idle unload.
        val reloaded = provider.openSession()
        assertEquals(3, bridge.loadCalls)
        val reloadedOut = outSentinel()
        assertIs<SeparationResult.Separated>(reloaded.separate(window(68), reloadedOut, epoch = 0L))
        assertEquals(68, reloadedOut[0].toInt())

        // Dry fallback: load failure => false and caller output untouched.
        bridge.loadFailure = MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "runtime missing")
        val dryOut = outSentinel()
        assertFalse(provider.separate(window(70), dryOut, ahead = { 0L }))
        assertUntouched(dryOut)
        assertFalse(provider.available)
        bridge.ortAvailable = false
        assertFalse(provider.refreshAvailability())
        bridge.ortAvailable = true
        bridge.support = RuntimeSupport.Unsupported("runtime_unavailable", "missing")
        assertFalse(provider.refreshAvailability())
    }

    private fun assertUntouched(out: ShortArray) {
        assertTrue(out.all { it == (-7).toShort() }, "output buffer must not be modified on failure/cancellation")
    }
}
