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
        val expected = request.expectedSha256
        if (expected != null) {
            if (!HEX64.matches(expected)) {
                return WorkerLaunchValidation(false, WorkerProtocolError.EXECUTABLE_INVALID, "expected executable hash is malformed")
            }
            if (!Sha256.constantTimeEqualsHex(actualHash, expected)) {
                return WorkerLaunchValidation(false, WorkerProtocolError.EXECUTABLE_INVALID, "worker executable hash mismatch")
            }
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
    }
}

object WorkerRolePolicy {
    fun limitsFor(role: WorkerRole): WorkerLimits = when (role) {
        WorkerRole.FOCUS_SEPARATION -> WorkerLimits(
            maxControlFrameBytes = 64 * 1024,
            maxBinaryFrameBytes = 8 * 1024 * 1024,
            maxSlots = 2,
            maxTensorBytes = 4 * 1024 * 1024,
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
 * process/pipe/job-object I/O goes through injectable ports. No threads are spawned here, so tests
 * drive handshake/heartbeat/timeout/retry/circuit/suspend behavior without wall-clock sleeps.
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

    private var state: WorkerState = WorkerState.STOPPED
    private var child: WorkerProcessChild? = null
    private var jobObject: WorkerJobObject? = null
    private var activeLaunchId: Long = 0L
    private var launchCounter: Long = 0L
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
    private var nextRequestId: Long = 1L

    private val activeJobs = LinkedHashMap<Long, JobRecord>()
    private val slotOwners = HashMap<Int, Long>()
    private val outcomes = LinkedHashMap<Long, WorkerJobOutcome>()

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

    fun rejectionCodes(): List<WorkerProtocolError> = synchronized(lock) { rejectionCodes.toList() }

    fun lastRejection(): WorkerProtocolError? = synchronized(lock) { rejectionCodes.lastOrNull() }

    fun logLines(): List<String> = synchronized(lock) { logs.toList() }

    fun records(): List<WorkerRecord> = synchronized(lock) { records.toList() }

    fun jobOutcome(requestId: Long): WorkerJobOutcome? = synchronized(lock) { outcomes[requestId] }

    fun start(now: Long = clock.monoMs()): WorkerStartResult = synchronized(lock) {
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
        launchLocked(now)
    }

    /** Explicit retry closes the circuit (or skips cooldown) and launches immediately. */
    fun explicitRetry(now: Long = clock.monoMs()): WorkerStartResult = synchronized(lock) {
        if (state == WorkerState.STOPPING) {
            return WorkerStartResult.Rejected(WorkerProtocolError.INVALID_STATE, "worker is stopping")
        }
        if (state == WorkerState.READY || state == WorkerState.IDLE_UNLOADED || state == WorkerState.HANDSHAKING) {
            return WorkerStartResult.Started
        }
        circuitOpen = false
        circuitOpenUntil = 0L
        automaticRetries = 0
        retryAt = 0L
        state = WorkerState.STOPPED
        launchLocked(now)
    }

    private fun launchLocked(now: Long): WorkerStartResult {
        if (suspended) {
            return WorkerStartResult.Rejected(WorkerProtocolError.INVALID_STATE, "system is suspended")
        }
        val validation = WorkerExecutableVerifier.verify(launchRequest)
        if (!validation.ok || validation.canonicalPath == null) {
            val error = validation.error ?: WorkerProtocolError.EXECUTABLE_INVALID
            lastError = sanitizeLog(validation.message)
            logLocked("launch rejected: $error")
            noteRecordLocked(now)
            return WorkerStartResult.Rejected(error, validation.message)
        }
        val roleLimits = WorkerRolePolicy.limitsFor(role)
        val rawNonce = nonceSource().trim().ifEmpty { "nonce" }
        var nonce = rawNonce.take(100)
        var suffix = 1
        while (!usedNonces.add(nonce)) {
            nonce = rawNonce.take(90) + "-" + (++suffix)
            if (usedNonces.size > 512) usedNonces.remove(usedNonces.first())
        }
        val offer = WorkerRolePolicy.applyTo(expectation.copy(nonce = nonce), role)
        val jobObjectName = "xmusic-worker-${role.wire}"
        val newJobObject = try {
            jobObjectPort.createKillOnClose(jobObjectName)
        } catch (t: Throwable) {
            failures++
            lastError = "job object creation failed"
            logLocked("failure: job object creation failed")
            scheduleRetryOrCircuitLocked(now)
            return WorkerStartResult.Rejected(WorkerProtocolError.TRANSPORT_ERROR, "job object creation failed")
        }

        val launchId = ++launchCounter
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
            nonce = nonce,
            jobObjectName = jobObjectName,
        )
        val newChild = try {
            processPort.launch(spec, listener)
        } catch (t: Throwable) {
            runCatching { newJobObject.close() }
            failures++
            lastError = "worker launch failed"
            logLocked("failure: worker launch failed")
            scheduleRetryOrCircuitLocked(now)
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
            failures++
            lastError = "job object assignment failed"
            logLocked("failure: job object assignment failed")
            scheduleRetryOrCircuitLocked(now)
            return WorkerStartResult.Rejected(WorkerProtocolError.TRANSPORT_ERROR, "job object assignment failed")
        }

        child = newChild
        jobObject = newJobObject
        activeLaunchId = launchId
        currentOffer = offer
        negotiatedLimits = offer.limits
        codec = WorkerCodec(negotiatedLimits)
        lastAccepted = null
        state = WorkerState.HANDSHAKING
        handshakeDeadline = now + config.handshakeTimeoutMs
        heartbeatSent = 0L
        heartbeatAcked = 0L
        lastHeartbeatSentAt = now
        lastInferenceAt = now
        modelLoaded = false
        pendingRetryAfterStop = false
        launches++
        lastError = null
        activeJobs.clear()
        jobDeadlines.clear()
        slotOwners.clear()
        logLocked("launched worker pid=${newChild.pid} role=${role.wire} limits=$negotiatedLimits")
        noteRecordLocked(now)
        return WorkerStartResult.Started
    }

    fun onTick(now: Long = clock.monoMs()) {
        synchronized(lock) {
            if (suspended) return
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
                    if (now >= retryAt) {
                        when (val result = launchLocked(now)) {
                            is WorkerStartResult.Started -> Unit
                            is WorkerStartResult.Rejected -> {
                                if (result.error == WorkerProtocolError.EXECUTABLE_INVALID) {
                                    failures++
                                    openCircuitLocked(now, "executable rejected during retry")
                                }
                            }
                        }
                    }
                }
                WorkerState.CIRCUIT_OPEN -> {
                    if (now >= circuitOpenUntil) {
                        circuitOpen = false
                        automaticRetries = 0
                        retryAt = 0L
                        state = WorkerState.STOPPED
                        when (val result = launchLocked(now)) {
                            is WorkerStartResult.Started -> Unit
                            is WorkerStartResult.Rejected -> {
                                if (result.error == WorkerProtocolError.EXECUTABLE_INVALID) {
                                    failures++
                                    openCircuitLocked(now, "executable rejected after cooldown")
                                }
                            }
                        }
                    }
                }
                WorkerState.READY, WorkerState.IDLE_UNLOADED -> {
                    val expired = activeJobs.values.firstOrNull { job ->
                        now > (jobDeadlines[job.requestId] ?: job.spec.deadlineMonoMs)
                    }
                    if (expired != null) {
                        recordRejectionLocked(WorkerProtocolError.JOB_DEADLINE_EXPIRED)
                        beginFailureLocked(now, "job progress deadline expired for request ${expired.requestId}")
                        return
                    }
                    processHeartbeatTickLocked(now)
                    if (state != WorkerState.READY && state != WorkerState.IDLE_UNLOADED) return
                    if (activeJobs.isEmpty() && modelLoaded && state == WorkerState.READY &&
                        now - lastInferenceAt >= config.idleUnloadMs
                    ) {
                        val sent = sendControlLocked(WorkerControl.UnloadModel(0L))
                        if (sent) {
                            modelLoaded = false
                            state = WorkerState.IDLE_UNLOADED
                            logLocked("inference model unloaded after ${config.idleUnloadMs}ms idle")
                            noteRecordLocked(now)
                        }
                    }
                }
                WorkerState.STOPPED -> Unit
            }
        }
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
                if (state == WorkerState.STOPPING) stopDeadline += delta
                if (state == WorkerState.RETRY_WAIT) retryAt += delta
                if (state == WorkerState.CIRCUIT_OPEN) circuitOpenUntil += delta
                lastHeartbeatSentAt += delta
                lastInferenceAt += delta
                for (jobId in activeJobs.keys) {
                    val deadline = jobDeadlines[jobId]
                    if (deadline != null) jobDeadlines[jobId] = deadline + delta
                }
            }
            val c = child
            if (c != null && state != WorkerState.STOPPED) {
                if (!safeAlive(c)) {
                    beginFailureLocked(now, "worker exited during system sleep")
                    return
                }
                if (state == WorkerState.READY || state == WorkerState.IDLE_UNLOADED) {
                    heartbeatSent++
                    lastHeartbeatSentAt = now
                    if (!sendControlLocked(WorkerControl.Heartbeat(heartbeatSent))) return
                }
            }
            logLocked("system resume; watchdog timers revalidated")
            noteRecordLocked(now)
        }
    }

    private val jobDeadlines = HashMap<Long, Long>()

    fun submitInference(spec: WorkerJobSpec): WorkerSubmitResult = synchronized(lock) {
        val now = clock.monoMs()
        if (state != WorkerState.READY && state != WorkerState.IDLE_UNLOADED) {
            val error = if (circuitOpen || state == WorkerState.CIRCUIT_OPEN) {
                WorkerProtocolError.CIRCUIT_OPEN
            } else {
                WorkerProtocolError.INVALID_STATE
            }
            return WorkerSubmitResult.Rejected(error, "worker is not ready (state=$state)")
        }
        if (!SESSION_ID.matches(spec.sessionId)) {
            return WorkerSubmitResult.Rejected(WorkerProtocolError.INVALID_FIELD, "invalid session id")
        }
        if (spec.trackEpoch < 0 || spec.generation < 0 || spec.sampleStart < 0 || spec.sampleCount !in 1..1_000_000) {
            return WorkerSubmitResult.Rejected(WorkerProtocolError.INVALID_FIELD, "invalid job parameters")
        }
        if (spec.deadlineMonoMs < now) {
            return WorkerSubmitResult.Rejected(WorkerProtocolError.JOB_DEADLINE_EXPIRED, "job deadline already expired")
        }
        if (spec.artifactSha256 != expectation.artifact.sha256) {
            return WorkerSubmitResult.Rejected(WorkerProtocolError.ARTIFACT_MISMATCH, "job artifact does not match negotiated artifact")
        }
        val bytes = tensorByteCount(spec.expectedDims)
            ?: return WorkerSubmitResult.Rejected(WorkerProtocolError.DIMENSION_MISMATCH, "invalid tensor dimensions")
        if (bytes > negotiatedLimits.maxTensorBytes.toLong()) {
            return WorkerSubmitResult.Rejected(WorkerProtocolError.ROLE_LIMIT, "tensor exceeds role/negotiated limit")
        }
        val maxConcurrent = minOf(negotiatedLimits.maxSlots, negotiatedLimits.maxQueueDepth)
        if (activeJobs.size >= maxConcurrent) {
            return WorkerSubmitResult.Rejected(WorkerProtocolError.QUEUE_FULL, "worker queue/slot limit reached")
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
        val load = if (!modelLoaded) WorkerControl.LoadModel(expectation.artifact.sha256, spec.generation) else null
        try {
            codec.encodeFrame(WorkerFrame.Control(submit))
            if (load != null) codec.encodeFrame(WorkerFrame.Control(load))
        } catch (e: WorkerProtocolException) {
            recordRejectionLocked(e.error)
            return WorkerSubmitResult.Rejected(e.error, e.message ?: "frame rejected")
        }
        nextRequestId++
        if (state == WorkerState.IDLE_UNLOADED) state = WorkerState.READY
        val job = JobRecord(requestId, spec)
        activeJobs[requestId] = job
        jobDeadlines[requestId] = spec.deadlineMonoMs
        lastInferenceAt = now
        if (load != null) {
            modelLoaded = true
            if (!sendControlLocked(load)) {
                // send failure already moved the worker into failure handling
                return WorkerSubmitResult.Submitted(requestId, WorkerJobHandle(requestId, this))
            }
        }
        if (state == WorkerState.READY || state == WorkerState.IDLE_UNLOADED) {
            sendControlLocked(submit)
        }
        noteRecordLocked(now)
        WorkerSubmitResult.Submitted(requestId, WorkerJobHandle(requestId, this))
    }

    fun cancelJob(requestId: Long, reason: String = "cancelled"): Boolean = synchronized(lock) {
        val job = activeJobs[requestId] ?: return false
        val now = clock.monoMs()
        val safeReason = sanitizeLog(reason).take(120).ifEmpty { "cancelled" }
        if (state == WorkerState.READY || state == WorkerState.IDLE_UNLOADED) {
            val sent = sendControlLocked(WorkerControl.CancelJob(requestId, job.spec.sessionId, safeReason))
            if (!sent && activeJobs[requestId] == null) return true
        }
        val slot = job.slot
        storeOutcomeLocked(
            WorkerJobOutcome(requestId, WorkerJobState.CANCELLED, slot, null, "cancelled: $safeReason")
        )
        activeJobs.remove(requestId)
        jobDeadlines.remove(requestId)
        slot?.let { if (slotOwners[it] == requestId) slotOwners.remove(it) }
        logLocked("cancelled job $requestId")
        noteRecordLocked(now)
        true
    }

    fun shutdown(now: Long = clock.monoMs()) {
        synchronized(lock) {
            pendingRetryAfterStop = false
            if (state == WorkerState.STOPPED) {
                failOrCancelJobsLocked(WorkerJobState.CANCELLED, "worker shutdown")
                closeResourcesLocked()
                return
            }
            failOrCancelJobsLocked(WorkerJobState.CANCELLED, "worker shutdown")
            if (state == WorkerState.HANDSHAKING || state == WorkerState.READY || state == WorkerState.IDLE_UNLOADED) {
                val c = child
                if (c != null && safeAlive(c)) {
                    state = WorkerState.STOPPING
                    stopDeadline = now + config.gracefulStopMs
                    runCatching { c.requestGracefulStop() }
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
                state = WorkerState.STOPPED
                closeResourcesLocked()
                noteRecordLocked(now)
            }
        }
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
                return
            } catch (_: Throwable) {
                recordRejectionLocked(WorkerProtocolError.MALFORMED)
                beginFailureLocked(now, "protocol error")
                return
            }
            when (frame) {
                is WorkerFrame.Control -> handleControlLocked(now, frame.control)
                is WorkerFrame.Tensor -> handleTensorLocked(now, frame.tensor)
            }
        }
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
                        logLocked("handshake accepted minor=${result.chosenMinor}")
                        if (!sendControlLocked(WorkerControl.HandshakeAccepted(result.accepted))) return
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
            is WorkerControl.SubmitJob, is WorkerControl.LoadModel, is WorkerControl.UnloadModel -> {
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
        if (control.deadlineMonoMs > current) jobDeadlines[control.requestId] = control.deadlineMonoMs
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
        slotOwners.clear()
    }

    private fun storeOutcomeLocked(outcome: WorkerJobOutcome) {
        outcomes[outcome.requestId] = outcome
        while (outcomes.size > 64) {
            val oldest = outcomes.keys.first()
            outcomes.remove(oldest)
        }
    }

    private fun onWorkerExit(launchId: Long, exitCode: Int?) {
        synchronized(lock) {
            if (launchId != activeLaunchId) return
            val now = clock.monoMs()
            if (state == WorkerState.STOPPING) {
                finishStopLocked(now)
                return
            }
            if (state == WorkerState.HANDSHAKING || state == WorkerState.READY || state == WorkerState.IDLE_UNLOADED) {
                beginFailureLocked(now, "worker exited (code=${exitCode ?: "unknown"})")
            }
        }
    }

    private fun beginFailureLocked(now: Long, reason: String) {
        if (state == WorkerState.STOPPED || state == WorkerState.STOPPING) return
        failures++
        lastError = sanitizeLog(reason)
        logLocked("failure: ${sanitizeLog(reason)}")
        failOrCancelJobsLocked(WorkerJobState.FAILED, reason)
        val c = child
        if (c != null && safeAlive(c)) {
            pendingRetryAfterStop = true
            state = WorkerState.STOPPING
            stopDeadline = now + config.gracefulStopMs
            runCatching { c.requestGracefulStop() }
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
            runCatching { c.terminateTree() }
            logLocked("graceful stop deadline expired; child tree terminated")
        }
        runCatching { j?.terminate() }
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
        runCatching { c?.close() }
        runCatching { j?.close() }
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
        val c = child ?: return false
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
        return try {
            c.send(encoded)
            true
        } catch (_: Throwable) {
            beginFailureLocked(clock.monoMs(), "pipe write failed")
            false
        }
    }

    private fun safeAlive(c: WorkerProcessChild): Boolean = try {
        c.isAlive()
    } catch (_: Throwable) {
        false
    }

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
    }
}
