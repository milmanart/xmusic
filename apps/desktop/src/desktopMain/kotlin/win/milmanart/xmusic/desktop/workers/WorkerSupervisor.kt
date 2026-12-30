package win.milmanart.xmusic.desktop.workers

import win.milmanart.xmusic.ml.Sha256
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

interface WorkerClock {
    fun monoMs(): Long
    fun utcMs(): Long
}

class SystemWorkerClock : WorkerClock {
    override fun monoMs(): Long = System.nanoTime() / 1_000_000L
    override fun utcMs(): Long = System.currentTimeMillis()
}

class FakeWorkerClock(var now: Long = 0L) : WorkerClock {
    override fun monoMs(): Long = now
    override fun utcMs(): Long = now
}

data class WorkerLaunchRequest(
    val executable: Path,
    /** Required verified executable digest for every managed worker launch. */
    val expectedSha256: String? = null,
    val arguments: List<String> = emptyList(),
    val environment: Map<String, String> = emptyMap(),
)

data class WorkerLaunchSpec(
    val executable: Path,
    val arguments: List<String>,
    val environment: Map<String, String>,
    val role: WorkerRole,
    val nonce: String,
    val jobObjectName: String,
)

interface WorkerChildListener {
    fun onFrame(bytes: ByteArray)
    fun onExit(exitCode: Int?)
}

interface WorkerProcessChild {
    val pid: Long
    fun send(frame: ByteArray)
    fun isAlive(): Boolean
    fun requestGracefulStop()
    fun terminateTree()
    fun close()
}

/** Injectable process/pipe launcher. Production Windows adapters use inherited pipes + job objects. */
interface WorkerProcessPort {
    fun launch(spec: WorkerLaunchSpec, listener: WorkerChildListener): WorkerProcessChild
}

interface WorkerJobObject {
    fun assign(pid: Long): Boolean
    fun terminate()
    fun close()
    fun isClosed(): Boolean
}

/** Parent-exit cleanup contract: close() must kill-on-close all assigned child processes. */
interface WorkerJobObjectPort {
    fun createKillOnClose(name: String): WorkerJobObject
}

class NoopWorkerJobObjectPort : WorkerJobObjectPort {
    override fun createKillOnClose(name: String): WorkerJobObject = object : WorkerJobObject {
        private var closed = false
        override fun assign(pid: Long): Boolean = !closed
        override fun terminate() {}
        override fun close() { closed = true }
        override fun isClosed(): Boolean = closed
    }
}

class NoopWorkerProcessPort : WorkerProcessPort {
    override fun launch(spec: WorkerLaunchSpec, listener: WorkerChildListener): WorkerProcessChild {
        throw UnsupportedOperationException("No worker process adapter is wired; inject a WorkerProcessPort")
    }
}

object WorkerEnvironmentPolicy {
    private val SECRET_MARKERS = Regex(
        "(?i)(token|secret|password|passwd|api[_-]?key|cookie|auth|credential|session|bearer|private[_-]?key)"
    )

    // Only non-secret OS/runtime variables are copied; PATH is intentionally excluded (absolute executable only).
    private val ALLOWED = setOf(
        "SystemRoot", "WINDIR", "TEMP", "TMP", "LOCALAPPDATA", "USERPROFILE",
        "NUMBER_OF_PROCESSORS", "PROCESSOR_ARCHITECTURE", "OS", "ComSpec",
    )

    fun sanitize(source: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((key, value) in source) {
            if (key !in ALLOWED) continue
            if (SECRET_MARKERS.containsMatchIn(key)) continue
            if (value.length > 4096 || value.any { it == '\u0000' || it == '\r' || it == '\n' }) continue
            out[key] = value
        }
        return out
    }
}

data class WorkerLaunchValidation(
    val ok: Boolean,
    val error: WorkerProtocolError? = null,
    val message: String = "",
    val canonicalPath: Path? = null,
    val sha256: String? = null,
)

/** Verifies an absolute worker executable path before launch; rejects links/reparse points and hash drift. */
object WorkerExecutableVerifier {
    private val HEX64 = Regex("^[0-9a-f]{64}$")

    fun verify(request: WorkerLaunchRequest): WorkerLaunchValidation {
        val raw = request.executable
        if (!raw.isAbsolute) {
            return WorkerLaunchValidation(false, WorkerProtocolError.EXECUTABLE_INVALID, "worker path must be absolute")
        }
        val normalized = try {
            raw.normalize()
        } catch (_: Throwable) {
            return WorkerLaunchValidation(false, WorkerProtocolError.EXECUTABLE_INVALID, "worker path is invalid")
        }
        if (normalized != raw) {
            return WorkerLaunchValidation(false, WorkerProtocolError.EXECUTABLE_INVALID, "worker path must be normalized")
        }
        val text = normalized.toString()
        if (text.isEmpty() || text.length > 1024 || text.any { it.code < 0x20 || it == '\u0000' }) {
            return WorkerLaunchValidation(false, WorkerProtocolError.EXECUTABLE_INVALID, "worker path contains invalid characters")
        }
        if (isLinkOrReparse(normalized)) {
            return WorkerLaunchValidation(false, WorkerProtocolError.EXECUTABLE_INVALID, "worker path is a symlink or reparse point")
        }
        val parent = normalized.parent
        if (parent != null && isLinkOrReparse(parent)) {
            return WorkerLaunchValidation(false, WorkerProtocolError.EXECUTABLE_INVALID, "worker directory is a symlink or reparse point")
        }
        if (!Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
            return WorkerLaunchValidation(false, WorkerProtocolError.EXECUTABLE_INVALID, "worker executable is missing or not a regular file")
        }
        val expected = request.expectedSha256
            ?: return WorkerLaunchValidation(false, WorkerProtocolError.EXECUTABLE_INVALID, "managed worker launch requires an expected executable digest")
        if (!HEX64.matches(expected)) {
            return WorkerLaunchValidation(false, WorkerProtocolError.EXECUTABLE_INVALID, "expected executable hash is malformed")
        }
        val actualHash = try {
            val digest = Sha256()
            Files.newInputStream(normalized).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    digest.update(buffer, 0, n)
                }
            }
            digest.digestHex()
        } catch (_: Throwable) {
            return WorkerLaunchValidation(false, WorkerProtocolError.EXECUTABLE_INVALID, "cannot hash worker executable")
        }
        if (!Sha256.constantTimeEqualsHex(actualHash, expected)) {
            return WorkerLaunchValidation(false, WorkerProtocolError.EXECUTABLE_INVALID, "worker executable hash mismatch")
        }
        return WorkerLaunchValidation(true, canonicalPath = normalized, sha256 = actualHash)
    }

    private fun isLinkOrReparse(path: Path): Boolean {
        return try {
            if (Files.isSymbolicLink(path)) return true
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return false
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            attrs.isSymbolicLink || attrs.isOther
        } catch (_: IOException) {
            true
        } catch (_: Throwable) {
            true
        }
    }
}

/** Fixed tunables from the architecture plan; all injectable thresholds have deterministic defaults. */
data class WorkerSupervisorConfig(
    val handshakeTimeoutMs: Long = 3_000L,
    val heartbeatIntervalMs: Long = 2_000L,
    val missedHeartbeatLimit: Int = 3,
    val gracefulStopMs: Long = 1_000L,
    val idleUnloadMs: Long = 300_000L,
    val circuitCooldownMs: Long = 30_000L,
    val maxAutomaticRetries: Int = 1,
    val retryBaseDelayMs: Long = 500L,
    /** Host-controlled absolute upper bound for any single job, independent of progress extensions. */
    val maxJobDurationMs: Long = 120_000L,
    /** Hard bounded outbound transport queue; overflow fails the worker instead of blocking the watchdog. */
    val maxOutboundFrames: Int = 64,
    /** Byte budget for retained completed tensors; durable terminal status is stored separately. */
    val maxRetainedTensorBytes: Long = 32L * 1024 * 1024,
) {
    init {
        require(handshakeTimeoutMs > 0) { "handshakeTimeoutMs must be positive" }
        require(heartbeatIntervalMs > 0) { "heartbeatIntervalMs must be positive" }
        require(missedHeartbeatLimit >= 1) { "missedHeartbeatLimit must be positive" }
        require(gracefulStopMs >= 0) { "gracefulStopMs must not be negative" }
        require(idleUnloadMs >= 0) { "idleUnloadMs must not be negative" }
        require(circuitCooldownMs >= 0) { "circuitCooldownMs must not be negative" }
        require(maxAutomaticRetries >= 0) { "maxAutomaticRetries must not be negative" }
        require(retryBaseDelayMs >= 0) { "retryBaseDelayMs must not be negative" }
        require(maxJobDurationMs > 0) { "maxJobDurationMs must be positive" }
        require(maxOutboundFrames >= 1) { "maxOutboundFrames must be positive" }
        require(maxRetainedTensorBytes > 0) { "maxRetainedTensorBytes must be positive" }
    }
}

object WorkerRolePolicy {
    fun limitsFor(role: WorkerRole): WorkerLimits = when (role) {
        // Real MDX Focus tensor is [4, 2560, 256] float32 = 10 MiB plus bounded frame header.
        WorkerRole.FOCUS_SEPARATION -> WorkerLimits(
            maxControlFrameBytes = 64 * 1024,
            maxBinaryFrameBytes = 16 * 1024 * 1024,
            maxSlots = 2,
            maxTensorBytes = WORKER_MDX_TENSOR_BYTES,
            maxQueueDepth = 4,
            maxLogBytes = 4096,
            maxStringLength = 256,
        )
        WorkerRole.RTC_TRANSPORT -> WorkerLimits(
            maxControlFrameBytes = 32 * 1024,
            maxBinaryFrameBytes = 2 * 1024 * 1024,
            maxSlots = 8,
            maxTensorBytes = 512 * 1024,
            maxQueueDepth = 16,
            maxLogBytes = 4096,
            maxStringLength = 256,
        )
        WorkerRole.MOOD_ANALYSIS -> WorkerLimits(
            maxControlFrameBytes = 32 * 1024,
            maxBinaryFrameBytes = 1024 * 1024,
            maxSlots = 1,
            maxTensorBytes = 256 * 1024,
            maxQueueDepth = 2,
            maxLogBytes = 4096,
            maxStringLength = 256,
        )
        WorkerRole.JS_SOLVER -> WorkerLimits(
            maxControlFrameBytes = 32 * 1024,
            maxBinaryFrameBytes = 64 * 1024,
            maxSlots = 1,
            maxTensorBytes = 16 * 1024,
            maxQueueDepth = 1,
            maxLogBytes = 4096,
            maxStringLength = 256,
        )
    }

    fun applyTo(expectation: WorkerHostExpectation, role: WorkerRole): WorkerHostExpectation =
        expectation.copy(role = role, limits = WorkerLimits.tightened(expectation.limits, limitsFor(role)))
}

enum class WorkerState {
    STOPPED,
    HANDSHAKING,
    READY,
    IDLE_UNLOADED,
    STOPPING,
    RETRY_WAIT,
    CIRCUIT_OPEN,
}

enum class WorkerJobState {
    QUEUED,
    RUNNING,
    COMPLETED,
    CANCELLED,
    FAILED,
}

data class WorkerJobSpec(
    val sessionId: String,
    val trackEpoch: Long,
    val generation: Long,
    val deadlineMonoMs: Long,
    val sampleStart: Long,
    val sampleCount: Int,
    val expectedDims: List<Int>,
    val artifactSha256: String,
)

data class WorkerJobOutcome(
    val requestId: Long,
    val state: WorkerJobState,
    val slot: Int? = null,
    val tensor: WorkerTensorFrame? = null,
    val error: String? = null,
    val tensorEvicted: Boolean = false,
)

sealed interface WorkerSubmitResult {
    data class Submitted(val requestId: Long, val handle: WorkerJobHandle) : WorkerSubmitResult
    data class Rejected(val error: WorkerProtocolError, val message: String) : WorkerSubmitResult
}

class WorkerJobHandle internal constructor(
    val requestId: Long,
    private val supervisor: WorkerSupervisor,
) {
    fun cancel(reason: String = "cancelled"): Boolean = supervisor.cancelJob(requestId, reason)

    fun outcome(): WorkerJobOutcome? = supervisor.jobOutcome(requestId)

    val state: WorkerJobState
        get() = supervisor.jobOutcome(requestId)?.state ?: WorkerJobState.RUNNING
}

sealed interface WorkerStartResult {
    data object Started : WorkerStartResult
    data class Rejected(val error: WorkerProtocolError, val message: String) : WorkerStartResult
}

data class WorkerRecord(
    val role: WorkerRole,
    val pid: Long?,
    val state: WorkerState,
    val launches: Int,
    val failures: Int,
    val retries: Int,
    val circuitOpen: Boolean,
    val lastError: String?,
    val updatedMonoMs: Long,
)

/**
 * Deterministic worker supervisor. All timers advance through [onTick] using the injected clock;
 * process/pipe/job-object I/O goes through injectable ports. Blocking child operations execute
 * outside the state monitor: outbound frames are queued in a bounded transport and child
 * stop/terminate/close actions are drained after the monitor is released.
 */
class WorkerSupervisor(
    val role: WorkerRole,
    private val expectation: WorkerHostExpectation,
    private val launchRequest: WorkerLaunchRequest,
    private val processPort: WorkerProcessPort = NoopWorkerProcessPort(),
    private val jobObjectPort: WorkerJobObjectPort = NoopWorkerJobObjectPort(),
    private val clock: WorkerClock = SystemWorkerClock(),
    private val config: WorkerSupervisorConfig = WorkerSupervisorConfig(),
    private val nonceSource: () -> String = { UUID.randomUUID().toString() },
    private val jitterMs: (attempt: Int, baseDelayMs: Long) -> Long = { _, base -> base },
) {
    private val lock = Any()

    private data class JobRecord(
        val requestId: Long,
        val spec: WorkerJobSpec,
        var slot: Int? = null,
        var resultSequence: Long? = null,
    )

    private data class QueuedFrame(val launchId: Long, val bytes: ByteArray)

    private sealed interface WorkerAction {
        data class RequestStop(val child: WorkerProcessChild) : WorkerAction
        data class TerminateChild(val child: WorkerProcessChild) : WorkerAction
        data class TerminateJob(val job: WorkerJobObject) : WorkerAction
        data class CloseChild(val child: WorkerProcessChild) : WorkerAction
        data class CloseJob(val job: WorkerJobObject) : WorkerAction
    }

    private data class LaunchPlan(
        val launchId: Long,
        val offer: WorkerHostExpectation,
        val jobObjectName: String,
        val startedAt: Long,
        val fromRetry: Boolean,
    )

    private var state: WorkerState = WorkerState.STOPPED
    private var child: WorkerProcessChild? = null
    private var jobObject: WorkerJobObject? = null
    private var activeLaunchId: Long = 0L
    private var launchCounter: Long = 0L
    private var launchInProgress: Boolean = false
    private var launchToken: Long = 0L
    private var launchDeadline: Long = 0L
    private val usedNonces = LinkedHashSet<String>()
    private var currentOffer: WorkerHostExpectation? = null
    private var negotiatedLimits: WorkerLimits = WorkerRolePolicy.applyTo(expectation, role).limits
    private var codec: WorkerCodec = WorkerCodec(negotiatedLimits)
    private var lastAccepted: WorkerAccepted? = null

    private var handshakeDeadline: Long = 0L
    private var stopDeadline: Long = 0L
    private var retryAt: Long = 0L
    private var circuitOpen: Boolean = false
    private var circuitOpenUntil: Long = 0L
    private var automaticRetries: Int = 0
    private var pendingRetryAfterStop: Boolean = false

    private var heartbeatSent: Long = 0L
    private var heartbeatAcked: Long = 0L
    private var lastHeartbeatSentAt: Long = 0L
    private var lastInferenceAt: Long = 0L
    private var modelLoaded: Boolean = false
    private var loadPending: Boolean = false
    private var pendingLoadGeneration: Long = 0L
    private var unloadPending: Boolean = false
    private var pendingUnloadGeneration: Long = 0L
    private var nextRequestId: Long = 1L

    private val activeJobs = LinkedHashMap<Long, JobRecord>()
    private val slotOwners = HashMap<Int, Long>()
    private val jobDeadlines = HashMap<Long, Long>()
    private val jobAbsoluteDeadlines = HashMap<Long, Long>()
    private val pendingCancelAcks = HashMap<Long, Long>()

    // Durable terminal status is separate from consumable tensor storage.
    private val terminalOutcomes = LinkedHashMap<Long, WorkerJobOutcome>()
    private val retainedTensors = LinkedHashMap<Long, WorkerTensorFrame>()
    private var retainedTensorBytes: Long = 0L

    private val pendingActions = ArrayDeque<WorkerAction>()
    private var actionDraining: Boolean = false
    private val outboundQueue = ArrayDeque<QueuedFrame>()
    private var drainingOutbound: Boolean = false

    private var suspended: Boolean = false
    private var suspendStartedAt: Long = 0L

    private var launches: Int = 0
    private var failures: Int = 0
    private var retries: Int = 0
    private var lastError: String? = null
    private val rejectionCodes = ArrayList<WorkerProtocolError>()
    private val logs = ArrayList<String>()
    private val records = ArrayList<WorkerRecord>()

    init {
        require(expectation.role == role) { "expectation role ${expectation.role} does not match supervisor role $role" }
        val baseLimits = WorkerRolePolicy.limitsFor(role)
        require(expectation.limits.validate() == null) { "invalid expectation limits" }
        negotiatedLimits = WorkerLimits.tightened(expectation.limits, baseLimits)
        codec = WorkerCodec(negotiatedLimits)
    }

    fun state(): WorkerState = synchronized(lock) { state }

    fun negotiatedLimits(): WorkerLimits = synchronized(lock) { negotiatedLimits }

    fun accepted(): WorkerAccepted? = synchronized(lock) { lastAccepted }

    fun modelLoaded(): Boolean = synchronized(lock) { modelLoaded }

    fun isCircuitOpen(): Boolean = synchronized(lock) { circuitOpen || state == WorkerState.CIRCUIT_OPEN }

    fun launchCount(): Int = synchronized(lock) { launches }

    fun failureCount(): Int = synchronized(lock) { failures }

    fun retryCount(): Int = synchronized(lock) { retries }

    fun activeJobCount(): Int = synchronized(lock) { activeJobs.size }

    fun pendingCancelAckCount(): Int = synchronized(lock) { pendingCancelAcks.size }

    fun retainedNonceCount(): Int = synchronized(lock) { usedNonces.size }

    fun retainedTensorBytes(): Long = synchronized(lock) { retainedTensorBytes }

    fun rejectionCodes(): List<WorkerProtocolError> = synchronized(lock) { rejectionCodes.toList() }

    fun lastRejection(): WorkerProtocolError? = synchronized(lock) { rejectionCodes.lastOrNull() }

    fun logLines(): List<String> = synchronized(lock) { logs.toList() }

    fun records(): List<WorkerRecord> = synchronized(lock) { records.toList() }

    fun jobOutcome(requestId: Long): WorkerJobOutcome? = synchronized(lock) {
        val terminal = terminalOutcomes[requestId] ?: return null
        val tensor = retainedTensors[requestId]
        if (tensor != null) terminal.copy(tensor = tensor, tensorEvicted = false) else terminal
    }

    fun start(now: Long = clock.monoMs()): WorkerStartResult {
        var plan: LaunchPlan? = null
        synchronized(lock) {
            when (state) {
                WorkerState.READY, WorkerState.IDLE_UNLOADED, WorkerState.HANDSHAKING -> return WorkerStartResult.Started
                WorkerState.STOPPING -> return WorkerStartResult.Rejected(WorkerProtocolError.INVALID_STATE, "worker is stopping")
                WorkerState.RETRY_WAIT, WorkerState.CIRCUIT_OPEN -> {
                    if (state == WorkerState.CIRCUIT_OPEN && now < circuitOpenUntil) {
                        return WorkerStartResult.Rejected(WorkerProtocolError.CIRCUIT_OPEN, "worker circuit is open")
                    }
                    circuitOpen = false
                    automaticRetries = 0
                    retryAt = 0
                    state = WorkerState.STOPPED
                }
                WorkerState.STOPPED -> Unit
            }
            if (launchInProgress) return WorkerStartResult.Started
            if (suspended) {
                return WorkerStartResult.Rejected(WorkerProtocolError.INVALID_STATE, "system is suspended")
            }
            plan = prepareLaunchLocked(now, fromRetry = false)
        }
        val result = performLaunch(plan!!)
        executePendingActions()
        drainOutbound()
        return result
    }

    /** Explicit retry closes the circuit (or skips cooldown) and launches immediately. */
    fun explicitRetry(now: Long = clock.monoMs()): WorkerStartResult {
        var plan: LaunchPlan? = null
        synchronized(lock) {
            if (state == WorkerState.STOPPING) {
                return WorkerStartResult.Rejected(WorkerProtocolError.INVALID_STATE, "worker is stopping")
            }
            if (state == WorkerState.READY || state == WorkerState.IDLE_UNLOADED || state == WorkerState.HANDSHAKING) {
                return WorkerStartResult.Started
            }
            if (launchInProgress) return WorkerStartResult.Started
            if (suspended) {
                return WorkerStartResult.Rejected(WorkerProtocolError.INVALID_STATE, "system is suspended")
            }
            circuitOpen = false
            circuitOpenUntil = 0L
            automaticRetries = 0
            retryAt = 0L
            state = WorkerState.STOPPED
            plan = prepareLaunchLocked(now, fromRetry = false)
        }
        val result = performLaunch(plan!!)
        executePendingActions()
        drainOutbound()
        return result
    }

    private fun prepareLaunchLocked(now: Long, fromRetry: Boolean): LaunchPlan {
        val rawNonce = nonceSource().trim().ifEmpty { "nonce" }
        var nonce = rawNonce.take(100)
        var suffix = 1
        while (!usedNonces.add(nonce)) {
            nonce = rawNonce.take(90) + "-" + (++suffix)
        }
        // Bound nonce history after insertion so unique nonces cannot accumulate forever.
        while (usedNonces.size > MAX_NONCE_HISTORY) usedNonces.remove(usedNonces.first())
        val offer = WorkerRolePolicy.applyTo(expectation.copy(nonce = nonce), role)
        val jobObjectName = "xmusic-worker-${role.wire}"
        val launchId = ++launchCounter
        launchInProgress = true
        launchToken = launchId
        launchDeadline = now + config.handshakeTimeoutMs
        return LaunchPlan(launchId, offer, jobObjectName, now, fromRetry)
    }

    private fun performLaunch(plan: LaunchPlan): WorkerStartResult {
        // Executable hashing, job object creation, process creation and assignment all happen
        // without holding the supervisor state monitor.
        val validation = WorkerExecutableVerifier.verify(launchRequest)
        if (!validation.ok || validation.canonicalPath == null) {
            val error = validation.error ?: WorkerProtocolError.EXECUTABLE_INVALID
            commitLaunchRejected(plan, error, validation.message, countFailure = false, validationFailure = true)
            return WorkerStartResult.Rejected(error, validation.message)
        }
        val newJobObject = try {
            jobObjectPort.createKillOnClose(plan.jobObjectName)
        } catch (t: Throwable) {
            commitLaunchRejected(plan, WorkerProtocolError.TRANSPORT_ERROR, "job object creation failed", countFailure = true)
            return WorkerStartResult.Rejected(WorkerProtocolError.TRANSPORT_ERROR, "job object creation failed")
        }
        val launchId = plan.launchId
        val listener = object : WorkerChildListener {
            override fun onFrame(bytes: ByteArray) {
                onFrameFromWorker(launchId, bytes)
            }

            override fun onExit(exitCode: Int?) {
                onWorkerExit(launchId, exitCode)
            }
        }
        val spec = WorkerLaunchSpec(
            executable = validation.canonicalPath,
            arguments = launchRequest.arguments,
            environment = WorkerEnvironmentPolicy.sanitize(launchRequest.environment),
            role = role,
            nonce = plan.offer.nonce,
            jobObjectName = plan.jobObjectName,
        )
        val newChild = try {
            processPort.launch(spec, listener)
        } catch (t: Throwable) {
            runCatching { newJobObject.close() }
            commitLaunchRejected(plan, WorkerProtocolError.TRANSPORT_ERROR, "worker launch failed", countFailure = true)
            return WorkerStartResult.Rejected(WorkerProtocolError.TRANSPORT_ERROR, "worker launch failed")
        }
        val assigned = try {
            newJobObject.assign(newChild.pid)
        } catch (_: Throwable) {
            false
        }
        if (!assigned) {
            runCatching { newChild.terminateTree() }
            runCatching { newChild.close() }
            runCatching { newJobObject.close() }
            commitLaunchRejected(plan, WorkerProtocolError.TRANSPORT_ERROR, "job object assignment failed", countFailure = true)
            return WorkerStartResult.Rejected(WorkerProtocolError.TRANSPORT_ERROR, "job object assignment failed")
        }

        var committed = false
        synchronized(lock) {
            if (launchInProgress && launchToken == plan.launchId) {
                child = newChild
                jobObject = newJobObject
                activeLaunchId = plan.launchId
                currentOffer = plan.offer
                negotiatedLimits = plan.offer.limits
                codec = WorkerCodec(negotiatedLimits)
                lastAccepted = null
                state = WorkerState.HANDSHAKING
                handshakeDeadline = plan.startedAt + config.handshakeTimeoutMs
                heartbeatSent = 0L
                heartbeatAcked = 0L
                lastHeartbeatSentAt = clock.monoMs()
                lastInferenceAt = clock.monoMs()
                modelLoaded = false
                loadPending = false
                pendingLoadGeneration = 0L
                unloadPending = false
                pendingUnloadGeneration = 0L
                pendingCancelAcks.clear()
                pendingRetryAfterStop = false
                launches++
                lastError = null
                activeJobs.clear()
                jobDeadlines.clear()
                jobAbsoluteDeadlines.clear()
                slotOwners.clear()
                outboundQueue.clear()
                launchInProgress = false
                logLocked("launched worker pid=${newChild.pid} role=${role.wire} limits=$negotiatedLimits")
                noteRecordLocked(clock.monoMs())
                committed = true
            }
        }
        if (!committed) {
            runCatching { newChild.terminateTree() }
            runCatching { newChild.close() }
            runCatching { newJobObject.close() }
            return WorkerStartResult.Rejected(WorkerProtocolError.INVALID_STATE, "worker launch superseded")
        }
        return WorkerStartResult.Started
    }

    private fun commitLaunchRejected(
        plan: LaunchPlan,
        error: WorkerProtocolError,
        message: String,
        countFailure: Boolean,
        validationFailure: Boolean = false,
    ) {
        synchronized(lock) {
            if (!launchInProgress || launchToken != plan.launchId) return
            launchInProgress = false
            lastError = sanitizeLog(message)
            if (countFailure) {
                failures++
                logLocked("failure: ${sanitizeLog(message)}")
                scheduleRetryOrCircuitLocked(clock.monoMs())
            } else {
                logLocked("launch rejected: $error")
                noteRecordLocked(clock.monoMs())
            }
            if (validationFailure) lastError = sanitizeLog(message)
        }
    }

    fun onTick(now: Long = clock.monoMs()) {
        var plan: LaunchPlan? = null
        var retryContext = false
        synchronized(lock) {
            if (suspended) return
            if (launchInProgress) {
                if (now >= launchDeadline) {
                    launchInProgress = false
                    launchToken++
                    recordRejectionLocked(WorkerProtocolError.HANDSHAKE_TIMEOUT)
                    failures++
                    lastError = "worker launch timed out"
                    logLocked("failure: worker launch timed out")
                    scheduleRetryOrCircuitLocked(now)
                }
                // A blocked launch must not prevent watchdog ticks or shutdown; do not start another
                // launch while the cancelled launcher has not returned yet only if it is still active.
                if (launchInProgress) return
            }
            when (state) {
                WorkerState.HANDSHAKING -> {
                    if (now >= handshakeDeadline) {
                        recordRejectionLocked(WorkerProtocolError.HANDSHAKE_TIMEOUT)
                        beginFailureLocked(now, "handshake timeout")
                    }
                }
                WorkerState.STOPPING -> {
                    if (now >= stopDeadline) {
                        forceStopLocked(now)
                    }
                }
                WorkerState.RETRY_WAIT -> {
                    if (now >= retryAt && !launchInProgress) {
                        plan = prepareLaunchLocked(now, fromRetry = true)
                        retryContext = true
                    }
                }
                WorkerState.CIRCUIT_OPEN -> {
                    if (now >= circuitOpenUntil && !launchInProgress) {
                        circuitOpen = false
                        automaticRetries = 0
                        retryAt = 0L
                        state = WorkerState.STOPPED
                        plan = prepareLaunchLocked(now, fromRetry = true)
                        retryContext = true
                    }
                }
                WorkerState.READY, WorkerState.IDLE_UNLOADED -> {
                    val expired = activeJobs.values.firstOrNull { job ->
                        val soft = jobDeadlines[job.requestId] ?: job.spec.deadlineMonoMs
                        val hard = jobAbsoluteDeadlines[job.requestId] ?: Long.MAX_VALUE
                        now > soft || now > hard
                    }
                    if (expired != null) {
                        recordRejectionLocked(WorkerProtocolError.JOB_DEADLINE_EXPIRED)
                        beginFailureLocked(now, "job progress deadline expired for request ${expired.requestId}")
                    } else {
                        processHeartbeatTickLocked(now)
                        if (state == WorkerState.READY || state == WorkerState.IDLE_UNLOADED) {
                            if (activeJobs.isEmpty() && modelLoaded && !unloadPending &&
                                state == WorkerState.READY && now - lastInferenceAt >= config.idleUnloadMs
                            ) {
                                pendingUnloadGeneration = 0L
                                unloadPending = true
                                if (!sendControlLocked(WorkerControl.UnloadModel(0L))) {
                                    unloadPending = false
                                } else {
                                    logLocked("inference model unload requested after ${config.idleUnloadMs}ms idle")
                                }
                            }
                        }
                    }
                }
                WorkerState.STOPPED -> Unit
            }
        }
        if (plan != null) {
            val result = performLaunch(plan!!)
            if (retryContext && result is WorkerStartResult.Rejected && result.error == WorkerProtocolError.EXECUTABLE_INVALID) {
                synchronized(lock) {
                    failures++
                    openCircuitLocked(now, if (state == WorkerState.CIRCUIT_OPEN) "executable rejected after cooldown" else "executable rejected during retry")
                }
            }
        }
        executePendingActions()
        drainOutbound()
    }

    private fun processHeartbeatTickLocked(now: Long) {
        if (now - lastHeartbeatSentAt < config.heartbeatIntervalMs) return
        var scheduled = lastHeartbeatSentAt + config.heartbeatIntervalMs
        var guard = 0
        while (scheduled <= now && guard++ < 1024) {
            val missed = heartbeatSent - heartbeatAcked
            if (missed >= config.missedHeartbeatLimit.toLong()) {
                recordRejectionLocked(WorkerProtocolError.HEARTBEAT_TIMEOUT)
                beginFailureLocked(now, "heartbeat timeout: $missed missed replies")
                return
            }
            heartbeatSent++
            if (!sendControlLocked(WorkerControl.Heartbeat(heartbeatSent))) return
            lastHeartbeatSentAt = scheduled
            scheduled += config.heartbeatIntervalMs
        }
    }

    fun onSystemSuspend(now: Long = clock.monoMs()) {
        synchronized(lock) {
            if (suspended) return
            suspended = true
            suspendStartedAt = now
            logLocked("system suspend; watchdog timers paused")
        }
    }

    fun onSystemResume(now: Long = clock.monoMs()) {
        synchronized(lock) {
            if (!suspended) return
            suspended = false
            val delta = (now - suspendStartedAt).coerceAtLeast(0L)
            if (delta > 0L) {
                if (state == WorkerState.HANDSHAKING) handshakeDeadline += delta
                if (launchInProgress) launchDeadline += delta
                if (state == WorkerState.STOPPING) stopDeadline += delta
                if (state == WorkerState.RETRY_WAIT) retryAt += delta
                if (state == WorkerState.CIRCUIT_OPEN) circuitOpenUntil += delta
                lastHeartbeatSentAt += delta
                lastInferenceAt += delta
                for (jobId in activeJobs.keys) {
                    val deadline = jobDeadlines[jobId]
                    if (deadline != null) jobDeadlines[jobId] = deadline + delta
                    val absolute = jobAbsoluteDeadlines[jobId]
                    if (absolute != null) jobAbsoluteDeadlines[jobId] = absolute + delta
                }
            }
            val c = child
            if (c != null && state != WorkerState.STOPPED) {
                if (!safeAlive(c)) {
                    beginFailureLocked(now, "worker exited during system sleep")
                } else if (state == WorkerState.READY || state == WorkerState.IDLE_UNLOADED) {
                    heartbeatSent++
                    lastHeartbeatSentAt = now
                    sendControlLocked(WorkerControl.Heartbeat(heartbeatSent))
                }
            }
            if (!suspended) logLocked("system resume; watchdog timers revalidated")
            if (delta > 0L) noteRecordLocked(now)
        }
        executePendingActions()
        drainOutbound()
    }

    fun submitInference(spec: WorkerJobSpec): WorkerSubmitResult {
        var submitted: WorkerSubmitResult? = null
        var failure: WorkerSubmitResult.Rejected? = null
        synchronized(lock) {
            val now = clock.monoMs()
            if (state != WorkerState.READY && state != WorkerState.IDLE_UNLOADED) {
                val error = if (circuitOpen || state == WorkerState.CIRCUIT_OPEN) {
                    WorkerProtocolError.CIRCUIT_OPEN
                } else {
                    WorkerProtocolError.INVALID_STATE
                }
                failure = WorkerSubmitResult.Rejected(error, "worker is not ready (state=$state)")
                return@synchronized
            }
            if (!SESSION_ID.matches(spec.sessionId)) {
                failure = WorkerSubmitResult.Rejected(WorkerProtocolError.INVALID_FIELD, "invalid session id")
                return@synchronized
            }
            if (spec.trackEpoch < 0 || spec.generation < 0 || spec.sampleStart < 0 || spec.sampleCount !in 1..1_000_000) {
                failure = WorkerSubmitResult.Rejected(WorkerProtocolError.INVALID_FIELD, "invalid job parameters")
                return@synchronized
            }
            if (spec.deadlineMonoMs < now) {
                failure = WorkerSubmitResult.Rejected(WorkerProtocolError.JOB_DEADLINE_EXPIRED, "job deadline already expired")
                return@synchronized
            }
            if (spec.artifactSha256 != expectation.artifact.sha256) {
                failure = WorkerSubmitResult.Rejected(WorkerProtocolError.ARTIFACT_MISMATCH, "job artifact does not match negotiated artifact")
                return@synchronized
            }
            val bytes = tensorByteCount(spec.expectedDims) ?: 0L
            if (bytes <= 0L) {
                failure = WorkerSubmitResult.Rejected(WorkerProtocolError.DIMENSION_MISMATCH, "invalid tensor dimensions")
                return@synchronized
            }
            if (bytes > negotiatedLimits.maxTensorBytes.toLong()) {
                failure = WorkerSubmitResult.Rejected(WorkerProtocolError.ROLE_LIMIT, "tensor exceeds role/negotiated limit")
                return@synchronized
            }
            val maxConcurrent = minOf(negotiatedLimits.maxSlots, negotiatedLimits.maxQueueDepth)
            if (activeJobs.size >= maxConcurrent) {
                failure = WorkerSubmitResult.Rejected(WorkerProtocolError.QUEUE_FULL, "worker queue/slot limit reached")
                return@synchronized
            }
            val requestId = nextRequestId
            val submit = WorkerControl.SubmitJob(
                requestId = requestId,
                sessionId = spec.sessionId,
                trackEpoch = spec.trackEpoch,
                generation = spec.generation,
                deadlineMonoMs = spec.deadlineMonoMs,
                sampleStart = spec.sampleStart,
                sampleCount = spec.sampleCount,
                expectedDims = spec.expectedDims,
                artifactSha256 = spec.artifactSha256,
            )
            val needLoad = !modelLoaded && !loadPending
            val load = if (needLoad) WorkerControl.LoadModel(expectation.artifact.sha256, spec.generation) else null
            try {
                codec.encodeFrame(WorkerFrame.Control(submit))
                if (load != null) codec.encodeFrame(WorkerFrame.Control(load))
            } catch (e: WorkerProtocolException) {
                recordRejectionLocked(e.error)
                failure = WorkerSubmitResult.Rejected(e.error, e.message ?: "frame rejected")
                return@synchronized
            }
            nextRequestId++
            if (state == WorkerState.IDLE_UNLOADED) state = WorkerState.READY
            val job = JobRecord(requestId, spec)
            activeJobs[requestId] = job
            jobDeadlines[requestId] = spec.deadlineMonoMs
            jobAbsoluteDeadlines[requestId] = saturatingAdd(now, config.maxJobDurationMs)
            lastInferenceAt = now
            if (load != null) {
                loadPending = true
                pendingLoadGeneration = spec.generation
                sendControlLocked(load)
            }
            sendControlLocked(submit)
            noteRecordLocked(now)
            submitted = WorkerSubmitResult.Submitted(requestId, WorkerJobHandle(requestId, this))
        }
        executePendingActions()
        drainOutbound()
        return submitted ?: failure ?: WorkerSubmitResult.Rejected(WorkerProtocolError.INVALID_STATE, "submission rejected")
    }

    /** Publishes a shared-memory input slot descriptor for an active job; host starts as slot owner. */
    fun publishInputTensor(descriptor: WorkerSlotDescriptor): Boolean {
        var accepted = false
        synchronized(lock) {
            if (state != WorkerState.READY && state != WorkerState.IDLE_UNLOADED) return@synchronized
            val job = activeJobs[descriptor.requestId] ?: return@synchronized
            if (descriptor.kind != WorkerSlotKind.INPUT) return@synchronized
            if (descriptor.epoch != job.spec.trackEpoch || descriptor.generation != job.spec.generation) return@synchronized
            if (descriptor.validate(negotiatedLimits) != null) return@synchronized
            accepted = sendControlLocked(WorkerControl.InputTensor(descriptor))
        }
        executePendingActions()
        drainOutbound()
        return accepted
    }

    fun cancelJob(requestId: Long, reason: String = "cancelled"): Boolean {
        var result = false
        synchronized(lock) {
            val job = activeJobs[requestId] ?: return false
            val now = clock.monoMs()
            val safeReason = sanitizeLog(reason).take(120).ifEmpty { "cancelled" }
            if (state == WorkerState.READY || state == WorkerState.IDLE_UNLOADED) {
                val sent = sendControlLocked(WorkerControl.CancelJob(requestId, job.spec.sessionId, safeReason))
                if (!sent && activeJobs[requestId] == null) {
                    result = true
                } else {
                    pendingCancelAcks[requestId] = job.spec.generation
                }
            }
            if (activeJobs[requestId] != null) {
                val slot = job.slot
                storeOutcomeLocked(WorkerJobOutcome(requestId, WorkerJobState.CANCELLED, slot, null, "cancelled: $safeReason"))
                activeJobs.remove(requestId)
                jobDeadlines.remove(requestId)
                jobAbsoluteDeadlines.remove(requestId)
                slot?.let { if (slotOwners[it] == requestId) slotOwners.remove(it) }
                logLocked("cancelled job $requestId")
                noteRecordLocked(now)
            }
            result = true
        }
        executePendingActions()
        drainOutbound()
        return result
    }

    fun shutdown(now: Long = clock.monoMs()) {
        synchronized(lock) {
            pendingRetryAfterStop = false
            if (launchInProgress) {
                launchInProgress = false
                launchToken++
            }
            if (state == WorkerState.STOPPED) {
                failOrCancelJobsLocked(WorkerJobState.CANCELLED, "worker shutdown")
                closeResourcesLocked()
            } else {
                failOrCancelJobsLocked(WorkerJobState.CANCELLED, "worker shutdown")
                if (state == WorkerState.HANDSHAKING || state == WorkerState.READY || state == WorkerState.IDLE_UNLOADED) {
                    val c = child
                    if (c != null && safeAlive(c)) {
                        state = WorkerState.STOPPING
                        stopDeadline = now + config.gracefulStopMs
                        pendingActions.addLast(WorkerAction.RequestStop(c))
                        logLocked("shutdown requested; graceful stop started")
                        noteRecordLocked(now)
                    } else {
                        closeResourcesLocked()
                        state = WorkerState.STOPPED
                        noteRecordLocked(now)
                    }
                } else {
                    circuitOpen = false
                    retryAt = 0L
                    launchInProgress = false
                    launchToken++
                    state = WorkerState.STOPPED
                    closeResourcesLocked()
                    noteRecordLocked(now)
                }
            }
        }
        executePendingActions()
        drainOutbound()
    }

    fun close() {
        shutdown()
    }

    private fun onFrameFromWorker(launchId: Long, bytes: ByteArray) {
        synchronized(lock) {
            if (launchId != activeLaunchId) return
            if (state == WorkerState.STOPPED || state == WorkerState.STOPPING) return
            val now = clock.monoMs()
            val frame = try {
                codec.decodeFrame(bytes)
            } catch (e: WorkerProtocolException) {
                recordRejectionLocked(e.error)
                beginFailureLocked(now, "protocol error: ${e.error}")
                return@synchronized
            } catch (_: Throwable) {
                recordRejectionLocked(WorkerProtocolError.MALFORMED)
                beginFailureLocked(now, "protocol error")
                return@synchronized
            }
            when (frame) {
                is WorkerFrame.Control -> handleControlLocked(now, frame.control)
                is WorkerFrame.Tensor -> handleTensorLocked(now, frame.tensor)
            }
        }
        executePendingActions()
        drainOutbound()
    }

    private fun handleControlLocked(now: Long, control: WorkerControl) {
        if (state == WorkerState.HANDSHAKING) {
            if (control is WorkerControl.HandshakeHello) {
                val offer = currentOffer
                if (offer == null) {
                    beginFailureLocked(now, "no handshake offer")
                    return
                }
                when (val result = WorkerNegotiator.negotiate(offer, control.hello)) {
                    is WorkerNegotiationResult.Rejected -> {
                        recordRejectionLocked(result.error)
                        beginFailureLocked(now, "handshake rejected: ${result.error}")
                    }
                    is WorkerNegotiationResult.Accepted -> {
                        negotiatedLimits = result.limits
                        codec = WorkerCodec(result.limits)
                        lastAccepted = result.accepted
                        state = WorkerState.READY
                        handshakeDeadline = 0L
                        heartbeatSent = 0L
                        heartbeatAcked = 0L
                        lastHeartbeatSentAt = now
                        lastInferenceAt = now
                        modelLoaded = false
                        loadPending = false
                        unloadPending = false
                        pendingCancelAcks.clear()
                        logLocked("handshake accepted minor=${result.chosenMinor}")
                        sendControlLocked(WorkerControl.HandshakeAccepted(result.accepted))
                        noteRecordLocked(now)
                    }
                }
            } else {
                recordRejectionLocked(WorkerProtocolError.MALFORMED)
                beginFailureLocked(now, "expected hello during handshake")
            }
            return
        }
        if (state != WorkerState.READY && state != WorkerState.IDLE_UNLOADED) return
        when (control) {
            is WorkerControl.HandshakeHello, is WorkerControl.HandshakeAccepted,
            is WorkerControl.SubmitJob, is WorkerControl.LoadModel, is WorkerControl.UnloadModel,
            is WorkerControl.InputTensor -> {
                recordRejectionLocked(WorkerProtocolError.MALFORMED)
                beginFailureLocked(now, "unexpected control frame from worker")
            }
            is WorkerControl.HeartbeatAck -> {
                if (control.seq in 1..heartbeatSent) {
                    if (control.seq > heartbeatAcked) heartbeatAcked = control.seq
                } else if (control.seq > heartbeatSent) {
                    recordRejectionLocked(WorkerProtocolError.STALE_OUTPUT)
                }
            }
            is WorkerControl.Heartbeat -> {
                // Worker-initiated heartbeats are not part of this protocol minor.
                recordRejectionLocked(WorkerProtocolError.MALFORMED)
            }
            is WorkerControl.JobAccepted -> handleJobAcceptedLocked(control)
            is WorkerControl.JobProgress -> handleJobProgressLocked(now, control)
            is WorkerControl.JobResult -> handleJobResultLocked(now, control)
            is WorkerControl.CancelJob -> {
                recordRejectionLocked(WorkerProtocolError.MALFORMED)
            }
            is WorkerControl.CancelAck -> {
                val expected = pendingCancelAcks[control.requestId]
                if (expected != null && expected == control.generation) {
                    pendingCancelAcks.remove(control.requestId)
                } else {
                    recordRejectionLocked(WorkerProtocolError.STALE_OUTPUT)
                }
            }
            is WorkerControl.ModelLoadedAck -> {
                if (loadPending && control.artifactSha256 == expectation.artifact.sha256 &&
                    control.generation == pendingLoadGeneration
                ) {
                    loadPending = false
                    modelLoaded = true
                    noteRecordLocked(now)
                } else {
                    recordRejectionLocked(WorkerProtocolError.STALE_OUTPUT)
                }
            }
            is WorkerControl.ModelUnloadedAck -> {
                if (unloadPending && control.generation == pendingUnloadGeneration) {
                    unloadPending = false
                    modelLoaded = false
                    if (activeJobs.isEmpty() && state == WorkerState.READY) state = WorkerState.IDLE_UNLOADED
                    noteRecordLocked(now)
                } else {
                    recordRejectionLocked(WorkerProtocolError.STALE_OUTPUT)
                }
            }
            is WorkerControl.SlotAck -> {
                val job = activeJobs[control.requestId]
                if (job == null) {
                    recordRejectionLocked(WorkerProtocolError.JOB_UNKNOWN)
                } else if (control.generation != job.spec.generation || control.slot !in 0 until negotiatedLimits.maxSlots) {
                    recordRejectionLocked(WorkerProtocolError.STALE_OUTPUT)
                }
            }
            is WorkerControl.Error -> {
                if (control.requestId != null) {
                    val job = activeJobs[control.requestId]
                    if (job != null) {
                        failJobLocked(job, "worker error: ${sanitizeLog(control.code)}", now)
                    } else {
                        recordRejectionLocked(WorkerProtocolError.JOB_UNKNOWN)
                    }
                } else {
                    beginFailureLocked(now, "worker fatal error: ${sanitizeLog(control.code)}")
                }
            }
        }
    }

    private fun handleJobAcceptedLocked(control: WorkerControl.JobAccepted) {
        val job = activeJobs[control.requestId]
        if (job == null) {
            recordRejectionLocked(WorkerProtocolError.JOB_UNKNOWN)
            return
        }
        val now = clock.monoMs()
        if (control.generation != job.spec.generation) {
            recordRejectionLocked(WorkerProtocolError.STALE_OUTPUT)
            failJobLocked(job, "stale jobAccepted generation", now)
            return
        }
        val existing = slotOwners[control.slot]
        if (existing != null && existing != job.requestId) {
            recordRejectionLocked(WorkerProtocolError.SLOT_OUT_OF_RANGE)
            failJobLocked(job, "slot ${control.slot} already owned", now)
            return
        }
        if (job.slot != null && job.slot != control.slot) {
            recordRejectionLocked(WorkerProtocolError.SLOT_OUT_OF_RANGE)
            failJobLocked(job, "job accepted on a different slot", now)
            return
        }
        job.slot = control.slot
        slotOwners[control.slot] = job.requestId
    }

    private fun handleJobProgressLocked(now: Long, control: WorkerControl.JobProgress) {
        val job = activeJobs[control.requestId]
        if (job == null) {
            recordRejectionLocked(WorkerProtocolError.JOB_UNKNOWN)
            return
        }
        if (control.epoch != job.spec.trackEpoch || control.generation != job.spec.generation ||
            control.slot != job.slot
        ) {
            recordRejectionLocked(WorkerProtocolError.STALE_OUTPUT)
            failJobLocked(job, "stale jobProgress", now)
            return
        }
        val current = jobDeadlines[control.requestId] ?: job.spec.deadlineMonoMs
        val hard = jobAbsoluteDeadlines[control.requestId] ?: Long.MAX_VALUE
        // Progress may move the soft deadline forward only up to the host-controlled absolute cap.
        val bounded = minOf(control.deadlineMonoMs, hard)
        if (bounded > current) jobDeadlines[control.requestId] = bounded
    }

    private fun handleJobResultLocked(now: Long, control: WorkerControl.JobResult) {
        val job = activeJobs[control.requestId]
        if (job == null) {
            recordRejectionLocked(WorkerProtocolError.JOB_UNKNOWN)
            return
        }
        if (control.epoch != job.spec.trackEpoch || control.generation != job.spec.generation ||
            control.slot != job.slot
        ) {
            recordRejectionLocked(WorkerProtocolError.STALE_OUTPUT)
            failJobLocked(job, "stale jobResult", now)
            return
        }
        if (control.dims != job.spec.expectedDims) {
            recordRejectionLocked(WorkerProtocolError.DIMENSION_MISMATCH)
            failJobLocked(job, "jobResult dims mismatch", now)
            return
        }
        if (job.resultSequence != null) {
            recordRejectionLocked(WorkerProtocolError.STALE_OUTPUT)
            failJobLocked(job, "duplicate jobResult", now)
            return
        }
        job.resultSequence = control.sequence
    }

    private fun handleTensorLocked(now: Long, tensor: WorkerTensorFrame) {
        if (state != WorkerState.READY && state != WorkerState.IDLE_UNLOADED) {
            recordRejectionLocked(WorkerProtocolError.INVALID_STATE)
            beginFailureLocked(now, "tensor frame outside ready state")
            return
        }
        val job = activeJobs[tensor.requestId]
        if (job == null) {
            recordRejectionLocked(WorkerProtocolError.JOB_UNKNOWN)
            return
        }
        if (job.slot == null || tensor.slot != job.slot) {
            recordRejectionLocked(WorkerProtocolError.SLOT_OUT_OF_RANGE)
            failJobLocked(job, "tensor slot mismatch", now)
            return
        }
        if (tensor.epoch != job.spec.trackEpoch || tensor.generation != job.spec.generation) {
            recordRejectionLocked(WorkerProtocolError.STALE_OUTPUT)
            failJobLocked(job, "stale tensor epoch/generation", now)
            return
        }
        val sequence = job.resultSequence
        if (sequence == null || tensor.sequence != sequence) {
            recordRejectionLocked(WorkerProtocolError.STALE_OUTPUT)
            failJobLocked(job, "stale tensor sequence", now)
            return
        }
        if (tensor.dims != job.spec.expectedDims) {
            recordRejectionLocked(WorkerProtocolError.DIMENSION_MISMATCH)
            failJobLocked(job, "tensor dimensions mismatch", now)
            return
        }
        val expectedBytes = tensorByteCount(job.spec.expectedDims)
        if (expectedBytes == null || tensor.data.size.toLong() != expectedBytes) {
            recordRejectionLocked(WorkerProtocolError.DIMENSION_MISMATCH)
            failJobLocked(job, "tensor byte size mismatch", now)
            return
        }
        val slot = job.slot
        storeOutcomeLocked(WorkerJobOutcome(job.requestId, WorkerJobState.COMPLETED, slot, tensor, null))
        activeJobs.remove(job.requestId)
        jobDeadlines.remove(job.requestId)
        jobAbsoluteDeadlines.remove(job.requestId)
        slot?.let { if (slotOwners[it] == job.requestId) slotOwners.remove(it) }
        lastInferenceAt = now
        logLocked("job ${job.requestId} completed")
        noteRecordLocked(now)
    }

    private fun failJobLocked(job: JobRecord, reason: String, now: Long) {
        val slot = job.slot
        storeOutcomeLocked(WorkerJobOutcome(job.requestId, WorkerJobState.FAILED, slot, null, sanitizeLog(reason)))
        activeJobs.remove(job.requestId)
        jobDeadlines.remove(job.requestId)
        jobAbsoluteDeadlines.remove(job.requestId)
        slot?.let { if (slotOwners[it] == job.requestId) slotOwners.remove(it) }
        logLocked("job ${job.requestId} failed: ${sanitizeLog(reason)}")
        noteRecordLocked(now)
    }

    private fun failOrCancelJobsLocked(state: WorkerJobState, reason: String) {
        val snapshot = activeJobs.values.toList()
        for (job in snapshot) {
            val slot = job.slot
            storeOutcomeLocked(WorkerJobOutcome(job.requestId, state, slot, null, sanitizeLog(reason)))
        }
        activeJobs.clear()
        jobDeadlines.clear()
        jobAbsoluteDeadlines.clear()
        slotOwners.clear()
        pendingCancelAcks.clear()
    }

    private fun storeOutcomeLocked(outcome: WorkerJobOutcome) {
        val incoming = outcome.tensor
        val tooLarge = incoming != null && incoming.data.size.toLong() > config.maxRetainedTensorBytes
        val lightweight = outcome.copy(tensor = null, tensorEvicted = tooLarge)
        terminalOutcomes[outcome.requestId] = lightweight
        while (terminalOutcomes.size > MAX_TERMINAL_OUTCOMES) {
            val oldest = terminalOutcomes.keys.first()
            terminalOutcomes.remove(oldest)
            retainedTensors.remove(oldest)?.let { retainedTensorBytes -= it.data.size.toLong() }
        }
        val tensor = incoming ?: return
        if (tooLarge) return
        retainedTensors[outcome.requestId]?.let { old ->
            retainedTensorBytes -= old.data.size.toLong()
        }
        retainedTensors[outcome.requestId] = tensor
        retainedTensorBytes += tensor.data.size.toLong()
        while (retainedTensorBytes > config.maxRetainedTensorBytes) {
            val evictedId = retainedTensors.keys.firstOrNull() ?: break
            val evicted = retainedTensors.remove(evictedId)
            if (evicted != null) retainedTensorBytes -= evicted.data.size.toLong()
            val existing = terminalOutcomes[evictedId]
            if (existing != null) terminalOutcomes[evictedId] = existing.copy(tensor = null, tensorEvicted = true)
        }
    }

    private fun onWorkerExit(launchId: Long, exitCode: Int?) {
        synchronized(lock) {
            if (launchId != activeLaunchId) return
            val now = clock.monoMs()
            if (state == WorkerState.STOPPING) {
                finishStopLocked(now)
                return@synchronized
            }
            if (state == WorkerState.HANDSHAKING || state == WorkerState.READY || state == WorkerState.IDLE_UNLOADED) {
                beginFailureLocked(now, "worker exited (code=${exitCode ?: "unknown"})")
            }
        }
        executePendingActions()
        drainOutbound()
    }

    private fun beginFailureLocked(now: Long, reason: String) {
        if (state == WorkerState.STOPPED || state == WorkerState.STOPPING) return
        failures++
        lastError = sanitizeLog(reason)
        logLocked("failure: ${sanitizeLog(reason)}")
        // Invalidate runtime acceptance/model evidence as soon as the worker is failed/exiting.
        lastAccepted = null
        modelLoaded = false
        loadPending = false
        unloadPending = false
        pendingLoadGeneration = 0L
        pendingUnloadGeneration = 0L
        pendingCancelAcks.clear()
        failOrCancelJobsLocked(WorkerJobState.FAILED, reason)
        val c = child
        if (c != null && safeAlive(c)) {
            pendingRetryAfterStop = true
            state = WorkerState.STOPPING
            stopDeadline = now + config.gracefulStopMs
            pendingActions.addLast(WorkerAction.RequestStop(c))
            logLocked("graceful stop requested")
            noteRecordLocked(now)
        } else {
            closeResourcesLocked()
            state = WorkerState.STOPPED
            pendingRetryAfterStop = false
            scheduleRetryOrCircuitLocked(now)
        }
    }

    private fun forceStopLocked(now: Long) {
        val c = child
        val j = jobObject
        if (c != null && safeAlive(c)) {
            pendingActions.addLast(WorkerAction.TerminateChild(c))
            logLocked("graceful stop deadline expired; child tree terminated")
        }
        if (j != null) pendingActions.addLast(WorkerAction.TerminateJob(j))
        finishStopLocked(now)
    }

    private fun finishStopLocked(now: Long) {
        closeResourcesLocked()
        val retry = pendingRetryAfterStop
        pendingRetryAfterStop = false
        state = WorkerState.STOPPED
        if (retry) scheduleRetryOrCircuitLocked(now) else noteRecordLocked(now)
    }

    private fun closeResourcesLocked() {
        activeLaunchId = 0L
        val c = child
        val j = jobObject
        child = null
        jobObject = null
        currentOffer = null
        lastAccepted = null
        modelLoaded = false
        loadPending = false
        unloadPending = false
        pendingLoadGeneration = 0L
        pendingUnloadGeneration = 0L
        pendingCancelAcks.clear()
        outboundQueue.clear()
        if (c != null) pendingActions.addLast(WorkerAction.CloseChild(c))
        if (j != null) pendingActions.addLast(WorkerAction.CloseJob(j))
    }

    private fun scheduleRetryOrCircuitLocked(now: Long) {
        if (automaticRetries < config.maxAutomaticRetries) {
            automaticRetries++
            retries++
            val jitter = jitterMs(automaticRetries, config.retryBaseDelayMs).coerceAtLeast(0L)
            retryAt = now + jitter
            state = WorkerState.RETRY_WAIT
            logLocked("automatic retry $automaticRetries scheduled in ${jitter}ms")
        } else {
            openCircuitLocked(now, "automatic retries exhausted")
        }
        noteRecordLocked(now)
    }

    private fun openCircuitLocked(now: Long, reason: String) {
        circuitOpen = true
        circuitOpenUntil = now + config.circuitCooldownMs
        state = WorkerState.CIRCUIT_OPEN
        lastError = sanitizeLog(reason)
        logLocked("circuit opened: ${sanitizeLog(reason)}")
        noteRecordLocked(now)
    }

    private fun sendControlLocked(control: WorkerControl): Boolean {
        child ?: return false
        val encoded = try {
            codec.encodeFrame(WorkerFrame.Control(control))
        } catch (e: WorkerProtocolException) {
            recordRejectionLocked(e.error)
            beginFailureLocked(clock.monoMs(), "send rejected: ${e.error}")
            return false
        } catch (_: Throwable) {
            beginFailureLocked(clock.monoMs(), "send encode failed")
            return false
        }
        if (outboundQueue.size >= config.maxOutboundFrames) {
            recordRejectionLocked(WorkerProtocolError.TRANSPORT_ERROR)
            beginFailureLocked(clock.monoMs(), "outbound transport queue full")
            return false
        }
        outboundQueue.addLast(QueuedFrame(activeLaunchId, encoded))
        return true
    }

    /** Drains bounded outbound frames outside the state monitor; one blocked writer never blocks ticks. */
    private fun drainOutbound() {
        while (true) {
            val item = synchronized(lock) {
                if (drainingOutbound) return
                val next = outboundQueue.removeFirstOrNull() ?: return
                drainingOutbound = true
                next
            }
            val target = synchronized(lock) {
                if (activeLaunchId == item.launchId) child else null
            }
            var failure: Throwable? = null
            if (target != null) {
                try {
                    target.send(item.bytes)
                } catch (t: Throwable) {
                    failure = t
                }
            }
            synchronized(lock) {
                drainingOutbound = false
            }
            if (failure != null) {
                synchronized(lock) {
                    outboundQueue.clear()
                    if (activeLaunchId == item.launchId && state != WorkerState.STOPPED) {
                        beginFailureLocked(clock.monoMs(), "pipe write failed")
                    }
                }
                executePendingActions()
                return
            }
        }
    }

    private fun executePendingActions() {
        while (true) {
            val action = synchronized(lock) {
                if (actionDraining) return
                val next = pendingActions.removeFirstOrNull() ?: return
                actionDraining = true
                next
            }
            try {
                when (action) {
                    is WorkerAction.RequestStop -> runCatching { action.child.requestGracefulStop() }
                    is WorkerAction.TerminateChild -> runCatching { action.child.terminateTree() }
                    is WorkerAction.TerminateJob -> runCatching { action.job.terminate() }
                    is WorkerAction.CloseChild -> runCatching { action.child.close() }
                    is WorkerAction.CloseJob -> runCatching { action.job.close() }
                }
            } finally {
                synchronized(lock) { actionDraining = false }
            }
        }
    }

    private fun safeAlive(c: WorkerProcessChild): Boolean = try {
        c.isAlive()
    } catch (_: Throwable) {
        false
    }

    private fun saturatingAdd(a: Long, b: Long): Long =
        if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

    private fun recordRejectionLocked(error: WorkerProtocolError) {
        if (rejectionCodes.size >= 64) rejectionCodes.removeAt(0)
        rejectionCodes.add(error)
    }

    private fun sanitizeLog(message: String): String {
        val cleaned = message.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ')
        return if (cleaned.length > 200) cleaned.take(200) else cleaned
    }

    private fun logLocked(message: String) {
        if (logs.size >= 64) logs.removeAt(0)
        logs.add(sanitizeLog(message))
    }

    private fun noteRecordLocked(now: Long) {
        val record = WorkerRecord(
            role = role,
            pid = child?.pid,
            state = state,
            launches = launches,
            failures = failures,
            retries = retries,
            circuitOpen = circuitOpen || state == WorkerState.CIRCUIT_OPEN,
            lastError = lastError,
            updatedMonoMs = now,
        )
        if (records.size >= 64) records.removeAt(0)
        records.add(record)
    }

    companion object {
        private val SESSION_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")
        private const val MAX_NONCE_HISTORY = 256
        private const val MAX_TERMINAL_OUTCOMES = 1024
    }
}
