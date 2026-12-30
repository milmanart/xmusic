package win.milmanart.xmusic.desktop.workers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

enum class WorkerProtocolError {
    FRAME_TOO_LARGE,
    TRUNCATED,
    MALFORMED,
    UNKNOWN_FIELD,
    OVERFLOW,
    INVALID_FIELD,
    INVALID_LIMIT,
    UNSUPPORTED_MAJOR,
    UNSUPPORTED_MINOR,
    ROLE_MISMATCH,
    PLATFORM_MISMATCH,
    ARCH_MISMATCH,
    ABI_MISMATCH,
    MODEL_SCHEMA_MISMATCH,
    FEATURE_MISMATCH,
    BUILD_MISMATCH,
    SLOT_OWNERSHIP_MISMATCH,
    SAMPLE_LAYOUT_MISMATCH,
    ARTIFACT_MISMATCH,
    NONCE_MISMATCH,
    ACCEPTED_INVALID,
    DIMENSION_MISMATCH,
    STALE_OUTPUT,
    SLOT_OUT_OF_RANGE,
    POINTER_FORBIDDEN,
    QUEUE_FULL,
    JOB_UNKNOWN,
    JOB_DEADLINE_EXPIRED,
    ROLE_LIMIT,
    EXECUTABLE_INVALID,
    HANDSHAKE_TIMEOUT,
    HEARTBEAT_TIMEOUT,
    CIRCUIT_OPEN,
    INVALID_STATE,
    TRANSPORT_ERROR,
}

class WorkerProtocolException(val error: WorkerProtocolError, message: String) : Exception(message)

enum class WorkerRole(val wire: String) {
    FOCUS_SEPARATION("focus-separation"),
    RTC_TRANSPORT("rtc-transport"),
    MOOD_ANALYSIS("mood-analysis"),
    JS_SOLVER("js-solver");

    companion object {
        fun fromWire(raw: String): WorkerRole? = entries.firstOrNull { it.wire == raw }
    }
}

data class WorkerLimits(
    val maxControlFrameBytes: Int = 64 * 1024,
    val maxBinaryFrameBytes: Int = 16 * 1024 * 1024,
    val maxSlots: Int = 4,
    val maxTensorBytes: Int = 10 * 1024 * 1024,
    val maxQueueDepth: Int = 8,
    val maxLogBytes: Int = 4096,
    val maxStringLength: Int = 256,
) {
    init {
        require(maxControlFrameBytes > 0) { "maxControlFrameBytes must be positive" }
        require(maxBinaryFrameBytes > 0) { "maxBinaryFrameBytes must be positive" }
        require(maxSlots > 0) { "maxSlots must be positive" }
        require(maxTensorBytes > 0) { "maxTensorBytes must be positive" }
        require(maxQueueDepth > 0) { "maxQueueDepth must be positive" }
        require(maxLogBytes > 0) { "maxLogBytes must be positive" }
        require(maxStringLength > 0) { "maxStringLength must be positive" }
    }

    fun validate(): WorkerProtocolError? {
        if (maxControlFrameBytes !in 1..(4 * 1024 * 1024)) return WorkerProtocolError.INVALID_LIMIT
        if (maxBinaryFrameBytes !in 1..(64 * 1024 * 1024)) return WorkerProtocolError.INVALID_LIMIT
        if (maxSlots !in 1..64) return WorkerProtocolError.INVALID_LIMIT
        if (maxTensorBytes !in 1..maxBinaryFrameBytes) return WorkerProtocolError.INVALID_LIMIT
        if (maxQueueDepth !in 1..1024) return WorkerProtocolError.INVALID_LIMIT
        if (maxLogBytes !in 1..(1024 * 1024)) return WorkerProtocolError.INVALID_LIMIT
        if (maxStringLength !in 1..4096) return WorkerProtocolError.INVALID_LIMIT
        return null
    }

    companion object {
        fun tightened(a: WorkerLimits, b: WorkerLimits): WorkerLimits = WorkerLimits(
            maxControlFrameBytes = minOf(a.maxControlFrameBytes, b.maxControlFrameBytes),
            maxBinaryFrameBytes = minOf(a.maxBinaryFrameBytes, b.maxBinaryFrameBytes),
            maxSlots = minOf(a.maxSlots, b.maxSlots),
            maxTensorBytes = minOf(a.maxTensorBytes, b.maxTensorBytes),
            maxQueueDepth = minOf(a.maxQueueDepth, b.maxQueueDepth),
            maxLogBytes = minOf(a.maxLogBytes, b.maxLogBytes),
            maxStringLength = minOf(a.maxStringLength, b.maxStringLength),
        )
    }
}

data class SampleLayout(
    val sampleRateHz: Int,
    val channels: Int,
    val framesPerChunk: Int,
    val format: String,
) {
    fun validate(): WorkerProtocolError? {
        if (sampleRateHz !in 1..384_000) return WorkerProtocolError.SAMPLE_LAYOUT_MISMATCH
        if (channels !in 1..16) return WorkerProtocolError.SAMPLE_LAYOUT_MISMATCH
        if (framesPerChunk !in 1..1_000_000) return WorkerProtocolError.SAMPLE_LAYOUT_MISMATCH
        if (format.isEmpty() || format.length > 16 || format.any { it.code < 0x20 || it.code > 0x7e }) {
            return WorkerProtocolError.SAMPLE_LAYOUT_MISMATCH
        }
        if (format !in setOf("f32le", "f32be", "s16le")) return WorkerProtocolError.SAMPLE_LAYOUT_MISMATCH
        return null
    }
}

data class WorkerArtifact(
    val id: String,
    val version: String,
    val sha256: String,
) {
    fun validate(): WorkerProtocolError? {
        if (!ID.matches(id)) return WorkerProtocolError.ARTIFACT_MISMATCH
        if (!VERSION.matches(version)) return WorkerProtocolError.ARTIFACT_MISMATCH
        if (!SHA256.matches(sha256)) return WorkerProtocolError.ARTIFACT_MISMATCH
        return null
    }

    companion object {
        private val ID = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
        private val VERSION = Regex("^[0-9]+(\\.[0-9]+){0,3}([-+][A-Za-z0-9.-]+)?$")
        private val SHA256 = Regex("^[0-9a-f]{64}$")
    }
}

const val WORKER_PROTOCOL_MAJOR = 1
const val WORKER_MIN_MINOR = 1
const val WORKER_MAX_MINOR = 3
const val WORKER_HANDSHAKE_MAX_BYTES = 64 * 1024

/** Real Focus MDX tensor dimensions frozen by native/xcore/src/mdx_stft.h: [4, 2560, 256] float32 (10 MiB). */
const val WORKER_MDX_TENSOR_DIMS_TEXT = "4x2560x256"
const val WORKER_MDX_TENSOR_FLOATS = 4 * 2560 * 256
const val WORKER_MDX_TENSOR_BYTES = WORKER_MDX_TENSOR_FLOATS * 4
val WORKER_MDX_TENSOR_DIMS: List<Int> = listOf(4, 2560, 256)

/**
 * Bounded RTC wire framing contract frozen separately from Focus shared-memory tensors.
 * Control JSON and binary XA payloads travel on distinct channels; each frame is bounded before
 * allocation and backpressure drops excess frames instead of growing unbounded queues.
 */
object WorkerRtcProtocol {
    const val FRAME_VERSION = 1
    const val MAX_CONTROL_BYTES = 16 * 1024
    const val MAX_FRAME_BYTES = 64 * 1024
    const val MAX_PAYLOAD_BYTES = 32 * 1024
    const val MAX_PENDING_FRAMES = 64

    init {
        require(MAX_PAYLOAD_BYTES <= MAX_FRAME_BYTES - 24) { "RTC payload must fit a bounded frame" }
    }
}

/** Explicit build compatibility policy; host and worker binaries must belong to the same build. */
object WorkerBuildCompatibility {
    fun compatible(hostBuild: String, workerBuild: String): Boolean = hostBuild == workerBuild

    fun isValidBuild(build: String): Boolean =
        build.isNotEmpty() && build.length <= 256 && build.none { it.code < 0x20 || it.code == 0x7f }
}

enum class WorkerSlotKind(val wire: String) {
    INPUT("input"),
    OUTPUT("output");

    companion object {
        fun fromWire(raw: String): WorkerSlotKind? = entries.firstOrNull { it.wire == raw }
    }
}

enum class WorkerSlotOwnership {
    FREE,
    HOST,
    WORKER,
}

/**
 * Shared-memory tensor slot descriptor. Only bounded geometry and an ownership token cross the
 * pipe; raw pointers or cross-process addresses are forbidden.
 */
data class WorkerSlotDescriptor(
    val slot: Int,
    val kind: WorkerSlotKind,
    val requestId: Long,
    val epoch: Long,
    val generation: Long,
    val dims: List<Int>,
    val byteLength: Int,
    val ownershipToken: Long,
) {
    fun validate(limits: WorkerLimits): WorkerProtocolError? {
        if (slot !in 0 until limits.maxSlots) return WorkerProtocolError.SLOT_OUT_OF_RANGE
        if (requestId < 1 || epoch < 0 || generation < 0 || ownershipToken < 0) return WorkerProtocolError.INVALID_FIELD
        val expected = tensorByteCount(dims) ?: return WorkerProtocolError.DIMENSION_MISMATCH
        if (expected > limits.maxTensorBytes.toLong()) return WorkerProtocolError.FRAME_TOO_LARGE
        if (byteLength.toLong() != expected) return WorkerProtocolError.DIMENSION_MISMATCH
        return null
    }
}

/**
 * Fixed-size producer/consumer slot table with explicit ownership transfer. Host fills an input
 * slot while it owns the slot, transfers ownership to the worker via [WorkerControl.InputTensor]
 * and releases it only after the worker acknowledges with [WorkerControl.SlotAck].
 */
class WorkerSlotPool(private val limits: WorkerLimits) {
    private data class SlotState(
        var owner: WorkerSlotOwnership = WorkerSlotOwnership.FREE,
        var descriptor: WorkerSlotDescriptor? = null,
    )

    private val slots = Array(limits.maxSlots) { SlotState() }
    private var nextToken = 1L

    init {
        require(limits.validate() == null) { "invalid slot limits" }
    }

    fun owner(slot: Int): WorkerSlotOwnership = slots.getOrNull(slot)?.owner ?: WorkerSlotOwnership.FREE

    fun descriptor(slot: Int): WorkerSlotDescriptor? = slots.getOrNull(slot)?.descriptor

    fun allocate(
        kind: WorkerSlotKind,
        requestId: Long,
        epoch: Long,
        generation: Long,
        dims: List<Int>,
        byteLength: Int,
        initialOwner: WorkerSlotOwnership,
    ): WorkerSlotDescriptor? {
        if (initialOwner == WorkerSlotOwnership.FREE) return null
        val free = slots.indexOfFirst { it.owner == WorkerSlotOwnership.FREE }
        if (free < 0) return null
        val token = nextToken++
        val descriptor = WorkerSlotDescriptor(free, kind, requestId, epoch, generation, dims, byteLength, token)
        if (descriptor.validate(limits) != null) return null
        slots[free] = SlotState(initialOwner, descriptor)
        return descriptor
    }

    fun allocateInputHostOwned(
        requestId: Long,
        epoch: Long,
        generation: Long,
        dims: List<Int>,
        byteLength: Int,
    ): WorkerSlotDescriptor? = allocate(WorkerSlotKind.INPUT, requestId, epoch, generation, dims, byteLength, WorkerSlotOwnership.HOST)

    fun allocateOutputWorkerOwned(
        requestId: Long,
        epoch: Long,
        generation: Long,
        dims: List<Int>,
        byteLength: Int,
    ): WorkerSlotDescriptor? = allocate(WorkerSlotKind.OUTPUT, requestId, epoch, generation, dims, byteLength, WorkerSlotOwnership.WORKER)

    fun transfer(descriptor: WorkerSlotDescriptor, from: WorkerSlotOwnership, to: WorkerSlotOwnership): Boolean {
        val state = slots.getOrNull(descriptor.slot) ?: return false
        val current = state.descriptor ?: return false
        if (current != descriptor || state.owner != from || from == WorkerSlotOwnership.FREE || to == WorkerSlotOwnership.FREE) {
            return false
        }
        state.owner = to
        return true
    }

    /** Host transfers a populated input slot to the worker. */
    fun transferInputToWorker(descriptor: WorkerSlotDescriptor): Boolean =
        descriptor.kind == WorkerSlotKind.INPUT &&
            transfer(descriptor, WorkerSlotOwnership.HOST, WorkerSlotOwnership.WORKER)

    /** Worker transfers a completed output slot to the host. */
    fun offerOutputToHost(descriptor: WorkerSlotDescriptor): Boolean =
        descriptor.kind == WorkerSlotKind.OUTPUT &&
            transfer(descriptor, WorkerSlotOwnership.WORKER, WorkerSlotOwnership.HOST)

    /** Explicit acknowledgement consumes the slot and returns it to FREE (accepted or rejected). */
    fun acknowledge(descriptor: WorkerSlotDescriptor, expectedOwner: WorkerSlotOwnership): Boolean {
        val state = slots.getOrNull(descriptor.slot) ?: return false
        if (state.descriptor != descriptor || state.owner != expectedOwner || expectedOwner == WorkerSlotOwnership.FREE) {
            return false
        }
        state.owner = WorkerSlotOwnership.FREE
        state.descriptor = null
        return true
    }

    fun activeSlots(): Int = slots.count { it.owner != WorkerSlotOwnership.FREE }
}

data class WorkerHello(
    val protocolMajor: Int,
    val minor: Int,
    val role: WorkerRole,
    val appBuild: String,
    val platform: String,
    val arch: String,
    val runtimeAbi: String,
    val modelSchema: String,
    val limits: WorkerLimits,
    val nonce: String,
    val supportedFeatures: Set<String>,
    val requiredFeatures: Set<String>,
    val sampleLayout: SampleLayout,
    val artifact: WorkerArtifact,
)

data class WorkerAccepted(
    val chosenMinor: Int,
    val features: Set<String>,
    val limits: WorkerLimits,
)

data class WorkerHostExpectation(
    val protocolMajor: Int = WORKER_PROTOCOL_MAJOR,
    val minMinor: Int = WORKER_MIN_MINOR,
    val maxMinor: Int = WORKER_MAX_MINOR,
    val role: WorkerRole,
    val appBuild: String = "xmusic-test",
    val platform: String = "windows",
    val arch: String = "x86_64",
    val runtimeAbi: String = "xmusic-abi-1",
    val modelSchema: String = "mdx-v1",
    val requiredFeatures: Set<String> = emptySet(),
    val supportedFeatures: Set<String> = requiredFeatures,
    val sampleLayout: SampleLayout = SampleLayout(48_000, 2, 1024, "f32le"),
    val artifact: WorkerArtifact,
    val limits: WorkerLimits = WorkerLimits(),
    val nonce: String,
)

sealed interface WorkerNegotiationResult {
    data class Accepted(
        val hello: WorkerHello,
        val accepted: WorkerAccepted,
        val chosenMinor: Int,
        val features: Set<String>,
        val limits: WorkerLimits,
    ) : WorkerNegotiationResult

    data class Rejected(
        val error: WorkerProtocolError,
        val message: String,
    ) : WorkerNegotiationResult
}

internal object WorkerJson {
    private val FEATURE = Regex("^[a-z0-9][a-z0-9._-]{0,31}$")
    private val SAFE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")

    fun parseObject(bytes: ByteArray, maxBytes: Int): JsonObject {
        if (bytes.isEmpty() || bytes.size > maxBytes) {
            throw WorkerProtocolException(WorkerProtocolError.FRAME_TOO_LARGE, "message is ${bytes.size} bytes, limit $maxBytes")
        }
        val element = try {
            Json.parseToJsonElement(String(bytes, StandardCharsets.UTF_8))
        } catch (_: Throwable) {
            throw WorkerProtocolException(WorkerProtocolError.MALFORMED, "message is not valid JSON")
        }
        return element as? JsonObject
            ?: throw WorkerProtocolException(WorkerProtocolError.MALFORMED, "message root must be a JSON object")
    }

    fun requireOnly(obj: JsonObject, allowed: Set<String>) {
        for (key in obj.keys) {
            if (key !in allowed) throw WorkerProtocolException(WorkerProtocolError.UNKNOWN_FIELD, "unknown field '$key'")
        }
    }

    fun req(obj: JsonObject, key: String): JsonElement =
        obj[key] ?: throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "missing field '$key'")

    fun str(obj: JsonObject, key: String, maxLen: Int = 512, allowEmpty: Boolean = false): String {
        val prim = req(obj, key) as? JsonPrimitive
            ?: throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' must be a string")
        if (!prim.isString) throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' must be a string")
        val value = prim.content
        if (!allowEmpty && value.isEmpty()) throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' is empty")
        if (value.length > maxLen) throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' is too long")
        if (value.any { it.code < 0x20 || it.code == 0x7f }) {
            throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' contains control characters")
        }
        return value
    }

    fun safeId(obj: JsonObject, key: String, maxLen: Int = 128): String {
        val value = str(obj, key, maxLen)
        if (!SAFE_ID.matches(value)) throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' has unsupported characters")
        return value
    }

    fun intVal(obj: JsonObject, key: String, min: Int, max: Int): Int {
        val prim = req(obj, key) as? JsonPrimitive
            ?: throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' must be an integer")
        if (prim.isString) throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' must be an integer")
        val raw = prim.content
        val long = raw.toLongOrNull() ?: throw WorkerProtocolException(WorkerProtocolError.OVERFLOW, "field '$key' overflows")
        if (long < min.toLong() || long > max.toLong()) {
            throw WorkerProtocolException(WorkerProtocolError.OVERFLOW, "field '$key' value $long is out of range [$min, $max]")
        }
        return long.toInt()
    }

    fun longVal(obj: JsonObject, key: String, min: Long, max: Long): Long {
        val prim = req(obj, key) as? JsonPrimitive
            ?: throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' must be an integer")
        if (prim.isString) throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' must be an integer")
        val raw = prim.content
        val value = raw.toLongOrNull() ?: throw WorkerProtocolException(WorkerProtocolError.OVERFLOW, "field '$key' overflows")
        if (value < min || value > max) {
            throw WorkerProtocolException(WorkerProtocolError.OVERFLOW, "field '$key' value $value is out of range")
        }
        return value
    }

    fun boolVal(obj: JsonObject, key: String): Boolean {
        val prim = req(obj, key) as? JsonPrimitive
            ?: throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' must be a boolean")
        if (prim.isString) throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' must be a boolean")
        return prim.booleanOrNull ?: throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' must be a boolean")
    }

    fun optLong(obj: JsonObject, key: String, min: Long, max: Long): Long? {
        val el = obj[key] ?: return null
        if (el is JsonNull) return null
        val prim = el as? JsonPrimitive
            ?: throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' must be an integer or null")
        if (prim.isString) throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' must be an integer or null")
        val value = prim.content.toLongOrNull() ?: throw WorkerProtocolException(WorkerProtocolError.OVERFLOW, "field '$key' overflows")
        if (value < min || value > max) {
            throw WorkerProtocolException(WorkerProtocolError.OVERFLOW, "field '$key' value $value is out of range")
        }
        return value
    }

    fun featureSet(obj: JsonObject, key: String, maxItems: Int = 64): Set<String> {
        val arr = req(obj, key) as? JsonArray
            ?: throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' must be an array")
        if (arr.size > maxItems) throw WorkerProtocolException(WorkerProtocolError.OVERFLOW, "field '$key' has too many entries")
        val out = LinkedHashSet<String>()
        for (el in arr) {
            val prim = el as? JsonPrimitive ?: throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "'$key' entries must be strings")
            if (!prim.isString) throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "'$key' entries must be strings")
            val value = prim.content
            if (!FEATURE.matches(value)) throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "invalid feature '$value'")
            if (!out.add(value)) throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "duplicate feature '$value'")
        }
        return out
    }

    fun dims(obj: JsonObject, key: String, maxTensorBytes: Int): List<Int> {
        val arr = req(obj, key) as? JsonArray
            ?: throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' must be an array")
        if (arr.isEmpty() || arr.size > 4) throw WorkerProtocolException(WorkerProtocolError.DIMENSION_MISMATCH, "invalid tensor rank")
        val out = ArrayList<Int>(arr.size)
        var bytes = 4L
        for (el in arr) {
            val prim = el as? JsonPrimitive ?: throw WorkerProtocolException(WorkerProtocolError.DIMENSION_MISMATCH, "invalid dimension")
            if (prim.isString) throw WorkerProtocolException(WorkerProtocolError.DIMENSION_MISMATCH, "invalid dimension")
            val value = prim.content.toLongOrNull() ?: throw WorkerProtocolException(WorkerProtocolError.OVERFLOW, "dimension overflows")
            if (value <= 0 || value > 1_000_000L) throw WorkerProtocolException(WorkerProtocolError.DIMENSION_MISMATCH, "dimension out of range")
            if (bytes > Long.MAX_VALUE / value) throw WorkerProtocolException(WorkerProtocolError.OVERFLOW, "tensor dimensions overflow")
            bytes *= value
            out.add(value.toInt())
        }
        if (bytes > maxTensorBytes.toLong()) throw WorkerProtocolException(WorkerProtocolError.FRAME_TOO_LARGE, "tensor exceeds maxTensorBytes")
        return out
    }

    fun encodeLimits(builder: kotlinx.serialization.json.JsonObjectBuilder, key: String, limits: WorkerLimits) {
        builder.putJsonObject(key) {
            put("maxControlFrameBytes", limits.maxControlFrameBytes)
            put("maxBinaryFrameBytes", limits.maxBinaryFrameBytes)
            put("maxSlots", limits.maxSlots)
            put("maxTensorBytes", limits.maxTensorBytes)
            put("maxQueueDepth", limits.maxQueueDepth)
            put("maxLogBytes", limits.maxLogBytes)
            put("maxStringLength", limits.maxStringLength)
        }
    }

    fun decodeLimits(obj: JsonObject, key: String): WorkerLimits {
        val limitsObj = req(obj, key) as? JsonObject
            ?: throw WorkerProtocolException(WorkerProtocolError.INVALID_LIMIT, "field '$key' must be an object")
        requireOnly(
            limitsObj,
            setOf(
                "maxControlFrameBytes", "maxBinaryFrameBytes", "maxSlots", "maxTensorBytes",
                "maxQueueDepth", "maxLogBytes", "maxStringLength",
            ),
        )
        val limits = try {
            WorkerLimits(
                maxControlFrameBytes = intVal(limitsObj, "maxControlFrameBytes", 1, Int.MAX_VALUE),
                maxBinaryFrameBytes = intVal(limitsObj, "maxBinaryFrameBytes", 1, Int.MAX_VALUE),
                maxSlots = intVal(limitsObj, "maxSlots", 1, Int.MAX_VALUE),
                maxTensorBytes = intVal(limitsObj, "maxTensorBytes", 1, Int.MAX_VALUE),
                maxQueueDepth = intVal(limitsObj, "maxQueueDepth", 1, Int.MAX_VALUE),
                maxLogBytes = intVal(limitsObj, "maxLogBytes", 1, Int.MAX_VALUE),
                maxStringLength = intVal(limitsObj, "maxStringLength", 1, Int.MAX_VALUE),
            )
        } catch (e: IllegalArgumentException) {
            throw WorkerProtocolException(WorkerProtocolError.INVALID_LIMIT, "invalid limits: ${e.message}")
        }
        val problem = limits.validate()
        if (problem != null) throw WorkerProtocolException(problem, "limits are out of range")
        return limits
    }

    fun encodeSampleLayout(builder: kotlinx.serialization.json.JsonObjectBuilder, layout: SampleLayout) {
        builder.putJsonObject("sampleLayout") {
            put("sampleRateHz", layout.sampleRateHz)
            put("channels", layout.channels)
            put("framesPerChunk", layout.framesPerChunk)
            put("format", layout.format)
        }
    }

    fun decodeSampleLayout(obj: JsonObject, key: String): SampleLayout {
        val layoutObj = req(obj, key) as? JsonObject
            ?: throw WorkerProtocolException(WorkerProtocolError.SAMPLE_LAYOUT_MISMATCH, "field '$key' must be an object")
        requireOnly(layoutObj, setOf("sampleRateHz", "channels", "framesPerChunk", "format"))
        val layout = SampleLayout(
            sampleRateHz = intVal(layoutObj, "sampleRateHz", 1, 384_000),
            channels = intVal(layoutObj, "channels", 1, 16),
            framesPerChunk = intVal(layoutObj, "framesPerChunk", 1, 1_000_000),
            format = str(layoutObj, "format", 16),
        )
        val problem = layout.validate() ?: return layout
        throw WorkerProtocolException(problem, "invalid sample layout")
    }

    fun encodeArtifact(builder: kotlinx.serialization.json.JsonObjectBuilder, artifact: WorkerArtifact) {
        builder.putJsonObject("artifact") {
            put("id", artifact.id)
            put("version", artifact.version)
            put("sha256", artifact.sha256)
        }
    }

    fun decodeArtifact(obj: JsonObject, key: String): WorkerArtifact {
        val artifactObj = req(obj, key) as? JsonObject
            ?: throw WorkerProtocolException(WorkerProtocolError.ARTIFACT_MISMATCH, "field '$key' must be an object")
        requireOnly(artifactObj, setOf("id", "version", "sha256"))
        val artifact = WorkerArtifact(
            id = str(artifactObj, "id", 64),
            version = str(artifactObj, "version", 64),
            sha256 = str(artifactObj, "sha256", 64),
        )
        val problem = artifact.validate() ?: return artifact
        throw WorkerProtocolException(problem, "invalid artifact identity")
    }

    fun encodeSlotDescriptor(builder: kotlinx.serialization.json.JsonObjectBuilder, key: String, descriptor: WorkerSlotDescriptor) {
        builder.putJsonObject(key) {
            put("slot", descriptor.slot)
            put("kind", descriptor.kind.wire)
            put("requestId", descriptor.requestId)
            put("epoch", descriptor.epoch)
            put("generation", descriptor.generation)
            putJsonArray("dims") { descriptor.dims.forEach { add(JsonPrimitive(it)) } }
            put("byteLength", descriptor.byteLength)
            put("ownershipToken", descriptor.ownershipToken)
        }
    }

    fun decodeSlotDescriptor(obj: JsonObject, key: String, limits: WorkerLimits): WorkerSlotDescriptor {
        val slotObj = req(obj, key) as? JsonObject
            ?: throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' must be an object")
        requireOnly(
            slotObj,
            setOf("slot", "kind", "requestId", "epoch", "generation", "dims", "byteLength", "ownershipToken"),
        )
        val kindWire = str(slotObj, "kind", 16)
        val kind = WorkerSlotKind.fromWire(kindWire)
            ?: throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "unknown slot kind '$kindWire'")
        val descriptor = WorkerSlotDescriptor(
            slot = intVal(slotObj, "slot", 0, Int.MAX_VALUE),
            kind = kind,
            requestId = longVal(slotObj, "requestId", 1L, Long.MAX_VALUE),
            epoch = longVal(slotObj, "epoch", 0L, Long.MAX_VALUE),
            generation = longVal(slotObj, "generation", 0L, Long.MAX_VALUE),
            dims = dims(slotObj, "dims", limits.maxTensorBytes),
            byteLength = intVal(slotObj, "byteLength", 0, Int.MAX_VALUE),
            ownershipToken = longVal(slotObj, "ownershipToken", 0L, Long.MAX_VALUE),
        )
        val problem = descriptor.validate(limits)
        if (problem != null) throw WorkerProtocolException(problem, "invalid slot descriptor")
        return descriptor
    }

    fun optString(obj: JsonObject, key: String, maxLen: Int, allowEmpty: Boolean = false): String? {
        val el = obj[key] ?: return null
        if (el is JsonNull) return null
        val prim = el as? JsonPrimitive
            ?: throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' must be a string or null")
        if (!prim.isString) throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' must be a string or null")
        val value = prim.content
        if (!allowEmpty && value.isEmpty()) throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' is empty")
        if (value.length > maxLen) throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' is too long")
        if (value.any { it.code < 0x20 || it.code == 0x7f }) {
            throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "field '$key' contains control characters")
        }
        return value
    }
}

object WorkerHandshakeCodec {
    private val HELLO_KEYS = setOf(
        "type", "protocolMajor", "minor", "role", "appBuild", "platform", "arch", "runtimeAbi",
        "modelSchema", "limits", "nonce", "supportedFeatures", "requiredFeatures", "sampleLayout", "artifact",
    )
    private val ACCEPTED_KEYS = setOf("type", "chosenMinor", "features", "limits")

    fun encodeHello(hello: WorkerHello, maxBytes: Int = WORKER_HANDSHAKE_MAX_BYTES): ByteArray {
        validateHello(hello)?.let { error -> throw WorkerProtocolException(error, "invalid hello: $error") }
        val obj = buildJsonObject {
            put("type", "hello")
            put("protocolMajor", hello.protocolMajor)
            put("minor", hello.minor)
            put("role", hello.role.wire)
            put("appBuild", hello.appBuild)
            put("platform", hello.platform)
            put("arch", hello.arch)
            put("runtimeAbi", hello.runtimeAbi)
            put("modelSchema", hello.modelSchema)
            WorkerJson.encodeLimits(this, "limits", hello.limits)
            put("nonce", hello.nonce)
            putJsonArray("supportedFeatures") { hello.supportedFeatures.sorted().forEach { add(JsonPrimitive(it)) } }
            putJsonArray("requiredFeatures") { hello.requiredFeatures.sorted().forEach { add(JsonPrimitive(it)) } }
            WorkerJson.encodeSampleLayout(this, hello.sampleLayout)
            WorkerJson.encodeArtifact(this, hello.artifact)
        }
        val bytes = obj.toString().toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > maxBytes) throw WorkerProtocolException(WorkerProtocolError.FRAME_TOO_LARGE, "hello exceeds $maxBytes bytes")
        return bytes
    }

    fun decodeHello(bytes: ByteArray, maxBytes: Int = WORKER_HANDSHAKE_MAX_BYTES): WorkerHello {
        val obj = WorkerJson.parseObject(bytes, maxBytes)
        WorkerJson.requireOnly(obj, HELLO_KEYS)
        val type = WorkerJson.str(obj, "type", 16)
        if (type != "hello") throw WorkerProtocolException(WorkerProtocolError.MALFORMED, "expected hello message")
        val roleWire = WorkerJson.str(obj, "role", 32)
        val role = WorkerRole.fromWire(roleWire)
            ?: throw WorkerProtocolException(WorkerProtocolError.ROLE_MISMATCH, "unknown role '$roleWire'")
        val limits = WorkerJson.decodeLimits(obj, "limits")
        val maxString = limits.maxStringLength.coerceAtMost(1024)
        val hello = WorkerHello(
            protocolMajor = WorkerJson.intVal(obj, "protocolMajor", 1, 1024),
            minor = WorkerJson.intVal(obj, "minor", 0, 1024),
            role = role,
            appBuild = WorkerJson.str(obj, "appBuild", maxString),
            platform = WorkerJson.str(obj, "platform", 64),
            arch = WorkerJson.str(obj, "arch", 64),
            runtimeAbi = WorkerJson.str(obj, "runtimeAbi", 64),
            modelSchema = WorkerJson.str(obj, "modelSchema", 64),
            limits = limits,
            nonce = WorkerJson.str(obj, "nonce", 128),
            supportedFeatures = WorkerJson.featureSet(obj, "supportedFeatures"),
            requiredFeatures = WorkerJson.featureSet(obj, "requiredFeatures"),
            sampleLayout = WorkerJson.decodeSampleLayout(obj, "sampleLayout"),
            artifact = WorkerJson.decodeArtifact(obj, "artifact"),
        )
        validateHello(hello)?.let { error -> throw WorkerProtocolException(error, "invalid hello: $error") }
        return hello
    }

    fun encodeAccepted(accepted: WorkerAccepted, maxBytes: Int = WORKER_HANDSHAKE_MAX_BYTES): ByteArray {
        validateAcceptedBasic(accepted)
        val obj = buildJsonObject {
            put("type", "accepted")
            put("chosenMinor", accepted.chosenMinor)
            putJsonArray("features") { accepted.features.sorted().forEach { add(JsonPrimitive(it)) } }
            WorkerJson.encodeLimits(this, "limits", accepted.limits)
        }
        val bytes = obj.toString().toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > maxBytes) throw WorkerProtocolException(WorkerProtocolError.FRAME_TOO_LARGE, "accepted exceeds $maxBytes bytes")
        return bytes
    }

    fun decodeAccepted(bytes: ByteArray, maxBytes: Int = WORKER_HANDSHAKE_MAX_BYTES): WorkerAccepted {
        val obj = WorkerJson.parseObject(bytes, maxBytes)
        WorkerJson.requireOnly(obj, ACCEPTED_KEYS)
        val type = WorkerJson.str(obj, "type", 16)
        if (type != "accepted") throw WorkerProtocolException(WorkerProtocolError.MALFORMED, "expected accepted message")
        val accepted = WorkerAccepted(
            chosenMinor = WorkerJson.intVal(obj, "chosenMinor", 0, 1024),
            features = WorkerJson.featureSet(obj, "features"),
            limits = WorkerJson.decodeLimits(obj, "limits"),
        )
        validateAcceptedBasic(accepted)
        return accepted
    }

    private fun validateAcceptedBasic(accepted: WorkerAccepted) {
        if (accepted.chosenMinor < WORKER_MIN_MINOR || accepted.chosenMinor > 1024) {
            throw WorkerProtocolException(WorkerProtocolError.UNSUPPORTED_MINOR, "chosenMinor ${accepted.chosenMinor} is outside [$WORKER_MIN_MINOR, 1024]")
        }
        val problem = accepted.limits.validate()
        if (problem != null) throw WorkerProtocolException(problem, "accepted limits are out of range")
        if (accepted.features.size > 64) throw WorkerProtocolException(WorkerProtocolError.FEATURE_MISMATCH, "too many accepted features")
        for (feature in accepted.features) {
            if (!Regex("^[a-z0-9][a-z0-9._-]{0,31}$").matches(feature)) {
                throw WorkerProtocolException(WorkerProtocolError.FEATURE_MISMATCH, "invalid feature '$feature'")
            }
        }
    }

    fun validateHello(hello: WorkerHello): WorkerProtocolError? {
        if (hello.protocolMajor <= 0 || hello.protocolMajor > 1024) return WorkerProtocolError.UNSUPPORTED_MAJOR
        if (hello.minor < WORKER_MIN_MINOR || hello.minor > 1024) return WorkerProtocolError.UNSUPPORTED_MINOR
        if (!WorkerBuildCompatibility.isValidBuild(hello.appBuild)) return WorkerProtocolError.INVALID_FIELD
        if (hello.platform.isEmpty() || hello.platform.length > 64) return WorkerProtocolError.INVALID_FIELD
        if (hello.arch.isEmpty() || hello.arch.length > 64) return WorkerProtocolError.INVALID_FIELD
        if (hello.runtimeAbi.isEmpty() || hello.runtimeAbi.length > 64) return WorkerProtocolError.INVALID_FIELD
        if (hello.modelSchema.isEmpty() || hello.modelSchema.length > 64) return WorkerProtocolError.INVALID_FIELD
        if (hello.nonce.isEmpty() || hello.nonce.length > 128 || hello.nonce.any { it.code < 0x20 || it.code > 0x7e }) {
            return WorkerProtocolError.NONCE_MISMATCH
        }
        hello.limits.validate()?.let { return it }
        hello.sampleLayout.validate()?.let { return it }
        hello.artifact.validate()?.let { return it }
        val names = Regex("^[a-z0-9][a-z0-9._-]{0,31}$")
        if (hello.supportedFeatures.size > 64 || hello.requiredFeatures.size > 64) return WorkerProtocolError.FEATURE_MISMATCH
        for (feature in hello.supportedFeatures + hello.requiredFeatures) {
            if (!names.matches(feature)) return WorkerProtocolError.FEATURE_MISMATCH
        }
        return null
    }
}

object WorkerNegotiator {
    private val FEATURE_REGEX = Regex("^[a-z0-9][a-z0-9._-]{0,31}$")

    fun negotiate(expectation: WorkerHostExpectation, hello: WorkerHello): WorkerNegotiationResult {
        WorkerHandshakeCodec.validateHello(hello)?.let { error ->
            return WorkerNegotiationResult.Rejected(error, "worker hello is invalid: $error")
        }
        if (hello.nonce != expectation.nonce) {
            return WorkerNegotiationResult.Rejected(WorkerProtocolError.NONCE_MISMATCH, "worker hello nonce does not match this launch")
        }
        if (!WorkerBuildCompatibility.isValidBuild(expectation.appBuild)) {
            return WorkerNegotiationResult.Rejected(WorkerProtocolError.INVALID_FIELD, "host appBuild is invalid")
        }
        if (!WorkerBuildCompatibility.compatible(expectation.appBuild, hello.appBuild)) {
            return WorkerNegotiationResult.Rejected(
                WorkerProtocolError.BUILD_MISMATCH,
                "worker build '${hello.appBuild}' is incompatible with host build '${expectation.appBuild}'",
            )
        }
        if (hello.protocolMajor != expectation.protocolMajor) {
            return WorkerNegotiationResult.Rejected(
                WorkerProtocolError.UNSUPPORTED_MAJOR,
                "protocol major ${hello.protocolMajor} != ${expectation.protocolMajor}",
            )
        }
        if (hello.role != expectation.role) {
            return WorkerNegotiationResult.Rejected(WorkerProtocolError.ROLE_MISMATCH, "role ${hello.role.wire} != ${expectation.role.wire}")
        }
        if (!hello.platform.equals(expectation.platform, ignoreCase = true)) {
            return WorkerNegotiationResult.Rejected(WorkerProtocolError.PLATFORM_MISMATCH, "platform mismatch")
        }
        if (!hello.arch.equals(expectation.arch, ignoreCase = true)) {
            return WorkerNegotiationResult.Rejected(WorkerProtocolError.ARCH_MISMATCH, "arch mismatch")
        }
        if (hello.runtimeAbi != expectation.runtimeAbi) {
            return WorkerNegotiationResult.Rejected(WorkerProtocolError.ABI_MISMATCH, "runtime ABI mismatch")
        }
        if (hello.modelSchema != expectation.modelSchema) {
            return WorkerNegotiationResult.Rejected(WorkerProtocolError.MODEL_SCHEMA_MISMATCH, "model schema mismatch")
        }
        if (hello.sampleLayout != expectation.sampleLayout) {
            return WorkerNegotiationResult.Rejected(WorkerProtocolError.SAMPLE_LAYOUT_MISMATCH, "sample layout mismatch")
        }
        if (hello.artifact != expectation.artifact) {
            return WorkerNegotiationResult.Rejected(WorkerProtocolError.ARTIFACT_MISMATCH, "artifact identity mismatch")
        }
        if (expectation.minMinor < WORKER_MIN_MINOR || expectation.maxMinor < expectation.minMinor || expectation.maxMinor > WORKER_MAX_MINOR) {
            return WorkerNegotiationResult.Rejected(WorkerProtocolError.UNSUPPORTED_MINOR, "invalid host minor protocol range")
        }
        if (hello.minor < WORKER_MIN_MINOR || hello.minor < expectation.minMinor) {
            return WorkerNegotiationResult.Rejected(
                WorkerProtocolError.UNSUPPORTED_MINOR,
                "worker minor ${hello.minor} is below supported minimum ${maxOf(expectation.minMinor, WORKER_MIN_MINOR)}",
            )
        }
        val chosenMinor = minOf(expectation.maxMinor, hello.minor)
        if (chosenMinor < expectation.minMinor || chosenMinor < WORKER_MIN_MINOR) {
            return WorkerNegotiationResult.Rejected(WorkerProtocolError.UNSUPPORTED_MINOR, "no compatible minor protocol")
        }
        // Feature negotiation requires both sides' required features to be supported by the other.
        if (expectation.requiredFeatures.any { it !in hello.supportedFeatures }) {
            return WorkerNegotiationResult.Rejected(WorkerProtocolError.FEATURE_MISMATCH, "worker lacks a required host feature")
        }
        if (expectation.requiredFeatures.any { it !in expectation.supportedFeatures } ||
            hello.requiredFeatures.any { it !in hello.supportedFeatures } ||
            hello.requiredFeatures.any { it !in expectation.supportedFeatures }
        ) {
            return WorkerNegotiationResult.Rejected(WorkerProtocolError.FEATURE_MISMATCH, "required feature is not mutually supported")
        }
        for (feature in expectation.requiredFeatures + hello.requiredFeatures) {
            if (!FEATURE_REGEX.matches(feature)) {
                return WorkerNegotiationResult.Rejected(WorkerProtocolError.FEATURE_MISMATCH, "invalid feature '$feature'")
            }
        }
        val hostLimitsProblem = expectation.limits.validate()
        if (hostLimitsProblem != null) {
            return WorkerNegotiationResult.Rejected(hostLimitsProblem, "host limits are invalid")
        }
        val chosenLimits = WorkerLimits.tightened(expectation.limits, hello.limits)
        if (chosenLimits.validate() != null) {
            return WorkerNegotiationResult.Rejected(WorkerProtocolError.INVALID_LIMIT, "negotiated limits are invalid")
        }
        val features = LinkedHashSet<String>()
        for (feature in expectation.supportedFeatures) if (feature in hello.supportedFeatures) features.add(feature)
        features.addAll(expectation.requiredFeatures)
        features.addAll(hello.requiredFeatures)
        val accepted = WorkerAccepted(
            chosenMinor = chosenMinor,
            features = features,
            limits = chosenLimits,
        )
        return WorkerNegotiationResult.Accepted(hello, accepted, chosenMinor, features, chosenLimits)
    }

    /** Worker-side validation of the host's Accepted frame. Returns null when valid. */
    fun validateAccepted(hello: WorkerHello, accepted: WorkerAccepted): String? {
        if (accepted.chosenMinor < WORKER_MIN_MINOR || accepted.chosenMinor > WORKER_MAX_MINOR || accepted.chosenMinor > hello.minor) {
            return "chosenMinor ${accepted.chosenMinor} is outside [$WORKER_MIN_MINOR, ${minOf(hello.minor, WORKER_MAX_MINOR)}]"
        }
        if (accepted.features.size > 64) return "too many accepted features"
        if (accepted.limits.validate() != null) return "accepted limits are invalid"
        if (accepted.features.any { it !in hello.supportedFeatures }) return "accepted feature is not advertised by worker"
        if (hello.requiredFeatures.any { it !in accepted.features }) return "accepted features miss worker required feature"
        if (accepted.limits.maxControlFrameBytes > hello.limits.maxControlFrameBytes ||
            accepted.limits.maxBinaryFrameBytes > hello.limits.maxBinaryFrameBytes ||
            accepted.limits.maxSlots > hello.limits.maxSlots ||
            accepted.limits.maxTensorBytes > hello.limits.maxTensorBytes ||
            accepted.limits.maxQueueDepth > hello.limits.maxQueueDepth ||
            accepted.limits.maxLogBytes > hello.limits.maxLogBytes ||
            accepted.limits.maxStringLength > hello.limits.maxStringLength
        ) {
            return "accepted limits exceed worker limits"
        }
        return accepted.limits.validate()?.name
    }
}

// -------------------------------------------------------------------------------------------------
// Control frames
// -------------------------------------------------------------------------------------------------

sealed interface WorkerControl {
    data class HandshakeHello(val hello: WorkerHello) : WorkerControl
    data class HandshakeAccepted(val accepted: WorkerAccepted) : WorkerControl
    data class Heartbeat(val seq: Long) : WorkerControl
    data class HeartbeatAck(val seq: Long) : WorkerControl
    data class SubmitJob(
        val requestId: Long,
        val sessionId: String,
        val trackEpoch: Long,
        val generation: Long,
        val deadlineMonoMs: Long,
        val sampleStart: Long,
        val sampleCount: Int,
        val expectedDims: List<Int>,
        val artifactSha256: String,
    ) : WorkerControl

    data class JobAccepted(val requestId: Long, val slot: Int, val generation: Long) : WorkerControl
    data class JobProgress(
        val requestId: Long,
        val slot: Int,
        val epoch: Long,
        val generation: Long,
        val progressPermille: Int,
        val deadlineMonoMs: Long,
    ) : WorkerControl

    data class JobResult(
        val requestId: Long,
        val slot: Int,
        val epoch: Long,
        val generation: Long,
        val sequence: Long,
        val dims: List<Int>,
        val byteLength: Int,
    ) : WorkerControl

    data class CancelJob(val requestId: Long, val sessionId: String, val reason: String) : WorkerControl
    data class CancelAck(val requestId: Long, val generation: Long) : WorkerControl
    data class LoadModel(val artifactSha256: String, val generation: Long) : WorkerControl
    data class UnloadModel(val generation: Long) : WorkerControl
    data class ModelLoadedAck(val artifactSha256: String, val generation: Long) : WorkerControl
    data class ModelUnloadedAck(val generation: Long) : WorkerControl
    data class InputTensor(val descriptor: WorkerSlotDescriptor) : WorkerControl
    data class SlotAck(
        val requestId: Long,
        val slot: Int,
        val generation: Long,
        val kind: WorkerSlotKind,
        val ownershipToken: Long,
        val accepted: Boolean,
        val error: String? = null,
    ) : WorkerControl
    data class Error(val requestId: Long?, val code: String, val message: String) : WorkerControl
}

object WorkerControlCodec {
    private val HEX64 = Regex("^[0-9a-f]{64}$")

    fun encode(control: WorkerControl): String {
        if (control is WorkerControl.HandshakeHello) {
            return String(WorkerHandshakeCodec.encodeHello(control.hello), StandardCharsets.UTF_8)
        }
        if (control is WorkerControl.HandshakeAccepted) {
            return String(WorkerHandshakeCodec.encodeAccepted(control.accepted), StandardCharsets.UTF_8)
        }
        val obj = buildJsonObject {
            when (control) {
                is WorkerControl.HandshakeHello, is WorkerControl.HandshakeAccepted -> Unit
                is WorkerControl.Heartbeat -> {
                    put("type", "heartbeat")
                    put("seq", control.seq)
                }
                is WorkerControl.HeartbeatAck -> {
                    put("type", "heartbeatAck")
                    put("seq", control.seq)
                }
                is WorkerControl.SubmitJob -> {
                    put("type", "submitJob")
                    put("requestId", control.requestId)
                    put("sessionId", control.sessionId)
                    put("trackEpoch", control.trackEpoch)
                    put("generation", control.generation)
                    put("deadlineMonoMs", control.deadlineMonoMs)
                    put("sampleStart", control.sampleStart)
                    put("sampleCount", control.sampleCount)
                    putJsonArray("expectedDims") { control.expectedDims.forEach { add(JsonPrimitive(it)) } }
                    put("artifactSha256", control.artifactSha256)
                }
                is WorkerControl.JobAccepted -> {
                    put("type", "jobAccepted")
                    put("requestId", control.requestId)
                    put("slot", control.slot)
                    put("generation", control.generation)
                }
                is WorkerControl.JobProgress -> {
                    put("type", "jobProgress")
                    put("requestId", control.requestId)
                    put("slot", control.slot)
                    put("epoch", control.epoch)
                    put("generation", control.generation)
                    put("progressPermille", control.progressPermille)
                    put("deadlineMonoMs", control.deadlineMonoMs)
                }
                is WorkerControl.JobResult -> {
                    put("type", "jobResult")
                    put("requestId", control.requestId)
                    put("slot", control.slot)
                    put("epoch", control.epoch)
                    put("generation", control.generation)
                    put("sequence", control.sequence)
                    putJsonArray("dims") { control.dims.forEach { add(JsonPrimitive(it)) } }
                    put("byteLength", control.byteLength)
                }
                is WorkerControl.CancelJob -> {
                    put("type", "cancelJob")
                    put("requestId", control.requestId)
                    put("sessionId", control.sessionId)
                    put("reason", control.reason)
                }
                is WorkerControl.CancelAck -> {
                    put("type", "cancelAck")
                    put("requestId", control.requestId)
                    put("generation", control.generation)
                }
                is WorkerControl.LoadModel -> {
                    put("type", "loadModel")
                    put("artifactSha256", control.artifactSha256)
                    put("generation", control.generation)
                }
                is WorkerControl.UnloadModel -> {
                    put("type", "unloadModel")
                    put("generation", control.generation)
                }
                is WorkerControl.ModelLoadedAck -> {
                    put("type", "modelLoadedAck")
                    put("artifactSha256", control.artifactSha256)
                    put("generation", control.generation)
                }
                is WorkerControl.ModelUnloadedAck -> {
                    put("type", "modelUnloadedAck")
                    put("generation", control.generation)
                }
                is WorkerControl.InputTensor -> {
                    put("type", "inputTensor")
                    WorkerJson.encodeSlotDescriptor(this, "descriptor", control.descriptor)
                }
                is WorkerControl.SlotAck -> {
                    put("type", "slotAck")
                    put("requestId", control.requestId)
                    put("slot", control.slot)
                    put("generation", control.generation)
                    put("kind", control.kind.wire)
                    put("ownershipToken", control.ownershipToken)
                    put("accepted", control.accepted)
                    if (control.error == null) put("error", JsonNull) else put("error", control.error)
                }
                is WorkerControl.Error -> {
                    put("type", "error")
                    if (control.requestId == null) put("requestId", JsonNull) else put("requestId", control.requestId)
                    put("code", control.code)
                    put("message", control.message)
                }
            }
        }
        validateControl(control)
        return obj.toString()
    }

    fun decode(json: String, limits: WorkerLimits): WorkerControl {
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        val obj = WorkerJson.parseObject(bytes, limits.maxControlFrameBytes)
        val type = WorkerJson.str(obj, "type", 32)
        val control: WorkerControl = when (type) {
            "hello" -> WorkerControl.HandshakeHello(WorkerHandshakeCodec.decodeHello(bytes, limits.maxControlFrameBytes))
            "accepted" -> WorkerControl.HandshakeAccepted(WorkerHandshakeCodec.decodeAccepted(bytes, limits.maxControlFrameBytes))
            "heartbeat" -> {
                WorkerJson.requireOnly(obj, setOf("type", "seq"))
                WorkerControl.Heartbeat(WorkerJson.longVal(obj, "seq", 0L, Long.MAX_VALUE))
            }
            "heartbeatAck" -> {
                WorkerJson.requireOnly(obj, setOf("type", "seq"))
                WorkerControl.HeartbeatAck(WorkerJson.longVal(obj, "seq", 0L, Long.MAX_VALUE))
            }
            "submitJob" -> {
                WorkerJson.requireOnly(
                    obj,
                    setOf(
                        "type", "requestId", "sessionId", "trackEpoch", "generation", "deadlineMonoMs",
                        "sampleStart", "sampleCount", "expectedDims", "artifactSha256",
                    ),
                )
                val sha = WorkerJson.str(obj, "artifactSha256", 64)
                if (!HEX64.matches(sha)) throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "invalid artifact sha256")
                WorkerControl.SubmitJob(
                    requestId = WorkerJson.longVal(obj, "requestId", 1L, Long.MAX_VALUE),
                    sessionId = WorkerJson.safeId(obj, "sessionId", 128),
                    trackEpoch = WorkerJson.longVal(obj, "trackEpoch", 0L, Long.MAX_VALUE),
                    generation = WorkerJson.longVal(obj, "generation", 0L, Long.MAX_VALUE),
                    deadlineMonoMs = WorkerJson.longVal(obj, "deadlineMonoMs", 0L, Long.MAX_VALUE),
                    sampleStart = WorkerJson.longVal(obj, "sampleStart", 0L, Long.MAX_VALUE),
                    sampleCount = WorkerJson.intVal(obj, "sampleCount", 1, 1_000_000),
                    expectedDims = WorkerJson.dims(obj, "expectedDims", limits.maxTensorBytes),
                    artifactSha256 = sha,
                )
            }
            "jobAccepted" -> {
                WorkerJson.requireOnly(obj, setOf("type", "requestId", "slot", "generation"))
                val slot = WorkerJson.intVal(obj, "slot", 0, Int.MAX_VALUE)
                if (slot !in 0 until limits.maxSlots) {
                    throw WorkerProtocolException(WorkerProtocolError.SLOT_OUT_OF_RANGE, "slot $slot is out of range")
                }
                WorkerControl.JobAccepted(
                    requestId = WorkerJson.longVal(obj, "requestId", 1L, Long.MAX_VALUE),
                    slot = slot,
                    generation = WorkerJson.longVal(obj, "generation", 0L, Long.MAX_VALUE),
                )
            }
            "jobProgress" -> {
                WorkerJson.requireOnly(
                    obj,
                    setOf("type", "requestId", "slot", "epoch", "generation", "progressPermille", "deadlineMonoMs"),
                )
                val slot = WorkerJson.intVal(obj, "slot", 0, Int.MAX_VALUE)
                if (slot !in 0 until limits.maxSlots) {
                    throw WorkerProtocolException(WorkerProtocolError.SLOT_OUT_OF_RANGE, "slot $slot is out of range")
                }
                WorkerControl.JobProgress(
                    requestId = WorkerJson.longVal(obj, "requestId", 1L, Long.MAX_VALUE),
                    slot = slot,
                    epoch = WorkerJson.longVal(obj, "epoch", 0L, Long.MAX_VALUE),
                    generation = WorkerJson.longVal(obj, "generation", 0L, Long.MAX_VALUE),
                    progressPermille = WorkerJson.intVal(obj, "progressPermille", 0, 1000),
                    deadlineMonoMs = WorkerJson.longVal(obj, "deadlineMonoMs", 0L, Long.MAX_VALUE),
                )
            }
            "jobResult" -> {
                WorkerJson.requireOnly(obj, setOf("type", "requestId", "slot", "epoch", "generation", "sequence", "dims", "byteLength"))
                val slot = WorkerJson.intVal(obj, "slot", 0, Int.MAX_VALUE)
                if (slot !in 0 until limits.maxSlots) {
                    throw WorkerProtocolException(WorkerProtocolError.SLOT_OUT_OF_RANGE, "slot $slot is out of range")
                }
                val dims = WorkerJson.dims(obj, "dims", limits.maxTensorBytes)
                // Parse the declared length as a bounded integer first; only the dims-derived
                // size gate determines whether it fits maxTensorBytes. A length within Int range
                // that disagrees with dims is a dimension mismatch, not an arithmetic overflow.
                val bytes = WorkerJson.intVal(obj, "byteLength", 0, Int.MAX_VALUE)
                val expectedBytes = tensorByteCount(dims)
                if (expectedBytes == null || expectedBytes > limits.maxTensorBytes.toLong()) {
                    throw WorkerProtocolException(WorkerProtocolError.OVERFLOW, "tensor dimensions overflow")
                }
                if (bytes.toLong() != expectedBytes) {
                    throw WorkerProtocolException(WorkerProtocolError.DIMENSION_MISMATCH, "byteLength does not match dims")
                }
                WorkerControl.JobResult(
                    requestId = WorkerJson.longVal(obj, "requestId", 1L, Long.MAX_VALUE),
                    slot = slot,
                    epoch = WorkerJson.longVal(obj, "epoch", 0L, Long.MAX_VALUE),
                    generation = WorkerJson.longVal(obj, "generation", 0L, Long.MAX_VALUE),
                    sequence = WorkerJson.longVal(obj, "sequence", 0L, Long.MAX_VALUE),
                    dims = dims,
                    byteLength = bytes,
                )
            }
            "cancelJob" -> {
                WorkerJson.requireOnly(obj, setOf("type", "requestId", "sessionId", "reason"))
                WorkerControl.CancelJob(
                    requestId = WorkerJson.longVal(obj, "requestId", 1L, Long.MAX_VALUE),
                    sessionId = WorkerJson.safeId(obj, "sessionId", 128),
                    reason = WorkerJson.str(obj, "reason", 256),
                )
            }
            "cancelAck" -> {
                WorkerJson.requireOnly(obj, setOf("type", "requestId", "generation"))
                WorkerControl.CancelAck(
                    requestId = WorkerJson.longVal(obj, "requestId", 1L, Long.MAX_VALUE),
                    generation = WorkerJson.longVal(obj, "generation", 0L, Long.MAX_VALUE),
                )
            }
            "loadModel" -> {
                WorkerJson.requireOnly(obj, setOf("type", "artifactSha256", "generation"))
                val sha = WorkerJson.str(obj, "artifactSha256", 64)
                if (!HEX64.matches(sha)) throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "invalid artifact sha256")
                WorkerControl.LoadModel(
                    artifactSha256 = sha,
                    generation = WorkerJson.longVal(obj, "generation", 0L, Long.MAX_VALUE),
                )
            }
            "unloadModel" -> {
                WorkerJson.requireOnly(obj, setOf("type", "generation"))
                WorkerControl.UnloadModel(WorkerJson.longVal(obj, "generation", 0L, Long.MAX_VALUE))
            }
            "modelLoadedAck" -> {
                WorkerJson.requireOnly(obj, setOf("type", "artifactSha256", "generation"))
                val sha = WorkerJson.str(obj, "artifactSha256", 64)
                if (!HEX64.matches(sha)) throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "invalid artifact sha256")
                WorkerControl.ModelLoadedAck(
                    artifactSha256 = sha,
                    generation = WorkerJson.longVal(obj, "generation", 0L, Long.MAX_VALUE),
                )
            }
            "modelUnloadedAck" -> {
                WorkerJson.requireOnly(obj, setOf("type", "generation"))
                WorkerControl.ModelUnloadedAck(WorkerJson.longVal(obj, "generation", 0L, Long.MAX_VALUE))
            }
            "inputTensor" -> {
                WorkerJson.requireOnly(obj, setOf("type", "descriptor"))
                WorkerControl.InputTensor(WorkerJson.decodeSlotDescriptor(obj, "descriptor", limits))
            }
            "slotAck" -> {
                WorkerJson.requireOnly(
                    obj,
                    setOf("type", "requestId", "slot", "generation", "kind", "ownershipToken", "accepted", "error"),
                )
                val slot = WorkerJson.intVal(obj, "slot", 0, Int.MAX_VALUE)
                if (slot !in 0 until limits.maxSlots) {
                    throw WorkerProtocolException(WorkerProtocolError.SLOT_OUT_OF_RANGE, "slot $slot is out of range")
                }
                val kindWire = WorkerJson.str(obj, "kind", 16)
                val kind = WorkerSlotKind.fromWire(kindWire)
                    ?: throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "unknown slot kind '$kindWire'")
                WorkerControl.SlotAck(
                    requestId = WorkerJson.longVal(obj, "requestId", 1L, Long.MAX_VALUE),
                    slot = slot,
                    generation = WorkerJson.longVal(obj, "generation", 0L, Long.MAX_VALUE),
                    kind = kind,
                    ownershipToken = WorkerJson.longVal(obj, "ownershipToken", 0L, Long.MAX_VALUE),
                    accepted = WorkerJson.boolVal(obj, "accepted"),
                    error = WorkerJson.optString(obj, "error", 256, allowEmpty = true),
                )
            }
            "error" -> {
                WorkerJson.requireOnly(obj, setOf("type", "requestId", "code", "message"))
                WorkerControl.Error(
                    requestId = WorkerJson.optLong(obj, "requestId", 1L, Long.MAX_VALUE),
                    code = WorkerJson.str(obj, "code", 64),
                    message = WorkerJson.str(obj, "message", 512, allowEmpty = true),
                )
            }
            else -> throw WorkerProtocolException(WorkerProtocolError.UNKNOWN_FIELD, "unknown control type '$type'")
        }
        validateControl(control)
        return control
    }

    fun validateControl(control: WorkerControl) {
        when (control) {
            is WorkerControl.HandshakeHello -> {
                WorkerHandshakeCodec.validateHello(control.hello)?.let { error -> invalid("invalid hello: $error") }
            }
            is WorkerControl.HandshakeAccepted -> {
                if (control.accepted.chosenMinor < 0) invalid("negative chosenMinor")
                if (control.accepted.limits.validate() != null) invalid("invalid accepted limits")
            }
            is WorkerControl.Heartbeat -> if (control.seq < 0) invalid("negative heartbeat sequence")
            is WorkerControl.HeartbeatAck -> if (control.seq < 0) invalid("negative heartbeat ack")
            is WorkerControl.SubmitJob -> {
                if (control.requestId < 1) invalid("requestId must be positive")
                if (!Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$").matches(control.sessionId)) invalid("invalid sessionId")
                if (control.deadlineMonoMs < 0) invalid("negative deadline")
                if (control.sampleCount !in 1..1_000_000) invalid("sampleCount out of range")
                if (control.expectedDims.isEmpty() || control.expectedDims.size > 4 || control.expectedDims.any { it <= 0 }) invalid("invalid expected dims")
                if (!HEX64.matches(control.artifactSha256)) invalid("invalid artifact sha256")
            }
            is WorkerControl.JobAccepted -> {
                if (control.requestId < 1 || control.slot < 0) invalid("invalid jobAccepted")
            }
            is WorkerControl.JobProgress -> {
                if (control.requestId < 1 || control.slot < 0 || control.progressPermille !in 0..1000) invalid("invalid jobProgress")
            }
            is WorkerControl.JobResult -> {
                if (control.requestId < 1 || control.slot < 0 || control.sequence < 0) invalid("invalid jobResult")
                val expected = tensorByteCount(control.dims)
                if (expected == null || expected != control.byteLength.toLong() || control.byteLength < 0) invalid("invalid jobResult dims")
            }
            is WorkerControl.CancelJob -> {
                if (control.requestId < 1) invalid("invalid cancelJob requestId")
                if (!Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$").matches(control.sessionId)) invalid("invalid sessionId")
            }
            is WorkerControl.CancelAck -> {
                if (control.requestId < 1 || control.generation < 0) invalid("invalid cancelAck")
            }
            is WorkerControl.LoadModel -> if (!HEX64.matches(control.artifactSha256) || control.generation < 0) invalid("invalid loadModel")
            is WorkerControl.UnloadModel -> if (control.generation < 0) invalid("invalid unloadModel")
            is WorkerControl.ModelLoadedAck -> {
                if (!HEX64.matches(control.artifactSha256) || control.generation < 0) invalid("invalid modelLoadedAck")
            }
            is WorkerControl.ModelUnloadedAck -> if (control.generation < 0) invalid("invalid modelUnloadedAck")
            is WorkerControl.InputTensor -> {
                val d = control.descriptor
                if (d.requestId < 1 || d.epoch < 0 || d.generation < 0 || d.ownershipToken < 0 || d.byteLength < 0) {
                    invalid("invalid input tensor descriptor")
                }
                val expected = tensorByteCount(d.dims) ?: invalid("invalid input tensor descriptor dims")
                if (expected != d.byteLength.toLong()) invalid("input tensor descriptor byteLength mismatch")
            }
            is WorkerControl.SlotAck -> {
                if (control.requestId < 1 || control.slot < 0 || control.generation < 0 || control.ownershipToken < 0) {
                    invalid("invalid slotAck")
                }
                if (control.error != null && control.error.length > 256) invalid("invalid slotAck error")
            }
            is WorkerControl.Error -> if (control.code.isEmpty() || control.code.length > 64) invalid("invalid error code")
        }
    }

    private fun invalid(message: String): Nothing = throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, message)
}

// -------------------------------------------------------------------------------------------------
// Binary tensor frames and bounded framing codec
// -------------------------------------------------------------------------------------------------

private const val FRAME_KIND_CONTROL = 1
private const val FRAME_KIND_TENSOR = 2
private const val TENSOR_HEADER_VERSION = 1

data class WorkerTensorFrame(
    val requestId: Long,
    val slot: Int,
    val epoch: Long,
    val generation: Long,
    val sequence: Long,
    val dims: List<Int>,
    val data: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WorkerTensorFrame) return false
        return requestId == other.requestId && slot == other.slot && epoch == other.epoch &&
            generation == other.generation && sequence == other.sequence && dims == other.dims &&
            data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = requestId.hashCode()
        result = 31 * result + slot
        result = 31 * result + epoch.hashCode()
        result = 31 * result + generation.hashCode()
        result = 31 * result + sequence.hashCode()
        result = 31 * result + dims.hashCode()
        result = 31 * result + data.contentHashCode()
        return result
    }
}

sealed interface WorkerFrame {
    data class Control(val control: WorkerControl) : WorkerFrame
    data class Tensor(val tensor: WorkerTensorFrame) : WorkerFrame
}

fun tensorElementCount(dims: List<Int>): Long? {
    if (dims.isEmpty() || dims.size > 4) return null
    var count = 1L
    for (dim in dims) {
        if (dim <= 0 || dim > 1_000_000) return null
        if (count > Long.MAX_VALUE / dim) return null
        count *= dim
    }
    return count
}

fun tensorByteCount(dims: List<Int>): Long? {
    val count = tensorElementCount(dims) ?: return null
    if (count > Long.MAX_VALUE / 4L) return null
    return count * 4L
}

class WorkerCodec(val limits: WorkerLimits = WorkerLimits()) {
    init {
        require(limits.validate() == null) { "invalid worker limits: ${limits.validate()}" }
    }

    fun encodeFrame(frame: WorkerFrame): ByteArray {
        val encoded: Triple<Int, ByteArray, Int> = when (frame) {
            is WorkerFrame.Control -> {
                when (val control = frame.control) {
                    is WorkerControl.InputTensor -> {
                        control.descriptor.validate(limits)?.let { error ->
                            throw WorkerProtocolException(error, "input tensor descriptor violates worker limits")
                        }
                    }
                    is WorkerControl.SlotAck -> {
                        if (control.slot !in 0 until limits.maxSlots) {
                            throw WorkerProtocolException(WorkerProtocolError.SLOT_OUT_OF_RANGE, "slot ${control.slot} is out of range")
                        }
                    }
                    else -> Unit
                }
                val json = WorkerControlCodec.encode(frame.control).toByteArray(StandardCharsets.UTF_8)
                if (json.size + 1 > limits.maxControlFrameBytes) {
                    throw WorkerProtocolException(WorkerProtocolError.FRAME_TOO_LARGE, "control frame exceeds maxControlFrameBytes")
                }
                Triple(FRAME_KIND_CONTROL, json, limits.maxControlFrameBytes)
            }
            is WorkerFrame.Tensor -> {
                Triple(FRAME_KIND_TENSOR, encodeTensorBody(frame.tensor), limits.maxBinaryFrameBytes)
            }
        }
        val kind = encoded.first
        val body = encoded.second
        val maxBytes = encoded.third
        val payloadLength = 1 + body.size
        if (payloadLength > maxBytes) {
            throw WorkerProtocolException(WorkerProtocolError.FRAME_TOO_LARGE, "frame exceeds $maxBytes bytes")
        }
        if (payloadLength > Int.MAX_VALUE - 4) {
            throw WorkerProtocolException(WorkerProtocolError.OVERFLOW, "frame length overflows")
        }
        val out = ByteArray(4 + payloadLength)
        ByteBuffer.wrap(out).putInt(payloadLength)
        out[4] = kind.toByte()
        body.copyInto(out, 5)
        return out
    }

    fun decodeFrame(bytes: ByteArray): WorkerFrame {
        if (bytes.size < 4) throw WorkerProtocolException(WorkerProtocolError.TRUNCATED, "frame header is truncated")
        val length = ByteBuffer.wrap(bytes, 0, 4).int
        val globalMax = maxOf(limits.maxControlFrameBytes, limits.maxBinaryFrameBytes)
        if (length <= 0) throw WorkerProtocolException(WorkerProtocolError.MALFORMED, "non-positive frame length")
        if (length > globalMax) throw WorkerProtocolException(WorkerProtocolError.FRAME_TOO_LARGE, "frame length $length exceeds limit $globalMax")
        if (bytes.size < 4 + length) throw WorkerProtocolException(WorkerProtocolError.TRUNCATED, "frame body is truncated")
        if (bytes.size != 4 + length) throw WorkerProtocolException(WorkerProtocolError.MALFORMED, "trailing bytes after frame")
        return decodePayload(bytes, 4, length)
    }

    fun readFrame(input: InputStream): WorkerFrame? {
        val first = input.read()
        if (first < 0) return null
        val header = ByteArray(4)
        header[0] = first.toByte()
        readExact(input, header, 1, 3)
        val length = ByteBuffer.wrap(header).int
        val globalMax = maxOf(limits.maxControlFrameBytes, limits.maxBinaryFrameBytes)
        if (length <= 0) throw WorkerProtocolException(WorkerProtocolError.MALFORMED, "non-positive frame length")
        if (length > globalMax) {
            throw WorkerProtocolException(WorkerProtocolError.FRAME_TOO_LARGE, "frame length $length exceeds limit $globalMax")
        }
        val kindByte = input.read()
        if (kindByte < 0) throw WorkerProtocolException(WorkerProtocolError.TRUNCATED, "frame kind is truncated")
        val bodyLength = length - 1
        val perKindLimit = when (kindByte) {
            FRAME_KIND_CONTROL -> limits.maxControlFrameBytes
            FRAME_KIND_TENSOR -> limits.maxBinaryFrameBytes
            else -> throw WorkerProtocolException(WorkerProtocolError.MALFORMED, "unknown frame kind $kindByte")
        }
        if (bodyLength + 1 > perKindLimit) {
            throw WorkerProtocolException(WorkerProtocolError.FRAME_TOO_LARGE, "frame exceeds kind limit $perKindLimit")
        }
        val payload = ByteArray(length)
        payload[0] = kindByte.toByte()
        readExact(input, payload, 1, bodyLength)
        return decodePayload(payload, 0, length)
    }

    fun writeFrame(output: OutputStream, frame: WorkerFrame) {
        output.write(encodeFrame(frame))
        output.flush()
    }

    private fun decodePayload(payload: ByteArray, offset: Int, length: Int): WorkerFrame {
        val kind = payload[offset].toInt() and 0xff
        val bodyOffset = offset + 1
        val bodyLength = length - 1
        return when (kind) {
            FRAME_KIND_CONTROL -> {
                if (length > limits.maxControlFrameBytes) {
                    throw WorkerProtocolException(WorkerProtocolError.FRAME_TOO_LARGE, "control frame exceeds limit")
                }
                val json = String(payload, bodyOffset, bodyLength, StandardCharsets.UTF_8)
                WorkerFrame.Control(WorkerControlCodec.decode(json, limits))
            }
            FRAME_KIND_TENSOR -> {
                if (length > limits.maxBinaryFrameBytes) {
                    throw WorkerProtocolException(WorkerProtocolError.FRAME_TOO_LARGE, "binary frame exceeds limit")
                }
                WorkerFrame.Tensor(decodeTensorBody(payload, bodyOffset, bodyLength))
            }
            else -> throw WorkerProtocolException(WorkerProtocolError.MALFORMED, "unknown frame kind $kind")
        }
    }

    private fun encodeTensorBody(tensor: WorkerTensorFrame): ByteArray {
        if (tensor.slot !in 0 until limits.maxSlots) {
            throw WorkerProtocolException(WorkerProtocolError.SLOT_OUT_OF_RANGE, "slot ${tensor.slot} is out of range")
        }
        if (tensor.requestId < 1 || tensor.epoch < 0 || tensor.generation < 0 || tensor.sequence < 0) {
            throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "invalid tensor identifiers")
        }
        val expectedBytes = tensorByteCount(tensor.dims)
            ?: throw WorkerProtocolException(WorkerProtocolError.DIMENSION_MISMATCH, "invalid tensor dimensions")
        if (expectedBytes > limits.maxTensorBytes.toLong()) {
            throw WorkerProtocolException(WorkerProtocolError.FRAME_TOO_LARGE, "tensor exceeds maxTensorBytes")
        }
        if (tensor.data.size.toLong() != expectedBytes) {
            throw WorkerProtocolException(WorkerProtocolError.DIMENSION_MISMATCH, "tensor data size does not match dims")
        }
        if (expectedBytes > (Int.MAX_VALUE - 64).toLong()) throw WorkerProtocolException(WorkerProtocolError.OVERFLOW, "tensor too large")
        val headerSize = 4 + 8 + 4 + 8 + 8 + 8 + 1 + tensor.dims.size * 4 + 4
        val buffer = ByteBuffer.allocate(headerSize + tensor.data.size).order(ByteOrder.BIG_ENDIAN)
        buffer.put(TENSOR_HEADER_VERSION.toByte())
        buffer.put(0) // reserved: pointer/direct-memory fields are forbidden
        buffer.putShort(0)
        buffer.putLong(tensor.requestId)
        buffer.putInt(tensor.slot)
        buffer.putLong(tensor.epoch)
        buffer.putLong(tensor.generation)
        buffer.putLong(tensor.sequence)
        buffer.put(tensor.dims.size.toByte())
        for (dim in tensor.dims) buffer.putInt(dim)
        buffer.putInt(tensor.data.size)
        buffer.put(tensor.data)
        return buffer.array()
    }

    private fun decodeTensorBody(payload: ByteArray, offset: Int, length: Int): WorkerTensorFrame {
        if (length < 4) throw WorkerProtocolException(WorkerProtocolError.TRUNCATED, "tensor header is truncated")
        val buffer = ByteBuffer.wrap(payload, offset, length).order(ByteOrder.BIG_ENDIAN)
        val version = buffer.get().toInt() and 0xff
        if (version != TENSOR_HEADER_VERSION) {
            throw WorkerProtocolException(WorkerProtocolError.MALFORMED, "unsupported tensor header version $version")
        }
        val reserved = buffer.get().toInt() and 0xff
        val flags = buffer.getShort().toInt() and 0xffff
        if (reserved != 0 || flags != 0) {
            throw WorkerProtocolException(WorkerProtocolError.POINTER_FORBIDDEN, "tensor header reserved/pointer fields must be zero")
        }
        if (buffer.remaining() < 8 + 4 + 8 + 8 + 8 + 1) {
            throw WorkerProtocolException(WorkerProtocolError.TRUNCATED, "tensor header is truncated")
        }
        val requestId = buffer.long
        val slot = buffer.int
        val epoch = buffer.long
        val generation = buffer.long
        val sequence = buffer.long
        val rank = buffer.get().toInt() and 0xff
        if (rank !in 1..4) throw WorkerProtocolException(WorkerProtocolError.DIMENSION_MISMATCH, "invalid tensor rank $rank")
        if (buffer.remaining() < rank * 4 + 4) throw WorkerProtocolException(WorkerProtocolError.TRUNCATED, "tensor dims truncated")
        val dims = ArrayList<Int>(rank)
        for (i in 0 until rank) dims.add(buffer.int)
        val byteLength = buffer.int
        if (slot !in 0 until limits.maxSlots) {
            throw WorkerProtocolException(WorkerProtocolError.SLOT_OUT_OF_RANGE, "slot $slot is out of range")
        }
        if (requestId < 1 || epoch < 0 || generation < 0 || sequence < 0) {
            throw WorkerProtocolException(WorkerProtocolError.INVALID_FIELD, "invalid tensor identifiers")
        }
        val expectedBytes = tensorByteCount(dims)
            ?: throw WorkerProtocolException(WorkerProtocolError.DIMENSION_MISMATCH, "invalid tensor dimensions")
        if (expectedBytes > limits.maxTensorBytes.toLong()) {
            throw WorkerProtocolException(WorkerProtocolError.FRAME_TOO_LARGE, "tensor exceeds maxTensorBytes")
        }
        if (byteLength < 0 || byteLength.toLong() != expectedBytes) {
            throw WorkerProtocolException(WorkerProtocolError.DIMENSION_MISMATCH, "tensor byteLength does not match dims")
        }
        if (buffer.remaining() != byteLength) {
            throw WorkerProtocolException(WorkerProtocolError.TRUNCATED, "tensor payload length mismatch")
        }
        val data = ByteArray(byteLength)
        buffer.get(data)
        return WorkerTensorFrame(requestId, slot, epoch, generation, sequence, dims, data)
    }

    private fun readExact(input: InputStream, buffer: ByteArray, offset: Int, length: Int) {
        var read = 0
        while (read < length) {
            val n = try {
                input.read(buffer, offset + read, length - read)
            } catch (_: EOFException) {
                -1
            }
            if (n < 0) throw WorkerProtocolException(WorkerProtocolError.TRUNCATED, "stream ended mid-frame")
            if (n == 0) continue
            read += n
        }
    }
}
