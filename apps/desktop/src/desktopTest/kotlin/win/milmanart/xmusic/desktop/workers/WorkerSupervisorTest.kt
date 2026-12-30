package win.milmanart.xmusic.desktop.workers

import win.milmanart.xmusic.ml.Sha256
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkerSupervisorTest {
    private class HostPlaybackFake {
        var playing: Boolean = true
        var playheadMs: Long = 0L
        var ticks: Int = 0

        fun advance(ms: Long) {
            playheadMs += ms
            ticks++
        }
    }

    private class Rig(
        val dir: Path,
        val exe: Path,
        val expectation: WorkerHostExpectation,
        val port: FakeProcessPort,
        val jobPort: FakeJobObjectPort,
        val clock: FakeWorkerClock,
        val supervisor: WorkerSupervisor,
        val launchEnv: Map<String, String>,
    )

    private fun rig(
        temp: Path,
        role: WorkerRole = WorkerRole.FOCUS_SEPARATION,
        config: WorkerSupervisorConfig = WorkerSupervisorConfig(),
        expectation: WorkerHostExpectation = WorkerTestFixtures.expectations(role = role),
        executableSha: String? = null,
        assignResult: Boolean = true,
        env: Map<String, String> = defaultEnv(),
    ): Rig {
        val bin = temp.resolve("bin")
        Files.createDirectories(bin)
        val exe = bin.resolve("xmusic-worker.exe")
        Files.writeString(exe, "worker-binary")
        val actualSha = Sha256.hex("worker-binary".toByteArray())
        val port = FakeProcessPort()
        val jobPort = FakeJobObjectPort(assignResult)
        val clock = FakeWorkerClock(0L)
        var nonceCounter = 0
        val supervisor = WorkerSupervisor(
            role = role,
            expectation = expectation,
            launchRequest = WorkerLaunchRequest(
                executable = exe.toAbsolutePath().normalize(),
                expectedSha256 = executableSha ?: actualSha,
                arguments = listOf("--role", role.wire),
                environment = env,
            ),
            processPort = port,
            jobObjectPort = jobPort,
            clock = clock,
            config = config,
            nonceSource = { "nonce-${nonceCounter++}" },
            jitterMs = { attempt, base -> base + attempt * 100L },
        )
        return Rig(temp, exe.toAbsolutePath().normalize(), expectation, port, jobPort, clock, supervisor, env)
    }

    private fun defaultEnv(): Map<String, String> = mapOf(
        "SystemRoot" to "C:\\Windows",
        "TEMP" to "C:\\Temp",
        "OPENAI_API_KEY" to "sk-secret-123",
        "SESSION_TOKEN" to "tok-secret-456",
        "PATH" to "C:\\evil",
    )

    private fun handshake(
        rig: Rig,
        minor: Int = 2,
        helloLimits: WorkerLimits? = null,
    ): WorkerHostExpectation {
        val spec = rig.port.lastLaunch()
        val offer = WorkerTestFixtures.effectiveOffer(rig.expectation, spec.nonce)
        val hello = WorkerTestFixtures.hello(offer, minor = minor, limits = helloLimits ?: offer.limits)
        rig.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.HandshakeHello(hello), offer.limits))
        assertEquals(WorkerState.READY, rig.supervisor.state(), "handshake should be accepted")
        val limits = WorkerLimits.tightened(offer.limits, hello.limits)
        return offer.copy(limits = limits)
    }

    private fun startReady(
        rig: Rig,
        minor: Int = 2,
        helloLimits: WorkerLimits? = null,
    ): WorkerHostExpectation {
        val started = rig.supervisor.start(rig.clock.now)
        assertIs<WorkerStartResult.Started>(started)
        return handshake(rig, minor, helloLimits)
    }

    private fun acceptedFrames(rig: Rig, limits: WorkerLimits): List<WorkerControl> =
        WorkerTestFixtures.decodeFrames(rig.port.lastChild(), limits)
            .filterIsInstance<WorkerFrame.Control>()
            .map { it.control }

    @Test
    fun launchHandshakeHeartbeatSanitizesEnvironmentAndLogsNoSecrets() {
        val temp = WorkerTestFixtures.tempFile().parent!!
        try {
            val rig = rig(temp)
            val started = rig.supervisor.start(0L)
            assertIs<WorkerStartResult.Started>(started)
            assertEquals(WorkerState.HANDSHAKING, rig.supervisor.state())
            val spec = rig.port.lastLaunch()
            assertEquals(rig.exe, spec.executable)
            assertTrue(spec.executable.isAbsolute)
            assertEquals("nonce-0", spec.nonce)
            assertEquals(WorkerRole.FOCUS_SEPARATION, spec.role)
            assertEquals(setOf("SystemRoot", "TEMP"), spec.environment.keys, "environment must be allowlisted")
            assertFalse(spec.environment.values.any { it.contains("secret") || it.contains("evil") })
            assertEquals(1, rig.jobPort.created.size)
            assertEquals(rig.port.lastChild().pid, rig.jobPort.last().assignedPid)
            assertTrue(rig.port.lastChild().sent.isEmpty(), "supervisor waits for worker Hello before sending")

            val offer = handshake(rig, minor = 2)
            val accepted = assertNotNull(rig.supervisor.accepted())
            assertEquals(2, accepted.chosenMinor)
            assertEquals(setOf("separate", "cancel", "progress"), accepted.features)
            assertEquals(offer.limits, accepted.limits)
            val controls = acceptedFrames(rig, offer.limits)
            assertEquals(1, controls.size)
            val acceptedFrame = assertIs<WorkerControl.HandshakeAccepted>(controls.single())
            assertEquals(accepted, acceptedFrame.accepted)

            // Heartbeat every 2s; an ack keeps the worker ready.
            rig.clock.now = 2_000L
            rig.supervisor.onTick(rig.clock.now)
            val afterHb1 = acceptedFrames(rig, offer.limits).last()
            assertEquals(WorkerControl.Heartbeat(1L), afterHb1)
            rig.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.HeartbeatAck(1L), offer.limits))
            rig.clock.now = 4_000L
            rig.supervisor.onTick(rig.clock.now)
            assertEquals(WorkerControl.Heartbeat(2L), acceptedFrames(rig, offer.limits).last())
            rig.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.HeartbeatAck(2L), offer.limits))
            assertEquals(WorkerState.READY, rig.supervisor.state())
            assertEquals(0, rig.supervisor.failureCount())

            val combinedLogs = rig.supervisor.logLines().joinToString("\n")
            val records = rig.supervisor.records()
            assertTrue(records.isNotEmpty())
            assertEquals(WorkerRole.FOCUS_SEPARATION, records.last().role)
            assertEquals(1, records.last().launches)
            assertFalse(combinedLogs.contains("nonce-0"), "nonce must not appear in logs")
            assertFalse(combinedLogs.contains("sk-secret-123"))
            assertFalse(combinedLogs.contains("tok-secret-456"))
            assertFalse(records.toString().contains("nonce-0"))
            assertFalse(records.toString().contains("sk-secret-123"))
        } finally {
            WorkerTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun handshakeTimeoutStopsGracefullyThenTerminatesRetriesOnceAndOpensCircuit() {
        val temp = WorkerTestFixtures.tempFile().parent!!
        try {
            val config = WorkerSupervisorConfig(
                handshakeTimeoutMs = 3_000L,
                heartbeatIntervalMs = 2_000L,
                missedHeartbeatLimit = 3,
                gracefulStopMs = 1_000L,
                idleUnloadMs = 300_000L,
                circuitCooldownMs = 30_000L,
                maxAutomaticRetries = 1,
                retryBaseDelayMs = 500L,
            )
            val rig = rig(temp, config = config)
            assertIs<WorkerStartResult.Started>(rig.supervisor.start(0L))
            assertEquals(1, rig.supervisor.launchCount())
            rig.supervisor.onTick(2_999L)
            assertEquals(WorkerState.HANDSHAKING, rig.supervisor.state())
            rig.supervisor.onTick(3_000L)
            assertEquals(WorkerState.STOPPING, rig.supervisor.state())
            assertEquals(1, rig.port.lastChild().gracefulStops)
            assertEquals(0, rig.port.lastChild().terminateTreeCalls)
            assertTrue(rig.supervisor.rejectionCodes().contains(WorkerProtocolError.HANDSHAKE_TIMEOUT))
            rig.supervisor.onTick(3_999L)
            assertEquals(WorkerState.STOPPING, rig.supervisor.state())
            assertEquals(0, rig.port.lastChild().terminateTreeCalls)
            rig.supervisor.onTick(4_000L)
            assertEquals(1, rig.port.lastChild().terminateTreeCalls)
            assertEquals(1, rig.jobPort.last().terminateCalls)
            assertEquals(1, rig.jobPort.last().closeCalls)
            assertEquals(WorkerState.RETRY_WAIT, rig.supervisor.state())
            assertEquals(1, rig.supervisor.retryCount())
            // Jitter delay = base 500 + attempt 1 * 100 = 600ms, so retry launches at 4600.
            rig.supervisor.onTick(4_599L)
            assertEquals(1, rig.supervisor.launchCount())
            rig.supervisor.onTick(4_600L)
            assertEquals(2, rig.supervisor.launchCount())
            assertEquals(WorkerState.HANDSHAKING, rig.supervisor.state())
            assertNotEquals(rig.port.launches[0].nonce, rig.port.launches[1].nonce, "per-launch nonce must be fresh")

            rig.supervisor.onTick(7_600L)
            assertEquals(WorkerState.STOPPING, rig.supervisor.state())
            assertEquals(1, rig.port.lastChild().gracefulStops)
            rig.supervisor.onTick(8_600L)
            assertEquals(1, rig.port.lastChild().terminateTreeCalls)
            assertEquals(WorkerState.CIRCUIT_OPEN, rig.supervisor.state())
            assertTrue(rig.supervisor.isCircuitOpen())
            assertEquals(2, rig.supervisor.failureCount())

            val blocked = rig.supervisor.start(8_700L)
            assertEquals(WorkerProtocolError.CIRCUIT_OPEN, assertIs<WorkerStartResult.Rejected>(blocked).error)
            assertEquals(2, rig.supervisor.launchCount())

            val explicit = rig.supervisor.explicitRetry(9_000L)
            assertIs<WorkerStartResult.Started>(explicit)
            assertEquals(3, rig.supervisor.launchCount())
            assertFalse(rig.supervisor.isCircuitOpen())
            assertEquals(WorkerState.HANDSHAKING, rig.supervisor.state())
            // Explicit retry lets a healthy worker complete the handshake.
            val offer = handshake(rig, minor = 1)
            assertEquals(1, assertNotNull(rig.supervisor.accepted()).chosenMinor)
            assertEquals(offer.limits, rig.supervisor.negotiatedLimits())
        } finally {
            WorkerTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun gracefulWorkerExitFinishesStopWithoutForcedTermination() {
        val temp = WorkerTestFixtures.tempFile().parent!!
        try {
            val rig = rig(temp)
            assertIs<WorkerStartResult.Started>(rig.supervisor.start(0L))
            rig.supervisor.onTick(3_000L)
            assertEquals(WorkerState.STOPPING, rig.supervisor.state())
            assertEquals(1, rig.port.lastChild().gracefulStops)
            rig.port.gracefulExit(0)
            assertEquals(WorkerState.RETRY_WAIT, rig.supervisor.state())
            assertEquals(0, rig.port.lastChild().terminateTreeCalls)
            assertEquals(1, rig.jobPort.last().closeCalls)
        } finally {
            WorkerTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun circuitCooldownAllowsAutomaticLaunchAfterExpiry() {
        val temp = WorkerTestFixtures.tempFile().parent!!
        try {
            val config = WorkerSupervisorConfig(
                handshakeTimeoutMs = 1_000L,
                gracefulStopMs = 1_000L,
                circuitCooldownMs = 1_000L,
                maxAutomaticRetries = 0,
            )
            val rig = rig(temp, config = config)
            assertIs<WorkerStartResult.Started>(rig.supervisor.start(0L))
            rig.supervisor.onTick(1_000L)
            rig.supervisor.onTick(2_000L)
            assertEquals(WorkerState.CIRCUIT_OPEN, rig.supervisor.state())
            assertTrue(rig.supervisor.isCircuitOpen())
            rig.supervisor.onTick(2_999L)
            assertEquals(1, rig.supervisor.launchCount())
            rig.supervisor.onTick(3_000L)
            assertEquals(2, rig.supervisor.launchCount())
            assertEquals(WorkerState.HANDSHAKING, rig.supervisor.state())
            assertFalse(rig.supervisor.isCircuitOpen())
        } finally {
            WorkerTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun heartbeatMissedRepliesAckResetAndJobProgressDeadlineTriggerShutdown() {
        val temp = WorkerTestFixtures.tempFile().parent!!
        try {
            val rig = rig(temp)
            val offer = startReady(rig)
            rig.supervisor.onTick(2_000L)
            rig.supervisor.onTick(4_000L)
            rig.supervisor.onTick(6_000L)
            assertEquals(WorkerState.READY, rig.supervisor.state())
            rig.supervisor.onTick(7_999L)
            assertEquals(WorkerState.READY, rig.supervisor.state())
            rig.supervisor.onTick(8_000L)
            assertEquals(WorkerState.STOPPING, rig.supervisor.state())
            assertTrue(rig.supervisor.rejectionCodes().contains(WorkerProtocolError.HEARTBEAT_TIMEOUT))
            assertEquals(1, rig.port.lastChild().gracefulStops)

            // Acks reset the missed count.
            val rig2 = rig(temp.resolve("second"))
            val offer2 = startReady(rig2)
            rig2.supervisor.onTick(2_000L)
            rig2.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.HeartbeatAck(1L), offer2.limits))
            rig2.supervisor.onTick(4_000L)
            rig2.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.HeartbeatAck(2L), offer2.limits))
            rig2.supervisor.onTick(6_000L)
            rig2.supervisor.onTick(8_000L)
            rig2.supervisor.onTick(10_000L)
            assertEquals(WorkerState.READY, rig2.supervisor.state(), "2 acked heartbeats must not count as missed")
            rig2.supervisor.onTick(12_000L)
            assertEquals(WorkerState.STOPPING, rig2.supervisor.state())

            // Job progress deadline (and extension) triggers shutdown.
            val rig3 = rig(temp.resolve("third"))
            val offer3 = startReady(rig3)
            val host3 = HostPlaybackFake()
            host3.advance(250L)
            val spec = WorkerTestFixtures.jobSpec(deadlineMonoMs = 1_000L, expectedDims = listOf(1, 2, 4))
            val submitted = assertIs<WorkerSubmitResult.Submitted>(rig3.supervisor.submitInference(spec))
            assertEquals(1L, submitted.requestId)
            val sent = acceptedFrames(rig3, offer3.limits)
            assertIs<WorkerControl.LoadModel>(sent[sent.size - 2])
            val submitFrame = assertIs<WorkerControl.SubmitJob>(sent.last())
            assertEquals(1L, submitFrame.requestId)
            assertEquals(7L, submitFrame.trackEpoch)
            assertEquals(3L, submitFrame.generation)
            assertEquals(listOf(1, 2, 4), submitFrame.expectedDims)

            // Before acceptance, progress is stale/rejected; accept then extend deadline.
            rig3.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.JobAccepted(1L, 0, 3L), offer3.limits))
            rig3.port.feed(
                WorkerTestFixtures.controlFrame(
                    WorkerControl.JobProgress(1L, 0, 7L, 3L, 500, 5_000L),
                    offer3.limits,
                )
            )
            rig3.supervisor.onTick(1_500L)
            assertEquals(WorkerState.READY, rig3.supervisor.state(), "progress extended the deadline")
            rig3.supervisor.onTick(5_001L)
            assertEquals(WorkerState.STOPPING, rig3.supervisor.state())
            assertEquals(1, rig3.port.lastChild().gracefulStops)
            assertTrue(rig3.supervisor.rejectionCodes().contains(WorkerProtocolError.JOB_DEADLINE_EXPIRED))
            assertEquals(WorkerJobState.FAILED, assertNotNull(submitted.handle.outcome()).state)
            assertTrue(host3.playing, "worker shutdown must not touch host playback")
            assertEquals(250L, host3.playheadMs)
            assertEquals(1, host3.ticks)
            // Already-expired submission is rejected before allocation.
            val expiredRig = rig(temp.resolve("expired"))
            val off4 = startReady(expiredRig)
            expiredRig.clock.now = 10_000L
            val expired = expiredRig.supervisor.submitInference(WorkerTestFixtures.jobSpec(deadlineMonoMs = 9_000L))
            assertEquals(WorkerProtocolError.JOB_DEADLINE_EXPIRED, assertIs<WorkerSubmitResult.Rejected>(expired).error)
            assertTrue(WorkerTestFixtures.decodeFrames(expiredRig.port.lastChild(), off4.limits).isNotEmpty())
        } finally {
            WorkerTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun jobLifecycleValidatesSlotsDimsStaleOutputCancellationAndCrashIsolation() {
        val temp = WorkerTestFixtures.tempFile().parent!!
        try {
            val rig = rig(temp)
            val offer = startReady(rig)
            val limits = offer.limits
            val host = HostPlaybackFake()
            host.advance(500L)

            // Cancel sends a control frame and completes the job independently of playback.
            val j1 = assertIs<WorkerSubmitResult.Submitted>(rig.supervisor.submitInference(WorkerTestFixtures.jobSpec(100_000L)))
            rig.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.JobAccepted(j1.requestId, 0, 3L), limits))
            assertTrue(rig.supervisor.cancelJob(j1.requestId, "user-cancel"))
            val cancelFrame = assertIs<WorkerControl.CancelJob>(acceptedFrames(rig, limits).last())
            assertEquals(j1.requestId, cancelFrame.requestId)
            assertEquals("session-1", cancelFrame.sessionId)
            assertEquals(WorkerJobState.CANCELLED, assertNotNull(j1.handle.outcome()).state)
            assertTrue(rig.supervisor.cancelJob(999L) == false)

            // Role limit: Focus allows at most 2 slots; duplicate slot assignment fails.
            val j2 = assertIs<WorkerSubmitResult.Submitted>(rig.supervisor.submitInference(WorkerTestFixtures.jobSpec(100_000L)))
            val j3 = assertIs<WorkerSubmitResult.Submitted>(rig.supervisor.submitInference(WorkerTestFixtures.jobSpec(100_000L)))
            val full = rig.supervisor.submitInference(WorkerTestFixtures.jobSpec(100_000L))
            assertEquals(WorkerProtocolError.QUEUE_FULL, assertIs<WorkerSubmitResult.Rejected>(full).error)
            rig.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.JobAccepted(j2.requestId, 0, 3L), limits))
            rig.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.JobAccepted(j3.requestId, 0, 3L), limits))
            assertEquals(WorkerJobState.FAILED, assertNotNull(j3.handle.outcome()).state)
            assertTrue(rig.supervisor.rejectionCodes().contains(WorkerProtocolError.SLOT_OUT_OF_RANGE))

            // Wrong result dimensions fail the job.
            rig.port.feed(
                WorkerTestFixtures.controlFrame(
                    WorkerControl.JobResult(j2.requestId, 0, 7L, 3L, 1L, listOf(1, 1, 1), 4),
                    limits,
                )
            )
            assertEquals(WorkerJobState.FAILED, assertNotNull(j2.handle.outcome()).state)
            assertTrue(rig.supervisor.rejectionCodes().contains(WorkerProtocolError.DIMENSION_MISMATCH))

            // Stale epoch result fails the job.
            val j4 = assertIs<WorkerSubmitResult.Submitted>(rig.supervisor.submitInference(WorkerTestFixtures.jobSpec(100_000L)))
            rig.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.JobAccepted(j4.requestId, 1, 3L), limits))
            rig.port.feed(
                WorkerTestFixtures.controlFrame(
                    WorkerControl.JobResult(j4.requestId, 1, 99L, 3L, 1L, listOf(1, 2, 4), 32),
                    limits,
                )
            )
            assertEquals(WorkerJobState.FAILED, assertNotNull(j4.handle.outcome()).state)
            assertTrue(rig.supervisor.rejectionCodes().contains(WorkerProtocolError.STALE_OUTPUT))

            // Valid result control + tensor frame completes and frees the slot.
            val j5 = assertIs<WorkerSubmitResult.Submitted>(rig.supervisor.submitInference(WorkerTestFixtures.jobSpec(100_000L)))
            rig.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.JobAccepted(j5.requestId, 0, 3L), limits))
            rig.port.feed(
                WorkerTestFixtures.controlFrame(
                    WorkerControl.JobResult(j5.requestId, 0, 7L, 3L, 9L, listOf(1, 2, 4), 32),
                    limits,
                )
            )
            // Wrong tensor dimensions are rejected.
            val wrongTensor = WorkerTensorFrame(j5.requestId, 0, 7L, 3L, 9L, listOf(1, 1, 1), ByteArray(4))
            rig.port.feed(WorkerTestFixtures.tensorFrame(wrongTensor, limits))
            assertEquals(WorkerJobState.FAILED, assertNotNull(j5.handle.outcome()).state)
            assertTrue(rig.supervisor.rejectionCodes().contains(WorkerProtocolError.DIMENSION_MISMATCH))

            val j6 = assertIs<WorkerSubmitResult.Submitted>(rig.supervisor.submitInference(WorkerTestFixtures.jobSpec(100_000L)))
            rig.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.JobAccepted(j6.requestId, 0, 3L), limits))
            rig.port.feed(
                WorkerTestFixtures.controlFrame(
                    WorkerControl.JobResult(j6.requestId, 0, 7L, 3L, 9L, listOf(1, 2, 4), 32),
                    limits,
                )
            )
            val data = WorkerTestFixtures.tensorData(listOf(1, 2, 4))
            val tensor = WorkerTensorFrame(j6.requestId, 0, 7L, 3L, 9L, listOf(1, 2, 4), data)
            rig.port.feed(WorkerTestFixtures.tensorFrame(tensor, limits))
            val outcome = assertNotNull(j6.handle.outcome())
            assertEquals(WorkerJobState.COMPLETED, outcome.state)
            assertEquals(0, rig.supervisor.activeJobCount())
            assertTrue(outcome.tensor!!.data.contentEquals(data))
            assertEquals(0, rig.supervisor.failureCount())
            assertTrue(host.playing)
            assertEquals(500L, host.playheadMs)

            // Crash fails only the worker job; host playback state stays untouched and retry is scheduled.
            val j7 = assertIs<WorkerSubmitResult.Submitted>(rig.supervisor.submitInference(WorkerTestFixtures.jobSpec(100_000L)))
            rig.port.crash(9)
            assertEquals(WorkerJobState.FAILED, assertNotNull(j7.handle.outcome()).state)
            assertEquals(1, rig.supervisor.failureCount())
            assertEquals(WorkerState.RETRY_WAIT, rig.supervisor.state())
            assertEquals(1, rig.jobPort.last().closeCalls)
            host.advance(100L)
            assertTrue(host.playing, "worker crash isolation must never touch host playback")
            assertEquals(600L, host.playheadMs)
            assertEquals(2, host.ticks)
            rig.clock.now = 600L
            rig.supervisor.onTick(600L)
            assertEquals(2, rig.supervisor.launchCount())
            assertEquals(WorkerState.HANDSHAKING, rig.supervisor.state())

            // Manual shutdown uses graceful window then terminates child tree.
            val shutdownRig = rig(temp.resolve("shutdown"))
            startReady(shutdownRig)
            shutdownRig.supervisor.shutdown(0L)
            assertEquals(WorkerState.STOPPING, shutdownRig.supervisor.state())
            assertEquals(1, shutdownRig.port.lastChild().gracefulStops)
            assertEquals(0, shutdownRig.port.lastChild().terminateTreeCalls)
            shutdownRig.supervisor.onTick(999L)
            assertEquals(WorkerState.STOPPING, shutdownRig.supervisor.state())
            shutdownRig.supervisor.onTick(1_000L)
            assertEquals(WorkerState.STOPPED, shutdownRig.supervisor.state())
            assertEquals(1, shutdownRig.port.lastChild().terminateTreeCalls)
            assertEquals(1, shutdownRig.jobPort.last().terminateCalls)
            assertEquals(1, shutdownRig.jobPort.last().closeCalls)
            assertTrue(host.playing)
            assertEquals(600L, host.playheadMs)
        } finally {
            WorkerTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun suspendPausesTimersAndResumeRevalidatesChildAndDeadlines() {
        val temp = WorkerTestFixtures.tempFile().parent!!
        try {
            val rig = rig(temp)
            val offer = startReady(rig)
            val job = assertIs<WorkerSubmitResult.Submitted>(
                rig.supervisor.submitInference(WorkerTestFixtures.jobSpec(deadlineMonoMs = 1_000L))
            )
            rig.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.JobAccepted(job.requestId, 0, 3L), offer.limits))
            rig.clock.now = 500L
            rig.supervisor.onSystemSuspend(500L)
            rig.clock.now = 2_000L
            rig.supervisor.onTick(2_000L)
            assertEquals(WorkerState.READY, rig.supervisor.state(), "suspended watchdog must not tick")
            rig.clock.now = 10_500L
            rig.supervisor.onSystemResume(10_500L)
            assertEquals(WorkerState.READY, rig.supervisor.state())
            val last = assertIs<WorkerControl.Heartbeat>(acceptedFrames(rig, offer.limits).last())
            assertEquals(1L, last.seq, "resume revalidates with an immediate heartbeat")
            // Job deadline 1000 was paused for 10000ms -> 11000.
            rig.clock.now = 10_600L
            rig.supervisor.onTick(10_600L)
            assertEquals(WorkerState.READY, rig.supervisor.state())
            rig.supervisor.onTick(11_001L)
            assertEquals(WorkerState.STOPPING, rig.supervisor.state())
            assertTrue(rig.supervisor.rejectionCodes().contains(WorkerProtocolError.JOB_DEADLINE_EXPIRED))

            // Handshake deadline is also shifted across sleep.
            val handshakeRig = rig(temp.resolve("handshake-sleep"))
            assertIs<WorkerStartResult.Started>(handshakeRig.supervisor.start(0L))
            handshakeRig.clock.now = 1_000L
            handshakeRig.supervisor.onSystemSuspend(1_000L)
            handshakeRig.clock.now = 10_000L
            handshakeRig.supervisor.onSystemResume(10_000L)
            handshakeRig.supervisor.onTick(11_999L)
            assertEquals(WorkerState.HANDSHAKING, handshakeRig.supervisor.state())
            handshakeRig.supervisor.onTick(12_000L)
            assertEquals(WorkerState.STOPPING, handshakeRig.supervisor.state())

            // Child death during sleep is detected on wake.
            val deadRig = rig(temp.resolve("dead-sleep"))
            startReady(deadRig)
            deadRig.clock.now = 100L
            deadRig.supervisor.onSystemSuspend(100L)
            deadRig.port.lastChild().alive = false
            deadRig.clock.now = 5_000L
            deadRig.supervisor.onSystemResume(5_000L)
            assertEquals(1, deadRig.supervisor.failureCount())
            assertEquals(WorkerState.RETRY_WAIT, deadRig.supervisor.state())
        } finally {
            WorkerTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun inferenceIdleUnloadAfter300SecondsAndReloadOnNextUse() {
        val temp = WorkerTestFixtures.tempFile().parent!!
        try {
            val config = WorkerSupervisorConfig(
                heartbeatIntervalMs = 1_000_000L,
                idleUnloadMs = 300_000L,
                // Long enough that the host-controlled absolute job deadline does not expire while
                // this test exercises the 300s idle-unload policy with an active job.
                maxJobDurationMs = 1_000_000L,
            )
            val rig = rig(temp, config = config)
            val offer = startReady(rig)
            val job = assertIs<WorkerSubmitResult.Submitted>(
                rig.supervisor.submitInference(WorkerTestFixtures.jobSpec(deadlineMonoMs = 1_000_000L))
            )
            // modelLoaded is only established by the worker's explicit acknowledgement.
            assertFalse(rig.supervisor.modelLoaded())
            rig.port.feed(
                WorkerTestFixtures.controlFrame(
                    WorkerControl.ModelLoadedAck(WorkerTestFixtures.artifactSha, 3L),
                    offer.limits,
                )
            )
            assertTrue(rig.supervisor.modelLoaded())
            rig.clock.now = 1_000L
            rig.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.JobAccepted(job.requestId, 0, 3L), offer.limits))
            rig.port.feed(
                WorkerTestFixtures.controlFrame(
                    WorkerControl.JobResult(job.requestId, 0, 7L, 3L, 1L, listOf(1, 2, 4), 32),
                    offer.limits,
                )
            )
            rig.port.feed(
                WorkerTestFixtures.tensorFrame(
                    WorkerTensorFrame(job.requestId, 0, 7L, 3L, 1L, listOf(1, 2, 4), WorkerTestFixtures.tensorData(listOf(1, 2, 4))),
                    offer.limits,
                )
            )
            assertEquals(WorkerJobState.COMPLETED, assertNotNull(job.handle.outcome()).state)
            assertTrue(rig.supervisor.modelLoaded())
            // Idle timer counts from completion at 1000ms.
            rig.clock.now = 300_999L
            rig.supervisor.onTick(300_999L)
            assertEquals(WorkerState.READY, rig.supervisor.state())
            assertTrue(rig.supervisor.modelLoaded())
            rig.clock.now = 301_000L
            rig.supervisor.onTick(301_000L)
            // Unload is pending until the worker acknowledges; modelLoaded stays true until then.
            assertTrue(rig.supervisor.modelLoaded())
            assertEquals(WorkerControl.UnloadModel(0L), acceptedFrames(rig, offer.limits).last())
            rig.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.ModelUnloadedAck(0L), offer.limits))
            assertEquals(WorkerState.IDLE_UNLOADED, rig.supervisor.state())
            assertFalse(rig.supervisor.modelLoaded())

            // Next inference reloads the model and prevents idle unload while a job is active.
            val next = assertIs<WorkerSubmitResult.Submitted>(
                rig.supervisor.submitInference(WorkerTestFixtures.jobSpec(deadlineMonoMs = 1_000_000L))
            )
            assertEquals(WorkerState.READY, rig.supervisor.state())
            assertFalse(rig.supervisor.modelLoaded(), "model reload must await acknowledgement")
            val recent = acceptedFrames(rig, offer.limits)
            val loadFrame = recent[recent.size - 2]
            assertIs<WorkerControl.LoadModel>(loadFrame)
            assertIs<WorkerControl.SubmitJob>(recent.last())
            rig.port.feed(
                WorkerTestFixtures.controlFrame(
                    WorkerControl.ModelLoadedAck(WorkerTestFixtures.artifactSha, 3L),
                    offer.limits,
                )
            )
            assertTrue(rig.supervisor.modelLoaded())
            rig.clock.now = 601_000L
            rig.supervisor.onTick(601_000L)
            assertEquals(WorkerState.READY, rig.supervisor.state())
            assertTrue(rig.supervisor.modelLoaded())
            assertNotNull(next)
        } finally {
            WorkerTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun executablePathHashValidationEnvironmentAndJobObjectFailureContracts() {
        val temp = WorkerTestFixtures.tempFile().parent!!
        try {
            val bin = temp.resolve("bin")
            Files.createDirectories(bin)
            val exe = bin.resolve("xmusic-worker.exe")
            Files.writeString(exe, "worker-binary")
            val expectation = WorkerTestFixtures.expectations()
            val actualSha = Sha256.hex("worker-binary".toByteArray())

            fun verifyRejected(request: WorkerLaunchRequest, config: WorkerSupervisorConfig = WorkerSupervisorConfig()): WorkerStartResult.Rejected {
                val port = FakeProcessPort()
                val sup = WorkerSupervisor(
                    role = expectation.role,
                    expectation = expectation,
                    launchRequest = request,
                    processPort = port,
                    jobObjectPort = FakeJobObjectPort(),
                    clock = FakeWorkerClock(0L),
                    config = config,
                    nonceSource = { "nonce-x" },
                )
                val result = sup.start(0L)
                assertTrue(port.launches.isEmpty(), "rejected path must not launch")
                return assertIs<WorkerStartResult.Rejected>(result)
            }

            assertEquals(
                WorkerProtocolError.EXECUTABLE_INVALID,
                verifyRejected(WorkerLaunchRequest(Path.of("relative/worker.exe"), actualSha)).error,
            )
            assertEquals(
                WorkerProtocolError.EXECUTABLE_INVALID,
                verifyRejected(WorkerLaunchRequest(temp.resolve("missing.exe").toAbsolutePath().normalize(), null)).error,
            )
            assertEquals(
                WorkerProtocolError.EXECUTABLE_INVALID,
                verifyRejected(WorkerLaunchRequest(exe.toAbsolutePath().normalize(), null)).error,
            )
            assertEquals(
                WorkerProtocolError.EXECUTABLE_INVALID,
                verifyRejected(WorkerLaunchRequest(bin.resolve("..").resolve("bin/xmusic-worker.exe").toAbsolutePath(), actualSha)).error,
            )
            if (Files.exists(exe)) {
                val link = temp.resolve("worker-link.exe")
                try {
                    Files.createSymbolicLink(link, exe)
                } catch (_: UnsupportedOperationException) {
                    // symlink creation unsupported on this filesystem
                } catch (_: java.io.IOException) {
                    // symlink privilege unavailable on this host
                } catch (_: SecurityException) {
                    // symlink privilege unavailable on this host
                }
                if (Files.isSymbolicLink(link)) {
                    assertEquals(
                        WorkerProtocolError.EXECUTABLE_INVALID,
                        verifyRejected(WorkerLaunchRequest(link.toAbsolutePath().normalize(), null)).error,
                    )
                }
            }
            assertEquals(
                WorkerProtocolError.EXECUTABLE_INVALID,
                verifyRejected(WorkerLaunchRequest(exe.toAbsolutePath().normalize(), "b".repeat(64))).error,
            )
            assertEquals(
                WorkerProtocolError.EXECUTABLE_INVALID,
                verifyRejected(WorkerLaunchRequest(exe.toAbsolutePath().normalize(), "not-a-hash")).error,
            )
            assertTrue(WorkerExecutableVerifier.verify(WorkerLaunchRequest(exe.toAbsolutePath().normalize(), actualSha)).ok)

            // Job-object assignment failure terminates and closes the child; no handshake is attempted.
            val failedRig = rig(temp.resolve("job-fail"), assignResult = false)
            val failedStart = failedRig.supervisor.start(0L)
            assertEquals(WorkerProtocolError.TRANSPORT_ERROR, assertIs<WorkerStartResult.Rejected>(failedStart).error)
            assertEquals(1, failedRig.port.launches.size)
            val child = failedRig.port.lastChild()
            assertEquals(1, child.terminateTreeCalls)
            assertEquals(1, child.closeCalls)
            assertTrue(child.sent.isEmpty())
            assertEquals(1, failedRig.jobPort.created.size)
            val job = failedRig.jobPort.last()
            assertEquals(1, job.assignCalls)
            assertEquals(child.pid, job.assignedPid)
            assertEquals(1, job.closeCalls)
            assertEquals(1, failedRig.supervisor.failureCount())
            assertEquals(WorkerState.RETRY_WAIT, failedRig.supervisor.state())

            // Role limits tighten negotiated limits and are enforced on submissions.
            val hugeLimits = WorkerLimits(
                maxControlFrameBytes = 512 * 1024,
                maxBinaryFrameBytes = 32 * 1024 * 1024,
                maxSlots = 16,
                maxTensorBytes = 10 * 1024 * 1024,
                maxQueueDepth = 16,
                maxLogBytes = 4096,
                maxStringLength = 256,
            )
            val moodExpectation = WorkerTestFixtures.expectations(
                role = WorkerRole.MOOD_ANALYSIS,
                limits = hugeLimits,
                requiredFeatures = setOf("separate"),
            )
            val moodRig = rig(temp.resolve("mood"), role = WorkerRole.MOOD_ANALYSIS, expectation = moodExpectation)
            val moodOffer = startReady(moodRig)
            assertEquals(1, moodOffer.limits.maxSlots)
            assertEquals(256 * 1024, moodOffer.limits.maxTensorBytes)
            assertEquals(1, assertNotNull(moodRig.supervisor.accepted()).limits.maxSlots)
            val moodJob = moodRig.supervisor.submitInference(
                WorkerTestFixtures.jobSpec(deadlineMonoMs = 100_000L, expectedDims = listOf(1, 2, 4))
            )
            assertIs<WorkerSubmitResult.Submitted>(moodJob)
            val second = moodRig.supervisor.submitInference(
                WorkerTestFixtures.jobSpec(deadlineMonoMs = 100_000L, expectedDims = listOf(1, 2, 4))
            )
            assertEquals(WorkerProtocolError.QUEUE_FULL, assertIs<WorkerSubmitResult.Rejected>(second).error)
            val oversized = moodRig.supervisor.submitInference(
                WorkerTestFixtures.jobSpec(
                    deadlineMonoMs = 100_000L,
                    expectedDims = listOf(1, 512, 512), // 1 MiB > MOOD_ANALYSIS 256 KiB tensor cap
                )
            )
            assertEquals(WorkerProtocolError.ROLE_LIMIT, assertIs<WorkerSubmitResult.Rejected>(oversized).error)
            assertEquals(1, WorkerRolePolicy.limitsFor(WorkerRole.MOOD_ANALYSIS).maxSlots)
            assertEquals(8, WorkerRolePolicy.limitsFor(WorkerRole.RTC_TRANSPORT).maxSlots)
            assertEquals(1, WorkerRolePolicy.limitsFor(WorkerRole.JS_SOLVER).maxQueueDepth)
            assertEquals(2, WorkerRolePolicy.limitsFor(WorkerRole.FOCUS_SEPARATION).maxSlots)
            val record = moodRig.supervisor.records().last()
            assertEquals(WorkerRole.MOOD_ANALYSIS, record.role)
            assertTrue(record.updatedMonoMs >= 0L)
        } finally {
            WorkerTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun stalledWriterLaunchAndStopNeverBlockWatchdogMonitor() {
        val temp = WorkerTestFixtures.tempFile().parent!!
        try {
            // Stalled pipe writer: submit blocks in send outside the monitor; onTick still runs.
            val rig = rig(temp)
            val offer = startReady(rig)
            val sendEntered = CountDownLatch(1)
            val releaseSend = CountDownLatch(1)
            val child = rig.port.lastChild()
            child.beforeSend = {
                sendEntered.countDown()
                releaseSend.await()
            }
            val writerExecutor = Executors.newFixedThreadPool(2)
            try {
                val submitFuture = writerExecutor.submit<WorkerSubmitResult> {
                    rig.supervisor.submitInference(WorkerTestFixtures.jobSpec(100_000L))
                }
                assertTrue(sendEntered.await(2, TimeUnit.SECONDS), "writer should have entered blocked send")
                val tickFuture = writerExecutor.submit(Runnable { rig.supervisor.onTick(2_000L) })
                tickFuture.get(2, TimeUnit.SECONDS)
                assertEquals(WorkerState.READY, rig.supervisor.state())
                releaseSend.countDown()
                assertIs<WorkerSubmitResult.Submitted>(submitFuture.get(2, TimeUnit.SECONDS))
                child.beforeSend = null
                assertTrue(acceptedFrames(rig, offer.limits).isNotEmpty())
            } finally {
                writerExecutor.shutdownNow()
            }

            // Stalled launch: start blocks in processPort.launch; onTick timeout still progresses.
            val launchConfig = WorkerSupervisorConfig(
                handshakeTimeoutMs = 1_000L,
                maxAutomaticRetries = 0,
                circuitCooldownMs = 5_000L,
            )
            val launchRig = rig(temp.resolve("stalled-launch"), config = launchConfig)
            val launchEntered = CountDownLatch(1)
            val releaseLaunch = CountDownLatch(1)
            launchRig.port.beforeLaunch = {
                launchEntered.countDown()
                releaseLaunch.await()
            }
            val launchExecutor = Executors.newFixedThreadPool(2)
            try {
                val startFuture = launchExecutor.submit<WorkerStartResult> { launchRig.supervisor.start(0L) }
                assertTrue(launchEntered.await(2, TimeUnit.SECONDS), "launch should have entered blocked port")
                val tickFuture = launchExecutor.submit(Runnable { launchRig.supervisor.onTick(1_000L) })
                tickFuture.get(2, TimeUnit.SECONDS)
                assertEquals(1, launchRig.supervisor.failureCount())
                assertEquals(WorkerState.CIRCUIT_OPEN, launchRig.supervisor.state())
                releaseLaunch.countDown()
                assertIs<WorkerStartResult.Rejected>(startFuture.get(2, TimeUnit.SECONDS))
                assertTrue(launchRig.port.children.isNotEmpty())
                assertEquals(1, launchRig.port.lastChild().terminateTreeCalls)
                assertEquals(1, launchRig.port.lastChild().closeCalls)
            } finally {
                launchExecutor.shutdownNow()
            }

            // Stalled graceful stop: shutdown blocks outside the monitor; tick forces termination.
            val stopRig = rig(temp.resolve("stalled-stop"))
            startReady(stopRig)
            val stopChild = stopRig.port.lastChild()
            val stopEntered = CountDownLatch(1)
            val releaseStop = CountDownLatch(1)
            stopChild.beforeGracefulStop = {
                stopEntered.countDown()
                releaseStop.await()
            }
            val stopExecutor = Executors.newFixedThreadPool(2)
            try {
                val shutdownFuture = stopExecutor.submit(Runnable { stopRig.supervisor.shutdown(0L) })
                assertTrue(stopEntered.await(2, TimeUnit.SECONDS), "shutdown should be blocked in graceful stop")
                val tickFuture = stopExecutor.submit(Runnable { stopRig.supervisor.onTick(1_000L) })
                tickFuture.get(2, TimeUnit.SECONDS)
                assertEquals(WorkerState.STOPPED, stopRig.supervisor.state())
                releaseStop.countDown()
                shutdownFuture.get(2, TimeUnit.SECONDS)
                assertEquals(1, stopChild.terminateTreeCalls)
                assertEquals(1, stopChild.closeCalls)
            } finally {
                stopExecutor.shutdownNow()
            }
        } finally {
            WorkerTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun continuingProgressCannotExtendJobPastIndependentAbsoluteDeadline() {
        val temp = WorkerTestFixtures.tempFile().parent!!
        try {
            val rig = rig(
                temp,
                config = WorkerSupervisorConfig(maxJobDurationMs = 3_000L, heartbeatIntervalMs = 1_000_000L),
            )
            val offer = startReady(rig)
            val submitted = assertIs<WorkerSubmitResult.Submitted>(
                rig.supervisor.submitInference(WorkerTestFixtures.jobSpec(deadlineMonoMs = 1_000L))
            )
            rig.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.JobAccepted(1L, 0, 3L), offer.limits))
            rig.port.feed(
                WorkerTestFixtures.controlFrame(
                    WorkerControl.JobProgress(1L, 0, 7L, 3L, 100, 2_000L),
                    offer.limits,
                )
            )
            rig.supervisor.onTick(1_500L)
            assertEquals(WorkerState.READY, rig.supervisor.state())
            rig.port.feed(
                WorkerTestFixtures.controlFrame(
                    WorkerControl.JobProgress(1L, 0, 7L, 3L, 200, 10_000L),
                    offer.limits,
                )
            )
            rig.supervisor.onTick(2_900L)
            assertEquals(WorkerState.READY, rig.supervisor.state())
            rig.supervisor.onTick(3_001L)
            assertEquals(WorkerState.STOPPING, rig.supervisor.state())
            assertTrue(rig.supervisor.rejectionCodes().contains(WorkerProtocolError.JOB_DEADLINE_EXPIRED))
            assertEquals(WorkerJobState.FAILED, assertNotNull(submitted.handle.outcome()).state)
        } finally {
            WorkerTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun retainedTensorBudgetEvictsPayloadsWithoutRevertingTerminalState() {
        val temp = WorkerTestFixtures.tempFile().parent!!
        try {
            val rig = rig(
                temp,
                config = WorkerSupervisorConfig(maxRetainedTensorBytes = 32L, heartbeatIntervalMs = 1_000_000L),
            )
            val offer = startReady(rig)
            val handles = ArrayList<WorkerJobHandle>()
            repeat(4) {
                val submitted = assertIs<WorkerSubmitResult.Submitted>(
                    rig.supervisor.submitInference(WorkerTestFixtures.jobSpec(100_000L))
                )
                handles.add(submitted.handle)
                rig.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.JobAccepted(submitted.requestId, 0, 3L), offer.limits))
                rig.port.feed(
                    WorkerTestFixtures.controlFrame(
                        WorkerControl.JobResult(submitted.requestId, 0, 7L, 3L, 1L, listOf(1, 2, 4), 32),
                        offer.limits,
                    )
                )
                rig.port.feed(
                    WorkerTestFixtures.tensorFrame(
                        WorkerTensorFrame(submitted.requestId, 0, 7L, 3L, 1L, listOf(1, 2, 4), WorkerTestFixtures.tensorData(listOf(1, 2, 4))),
                        offer.limits,
                    )
                )
                assertEquals(WorkerJobState.COMPLETED, submitted.handle.state)
            }
            assertTrue(rig.supervisor.retainedTensorBytes() <= 32L)
            val first = assertNotNull(handles.first().outcome())
            assertEquals(WorkerJobState.COMPLETED, first.state)
            assertTrue(first.tensorEvicted)
            assertNull(first.tensor)
            val last = assertNotNull(handles.last().outcome())
            assertEquals(WorkerJobState.COMPLETED, last.state)
            assertNotNull(last.tensor)
            assertTrue(handles.all { it.state == WorkerJobState.COMPLETED })
        } finally {
            WorkerTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun nonceHistoryStaysBoundedAcrossUniqueLaunchesAndAcceptanceInvalidatesOnExit() {
        val temp = WorkerTestFixtures.tempFile().parent!!
        try {
            val bin = temp.resolve("bin")
            Files.createDirectories(bin)
            val exe = bin.resolve("xmusic-worker.exe")
            Files.writeString(exe, "worker-binary")
            val actualSha = Sha256.hex("worker-binary".toByteArray())
            val port = FakeProcessPort()
            val jobPort = FakeJobObjectPort()
            var nonce = 0
            val supervisor = WorkerSupervisor(
                role = WorkerRole.FOCUS_SEPARATION,
                expectation = WorkerTestFixtures.expectations(),
                launchRequest = WorkerLaunchRequest(exe.toAbsolutePath().normalize(), actualSha),
                processPort = port,
                jobObjectPort = jobPort,
                clock = FakeWorkerClock(0L),
                config = WorkerSupervisorConfig(maxAutomaticRetries = 0, circuitCooldownMs = 0L),
                nonceSource = { "n-${nonce++}" },
            )
            assertIs<WorkerStartResult.Started>(supervisor.start(0L))
            port.crash(1)
            assertNull(supervisor.accepted(), "accepted handshake evidence must be invalidated on exit")
            assertFalse(supervisor.modelLoaded())
            repeat(299) {
                assertIs<WorkerStartResult.Started>(supervisor.explicitRetry(0L))
                port.crash(1)
            }
            assertEquals(300, port.launches.size)
            assertEquals(300, port.launches.map { it.nonce }.toSet().size)
            assertTrue(supervisor.retainedNonceCount() <= 256)
            assertNull(supervisor.accepted())
        } finally {
            WorkerTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun observableHostSurvivesWorkerCrashAndStaleOutputIsRejected() {
        val temp = WorkerTestFixtures.tempFile().parent!!
        try {
            class ObservableHostFake {
                var playing: Boolean = true
                var playheadMs: Long = 0L
                var serviceTicks: Int = 0
                fun advance(ms: Long) {
                    playheadMs += ms
                    serviceTicks++
                }
            }
            val host = ObservableHostFake()
            val rig = rig(temp)
            val offer = startReady(rig)
            val j1 = assertIs<WorkerSubmitResult.Submitted>(
                rig.supervisor.submitInference(WorkerTestFixtures.jobSpec(100_000L))
            )
            host.advance(500L)
            rig.port.crash(9)
            assertEquals(WorkerJobState.FAILED, assertNotNull(j1.handle.outcome()).state)
            assertEquals(WorkerState.RETRY_WAIT, rig.supervisor.state())
            assertNull(rig.supervisor.accepted())
            assertFalse(rig.supervisor.modelLoaded())
            assertTrue(host.playing)
            assertEquals(500L, host.playheadMs)
            assertTrue(host.serviceTicks > 0)

            // A stale frame delivered through the crashed child's old listener is ignored.
            val staleFrame = WorkerTestFixtures.controlFrame(
                WorkerControl.JobResult(j1.requestId, 0, 7L, 3L, 1L, listOf(1, 2, 4), 32),
                offer.limits,
            )
            rig.port.listener(0).onFrame(staleFrame)
            assertEquals(500L, host.playheadMs)
            assertEquals(WorkerState.RETRY_WAIT, rig.supervisor.state())
            host.advance(250L)

            rig.clock.now = 600L
            rig.supervisor.onTick(600L)
            assertEquals(2, rig.supervisor.launchCount())
            assertEquals(WorkerState.HANDSHAKING, rig.supervisor.state())
            val newOffer = handshake(rig)
            assertEquals(WorkerState.READY, rig.supervisor.state())
            rig.port.listener(0).onFrame(staleFrame)
            assertEquals(WorkerState.READY, rig.supervisor.state())

            val j2 = assertIs<WorkerSubmitResult.Submitted>(
                rig.supervisor.submitInference(WorkerTestFixtures.jobSpec(100_000L))
            )
            rig.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.JobAccepted(j2.requestId, 0, 3L), newOffer.limits))
            rig.port.feed(
                WorkerTestFixtures.controlFrame(
                    WorkerControl.JobResult(j2.requestId, 0, 99L, 3L, 1L, listOf(1, 2, 4), 32),
                    newOffer.limits,
                )
            )
            assertEquals(WorkerJobState.FAILED, assertNotNull(j2.handle.outcome()).state)
            assertTrue(rig.supervisor.rejectionCodes().contains(WorkerProtocolError.STALE_OUTPUT))
            assertTrue(host.playing)
            assertEquals(750L, host.playheadMs)
            assertNotNull(rig.supervisor.accepted())
        } finally {
            WorkerTestFixtures.deleteTree(temp)
        }
    }


    @Test
    fun focusRoleAcceptsRealMdxTensorAndPublishesSharedInputSlotDescriptor() {
        val temp = WorkerTestFixtures.tempFile().parent!!
        try {
            val rig = rig(temp)
            val offer = startReady(rig)
            val submitted = assertIs<WorkerSubmitResult.Submitted>(
                rig.supervisor.submitInference(
                    WorkerTestFixtures.jobSpec(deadlineMonoMs = 100_000L, expectedDims = WORKER_MDX_TENSOR_DIMS)
                )
            )
            val submitControl = assertIs<WorkerControl.SubmitJob>(acceptedFrames(rig, offer.limits).last())
            assertEquals(WORKER_MDX_TENSOR_DIMS, submitControl.expectedDims)

            val pool = WorkerSlotPool(offer.limits)
            val descriptor = assertNotNull(
                pool.allocateInputHostOwned(submitted.requestId, 7L, 3L, listOf(1, 2, 4), 32)
            )
            assertTrue(pool.transferInputToWorker(descriptor))
            assertTrue(rig.supervisor.publishInputTensor(descriptor))
            val inputFrame = assertIs<WorkerControl.InputTensor>(acceptedFrames(rig, offer.limits).last())
            assertEquals(descriptor, inputFrame.descriptor)
            rig.port.feed(
                WorkerTestFixtures.controlFrame(
                    WorkerControl.SlotAck(
                        requestId = submitted.requestId,
                        slot = descriptor.slot,
                        generation = 3L,
                        kind = WorkerSlotKind.INPUT,
                        ownershipToken = descriptor.ownershipToken,
                        accepted = true,
                    ),
                    offer.limits,
                )
            )
            assertEquals(WorkerState.READY, rig.supervisor.state())
            assertTrue(rig.supervisor.cancelJob(submitted.requestId, "stop"))
            assertEquals(1, rig.supervisor.pendingCancelAckCount())
            rig.port.feed(WorkerTestFixtures.controlFrame(WorkerControl.CancelAck(submitted.requestId, 3L), offer.limits))
            assertEquals(0, rig.supervisor.pendingCancelAckCount())
        } finally {
            WorkerTestFixtures.deleteTree(temp)
        }
    }

}
