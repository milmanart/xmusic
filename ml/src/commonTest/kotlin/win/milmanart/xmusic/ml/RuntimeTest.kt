package win.milmanart.xmusic.ml

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RuntimeTest {

    private val testModelBytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)

    private suspend fun installModel(
        descriptor: ModelDescriptor = testDescriptor(),
        device: ComputeDevice = testDevice(),
    ): VerifiedModel {
        val registry = MlModelRegistry(ModelManifest(models = listOf(descriptor)))
        val result = registry.install(
            descriptor.id, descriptor.version, device, consent = true,
            source = CountingSource(mapOf("model.onnx" to testModelBytes)),
        )
        return assertIsInstalled(result).model
    }

    private fun assertIsInstalled(result: InstallResult): InstallResult.Installed {
        assertTrue(result is InstallResult.Installed, "expected Installed, got $result")
        return result as InstallResult.Installed
    }

    private fun inputArray(value: Float = 1f): FloatArray = FloatArray(TEST_ELEMENTS) { value }

    @Test
    fun probeSupportsAndLoadLifecycle() = runSuspend {
        val device = testDevice()
        val model = installModel(device = device)
        val fake = FakeMlRuntime()

        fake.available = false
        fake.unavailableReason = "native runtime missing"
        val probeDown = fake.probe()
        assertFalse(probeDown.available)
        assertEquals("native runtime missing", probeDown.unavailableReason)
        assertTrue(probeDown.devices.isEmpty())
        assertEquals("fake-runtime", probeDown.runtimeId)
        assertEquals("1.0.0", probeDown.runtimeVersion)
        assertTrue(fake.supports(model.descriptor, device) is RuntimeSupport.Unsupported)
        val unavailable = assertFailsWith<MlException> { fake.load(model, device) }
        assertEquals(MlErrorCode.RUNTIME_UNAVAILABLE, unavailable.code)

        fake.available = true
        val probeUp = fake.probe()
        assertTrue(probeUp.available)
        assertEquals(1, probeUp.devices.size)
        val supported = fake.supports(model.descriptor, device)
        assertTrue(supported is RuntimeSupport.Supported)
        assertEquals(Backend.ORT_XNNPACK, (supported as RuntimeSupport.Supported).backend)
        assertEquals(Accelerator.CPU, supported.accelerator)

        val badDevice = device.copy(supportedFormats = setOf(ModelFormat.TFLITE))
        assertTrue(fake.supports(model.descriptor, badDevice) is RuntimeSupport.Unsupported)
        assertEquals(MlErrorCode.INCOMPATIBLE_DEVICE, assertFailsWith<MlException> { fake.load(model, badDevice) }.code)

        fake.loadFailure = MlException(MlErrorCode.LOAD_FAILED, "driver init failed")
        val loadFailed = assertFailsWith<MlException> { fake.load(model, device) }
        assertEquals(MlErrorCode.LOAD_FAILED, loadFailed.code)
        fake.loadFailure = null
        assertEquals(3, fake.loadCount)

        val session = fake.load(model, device)
        assertEquals(model.modelId, session.modelId)
        assertEquals(model.version, session.modelVersion)
        assertEquals(0L, session.epoch)
        assertEquals(0, session.activeRuns)
        assertFalse(session.isClosed)
        // CPU request with LOAD_SUCCEEDED evidence is Verified; NPU/GPU would be Unknown with that evidence alone.
        assertEquals(Accelerator.CPU, session.requested.accelerator)
        assertEquals(PlacementStatus.Verified, session.placement.status)
        session.release()
    }

    @Test
    fun runCopiesOutputsAndExposesReusableBufferMetadata() = runSuspend {
        val device = testDevice()
        val model = installModel(device = device)
        var now = 1000L
        val fake = FakeMlRuntime(clock = { now })
        val session = fake.load(model, device)

        assertEquals(2, session.buffers.size)
        val inputSpec = session.buffers.first { it.direction == TensorDirection.INPUT }
        assertEquals("input", inputSpec.name)
        assertEquals(DataType.FLOAT32, inputSpec.dtype)
        assertEquals(listOf(1, 4, 8, 8), inputSpec.shape)
        assertEquals(TensorLayout.NCHW, inputSpec.layout)
        assertEquals(TEST_ELEMENTS, inputSpec.capacityElements)
        assertEquals(BufferLifetime.PER_CALL, inputSpec.lifetime)
        val outputSpec = session.buffers.first { it.direction == TensorDirection.OUTPUT }
        assertEquals("output", outputSpec.name)
        assertEquals(TEST_ELEMENTS, outputSpec.capacityElements)

        // Helper from FutureProviders.kt allocates outputs from buffer metadata.
        val allocated = MlSessionBuffers.allocateOutputs(session)
        assertEquals(setOf("output"), allocated.keys)
        assertEquals(TEST_ELEMENTS, allocated.getValue("output").size)
        assertEquals("output", MlSessionBuffers.firstOutputName(session))

        val input = FloatArray(TEST_ELEMENTS) { it.toFloat() }
        val output = FloatArray(TEST_ELEMENTS)
        val report = session.run(mapOf("input" to input), mapOf("output" to output), epoch = 0)
        assertEquals(model.modelId, report.modelId)
        assertEquals(model.version, report.modelVersion)
        assertEquals(0L, report.epoch)
        assertEquals(1000L, report.startedMonoMs)
        assertEquals(1000L, report.finishedMonoMs)
        assertEquals(0L, report.elapsedMs)
        assertEquals(input.toList(), output.toList())
        assertEquals(1, fake.runCount)
        assertEquals(0, session.activeRuns)

        now = 1050L
        val second = session.run(mapOf("input" to input), mapOf("output" to output))
        assertEquals(0L, second.epoch)
        assertEquals(1050L, second.finishedMonoMs)
        assertEquals(2, fake.runCount)
        session.release()
    }

    @Test
    fun runRejectsWrongIoShapesAndDtype() = runSuspend {
        val device = testDevice()
        val model = installModel(device = device)
        val fake = FakeMlRuntime()
        val session = fake.load(model, device)
        val goodIn = inputArray()
        val goodOut = FloatArray(TEST_ELEMENTS)

        assertEquals(MlErrorCode.INVALID_INPUT, assertFailsWith<MlException> { session.run(emptyMap(), mapOf("output" to goodOut)) }.code)
        assertEquals(
            MlErrorCode.INVALID_INPUT,
            assertFailsWith<MlException> { session.run(mapOf("input" to goodIn, "extra" to goodIn), mapOf("output" to goodOut)) }.code,
        )
        assertEquals(
            MlErrorCode.INVALID_INPUT,
            assertFailsWith<MlException> { session.run(mapOf("input" to FloatArray(10)), mapOf("output" to goodOut)) }.code,
        )
        assertEquals(MlErrorCode.INVALID_OUTPUT, assertFailsWith<MlException> { session.run(mapOf("input" to goodIn), emptyMap()) }.code)
        assertEquals(
            MlErrorCode.INVALID_OUTPUT,
            assertFailsWith<MlException> { session.run(mapOf("input" to goodIn), mapOf("output" to goodOut, "extra" to goodOut)) }.code,
        )
        assertEquals(
            MlErrorCode.INVALID_OUTPUT,
            assertFailsWith<MlException> { session.run(mapOf("input" to goodIn), mapOf("output" to FloatArray(255))) }.code,
        )
        assertEquals(0, fake.runCount)
        assertEquals(0, session.activeRuns)
        session.release()

        // Wrong dtype declared by the model I/O spec.
        val badIo = testIo().let { io ->
            io.copy(inputs = listOf(io.inputs.single().copy(dtype = DataType.FLOAT16)))
        }
        val badModel = installModel(
            descriptor = testDescriptor(io = badIo),
            device = device,
        )
        val s2 = FakeMlRuntime().load(badModel, device)
        val err = assertFailsWith<MlException> { s2.run(mapOf("input" to goodIn), mapOf("output" to goodOut)) }
        assertEquals(MlErrorCode.INVALID_INPUT, err.code)
        assertTrue(err.message.orEmpty().contains("FLOAT16"))
        s2.release()
    }

    @Test
    fun runAfterReleaseIsRejectedAndReleaseIsIdempotent() = runSuspend {
        val model = installModel()
        val fake = FakeMlRuntime()
        val session = fake.load(model, testDevice())
        val input = inputArray()
        val output = FloatArray(TEST_ELEMENTS)
        session.release()
        session.release() // idempotent
        assertTrue(session.isClosed)
        assertFalse(session.isReleasing)
        assertEquals(MlErrorCode.SESSION_CLOSED, assertFailsWith<MlException> { session.run(mapOf("input" to input), mapOf("output" to output)) }.code)
        assertEquals(MlErrorCode.SESSION_CLOSED, assertFailsWith<MlException> { session.advanceEpoch(1) }.code)
        assertEquals(0, fake.runCount)
    }

    @Test
    fun runVersusReleaseRaceWaitsForActiveRunBeforeClosing() = runSuspend {
        val model = installModel()
        val fake = FakeMlRuntime()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var hookCalls = 0
        fake.runHook = {
            hookCalls++
            started.complete(Unit)
            gate.await()
        }
        val session = fake.load(model, testDevice())
        val input = inputArray(2f)
        val output = FloatArray(TEST_ELEMENTS)

        val runResult = async { session.run(mapOf("input" to input), mapOf("output" to output), epoch = 0) }
        started.await()
        assertEquals(1, session.activeRuns)

        val releaseJob = launch { session.release() }
        withTimeout(5_000) { while (!session.isReleasing) yield() }
        assertFalse(releaseJob.isCompleted, "release must wait for the active run")
        assertEquals(1, session.activeRuns)
        assertFalse(session.isClosed)

        // New runs are rejected while release is pending.
        assertEquals(
            MlErrorCode.SESSION_CLOSED,
            assertFailsWith<MlException> { session.run(mapOf("input" to input), mapOf("output" to output)) }.code,
        )

        gate.complete(Unit)
        val report = withTimeout(5_000) { runResult.await() }
        assertEquals(0L, report.epoch)
        withTimeout(5_000) { releaseJob.join() }
        assertTrue(session.isClosed)
        assertFalse(session.isReleasing)
        assertEquals(0, session.activeRuns)
        assertEquals(1, hookCalls)
        assertEquals(input.toList(), output.toList())

        assertEquals(
            MlErrorCode.SESSION_CLOSED,
            assertFailsWith<MlException> { session.run(mapOf("input" to input), mapOf("output" to output)) }.code,
        )
        session.release() // idempotent after close
    }

    @Test
    fun advanceEpochDuringRunCancelsStaleRunAndOldEpochCannotWriteOutput() = runSuspend {
        supervisorScope {
            val model = installModel()
            val fake = FakeMlRuntime()
            val started = CompletableDeferred<Unit>()
            var calls = 0
            fake.runHook = {
                if (calls++ == 0) {
                    started.complete(Unit)
                    awaitCancellation()
                }
            }
            val session = fake.load(model, testDevice())
            val input = inputArray(3f)
            val output = FloatArray(TEST_ELEMENTS)

            val staleRun = async { session.run(mapOf("input" to input), mapOf("output" to output), epoch = 0) }
            started.await()
            session.advanceEpoch(1)
            val err = withTimeout(5_000) { assertFailsWith<MlException> { staleRun.await() } }
            assertEquals(MlErrorCode.STALE_EPOCH, err.code)
            // Stale run must not have written outputs.
            assertEquals(0f, output[0])
            assertEquals(1L, session.epoch)
            assertEquals(0, session.activeRuns)

            // Explicit old epoch is rejected without running anything.
            val staleExplicit = assertFailsWith<MlException> {
                session.run(mapOf("input" to input), mapOf("output" to output), epoch = 0)
            }
            assertEquals(MlErrorCode.STALE_EPOCH, staleExplicit.code)
            assertEquals(0f, output[0])

            // Current epoch works and writes outputs.
            val fresh = session.run(mapOf("input" to input), mapOf("output" to output), epoch = 1)
            assertEquals(1L, fresh.epoch)
            assertEquals(3f, output[0])
            assertEquals(2, fake.runCount)

            // Non-increasing epoch is rejected explicitly.
            assertEquals(MlErrorCode.INVALID_EPOCH, assertFailsWith<MlException> { session.advanceEpoch(1) }.code)
            assertEquals(MlErrorCode.INVALID_EPOCH, assertFailsWith<MlException> { session.advanceEpoch(0) }.code)
            session.advanceEpoch(5)
            assertEquals(5L, session.epoch)
            assertEquals(
                MlErrorCode.STALE_EPOCH,
                assertFailsWith<MlException> { session.run(mapOf("input" to input), mapOf("output" to output), epoch = 1) }.code,
            )
            session.release()
        }
    }

    @Test
    fun cancelDuringRunFailsCancelledAndKeepsSessionUsable() = runSuspend {
        supervisorScope {
            val model = installModel()
            val fake = FakeMlRuntime()
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            fake.runHook = {
                if (calls++ == 0) {
                    started.complete(Unit)
                    gate.await()
                }
            }
            val session = fake.load(model, testDevice())
            val input = inputArray(4f)
            val output = FloatArray(TEST_ELEMENTS)

            val firstRun = async { session.run(mapOf("input" to input), mapOf("output" to output)) }
            started.await()
            val cancelJob = launch { session.cancel() }
            val err = withTimeout(5_000) { assertFailsWith<MlException> { firstRun.await() } }
            assertEquals(MlErrorCode.CANCELLED, err.code)
            withTimeout(5_000) { cancelJob.join() }
            assertEquals(0, session.activeRuns)
            assertFalse(session.isClosed)
            assertEquals(0f, output[0])

            // Session stays usable after a plain cancel (epoch unchanged).
            val report = session.run(mapOf("input" to input), mapOf("output" to output))
            assertEquals(0L, report.epoch)
            assertEquals(4f, output[0])
            assertEquals(2, fake.runCount)
            // cancel() on an idle session is a no-op.
            session.cancel()
            assertFalse(session.isClosed)
            session.release()
        }
    }

    @Test
    fun queuedRunFromOldEpochFailsWhenEpochAdvances() = runSuspend {
        supervisorScope {
            val model = installModel()
            val fake = FakeMlRuntime()
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            fake.runHook = { ctx ->
                if (ctx.callIndex == 0) {
                    started.complete(Unit)
                    gate.await()
                }
            }
            val session = fake.load(model, testDevice(), LoadOptions(serializedAccess = true))
            val input = inputArray(5f)
            val out1 = FloatArray(TEST_ELEMENTS)
            val out2 = FloatArray(TEST_ELEMENTS)

            val first = async { session.run(mapOf("input" to input), mapOf("output" to out1), epoch = 0) }
            started.await()
            val queued = async { session.run(mapOf("input" to input), mapOf("output" to out2), epoch = 0) }
            repeat(20) { yield() }
            assertEquals(1, fake.runCount)

            session.advanceEpoch(1)
            val firstErr = withTimeout(5_000) { assertFailsWith<MlException> { first.await() } }
            assertEquals(MlErrorCode.STALE_EPOCH, firstErr.code)
            val queuedErr = withTimeout(5_000) { assertFailsWith<MlException> { queued.await() } }
            assertEquals(MlErrorCode.STALE_EPOCH, queuedErr.code)
            // Queued stale run never started inference.
            assertEquals(1, fake.runCount)
            assertEquals(0f, out1[0])
            assertEquals(0f, out2[0])

            val out3 = FloatArray(TEST_ELEMENTS)
            val fresh = session.run(mapOf("input" to input), mapOf("output" to out3), epoch = 1)
            assertEquals(1L, fresh.epoch)
            assertEquals(5f, out3[0])
            assertEquals(2, fake.runCount)
            session.release()
        }
    }

    @Test
    fun serializedAccessOptionIsHonored() = runSuspend {
        val model = installModel()
        val device = testDevice()
        val input = inputArray(1f)

        // serializedAccess = true (default): second run waits for the first.
        val fakeSerial = FakeMlRuntime()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        fakeSerial.runHook = { ctx ->
            if (ctx.callIndex == 0) {
                started.complete(Unit)
                gate.await()
            }
        }
        val serialSession = fakeSerial.load(model, device, LoadOptions(serializedAccess = true))
        val outA = FloatArray(TEST_ELEMENTS)
        val outB = FloatArray(TEST_ELEMENTS)
        val first = async { serialSession.run(mapOf("input" to input), mapOf("output" to outA)) }
        started.await()
        val second = async { serialSession.run(mapOf("input" to input), mapOf("output" to outB)) }
        repeat(20) { yield() }
        assertEquals(1, fakeSerial.runCount)
        assertFalse(second.isCompleted)
        assertEquals(1, serialSession.activeRuns)
        gate.complete(Unit)
        withTimeout(5_000) { first.await() }
        withTimeout(5_000) { second.await() }
        assertEquals(2, fakeSerial.runCount)
        assertEquals(0, serialSession.activeRuns)
        serialSession.release()

        // serializedAccess = false: second run executes concurrently while the first is blocked.
        val fakeParallel = FakeMlRuntime()
        val startedP = CompletableDeferred<Unit>()
        val gateP = CompletableDeferred<Unit>()
        val seenBySecond = CompletableDeferred<Int>()
        fakeParallel.runHook = { ctx ->
            if (ctx.callIndex == 0) {
                startedP.complete(Unit)
                gateP.await()
            } else {
                seenBySecond.complete(ctx.session.activeRuns)
            }
        }
        val parallelSession = fakeParallel.load(model, device, LoadOptions(serializedAccess = false))
        val p1 = async {
            parallelSession.run(mapOf("input" to input), mapOf("output" to FloatArray(TEST_ELEMENTS)))
        }
        startedP.await()
        val p2 = async {
            parallelSession.run(mapOf("input" to input), mapOf("output" to FloatArray(TEST_ELEMENTS)))
        }
        val p2Report = withTimeout(5_000) { p2.await() }
        assertEquals(0L, p2Report.epoch)
        assertEquals(2, withTimeout(5_000) { seenBySecond.await() }, "second run observed both runs active")
        assertFalse(p1.isCompleted)
        assertEquals(1, parallelSession.activeRuns)
        assertEquals(2, fakeParallel.runCount)
        gateP.complete(Unit)
        withTimeout(5_000) { p1.await() }
        assertEquals(0, parallelSession.activeRuns)
        parallelSession.release()
    }

    @Test
    fun deadlineIsEnforcedBeforeAndAfterWork() = runSuspend {
        val model = installModel()
        val device = testDevice()
        var now = 1000L
        val fake = FakeMlRuntime(clock = { now })
        var hookCalls = 0
        fake.runHook = {
            hookCalls++
            now += 5000L
        }
        val session = fake.load(model, device)
        val input = inputArray(2f)
        val output = FloatArray(TEST_ELEMENTS)

        // Deadline already passed before starting: hook never runs.
        val early = assertFailsWith<MlException> { session.run(mapOf("input" to input), mapOf("output" to output), deadlineMonoMs = 500L) }
        assertEquals(MlErrorCode.DEADLINE_EXCEEDED, early.code)
        assertEquals(0, hookCalls)
        assertEquals(0, fake.runCount)

        // Deadline expires during the work (fake clock jumps 5000 ms inside the run).
        now = 1000L
        val late = assertFailsWith<MlException> { session.run(mapOf("input" to input), mapOf("output" to output), deadlineMonoMs = 2000L) }
        assertEquals(MlErrorCode.DEADLINE_EXCEEDED, late.code)
        assertEquals(1, hookCalls)

        // Successful run reports elapsed time according to the injected clock.
        now = 1000L
        output.fill(0f)
        val report = session.run(mapOf("input" to input), mapOf("output" to output), deadlineMonoMs = 100_000L)
        assertEquals(1000L, report.startedMonoMs)
        assertEquals(6000L, report.finishedMonoMs)
        assertEquals(5000L, report.elapsedMs)
        assertEquals(2f, output[0])
        assertEquals(0, session.activeRuns)
        session.release()
    }

    @Test
    fun secondSessionOnSameExclusiveResourceIsRejectedUntilReleased() = runSuspend {
        val device = testDevice()
        val model = installModel(device = device)
        val fake = FakeMlRuntime(singleSessionPerDevice = true)
        val first = fake.load(model, device)
        assertEquals(1, fake.heldResources().size)

        val busy = assertFailsWith<MlException> { fake.load(model, device) }
        assertEquals(MlErrorCode.RESOURCE_BUSY, busy.code)
        assertEquals(1, fake.heldResources().size)

        // Another device id is a different resource.
        val otherDevice = device.copy(id = "test:cpu:1")
        val second = fake.load(model, otherDevice)
        assertEquals(2, fake.heldResources().size)

        first.release()
        assertEquals(1, fake.heldResources().size)
        val third = fake.load(model, device)
        assertEquals(2, fake.heldResources().size)

        // Released session rejects runs explicitly.
        assertEquals(
            MlErrorCode.SESSION_CLOSED,
            assertFailsWith<MlException> {
                first.run(mapOf("input" to inputArray()), mapOf("output" to FloatArray(TEST_ELEMENTS)))
            }.code,
        )

        second.release()
        third.release()
        assertTrue(fake.heldResources().isEmpty())
        // Resource can be acquired again after all releases.
        val fourth = fake.load(model, device)
        assertEquals(1, fake.heldResources().size)
        fourth.release()
        assertTrue(fake.heldResources().isEmpty())
    }

    @Test
    fun nonFiniteOutputsAndHookFailuresAreExplicit() = runSuspend {
        val model = installModel()
        val device = testDevice()
        val input = inputArray(2f)

        val fake = FakeMlRuntime()
        fake.outputGenerator = { _, outputs -> outputs.getValue("output").fill(Float.NaN) }
        val strict = fake.load(model, device, LoadOptions(validateFiniteOutputs = true))
        val nanOut = FloatArray(TEST_ELEMENTS)
        val nanErr = assertFailsWith<MlException> { strict.run(mapOf("input" to input), mapOf("output" to nanOut)) }
        assertEquals(MlErrorCode.NON_FINITE_OUTPUT, nanErr.code)
        assertTrue(nanOut[0].isNaN())

        fake.outputGenerator = { _, outputs -> outputs.getValue("output")[7] = Float.NEGATIVE_INFINITY }
        val infErr = assertFailsWith<MlException> { strict.run(mapOf("input" to input), mapOf("output" to FloatArray(TEST_ELEMENTS))) }
        assertEquals(MlErrorCode.NON_FINITE_OUTPUT, infErr.code)
        assertEquals(0, strict.activeRuns)

        // With validation disabled (default) the run completes; fidelity evaluation is responsible for catching NaN.
        fake.outputGenerator = { _, outputs -> outputs.getValue("output").fill(Float.NaN) }
        val lax = fake.load(model, device)
        val laxOut = FloatArray(TEST_ELEMENTS)
        lax.run(mapOf("input" to input), mapOf("output" to laxOut))
        assertTrue(laxOut[0].isNaN())
        val fidelity = FidelityEvaluator.evaluate(input, laxOut)
        assertFalse(fidelity.passed)
        assertEquals(FidelityFailures.NON_FINITE, fidelity.failure)

        // Hook exception is wrapped as RUN_FAILED with the cause preserved.
        val broken = FakeMlRuntime()
        broken.runHook = { error("boom") }
        val brokenSession = broken.load(model, device)
        val wrapped = assertFailsWith<MlException> { brokenSession.run(mapOf("input" to input), mapOf("output" to FloatArray(TEST_ELEMENTS))) }
        assertEquals(MlErrorCode.RUN_FAILED, wrapped.code)
        assertNotNull(wrapped.cause)
        assertEquals("boom", wrapped.cause?.message)
        assertEquals(0, brokenSession.activeRuns)

        // Explicit runFailure propagates its code.
        val failing = FakeMlRuntime()
        failing.runFailure = MlException(MlErrorCode.RUN_FAILED, "backend failure")
        val failingSession = failing.load(model, device)
        val runErr = assertFailsWith<MlException> { failingSession.run(mapOf("input" to input), mapOf("output" to FloatArray(TEST_ELEMENTS))) }
        assertEquals(MlErrorCode.RUN_FAILED, runErr.code)
        assertEquals(0, failingSession.activeRuns)
    }

    @Test
    fun separatorGridMathAndBufferChecks() {
        val grid = AudioSpec.Mdx48k
        assertEquals(568_428, SeparatorGrid.expectedWindowSamples(grid))
        assertEquals(557_280, SeparatorGrid.expectedOutputSamples(grid))
        val window = ShortArray(568_428)
        val out = ShortArray(557_280)
        assertNull(SeparatorGrid.checkBuffers(grid, window, out))
        assertNotNull(SeparatorGrid.checkBuffers(grid, ShortArray(10), out))
        assertNotNull(SeparatorGrid.checkBuffers(grid, window, ShortArray(10)))
        assertTrue(SeparatorGrid.isStandardMdx48k(grid))
        assertFalse(SeparatorGrid.isStandardMdx48k(grid.copy(sampleRate = 44_100)))
    }
}
