package win.milmanart.xmusic.ml

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.platformLocked
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.UUID

/**
 * Status of the native Windows ONNX Runtime + DirectML adapter.
 * [wired] is false until a verified ORT build with DmlExecutionProvider is actually loadable and
 * probed; mere presence of a JVM ORT dependency would NOT be proof of DirectML support.
 */
data class DirectMlAdapterStatus(
    val wired: Boolean,
    val ortAvailable: Boolean,
    val directMlProviderAvailable: Boolean,
    val runtimeVersion: String = "",
    val driverVersion: String = "",
    val deviceName: String = "",
    val reasonCode: ReasonCode? = null,
    val message: String = "",
) {
    val ready: Boolean get() = wired && ortAvailable && directMlProviderAvailable
}

/**
 * Contract for the Windows DirectML ML bridge (ORT + DirectML via a verified native/JNI shim).
 *
 * The reference workflow to preserve when wiring this adapter: instantiate the ORT session with
 * the DirectML EP, disable memory-pattern optimization and use sequential execution for DML
 * (mirrors `xmusic/separation/mdx.py`), expose the discovered GPU as a [ComputeDevice] with
 * [Backend.ORT_DML], and only report [PlacementStatus.Verified] after profiler or strict-run
 * evidence. STFT/iSTFT and 48 kHz grid conversion stay in the audio adapter (xcore), not here.
 */
interface WindowsDirectMlBridge : MlRuntime {
    /** Current adapter status (never throws; unwired stub returns wired=false). */
    suspend fun adapterStatus(): DirectMlAdapterStatus

    /** Devices discovered by a wired bridge; empty while unwired. */
    suspend fun devices(): List<ComputeDevice>

    /** Capability states this adapter can honestly publish for Focus on the current desktop host. */
    fun capabilityStates(): Map<FeatureKey, FeatureState>
}

/**
 * Default desktop implementation: an honest stub. It bundles no ONNX Runtime / DirectML native
 * dependency, performs no probing of GPU drivers, and reports every DirectML-dependent Focus
 * capability as Unavailable until a real bridge is wired (separate adapter task).
 */
object UnwiredWindowsDirectMlBridge : WindowsDirectMlBridge {
    override val id: String = "windows-directml-unwired"
    override val version: String = "0.0.0-stub"

    override suspend fun adapterStatus(): DirectMlAdapterStatus = DirectMlAdapterStatus(
        wired = false,
        ortAvailable = false,
        directMlProviderAvailable = false,
        reasonCode = ReasonCode.ADAPTER_NOT_WIRED,
        message = MESSAGE,
    )

    override suspend fun devices(): List<ComputeDevice> = emptyList()

    override suspend fun probe(): RuntimeProbe = RuntimeProbe(
        runtimeId = id,
        runtimeVersion = version,
        available = false,
        devices = emptyList(),
        detail = "DirectML bridge stub",
        unavailableReason = MESSAGE,
    )

    override fun supports(model: ModelDescriptor, device: ComputeDevice): RuntimeSupport =
        RuntimeSupport.Unsupported("adapter_not_wired", MESSAGE)

    override suspend fun load(model: VerifiedModel, device: ComputeDevice, options: LoadOptions): MlSession {
        throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, MESSAGE)
    }

    override fun capabilityStates(): Map<FeatureKey, FeatureState> {
        val isWindows = Platform.name.lowercase().let { it.contains("windows") || it.contains("win") }
        val gpuState = if (isWindows) {
            FeatureState.Unavailable(
                ReasonCode.ADAPTER_NOT_WIRED,
                "Windows DirectML bridge is not wired yet: no verified ORT + DirectML provider is available",
            )
        } else {
            FeatureState.Unavailable(
                ReasonCode.PLATFORM_UNSUPPORTED,
                "DirectML is a Windows technology; this desktop host has no DirectML bridge",
            )
        }
        return linkedMapOf(
            FeatureKey.FOCUS_LOCAL to FeatureState.Unavailable(
                ReasonCode.ADAPTER_NOT_WIRED,
                "Local Focus on desktop needs the wired ORT + DirectML bridge (or a reachable Focus host)",
            ),
            FeatureKey.FOCUS_GPU to gpuState,
            FeatureKey.FOCUS_NPU to FeatureState.Unavailable(
                ReasonCode.PLATFORM_UNSUPPORTED,
                "NPU acceleration is not part of the Windows DirectML adapter",
            ),
        )
    }

    const val MESSAGE: String = "ORT + DirectML bridge is not wired yet"
}

// -------------------------------------------------------------------------------------------------
// Wave 4a-W: wired Windows Focus worker bridge (protocol, process transport, session adapter)
// -------------------------------------------------------------------------------------------------

const val FOCUS_WORKER_PROTOCOL_MAJOR: Int = 1
const val FOCUS_WORKER_MIN_MINOR: Int = 1
const val FOCUS_WORKER_MAX_MINOR: Int = 3
const val FOCUS_WORKER_DEFAULT_MINOR: Int = 2
const val FOCUS_WORKER_ROLE: String = "focus-separation"
const val FOCUS_WORKER_RUNTIME_ABI: String = "xmusic-abi-1"
const val FOCUS_WORKER_MODEL_SCHEMA: String = "mdx-v1"

/** Protocol failure with a stable machine code (mirrors the Wave 4a-P worker error names). */
class FocusWorkerProtocolException(val code: String, message: String) : Exception("[$code] $message")

/** Mirrors Wave 4a-P [WorkerLimits] field-for-field so the native worker and supervisor agree. */
data class FocusWorkerLimits(
    val maxControlFrameBytes: Int = 64 * 1024,
    val maxBinaryFrameBytes: Int = 8 * 1024 * 1024,
    val maxSlots: Int = 2,
    val maxTensorBytes: Int = 4 * 1024 * 1024,
    val maxQueueDepth: Int = 4,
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

    fun validateProblem(): String? {
        if (maxControlFrameBytes !in 1..(4 * 1024 * 1024)) return "maxControlFrameBytes out of range"
        if (maxBinaryFrameBytes !in 1..(64 * 1024 * 1024)) return "maxBinaryFrameBytes out of range"
        if (maxSlots !in 1..64) return "maxSlots out of range"
        if (maxTensorBytes !in 1..maxBinaryFrameBytes) return "maxTensorBytes out of range"
        if (maxQueueDepth !in 1..1024) return "maxQueueDepth out of range"
        if (maxLogBytes !in 1..(1024 * 1024)) return "maxLogBytes out of range"
        if (maxStringLength !in 1..4096) return "maxStringLength out of range"
        return null
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("maxControlFrameBytes", maxControlFrameBytes)
        put("maxBinaryFrameBytes", maxBinaryFrameBytes)
        put("maxSlots", maxSlots)
        put("maxTensorBytes", maxTensorBytes)
        put("maxQueueDepth", maxQueueDepth)
        put("maxLogBytes", maxLogBytes)
        put("maxStringLength", maxStringLength)
    }

    companion object {
        fun tightened(a: FocusWorkerLimits, b: FocusWorkerLimits): FocusWorkerLimits = FocusWorkerLimits(
            maxControlFrameBytes = minOf(a.maxControlFrameBytes, b.maxControlFrameBytes),
            maxBinaryFrameBytes = minOf(a.maxBinaryFrameBytes, b.maxBinaryFrameBytes),
            maxSlots = minOf(a.maxSlots, b.maxSlots),
            maxTensorBytes = minOf(a.maxTensorBytes, b.maxTensorBytes),
            maxQueueDepth = minOf(a.maxQueueDepth, b.maxQueueDepth),
            maxLogBytes = minOf(a.maxLogBytes, b.maxLogBytes),
            maxStringLength = minOf(a.maxStringLength, b.maxStringLength),
        )

        private val LIMIT_KEYS = setOf(
            "maxControlFrameBytes", "maxBinaryFrameBytes", "maxSlots", "maxTensorBytes",
            "maxQueueDepth", "maxLogBytes", "maxStringLength",
        )

        fun parse(obj: JsonElement?): FocusWorkerLimits {
            val limitsObj = obj as? JsonObject
                ?: throw FocusWorkerProtocolException("invalid_limit", "limits must be an object")
            FocusWorkerJson.requireOnly(limitsObj, LIMIT_KEYS)
            return FocusWorkerLimits(
                maxControlFrameBytes = FocusWorkerJson.intVal(limitsObj, "maxControlFrameBytes", 1L, Int.MAX_VALUE.toLong()).toInt(),
                maxBinaryFrameBytes = FocusWorkerJson.intVal(limitsObj, "maxBinaryFrameBytes", 1L, Int.MAX_VALUE.toLong()).toInt(),
                maxSlots = FocusWorkerJson.intVal(limitsObj, "maxSlots", 1L, Int.MAX_VALUE.toLong()).toInt(),
                maxTensorBytes = FocusWorkerJson.intVal(limitsObj, "maxTensorBytes", 1L, Int.MAX_VALUE.toLong()).toInt(),
                maxQueueDepth = FocusWorkerJson.intVal(limitsObj, "maxQueueDepth", 1L, Int.MAX_VALUE.toLong()).toInt(),
                maxLogBytes = FocusWorkerJson.intVal(limitsObj, "maxLogBytes", 1L, Int.MAX_VALUE.toLong()).toInt(),
                maxStringLength = FocusWorkerJson.intVal(limitsObj, "maxStringLength", 1L, Int.MAX_VALUE.toLong()).toInt(),
            ).also { limits ->
                val problem = limits.validateProblem()
                if (problem != null) throw FocusWorkerProtocolException("invalid_limit", problem)
            }
        }
    }
}

data class FocusWorkerSampleLayout(
    val sampleRateHz: Int = 48_000,
    val channels: Int = 2,
    val framesPerChunk: Int = 1024,
    val format: String = "f32le",
) {
    fun validateProblem(): String? {
        if (sampleRateHz !in 1..384_000) return "invalid sample rate"
        if (channels !in 1..16) return "invalid channel count"
        if (framesPerChunk !in 1..1_000_000) return "invalid framesPerChunk"
        if (format != "f32le" && format != "f32be" && format != "s16le") return "invalid sample format"
        return null
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("sampleRateHz", sampleRateHz)
        put("channels", channels)
        put("framesPerChunk", framesPerChunk)
        put("format", format)
    }

    companion object {
        const val DEFAULT = "focus-standard"

        fun defaultLayout(): FocusWorkerSampleLayout = FocusWorkerSampleLayout()

        fun parse(obj: JsonElement?): FocusWorkerSampleLayout {
            val layout = obj as? JsonObject
                ?: throw FocusWorkerProtocolException("sample_layout_mismatch", "sampleLayout must be an object")
            FocusWorkerJson.requireOnly(layout, setOf("sampleRateHz", "channels", "framesPerChunk", "format"))
            val parsed = FocusWorkerSampleLayout(
                sampleRateHz = FocusWorkerJson.intVal(layout, "sampleRateHz", 1L, 384_000L).toInt(),
                channels = FocusWorkerJson.intVal(layout, "channels", 1L, 16L).toInt(),
                framesPerChunk = FocusWorkerJson.intVal(layout, "framesPerChunk", 1L, 1_000_000L).toInt(),
                format = FocusWorkerJson.str(layout, "format", 16),
            )
            val problem = parsed.validateProblem()
            if (problem != null) throw FocusWorkerProtocolException("sample_layout_mismatch", problem)
            return parsed
        }
    }
}

data class FocusWorkerArtifact(val id: String, val version: String, val sha256: String) {
    fun validateProblem(): String? {
        if (!ID.matches(id)) return "invalid artifact id"
        if (!VERSION.matches(version)) return "invalid artifact version"
        if (!SHA256.matches(sha256)) return "invalid artifact sha256"
        return null
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("version", version)
        put("sha256", sha256)
    }

    companion object {
        private val ID = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]{0,63}$")
        private val VERSION = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]{0,63}$")
        private val SHA256 = Regex("^[0-9a-f]{64}$")

        fun parse(obj: JsonElement?): FocusWorkerArtifact {
            val artifactObj = obj as? JsonObject
                ?: throw FocusWorkerProtocolException("artifact_mismatch", "artifact must be an object")
            FocusWorkerJson.requireOnly(artifactObj, setOf("id", "version", "sha256"))
            val parsed = FocusWorkerArtifact(
                id = FocusWorkerJson.str(artifactObj, "id", 64),
                version = FocusWorkerJson.str(artifactObj, "version", 64),
                sha256 = FocusWorkerJson.str(artifactObj, "sha256", 64),
            )
            val problem = parsed.validateProblem()
            if (problem != null) throw FocusWorkerProtocolException("artifact_mismatch", problem)
            return parsed
        }
    }
}

data class FocusWorkerHello(
    val protocolMajor: Int,
    val minor: Int,
    val role: String,
    val appBuild: String,
    val platform: String,
    val arch: String,
    val runtimeAbi: String,
    val modelSchema: String,
    val limits: FocusWorkerLimits,
    val nonce: String,
    val supportedFeatures: Set<String>,
    val requiredFeatures: Set<String>,
    val sampleLayout: FocusWorkerSampleLayout,
    val artifact: FocusWorkerArtifact,
) {
    fun validateProblem(): String? {
        if (protocolMajor !in 1..1024) return "invalid protocolMajor"
        if (minor !in 0..1024) return "invalid minor"
        if (appBuild.isEmpty() || appBuild.length > 256) return "invalid appBuild"
        if (platform.isEmpty() || platform.length > 64) return "invalid platform"
        if (arch.isEmpty() || arch.length > 64) return "invalid arch"
        if (runtimeAbi.isEmpty() || runtimeAbi.length > 64) return "invalid runtimeAbi"
        if (modelSchema.isEmpty() || modelSchema.length > 64) return "invalid modelSchema"
        if (nonce.isEmpty() || nonce.length > 128) return "invalid nonce"
        if (nonce.any { it.code < 0x20 || it.code > 0x7e }) return "invalid nonce"
        limits.validateProblem()?.let { return it }
        sampleLayout.validateProblem()?.let { return it }
        artifact.validateProblem()?.let { return "invalid artifact" }
        if (supportedFeatures.size > 64 || requiredFeatures.size > 64) return "too many features"
        for (f in supportedFeatures + requiredFeatures) {
            if (!FocusWorkerJson.FEATURE.matches(f)) return "invalid feature '$f'"
        }
        for (f in requiredFeatures) if (f !in supportedFeatures) return "required feature '$f' not supported"
        return null
    }

    companion object {
        private val KEYS = setOf(
            "type", "protocolMajor", "minor", "role", "appBuild", "platform", "arch", "runtimeAbi",
            "modelSchema", "limits", "nonce", "supportedFeatures", "requiredFeatures", "sampleLayout", "artifact",
        )

        fun parse(control: JsonObject): FocusWorkerHello {
            FocusWorkerJson.requireOnly(control, KEYS)
            if (FocusWorkerJson.str(control, "type", 16) != "hello") {
                throw FocusWorkerProtocolException("malformed", "expected hello message")
            }
            val hello = FocusWorkerHello(
                protocolMajor = FocusWorkerJson.intVal(control, "protocolMajor", 1L, 1024L).toInt(),
                minor = FocusWorkerJson.intVal(control, "minor", 0L, 1024L).toInt(),
                role = FocusWorkerJson.str(control, "role", 32),
                appBuild = FocusWorkerJson.str(control, "appBuild", 256),
                platform = FocusWorkerJson.str(control, "platform", 64),
                arch = FocusWorkerJson.str(control, "arch", 64),
                runtimeAbi = FocusWorkerJson.str(control, "runtimeAbi", 64),
                modelSchema = FocusWorkerJson.str(control, "modelSchema", 64),
                limits = FocusWorkerLimits.parse(control["limits"]),
                nonce = FocusWorkerJson.str(control, "nonce", 128),
                supportedFeatures = FocusWorkerJson.stringSet(control, "supportedFeatures", 64),
                requiredFeatures = FocusWorkerJson.stringSet(control, "requiredFeatures", 64),
                sampleLayout = FocusWorkerSampleLayout.parse(control["sampleLayout"]),
                artifact = FocusWorkerArtifact.parse(control["artifact"]),
            )
            hello.validateProblem()?.let { throw FocusWorkerProtocolException("malformed", "invalid hello: $it") }
            return hello
        }
    }
}

data class FocusWorkerAccepted(
    val chosenMinor: Int,
    val features: Set<String>,
    val limits: FocusWorkerLimits,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("type", "accepted")
        put("chosenMinor", chosenMinor)
        putJsonArray("features") { features.sorted().forEach { add(JsonPrimitive(it)) } }
        put("limits", limits.toJson())
    }
}

internal data class FocusWorkerErrorControl(
    val requestId: Long?,
    val code: String,
    val message: String,
)

internal object FocusWorkerJson {
    val FEATURE = Regex("^[a-z0-9][a-z0-9._-]{0,31}$")

    fun parseObject(bytes: ByteArray, maxBytes: Int): JsonObject {
        if (bytes.isEmpty() || bytes.size > maxBytes) {
            throw FocusWorkerProtocolException("frame_too_large", "control message is ${bytes.size} bytes")
        }
        val element = try {
            Json.parseToJsonElement(String(bytes, StandardCharsets.UTF_8))
        } catch (_: Throwable) {
            throw FocusWorkerProtocolException("malformed", "control message is not valid JSON")
        }
        return element as? JsonObject
            ?: throw FocusWorkerProtocolException("malformed", "control root must be an object")
    }

    fun requireOnly(obj: JsonObject, allowed: Set<String>) {
        for (key in obj.keys) {
            if (key !in allowed) throw FocusWorkerProtocolException("unknown_field", "unknown field '$key'")
        }
    }

    fun req(obj: JsonObject, key: String): JsonElement =
        obj[key] ?: throw FocusWorkerProtocolException("invalid_field", "missing field '$key'")

    fun str(obj: JsonObject, key: String, maxLen: Int = 512, allowEmpty: Boolean = false): String {
        val prim = req(obj, key) as? JsonPrimitive
            ?: throw FocusWorkerProtocolException("invalid_field", "field '$key' must be a string")
        if (!prim.isString) throw FocusWorkerProtocolException("invalid_field", "field '$key' must be a string")
        val value = prim.content
        if (!allowEmpty && value.isEmpty()) throw FocusWorkerProtocolException("invalid_field", "field '$key' is empty")
        if (value.length > maxLen) throw FocusWorkerProtocolException("invalid_field", "field '$key' is too long")
        if (value.any { it.code < 0x20 || it.code == 0x7f }) {
            throw FocusWorkerProtocolException("invalid_field", "field '$key' contains control characters")
        }
        return value
    }

    fun intVal(obj: JsonObject, key: String, min: Long, max: Long): Long {
        val prim = req(obj, key) as? JsonPrimitive
            ?: throw FocusWorkerProtocolException("invalid_field", "field '$key' must be an integer")
        if (prim.isString) throw FocusWorkerProtocolException("invalid_field", "field '$key' must be an integer")
        val raw = prim.content
        val value = raw.toLongOrNull()
            ?: throw FocusWorkerProtocolException("overflow", "field '$key' overflows")
        if (value < min || value > max) {
            throw FocusWorkerProtocolException("overflow", "field '$key' value $value is out of range")
        }
        return value
    }

    fun boolVal(obj: JsonObject, key: String): Boolean {
        val prim = req(obj, key) as? JsonPrimitive
            ?: throw FocusWorkerProtocolException("invalid_field", "field '$key' must be a boolean")
        if (prim.isString) throw FocusWorkerProtocolException("invalid_field", "field '$key' must be a boolean")
        return prim.booleanOrNull ?: throw FocusWorkerProtocolException("invalid_field", "field '$key' must be a boolean")
    }

    fun stringSet(obj: JsonObject, key: String, maxItems: Int = 64): Set<String> {
        val arr = req(obj, key) as? JsonArray
            ?: throw FocusWorkerProtocolException("invalid_field", "field '$key' must be an array")
        if (arr.size > maxItems) throw FocusWorkerProtocolException("overflow", "field '$key' has too many entries")
        val out = LinkedHashSet<String>()
        for (el in arr) {
            val prim = el as? JsonPrimitive
                ?: throw FocusWorkerProtocolException("invalid_field", "'$key' entries must be strings")
            if (!prim.isString) throw FocusWorkerProtocolException("invalid_field", "'$key' entries must be strings")
            val value = prim.content
            if (!FEATURE.matches(value)) throw FocusWorkerProtocolException("invalid_field", "invalid feature '$value'")
            if (!out.add(value)) throw FocusWorkerProtocolException("invalid_field", "duplicate feature '$value'")
        }
        return out
    }

    fun dims(obj: JsonObject, key: String, maxTensorBytes: Int): List<Int> {
        val arr = req(obj, key) as? JsonArray
            ?: throw FocusWorkerProtocolException("invalid_field", "field '$key' must be an array")
        if (arr.isEmpty() || arr.size > 4) {
            throw FocusWorkerProtocolException("dimension_mismatch", "invalid tensor rank")
        }
        val out = ArrayList<Int>(arr.size)
        var bytes = 4L
        for (el in arr) {
            val prim = el as? JsonPrimitive
                ?: throw FocusWorkerProtocolException("dimension_mismatch", "invalid dimension")
            if (prim.isString) throw FocusWorkerProtocolException("dimension_mismatch", "invalid dimension")
            val value = prim.content.toLongOrNull()
                ?: throw FocusWorkerProtocolException("overflow", "dimension overflows")
            if (value <= 0L || value > 1_000_000L) {
                throw FocusWorkerProtocolException("dimension_mismatch", "dimension out of range")
            }
            if (bytes > Long.MAX_VALUE / value) {
                throw FocusWorkerProtocolException("overflow", "tensor dimensions overflow")
            }
            bytes *= value
            out.add(value.toInt())
        }
        if (bytes > maxTensorBytes.toLong()) {
            throw FocusWorkerProtocolException("frame_too_large", "tensor exceeds maxTensorBytes")
        }
        return out
    }
}

internal sealed interface FocusWorkerIncoming {
    data class Control(val control: JsonObject) : FocusWorkerIncoming
    data class Tensor(
        val requestId: Long,
        val slot: Int,
        val epoch: Long,
        val generation: Long,
        val sequence: Long,
        val dims: List<Int>,
        val data: ByteArray,
    ) : FocusWorkerIncoming
}

internal object FocusWorkerCodec {
    private const val FRAME_KIND_CONTROL = 1
    private const val FRAME_KIND_TENSOR = 2
    private const val TENSOR_HEADER_VERSION = 1
    private val SAFE_SESSION = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")

    fun tensorByteCount(dims: List<Int>): Long? {
        if (dims.isEmpty() || dims.size > 4) return null
        var count = 1L
        for (dim in dims) {
            if (dim <= 0 || dim > 1_000_000) return null
            if (count > Long.MAX_VALUE / dim) return null
            count *= dim
        }
        if (count > Long.MAX_VALUE / 4L) return null
        return count * 4L
    }

    fun encodeControl(control: JsonObject, limits: FocusWorkerLimits): ByteArray {
        val json = control.toString().toByteArray(StandardCharsets.UTF_8)
        val payloadLength = 1 + json.size
        if (payloadLength > limits.maxControlFrameBytes) {
            throw FocusWorkerProtocolException("frame_too_large", "control frame exceeds maxControlFrameBytes")
        }
        val out = ByteArray(4 + payloadLength)
        ByteBuffer.wrap(out, 0, 4).order(ByteOrder.BIG_ENDIAN).putInt(payloadLength)
        out[4] = FRAME_KIND_CONTROL.toByte()
        json.copyInto(out, 5)
        return out
    }

    fun encodeTensor(
        requestId: Long,
        slot: Int,
        epoch: Long,
        generation: Long,
        sequence: Long,
        dims: List<Int>,
        data: ByteArray,
        limits: FocusWorkerLimits,
    ): ByteArray {
        if (slot !in 0 until limits.maxSlots) {
            throw FocusWorkerProtocolException("slot_out_of_range", "slot $slot is out of range")
        }
        if (requestId < 1 || epoch < 0 || generation < 0 || sequence < 0) {
            throw FocusWorkerProtocolException("invalid_field", "invalid tensor identifiers")
        }
        val expectedBytes = tensorByteCount(dims)
            ?: throw FocusWorkerProtocolException("dimension_mismatch", "invalid tensor dimensions")
        if (expectedBytes > limits.maxTensorBytes.toLong()) {
            throw FocusWorkerProtocolException("frame_too_large", "tensor exceeds maxTensorBytes")
        }
        if (data.size.toLong() != expectedBytes) {
            throw FocusWorkerProtocolException("dimension_mismatch", "tensor data size does not match dims")
        }
        val bodySize = 4 + 8 + 4 + 8 + 8 + 8 + 1 + dims.size * 4 + 4 + data.size
        val payloadLength = 1 + bodySize
        if (payloadLength > limits.maxBinaryFrameBytes) {
            throw FocusWorkerProtocolException("frame_too_large", "tensor frame exceeds maxBinaryFrameBytes")
        }
        val out = ByteArray(4 + payloadLength)
        val buffer = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(payloadLength)
        buffer.put(FRAME_KIND_TENSOR.toByte())
        buffer.put(TENSOR_HEADER_VERSION.toByte())
        buffer.put(0)
        buffer.putShort(0)
        buffer.putLong(requestId)
        buffer.putInt(slot)
        buffer.putLong(epoch)
        buffer.putLong(generation)
        buffer.putLong(sequence)
        buffer.put(dims.size.toByte())
        for (dim in dims) buffer.putInt(dim)
        buffer.putInt(data.size)
        buffer.put(data)
        return out
    }

    fun decodeFrame(bytes: ByteArray, limits: FocusWorkerLimits): FocusWorkerIncoming {
        if (bytes.size < 4) throw FocusWorkerProtocolException("truncated", "frame header is truncated")
        val length = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        if (length <= 0) throw FocusWorkerProtocolException("malformed", "non-positive frame length")
        val globalMax = maxOf(limits.maxControlFrameBytes, limits.maxBinaryFrameBytes)
        if (length > globalMax) {
            throw FocusWorkerProtocolException("frame_too_large", "frame length $length exceeds limit $globalMax")
        }
        if (bytes.size < 4 + length) throw FocusWorkerProtocolException("truncated", "frame body is truncated")
        if (bytes.size != 4 + length) throw FocusWorkerProtocolException("malformed", "trailing bytes after frame")
        val kind = bytes[4].toInt() and 0xff
        return when (kind) {
            FRAME_KIND_CONTROL -> {
                if (length > limits.maxControlFrameBytes) {
                    throw FocusWorkerProtocolException("frame_too_large", "control frame exceeds limit")
                }
                val body = bytes.copyOfRange(5, 4 + length)
                FocusWorkerIncoming.Control(FocusWorkerJson.parseObject(body, limits.maxControlFrameBytes))
            }
            FRAME_KIND_TENSOR -> {
                if (length > limits.maxBinaryFrameBytes) {
                    throw FocusWorkerProtocolException("frame_too_large", "binary frame exceeds limit")
                }
                decodeTensorBody(bytes, 5, length - 1, limits)
            }
            else -> throw FocusWorkerProtocolException("malformed", "unknown frame kind $kind")
        }
    }

    private fun decodeTensorBody(frame: ByteArray, offset: Int, length: Int, limits: FocusWorkerLimits): FocusWorkerIncoming.Tensor {
        if (length < 41) throw FocusWorkerProtocolException("truncated", "tensor header is truncated")
        val buffer = ByteBuffer.wrap(frame, offset, length).order(ByteOrder.BIG_ENDIAN)
        val version = buffer.get().toInt() and 0xff
        if (version != TENSOR_HEADER_VERSION) {
            throw FocusWorkerProtocolException("malformed", "unsupported tensor header version $version")
        }
        val reserved = buffer.get().toInt() and 0xff
        val flags = buffer.getShort().toInt() and 0xffff
        if (reserved != 0 || flags != 0) {
            throw FocusWorkerProtocolException("pointer_forbidden", "tensor reserved/pointer fields must be zero")
        }
        if (buffer.remaining() < 8 + 4 + 8 + 8 + 8 + 1) {
            throw FocusWorkerProtocolException("truncated", "tensor header is truncated")
        }
        val requestId = buffer.long
        val slot = buffer.int
        val epoch = buffer.long
        val generation = buffer.long
        val sequence = buffer.long
        val rank = buffer.get().toInt() and 0xff
        if (rank !in 1..4) throw FocusWorkerProtocolException("dimension_mismatch", "invalid tensor rank $rank")
        if (buffer.remaining() < rank * 4 + 4) {
            throw FocusWorkerProtocolException("truncated", "tensor dims truncated")
        }
        val dims = ArrayList<Int>(rank)
        for (i in 0 until rank) dims.add(buffer.int)
        val byteLength = buffer.int
        if (slot !in 0 until limits.maxSlots) {
            throw FocusWorkerProtocolException("slot_out_of_range", "slot $slot is out of range")
        }
        if (requestId < 1 || epoch < 0 || generation < 0 || sequence < 0) {
            throw FocusWorkerProtocolException("invalid_field", "invalid tensor identifiers")
        }
        val expectedBytes = tensorByteCount(dims)
            ?: throw FocusWorkerProtocolException("dimension_mismatch", "invalid tensor dimensions")
        if (expectedBytes > limits.maxTensorBytes.toLong()) {
            throw FocusWorkerProtocolException("frame_too_large", "tensor exceeds maxTensorBytes")
        }
        if (byteLength < 0 || byteLength.toLong() != expectedBytes) {
            throw FocusWorkerProtocolException("dimension_mismatch", "tensor byteLength does not match dims")
        }
        if (buffer.remaining() != byteLength) {
            throw FocusWorkerProtocolException("truncated", "tensor payload length mismatch")
        }
        val data = ByteArray(byteLength)
        buffer.get(data)
        return FocusWorkerIncoming.Tensor(requestId, slot, epoch, generation, sequence, dims, data)
    }

    fun floatsToBytesLe(data: FloatArray): ByteArray {
        val out = ByteArray(data.size * 4)
        val buffer = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        buffer.asFloatBuffer().put(data)
        return out
    }

    fun bytesToFloatsLe(data: ByteArray): FloatArray {
        if (data.size % 4 != 0) throw FocusWorkerProtocolException("dimension_mismatch", "tensor byte size is not a multiple of 4")
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val floats = buffer.asFloatBuffer()
        val out = FloatArray(floats.remaining())
        floats.get(out)
        return out
    }

    fun safeId(value: String, maxLen: Int = 128): Boolean =
        value.isNotEmpty() && value.length <= maxLen && SAFE_SESSION.matches(value)
}

/** Result of a timed frame read from a worker connection. */
sealed interface FocusWorkerReadResult {
    data class Frame(val bytes: ByteArray) : FocusWorkerReadResult
    data object Timeout : FocusWorkerReadResult
    data object Eof : FocusWorkerReadResult
    data class Failure(val message: String) : FocusWorkerReadResult
}

/** Bounded duplex channel to a worker child process (or a deterministic fake in tests). */
interface FocusWorkerConnection {
    val pid: Long
    fun send(frame: ByteArray)
    fun read(timeoutMs: Long): FocusWorkerReadResult
    fun isAlive(): Boolean
    fun close()
    fun destroyForcibly()
}

data class FocusWorkerLaunchSpec(
    val executable: Path,
    val arguments: List<String>,
    val environment: Map<String, String> = emptyMap(),
    val nonce: String = "",
    val artifactSha256: String = "",
    val backend: String = "",
)

fun interface FocusWorkerLauncher {
    fun launch(spec: FocusWorkerLaunchSpec): FocusWorkerConnection
}

/**
 * Default process launcher: absolute worker executable, sanitized environment, inherited pipes.
 * The native worker exits on pipe close; Windows kill-on-close Job Object assignment belongs to
 * the host launcher integration.
 */
class ProcessBuilderFocusWorkerLauncher : FocusWorkerLauncher {
    override fun launch(spec: FocusWorkerLaunchSpec): FocusWorkerConnection {
        val command = ArrayList<String>(1 + spec.arguments.size)
        command.add(spec.executable.toString())
        command.addAll(spec.arguments)
        val builder = ProcessBuilder(command)
        val env = builder.environment()
        val sanitized = sanitizeEnvironment(env)
        env.clear()
        env.putAll(sanitized)
        if (spec.environment.isNotEmpty()) env.putAll(spec.environment)
        builder.redirectError(ProcessBuilder.Redirect.DISCARD)
        val process = builder.start()
        return ProcessFocusWorkerConnection(process)
    }

    private fun sanitizeEnvironment(source: Map<String, String>): Map<String, String> {
        val allowed = setOf(
            "SystemRoot", "WINDIR", "TEMP", "TMP", "LOCALAPPDATA", "USERPROFILE",
            "NUMBER_OF_PROCESSORS", "PROCESSOR_ARCHITECTURE", "OS", "ComSpec",
        )
        val out = LinkedHashMap<String, String>()
        for ((key, value) in source) {
            if (key !in allowed) continue
            if (value.length > 4096 || value.any { it == '\u0000' || it == '\r' || it == '\n' }) continue
            out[key] = value
        }
        return out
    }
}

private class ProcessFocusWorkerConnection(private val process: Process) : FocusWorkerConnection {
    private val output = BufferedOutputStream(process.outputStream)
    private val input = BufferedInputStream(process.inputStream)
    private val lock = Any()

    override val pid: Long get() = process.pid()

    override fun send(frame: ByteArray) {
        synchronized(lock) {
            output.write(frame)
            output.flush()
        }
    }

    override fun read(timeoutMs: Long): FocusWorkerReadResult {
        return try {
            readWithDeadline(timeoutMs)
        } catch (t: Throwable) {
            FocusWorkerReadResult.Failure("read failed: ${t::class.simpleName}")
        }
    }

    @Suppress("UNREACHABLE_CODE")
    private fun readWithDeadline(timeoutMs: Long): FocusWorkerReadResult {
        val deadline = System.nanoTime() / 1_000_000L + timeoutMs.coerceAtLeast(0L)
        while (true) {
            val available = input.available()
            if (!process.isAlive && available == 0) return FocusWorkerReadResult.Eof
            if (available > 0) {
                val header = readExact(4) ?: return FocusWorkerReadResult.Eof
                val length = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN).int
                if (length <= 0 || length > 64 * 1024 * 1024) {
                    return FocusWorkerReadResult.Failure("invalid frame length $length")
                }
                val body = readExact(length) ?: return FocusWorkerReadResult.Failure("truncated frame body")
                val frame = ByteArray(4 + length)
                header.copyInto(frame, 0)
                body.copyInto(frame, 4)
                return FocusWorkerReadResult.Frame(frame)
            }
            val now = System.nanoTime() / 1_000_000L
            if (now >= deadline) return FocusWorkerReadResult.Timeout
            try {
                Thread.sleep(2L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return FocusWorkerReadResult.Failure("interrupted")
            }
        }
        return FocusWorkerReadResult.Failure("unreachable")
    }

    private fun readExact(count: Int): ByteArray? {
        val out = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = input.read(out, read, count - read)
            if (n < 0) return null
            if (n == 0) continue
            read += n
        }
        return out
    }

    override fun isAlive(): Boolean = process.isAlive

    override fun close() {
        runCatching { synchronized(lock) { output.close() } }
        runCatching {
            if (!process.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                process.destroy()
                if (!process.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)) process.destroyForcibly()
            }
        }
        runCatching { input.close() }
    }

    override fun destroyForcibly() {
        runCatching { process.toHandle().descendants().forEach { it.destroyForcibly() } }
        runCatching { process.destroyForcibly() }
        runCatching { synchronized(lock) { output.close() } }
        runCatching { input.close() }
    }
}

private fun focusWorkerDefaultPlatform(): String {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return when {
        os.contains("win") -> "windows"
        os.contains("mac") || os.contains("darwin") -> "macos"
        else -> "linux"
    }
}

private fun focusWorkerDefaultArch(): String {
    val arch = System.getProperty("os.arch").orEmpty().lowercase()
    return when (arch) {
        "amd64", "x86_64" -> "x86_64"
        "aarch64", "arm64" -> "arm64"
        else -> if (arch.isBlank()) "x86_64" else arch
    }
}

data class WindowsDirectMlBridgeConfig(
    val executable: Path? = null,
    val runtimeDir: Path? = null,
    val modelRoot: Path? = null,
    val launcher: FocusWorkerLauncher = ProcessBuilderFocusWorkerLauncher(),
    val platform: String = focusWorkerDefaultPlatform(),
    val arch: String = focusWorkerDefaultArch(),
    val appBuild: String = "xmusic-desktop",
    val runtimeAbi: String = FOCUS_WORKER_RUNTIME_ABI,
    val modelSchema: String = FOCUS_WORKER_MODEL_SCHEMA,
    val limits: FocusWorkerLimits = FocusWorkerLimits(),
    val clock: MonoClock = { Platform.monoMs() },
    val handshakeTimeoutMs: Long = 5_000L,
    val loadTimeoutMs: Long = 30_000L,
    val requestTimeoutMs: Long = 120_000L,
    val placementGraceMs: Long = 120L,
    val idleExitMs: Long = 300_000L,
    val nonceSource: () -> String = { UUID.randomUUID().toString() },
    val executableSha256: String? = null,
) {
    init {
        require(handshakeTimeoutMs > 0) { "handshakeTimeoutMs must be positive" }
        require(loadTimeoutMs > 0) { "loadTimeoutMs must be positive" }
        require(requestTimeoutMs > 0) { "requestTimeoutMs must be positive" }
        require(placementGraceMs >= 0) { "placementGraceMs must not be negative" }
        require(idleExitMs >= 0) { "idleExitMs must not be negative" }
        require(limits.validateProblem() == null) { "invalid worker limits" }
    }

    companion object {
        fun defaultWorkerPlatform(): String = focusWorkerDefaultPlatform()

        fun defaultWorkerArch(): String = focusWorkerDefaultArch()
    }
}

private data class ResolvedWorkerModel(
    val path: Path,
    val fileName: String,
    val sha256: String,
)

/**
 * Wired Windows Focus bridge: spawns the isolated `xmusic-focus-worker` process, negotiates the
 * Wave 4a-P handshake, confirms model load via a synchronous heartbeat barrier, and maps worker
 * runs onto [MlSession]. It never reports Ready from DLL presence alone: capability states stay
 * unavailable until a real model load + successful inference + placement assessment succeeded.
 */
class WiredWindowsDirectMlBridge(
    private val config: WindowsDirectMlBridgeConfig = WindowsDirectMlBridgeConfig(),
) : WindowsDirectMlBridge {
    override val id: String = "windows-directml-worker"
    override val version: String = "1.0.0"

    private val lock = Any()
    private val gate = ResourceSessionGate()
    private var lastStatus: DirectMlAdapterStatus? = null
    private var lastDevices: List<ComputeDevice> = emptyList()
    private var lastProbe: RuntimeProbe? = null
    private var lastCpuPlacement: PlacementReport? = null
    private var lastGpuPlacement: PlacementReport? = null
    private var cpuRunSucceeded: Boolean = false
    private var gpuRunSucceeded: Boolean = false

    private val isWindowsHost: Boolean
        get() = config.platform.lowercase().let { it.contains("windows") || it == "win" }

    private fun osTag(): String = if (isWindowsHost) "windows-11" else config.platform.lowercase()

    private fun probeLaunchSpec(nonce: String): FocusWorkerLaunchSpec {
        val executable = config.executable ?: throw MlException(
            MlErrorCode.RUNTIME_UNAVAILABLE,
            "Focus worker executable is not configured",
        )
        val args = ArrayList<String>()
        args += listOf(
            "--nonce", nonce,
            "--artifact-id", "probe-model",
            "--artifact-version", "0.0.0",
            "--artifact-sha256", "0".repeat(64),
            "--model-root", config.modelRoot?.toAbsolutePath()?.normalize()?.toString() ?: ".",
            "--model-file", "model.onnx",
            "--provider", "auto",
            "--idle-exit-ms", "0",
            "--host-clock-base-ms", config.clock().toString(),
            "--app-build", config.appBuild,
            "--platform", config.platform,
            "--arch", config.arch,
            "--runtime-abi", config.runtimeAbi,
            "--model-schema", config.modelSchema,
            "--role", FOCUS_WORKER_ROLE,
        )
        config.runtimeDir?.let { args += listOf("--runtime-dir", it.toAbsolutePath().normalize().toString()) }
        return FocusWorkerLaunchSpec(
            executable = executable,
            arguments = args,
            nonce = nonce,
            artifactSha256 = "0".repeat(64),
            backend = "auto",
        )
    }

    private suspend fun probeInternal(): RuntimeProbe = withContext(Dispatchers.IO) {
        if (config.executable == null) {
            return@withContext recordUnavailable(
                ReasonCode.RUNTIME_MISSING,
                "Focus worker executable is not configured",
                RuntimeProbe(
                    runtimeId = id,
                    runtimeVersion = version,
                    available = false,
                    devices = emptyList(),
                    detail = "Windows Focus worker executable is missing",
                    unavailableReason = "Focus worker executable is not configured",
                ),
            )
        }
        if (!isWindowsHost) {
            return@withContext recordUnavailable(
                ReasonCode.PLATFORM_UNSUPPORTED,
                "DirectML worker bridge is only available on Windows desktop hosts",
                RuntimeProbe(
                    runtimeId = id,
                    runtimeVersion = version,
                    available = false,
                    devices = emptyList(),
                    detail = "DirectML is Windows-only",
                    unavailableReason = "DirectML worker bridge is only available on Windows desktop hosts",
                ),
            )
        }
        val nonce = config.nonceSource()
        val spec = try {
            probeLaunchSpec(nonce)
        } catch (e: MlException) {
            return@withContext recordUnavailable(
                ReasonCode.RUNTIME_MISSING,
                e.message ?: "Focus worker executable is not configured",
                RuntimeProbe(
                    runtimeId = id,
                    runtimeVersion = version,
                    available = false,
                    devices = emptyList(),
                    detail = "Windows Focus worker executable is missing",
                    unavailableReason = e.message ?: "Focus worker executable is not configured",
                ),
            )
        }
        val probeArtifact = FocusWorkerArtifact("probe-model", "0.0.0", "0".repeat(64))
        var connection: FocusWorkerConnection? = null
        try {
            val conn = config.launcher.launch(spec)
            connection = conn
            val handshake = performHandshake(conn, spec, expectedArtifact = probeArtifact, requireBackend = "auto")
            val hello = handshake.hello
            val features = hello.supportedFeatures
            val ortVersion = features.firstOrNull { it.startsWith("runtime.ort.") }?.removePrefix("runtime.ort.").orEmpty()
            val ortAvailable = "provider.cpu" in features
            val dmlAvailable = "provider.dml" in features
            val devices = ArrayList<ComputeDevice>()
            if (ortAvailable) {
                devices.add(
                    ComputeDevice(
                        id = "windows:cpu:0:ort-cpu",
                        vendor = "ONNX Runtime",
                        arch = config.arch,
                        os = osTag(),
                        driverVersion = "",
                        runtimeVersion = ortVersion,
                        supportedPrecisions = setOf(Precision.FP32),
                        supportedFormats = setOf(ModelFormat.ONNX),
                        backend = Backend.ORT_CPU,
                        accelerator = Accelerator.CPU,
                        memoryLimitBytes = null,
                        dedicatedMemoryBytes = null,
                        socModel = "",
                        fingerprint = "ort-cpu|$ortVersion|${config.arch}",
                        extra = mapOf("runtime" to "onnxruntime-cpu"),
                    ),
                )
            }
            if (ortAvailable && dmlAvailable) {
                devices.add(
                    ComputeDevice(
                        id = "windows:gpu:0:dml",
                        vendor = "DirectML",
                        arch = config.arch,
                        os = osTag(),
                        driverVersion = "",
                        runtimeVersion = ortVersion,
                        supportedPrecisions = setOf(Precision.FP32, Precision.FP16),
                        supportedFormats = setOf(ModelFormat.ONNX),
                        backend = Backend.ORT_DML,
                        accelerator = Accelerator.GPU,
                        memoryLimitBytes = null,
                        dedicatedMemoryBytes = null,
                        socModel = "",
                        fingerprint = "ort-dml|$ortVersion|${config.arch}",
                        extra = mapOf("runtime" to "onnxruntime-directml"),
                    ),
                )
            }
            val status = DirectMlAdapterStatus(
                wired = ortAvailable,
                ortAvailable = ortAvailable,
                directMlProviderAvailable = dmlAvailable,
                runtimeVersion = ortVersion,
                driverVersion = "",
                deviceName = if (dmlAvailable) "DirectML device" else if (ortAvailable) "ORT CPU" else "",
                reasonCode = when {
                    !ortAvailable -> ReasonCode.RUNTIME_MISSING
                    !dmlAvailable -> ReasonCode.RUNTIME_MISSING
                    else -> null
                },
                message = when {
                    !ortAvailable -> "Focus worker did not report a loadable ONNX Runtime CPU provider"
                    !dmlAvailable -> "DirectML execution provider is not available"
                    else -> ""
                },
            )
            val probe = RuntimeProbe(
                runtimeId = id,
                runtimeVersion = ortVersion.ifBlank { version },
                available = ortAvailable,
                devices = devices,
                detail = if (ortAvailable) "Focus worker handshake verified ${devices.size} device(s)" else "ONNX Runtime/worker providers are unavailable",
                unavailableReason = if (ortAvailable) "" else "Focus worker did not report a loadable ONNX Runtime provider",
            )
            platformLocked(lock) {
                lastStatus = status
                lastDevices = devices
                lastProbe = probe
            }
            probe
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val message = sanitizePublicMessage(t.message ?: t::class.simpleName ?: "worker probe failed")
            val reason = if (t is java.io.IOException) ReasonCode.RUNTIME_MISSING else ReasonCode.PROBE_FAILED
            val probe = RuntimeProbe(
                runtimeId = id,
                runtimeVersion = version,
                available = false,
                devices = emptyList(),
                detail = "Focus worker probe failed",
                unavailableReason = message,
            )
            platformLocked(lock) {
                lastStatus = DirectMlAdapterStatus(
                    wired = false,
                    ortAvailable = false,
                    directMlProviderAvailable = false,
                    reasonCode = reason,
                    message = message,
                )
                lastDevices = emptyList()
                lastProbe = probe
            }
            probe
        } finally {
            runCatching { connection?.close() }
        }
    }

    private fun recordUnavailable(reason: ReasonCode, message: String, probe: RuntimeProbe): RuntimeProbe {
        platformLocked(lock) {
            lastStatus = DirectMlAdapterStatus(
                wired = false,
                ortAvailable = false,
                directMlProviderAvailable = false,
                reasonCode = reason,
                message = message,
            )
            lastDevices = emptyList()
            lastProbe = probe
        }
        return probe
    }

    override suspend fun adapterStatus(): DirectMlAdapterStatus {
        val existing = platformLocked(lock) { lastStatus }
        if (existing == null) probeInternal()
        return platformLocked(lock) {
            lastStatus ?: DirectMlAdapterStatus(
                wired = false,
                ortAvailable = false,
                directMlProviderAvailable = false,
                reasonCode = ReasonCode.PROBE_FAILED,
                message = "adapter status unavailable",
            )
        }
    }

    override suspend fun devices(): List<ComputeDevice> {
        if (platformLocked(lock) { lastStatus } == null) probeInternal()
        return platformLocked(lock) { lastDevices }
    }

    override suspend fun probe(): RuntimeProbe {
        return probeInternal()
    }

    override fun supports(model: ModelDescriptor, device: ComputeDevice): RuntimeSupport {
        if (device.accelerator == Accelerator.NPU) {
            return RuntimeSupport.Unsupported("unsupported_accelerator", "NPU acceleration is not part of the Windows DirectML adapter")
        }
        val backend = device.backend
        val supportedBackend = when (device.accelerator) {
            Accelerator.CPU -> backend in setOf(Backend.ORT_CPU, Backend.ORT_XNNPACK, Backend.CPU)
            Accelerator.GPU -> backend == Backend.ORT_DML
            Accelerator.NPU -> false
        }
        if (!supportedBackend) {
            return RuntimeSupport.Unsupported(
                "unsupported_backend",
                "device '${device.id}' backend ${backend.displayName} is not supported by the Windows worker bridge",
            )
        }
        val compat = MlCompatibility.check(model, device)
        if (!compat.compatible) return RuntimeSupport.Unsupported("incompatible", compat.summary())
        val status = platformLocked(lock) { lastStatus }
        if (status != null) {
            if (!status.ortAvailable) {
                return RuntimeSupport.Unsupported(
                    "runtime_unavailable",
                    status.message.ifBlank { "ONNX Runtime is not loadable through the Focus worker" },
                )
            }
            if (device.accelerator == Accelerator.GPU && !status.directMlProviderAvailable) {
                return RuntimeSupport.Unsupported("directml_unavailable", "DirectML execution provider is not available")
            }
        }
        return RuntimeSupport.Supported(backend, device.accelerator)
    }

    override suspend fun load(model: VerifiedModel, device: ComputeDevice, options: LoadOptions): MlSession {
        val descriptor = model.descriptor
        val compat = MlCompatibility.check(descriptor, device)
        if (!compat.compatible) throw MlException(MlErrorCode.INCOMPATIBLE_DEVICE, compat.summary())
        val support = supports(descriptor, device)
        if (support is RuntimeSupport.Unsupported) {
            val code = if (support.reasonCode == "runtime_unavailable" || support.reasonCode == "directml_unavailable") {
                MlErrorCode.RUNTIME_UNAVAILABLE
            } else if (support.reasonCode == "incompatible") {
                MlErrorCode.INCOMPATIBLE_DEVICE
            } else {
                MlErrorCode.NOT_SUPPORTED
            }
            throw MlException(code, support.message)
        }
        if (descriptor.task != ModelTask.VOCAL_SEPARATION) {
            throw MlException(MlErrorCode.NOT_SUPPORTED, "Windows Focus worker supports vocal separation models only")
        }
        val ioError = validateWorkerIo(descriptor)
        if (ioError != null) throw MlException(MlErrorCode.NOT_SUPPORTED, ioError)
        val resolved = resolveWorkerModel(model)
        val requested = options.requestedPlacement(device)
        val backend = when {
            requested.accelerator == Accelerator.CPU -> "cpu"
            requested.accelerator == Accelerator.GPU && requested.backend == Backend.ORT_DML -> "dml"
            else -> throw MlException(MlErrorCode.NOT_SUPPORTED, "requested placement ${requested.accelerator}/${requested.backend.displayName} is not supported by the Windows worker bridge")
        }
        val key = "${device.id}|${requested.accelerator.name}|${requested.provider}"
        if (!gate.tryAcquire(key)) {
            throw MlException(MlErrorCode.RESOURCE_BUSY, "device resource '$key' is already held by another session")
        }
        val nonce = config.nonceSource()
        val executable = config.executable ?: run {
            gate.release(key)
            throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker executable is not configured")
        }
        val args = ArrayList<String>()
        args += listOf(
            "--nonce", nonce,
            "--artifact-id", descriptor.id,
            "--artifact-version", descriptor.version,
            "--artifact-sha256", resolved.sha256,
            "--model-root", config.modelRoot!!.toAbsolutePath().normalize().toString(),
            "--model-file", resolved.fileName,
            "--provider", backend,
            "--idle-exit-ms", config.idleExitMs.toString(),
            "--host-clock-base-ms", config.clock().toString(),
            "--app-build", config.appBuild,
            "--platform", config.platform,
            "--arch", config.arch,
            "--runtime-abi", config.runtimeAbi,
            "--model-schema", config.modelSchema,
            "--role", FOCUS_WORKER_ROLE,
        )
        config.runtimeDir?.let { args += listOf("--runtime-dir", it.toAbsolutePath().normalize().toString()) }
        val expectedArtifact = FocusWorkerArtifact(descriptor.id, descriptor.version, resolved.sha256)
        val spec = FocusWorkerLaunchSpec(
            executable = executable,
            arguments = args,
            nonce = nonce,
            artifactSha256 = resolved.sha256,
            backend = backend,
        )
        var connection: FocusWorkerConnection? = null
        try {
            val handshake = withContext(Dispatchers.IO) {
                val conn = config.launcher.launch(spec)
                connection = conn
                val hs = performHandshake(conn, spec, expectedArtifact = expectedArtifact, requireBackend = backend)
                confirmModelLoad(conn, hs, resolved, descriptor)
                hs
            }
            return WorkerMlSession(
                bridge = this,
                connection = connection!!,
                hello = handshake.hello,
                limits = handshake.limits,
                model = model,
                device = device,
                options = options,
                requested = requested,
                backend = backend,
                resourceKey = key,
                generation = 1L,
                clock = config.clock,
                requestTimeoutMs = config.requestTimeoutMs,
                placementGraceMs = config.placementGraceMs,
            )
        } catch (e: CancellationException) {
            releaseFailedLaunch(connection, key)
            throw e
        } catch (e: MlException) {
            releaseFailedLaunch(connection, key)
            throw e
        } catch (t: Throwable) {
            releaseFailedLaunch(connection, key)
            throw MlException(
                MlErrorCode.LOAD_FAILED,
                "failed to start Focus worker: ${sanitizePublicMessage(t.message ?: t::class.simpleName ?: "worker error")}",
                t,
            )
        }
    }

    private fun releaseFailedLaunch(connection: FocusWorkerConnection?, key: String) {
        runCatching { connection?.destroyForcibly() }
        gate.release(key)
    }

    private suspend fun confirmModelLoad(
        connection: FocusWorkerConnection,
        handshake: WorkerHandshake,
        resolved: ResolvedWorkerModel,
        descriptor: ModelDescriptor,
    ) {
        val limits = handshake.limits
        val loadControl = buildJsonObject {
            put("type", "loadModel")
            put("artifactSha256", resolved.sha256)
            put("generation", 1L)
        }
        connection.send(FocusWorkerCodec.encodeControl(loadControl, limits))
        val heart = buildJsonObject {
            put("type", "heartbeat")
            put("seq", 1L)
        }
        connection.send(FocusWorkerCodec.encodeControl(heart, limits))
        val deadline = config.clock() + config.loadTimeoutMs
        while (true) {
            val remaining = deadline - config.clock()
            if (remaining <= 0) {
                throw MlException(MlErrorCode.LOAD_FAILED, "timed out waiting for Focus worker model load confirmation")
            }
            when (val read = connection.read(minOf(remaining, 100L))) {
                is FocusWorkerReadResult.Timeout -> continue
                is FocusWorkerReadResult.Eof -> throw MlException(MlErrorCode.LOAD_FAILED, "Focus worker exited during model load")
                is FocusWorkerReadResult.Failure -> throw MlException(MlErrorCode.LOAD_FAILED, "Focus worker read failed: ${read.message}")
                is FocusWorkerReadResult.Frame -> {
                    val incoming = try {
                        FocusWorkerCodec.decodeFrame(read.bytes, limits)
                    } catch (e: FocusWorkerProtocolException) {
                        throw MlException(MlErrorCode.LOAD_FAILED, "Focus worker protocol error: ${e.message}")
                    }
                    when (incoming) {
                        is FocusWorkerIncoming.Tensor -> throw MlException(MlErrorCode.LOAD_FAILED, "unexpected tensor during model load")
                        is FocusWorkerIncoming.Control -> {
                            val control = incoming.control
                            val type = control["type"] as? JsonPrimitive
                            val typeName = if (type != null && type.isString) type.content else ""
                            when (typeName) {
                                "heartbeatAck" -> {
                                    val seq = FocusWorkerJson.intVal(control, "seq", 0L, Long.MAX_VALUE)
                                    if (seq == 1L) return
                                }
                                "error" -> {
                                    val err = parseErrorControl(control)
                                    val code = if (err.requestId == null) {
                                        when (err.code) {
                                            "runtime_missing", "ort_bridge_missing", "abi_incompatible", "dml_unavailable", "cpu_provider_unavailable" ->
                                                MlErrorCode.RUNTIME_UNAVAILABLE
                                            "artifact_mismatch", "artifact_corrupt", "model_missing" -> MlErrorCode.LOAD_FAILED
                                            else -> MlErrorCode.LOAD_FAILED
                                        }
                                    } else MlErrorCode.LOAD_FAILED
                                    throw MlException(code, "Focus worker model load failed: ${err.code} ${sanitizePublicMessage(err.message)}".trim())
                                }
                                else -> Unit
                            }
                        }
                    }
                }
            }
        }
    }

    internal fun onRunSucceeded(backend: String, placement: PlacementReport) {
        platformLocked(lock) {
            if (backend == "dml") {
                lastGpuPlacement = placement
                gpuRunSucceeded = true
            } else {
                lastCpuPlacement = placement
                cpuRunSucceeded = true
            }
        }
    }

    internal fun onSessionClosed(backend: String) {
        platformLocked(lock) {
            if (backend == "dml") {
                lastGpuPlacement = null
                gpuRunSucceeded = false
            } else {
                lastCpuPlacement = null
                cpuRunSucceeded = false
            }
        }
    }

    override fun capabilityStates(): Map<FeatureKey, FeatureState> {
        val snapshot = platformLocked(lock) {
            CapabilitySnapshot(
                isWindowsHost = isWindowsHost,
                status = lastStatus,
                cpuPlacement = lastCpuPlacement,
                gpuPlacement = lastGpuPlacement,
                cpuSucceeded = cpuRunSucceeded,
                gpuSucceeded = gpuRunSucceeded,
            )
        }
        return computeCapabilityStates(snapshot)
    }

    private data class CapabilitySnapshot(
        val isWindowsHost: Boolean,
        val status: DirectMlAdapterStatus?,
        val cpuPlacement: PlacementReport?,
        val gpuPlacement: PlacementReport?,
        val cpuSucceeded: Boolean,
        val gpuSucceeded: Boolean,
    )

    private fun computeCapabilityStates(snapshot: CapabilitySnapshot): Map<FeatureKey, FeatureState> {
        val npu = FeatureState.Unavailable(
            ReasonCode.PLATFORM_UNSUPPORTED,
            "NPU acceleration is not part of the Windows DirectML adapter",
        )
        if (!snapshot.isWindowsHost) {
            return linkedMapOf(
                FeatureKey.FOCUS_LOCAL to FeatureState.Unavailable(
                    ReasonCode.PLATFORM_UNSUPPORTED,
                    "DirectML Focus worker is only available on Windows desktop hosts",
                ),
                FeatureKey.FOCUS_GPU to FeatureState.Unavailable(
                    ReasonCode.PLATFORM_UNSUPPORTED,
                    "DirectML is a Windows technology; this desktop host has no DirectML bridge",
                ),
                FeatureKey.FOCUS_NPU to npu,
            )
        }
        val status = snapshot.status
        if (status == null) {
            val pending = FeatureState.Unavailable(ReasonCode.PROBE_FAILED, "Windows Focus worker has not been probed yet")
            return linkedMapOf(
                FeatureKey.FOCUS_LOCAL to pending,
                FeatureKey.FOCUS_GPU to FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING, "DirectML has not been probed yet"),
                FeatureKey.FOCUS_NPU to npu,
            )
        }
        if (!status.ortAvailable) {
            val message = status.message.ifBlank { "ONNX Runtime is not loadable through the Focus worker" }
            return linkedMapOf(
                FeatureKey.FOCUS_LOCAL to FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING, message),
                FeatureKey.FOCUS_GPU to FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING, message),
                FeatureKey.FOCUS_NPU to npu,
            )
        }
        val gpuPlacement = snapshot.gpuPlacement
        val cpuPlacement = snapshot.cpuPlacement
        val gpuVerified = gpuPlacement?.status == PlacementStatus.Verified
        val localState: FeatureState = when {
            gpuVerified && snapshot.gpuSucceeded -> MlCapabilityStates.forPlacement(gpuPlacement!!, "GPU (DirectML)")
            cpuPlacement?.status == PlacementStatus.Verified && snapshot.cpuSucceeded ->
                MlCapabilityStates.forPlacement(cpuPlacement, "CPU (ONNX Runtime)")
            snapshot.gpuSucceeded && gpuPlacement != null ->
                MlCapabilityStates.forPlacement(gpuPlacement, "GPU (DirectML)")
            snapshot.cpuSucceeded && cpuPlacement != null ->
                MlCapabilityStates.forPlacement(cpuPlacement, "CPU (ONNX Runtime)")
            else -> FeatureState.Unavailable(
                ReasonCode.BENCHMARK_PENDING,
                "Focus model has not completed a verified inference on this bridge",
            )
        }
        val gpuState: FeatureState = when {
            !status.directMlProviderAvailable -> FeatureState.Unavailable(
                ReasonCode.RUNTIME_MISSING,
                status.message.ifBlank { "DirectML execution provider is not available" },
            )
            gpuVerified && snapshot.gpuSucceeded -> MlCapabilityStates.forPlacement(gpuPlacement!!, "GPU (DirectML)")
            snapshot.gpuSucceeded && gpuPlacement != null -> FeatureState.Unavailable(
                ReasonCode.PLACEMENT_UNVERIFIED,
                gpuPlacement.message.ifBlank { "DirectML placement is not verified" },
            )
            else -> FeatureState.Unavailable(
                ReasonCode.PLACEMENT_UNVERIFIED,
                "DirectML placement has not been verified by profiler or strict evidence",
            )
        }
        return linkedMapOf(
            FeatureKey.FOCUS_LOCAL to localState,
            FeatureKey.FOCUS_GPU to gpuState,
            FeatureKey.FOCUS_NPU to npu,
        )
    }

    private fun validateWorkerIo(descriptor: ModelDescriptor): String? {
        val io = descriptor.io
        if (io.inputs.size != 1) return "worker bridge requires exactly one FLOAT32 input tensor"
        if (io.outputs.size != 1) return "worker bridge requires exactly one FLOAT32 output tensor"
        val input = io.inputs[0]
        val output = io.outputs[0]
        if (input.dtype != DataType.FLOAT32 || output.dtype != DataType.FLOAT32) {
            return "worker bridge supports FLOAT32 tensors only"
        }
        if (input.elementCountOrNull() == null) return "worker bridge requires a static input shape"
        if (output.elementCountOrNull() == null) return "worker bridge requires a static output shape"
        if (input.shape != output.shape) return "worker bridge requires matching input and output shapes"
        return null
    }

    private fun resolveWorkerModel(model: VerifiedModel): ResolvedWorkerModel {
        val descriptor = model.descriptor
        if (descriptor.format != ModelFormat.ONNX) {
            throw MlException(MlErrorCode.NOT_SUPPORTED, "Windows Focus worker supports ONNX models only")
        }
        val primary = model.artifact(descriptor.primaryModelFile()?.name ?: "")
            ?: model.modelArtifact
        val root = config.modelRoot ?: throw MlException(
            MlErrorCode.LOAD_FAILED,
            "managed model root is not configured",
        )
        if (!isSafeManagedSegment(descriptor.id, 96)) {
            throw MlException(MlErrorCode.LOAD_FAILED, "model id is not a safe path segment")
        }
        if (!isSafeManagedSegment(descriptor.version, 96)) {
            throw MlException(MlErrorCode.LOAD_FAILED, "model version is not a safe path segment")
        }
        if (!ArtifactNames.isSafe(primary.name)) {
            throw MlException(MlErrorCode.LOAD_FAILED, "model file name is not safe")
        }
        val path = root.toAbsolutePath().normalize().resolve(descriptor.id).resolve(descriptor.version).resolve(primary.name).normalize()
        if (!path.startsWith(root.toAbsolutePath().normalize())) {
            throw MlException(MlErrorCode.LOAD_FAILED, "model path escapes the managed model root")
        }
        if (!Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw MlException(MlErrorCode.LOAD_FAILED, "verified model file is not installed in the managed store")
        }
        return ResolvedWorkerModel(path, primary.name, primary.sha256)
    }

    private fun isSafeManagedSegment(value: String, maxLen: Int): Boolean {
        if (value.isEmpty() || value.length > maxLen || value == "." || value == "..") return false
        if (value.any { it == '/' || it == '\\' || it == ':' || it.code < 0x20 || it.code == 0x7f }) return false
        return true
    }

    internal fun releaseResource(key: String) {
        gate.release(key)
    }

    private fun parseErrorControl(control: JsonObject): FocusWorkerErrorControl {
        FocusWorkerJson.requireOnly(control, setOf("type", "requestId", "code", "message"))
        val rawRequest = control["requestId"]
        val requestId = when {
            rawRequest == null || rawRequest is JsonNull -> null
            else -> {
                val prim = rawRequest as? JsonPrimitive
                    ?: throw FocusWorkerProtocolException("invalid_field", "requestId must be an integer or null")
                if (prim.isString) throw FocusWorkerProtocolException("invalid_field", "requestId must be an integer or null")
                val value = prim.content.toLongOrNull()
                    ?: throw FocusWorkerProtocolException("overflow", "requestId overflows")
                if (value < 1) throw FocusWorkerProtocolException("overflow", "requestId out of range")
                value
            }
        }
        return FocusWorkerErrorControl(
            requestId = requestId,
            code = FocusWorkerJson.str(control, "code", 64),
            message = FocusWorkerJson.str(control, "message", 512, allowEmpty = true),
        )
    }

    private fun sanitizePublicMessage(raw: String): String {
        val tokens = raw.split(' ', '\t', '\n', '\r')
        val out = ArrayList<String>(tokens.size)
        for (token in tokens) {
            if (token.isEmpty()) continue
            val looksPath = token.contains('/') || token.contains('\\') ||
                (token.length >= 2 && token[1] == ':' && token[0].isLetter()) ||
                token.contains(".onnx")
            out.add(if (looksPath) "[redacted]" else token.filter { it.code in 0x20..0x7e })
        }
        return out.joinToString(" ").take(240)
    }

    private data class WorkerHandshake(
        val hello: FocusWorkerHello,
        val limits: FocusWorkerLimits,
        val features: Set<String>,
        val chosenMinor: Int,
    )

    private suspend fun performHandshake(
        connection: FocusWorkerConnection,
        spec: FocusWorkerLaunchSpec,
        expectedArtifact: FocusWorkerArtifact,
        requireBackend: String,
    ): WorkerHandshake {
        val connectDeadline = config.clock() + config.handshakeTimeoutMs
        var helloFrame: ByteArray? = null
        while (helloFrame == null) {
            val remaining = connectDeadline - config.clock()
            if (remaining <= 0) {
                throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "timed out waiting for Focus worker hello")
            }
            when (val read = connection.read(minOf(remaining, 100L))) {
                is FocusWorkerReadResult.Timeout -> continue
                is FocusWorkerReadResult.Eof ->
                    throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker exited before handshake")
                is FocusWorkerReadResult.Failure ->
                    throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker handshake read failed: ${read.message}")
                is FocusWorkerReadResult.Frame -> helloFrame = read.bytes
            }
        }
        val preNegotiationLimits = FocusWorkerLimits(
            maxControlFrameBytes = 4 * 1024 * 1024,
            maxBinaryFrameBytes = 64 * 1024 * 1024,
            maxSlots = 64,
            maxTensorBytes = 64 * 1024 * 1024,
            maxQueueDepth = 1024,
            maxLogBytes = 1024 * 1024,
            maxStringLength = 4096,
        )
        val incoming = try {
            FocusWorkerCodec.decodeFrame(helloFrame, preNegotiationLimits)
        } catch (e: FocusWorkerProtocolException) {
            throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker hello protocol error: ${e.message}")
        }
        val control = (incoming as? FocusWorkerIncoming.Control)?.control
            ?: throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker did not send a control hello")
        val hello = try {
            FocusWorkerHello.parse(control)
        } catch (e: FocusWorkerProtocolException) {
            throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker hello is invalid: ${e.message}")
        }
        if (hello.nonce != spec.nonce) throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker hello nonce mismatch")
        if (hello.protocolMajor != FOCUS_WORKER_PROTOCOL_MAJOR) {
            throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker protocol major ${hello.protocolMajor} is unsupported")
        }
        if (hello.role != FOCUS_WORKER_ROLE) throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker role mismatch")
        if (!hello.platform.equals(config.platform, ignoreCase = true)) {
            throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker platform mismatch")
        }
        if (!hello.arch.equals(config.arch, ignoreCase = true)) {
            throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker arch mismatch")
        }
        if (hello.runtimeAbi != config.runtimeAbi) throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker runtime ABI mismatch")
        if (hello.modelSchema != config.modelSchema) throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker model schema mismatch")
        if (hello.sampleLayout != FocusWorkerSampleLayout.defaultLayout()) {
            throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker sample layout mismatch")
        }
        if (hello.artifact != expectedArtifact) throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker artifact identity mismatch")
        if (hello.minor < FOCUS_WORKER_MIN_MINOR) {
            throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker minor ${hello.minor} is unsupported")
        }
        if ("separate" !in hello.supportedFeatures) {
            throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker does not advertise separate")
        }
        if (hello.requiredFeatures.any { it !in setOf("separate", "cancel", "progress", "placement") }) {
            throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker requires an unsupported feature")
        }
        if (requireBackend != "auto") {
            val feature = if (requireBackend == "dml") "provider.dml" else "provider.cpu"
            if (feature !in hello.supportedFeatures) {
                val reason = if (requireBackend == "dml") {
                    "Focus worker reported no loadable DirectML execution provider"
                } else {
                    "Focus worker reported no loadable ONNX Runtime CPU provider"
                }
                throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, reason)
            }
        }
        val chosenMinor = minOf(FOCUS_WORKER_MAX_MINOR, hello.minor)
        val hostFeatures = setOf("separate", "cancel", "progress", "placement")
        val acceptedFeatures = LinkedHashSet<String>()
        for (f in hostFeatures) if (f in hello.supportedFeatures) acceptedFeatures.add(f)
        for (f in hello.requiredFeatures) {
            if (f !in hostFeatures) throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "Focus worker requires unsupported feature '$f'")
            acceptedFeatures.add(f)
        }
        val acceptedLimits = FocusWorkerLimits.tightened(config.limits, hello.limits)
        acceptedLimits.validateProblem()?.let {
            throw MlException(MlErrorCode.RUNTIME_UNAVAILABLE, "negotiated worker limits are invalid: $it")
        }
        val accepted = FocusWorkerAccepted(chosenMinor, acceptedFeatures, acceptedLimits)
        connection.send(FocusWorkerCodec.encodeControl(accepted.toJson(), acceptedLimits))
        return WorkerHandshake(hello, acceptedLimits, acceptedFeatures, chosenMinor)
    }
}

internal const val FOCUS_WORKER_EXE_NAME: String = "xmusic-focus-worker.exe"

internal data class FocusWorkerPathInputs(
    val explicitWorker: String? = null,
    val explicitDir: String? = null,
    val envWorker: String? = null,
    val envDir: String? = null,
    val userDir: String? = null,
    val codeSourceDir: String? = null,
    val resourcesDir: String? = null,
    val jpackageAppPath: String? = null,
) {
    companion object {
        fun fromSystem(): FocusWorkerPathInputs {
            fun prop(name: String): String? = try {
                System.getProperty(name)
            } catch (_: Exception) {
                null
            }
            fun env(name: String): String? = try {
                System.getenv(name)
            } catch (_: Exception) {
                null
            }
            val codeSourceDir: String? = try {
                val location = WindowsDirectMlBridgeFactory::class.java.protectionDomain?.codeSource?.location
                if (location == null) {
                    null
                } else {
                    val file = java.io.File(location.toURI())
                    (if (file.isFile) file.parentFile else file)?.absolutePath
                }
            } catch (_: Exception) {
                null
            }
            return FocusWorkerPathInputs(
                explicitWorker = prop("xmusic.focus.worker.exe"),
                explicitDir = prop("xmusic.focus.worker.dir"),
                envWorker = env("XMUSIC_FOCUS_WORKER_EXE"),
                envDir = env("XMUSIC_FOCUS_WORKER_DIR"),
                userDir = prop("user.dir"),
                codeSourceDir = codeSourceDir,
                resourcesDir = prop("compose.application.resources.dir"),
                jpackageAppPath = prop("jpackage.app-path"),
            )
        }
    }
}

private fun isPlainFocusWorkerFile(path: Path): Boolean = try {
    if (Files.isSymbolicLink(path)) {
        false
    } else {
        val attrs = Files.readAttributes(
            path,
            java.nio.file.attribute.BasicFileAttributes::class.java,
            java.nio.file.LinkOption.NOFOLLOW_LINKS,
        )
        attrs.isRegularFile && !attrs.isSymbolicLink && !attrs.isOther
    }
} catch (_: Exception) {
    false
}

/**
 * Resolves only an existing, absolute, normalized, regular non-symlink worker executable with the exact
 * [workerName]. Explicit properties/env values take precedence but invalid/relative/symlink values are skipped
 * so packaged discovery can still succeed honestly. Packaged candidates are next to the app (cwd, jar/codeSource
 * dir and its parent app dir, Compose resources dir, jpackage.app-path parent); repository build dirs are never
 * searched implicitly.
 */
internal fun resolveFocusWorkerExecutable(
    inputs: FocusWorkerPathInputs = FocusWorkerPathInputs.fromSystem(),
    workerName: String = FOCUS_WORKER_EXE_NAME,
): Path? {
    fun parseDir(raw: String?, base: Path?): Path? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return try {
            val parsed = Paths.get(trimmed)
            val resolved = if (parsed.isAbsolute) parsed else base?.resolve(parsed)
            resolved?.toAbsolutePath()?.normalize()
        } catch (_: Exception) {
            null
        }
    }

    fun explicitFile(raw: String?): Path? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return try {
            val parsed = Paths.get(trimmed)
            if (!parsed.isAbsolute) return null
            parsed.normalize()
        } catch (_: Exception) {
            null
        }
    }

    val userBase: Path? = parseDir(inputs.userDir, null)
    val candidates = LinkedHashSet<Path>()
    fun addInDir(dir: Path?) {
        if (dir == null) return
        val candidate = dir.resolve(workerName).normalize()
        if (candidate.isAbsolute) candidates.add(candidate)
    }
    fun addFile(file: Path?) {
        if (file != null && file.isAbsolute) candidates.add(file.normalize())
    }

    addFile(explicitFile(inputs.explicitWorker))
    addInDir(parseDir(inputs.explicitDir, userBase))
    addFile(explicitFile(inputs.envWorker))
    addInDir(parseDir(inputs.envDir, userBase))
    addInDir(userBase)
    parseDir(inputs.codeSourceDir, userBase)?.let { codeDir ->
        addInDir(codeDir)
        codeDir.parent?.let(::addInDir)
    }
    addInDir(parseDir(inputs.resourcesDir, userBase))
    parseDir(inputs.jpackageAppPath, userBase)?.let { appPath ->
        appPath.parent?.let(::addInDir)
        if (Files.isDirectory(appPath)) addInDir(appPath)
    }
    return candidates.firstOrNull { candidate ->
        candidate.isAbsolute &&
            candidate == candidate.normalize() &&
            candidate.fileName?.toString() == workerName &&
            isPlainFocusWorkerFile(candidate)
    }
}

/** Factory for the wired Windows DirectML Focus bridge; defaults stay honest when assets are absent. */
object WindowsDirectMlBridgeFactory {
    fun create(config: WindowsDirectMlBridgeConfig = WindowsDirectMlBridgeConfig()): WindowsDirectMlBridge =
        WiredWindowsDirectMlBridge(config)

    fun unwired(): WindowsDirectMlBridge = UnwiredWindowsDirectMlBridge

    /**
     * Default desktop bridge: discovers an installed worker exe / ORT dir / managed model root from
     * explicit properties/env, packaged app layout, or managed profile conventions only. Never downloads
     * or probes the network; if anything is absent the bridge reports Unavailable/NeedsConsent honestly.
     */
    fun default(): WindowsDirectMlBridge {
        val exe = resolveFocusWorkerExecutable(FocusWorkerPathInputs.fromSystem())
        val runtimeDir = systemDir("xmusic.ort.dir")
        val modelRoot = systemDir("xmusic.focus.model.root")?.resolve("installed")
        return WiredWindowsDirectMlBridge(
            WindowsDirectMlBridgeConfig(
                executable = exe,
                runtimeDir = runtimeDir,
                modelRoot = modelRoot,
            ),
        )
    }

    private fun systemDir(key: String): Path? {
        val raw = try {
            System.getProperty(key)
        } catch (_: Exception) {
            null
        }
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return try {
            Paths.get(trimmed).toAbsolutePath().normalize()
        } catch (_: Exception) {
            null
        }
    }
}

// -------------------------------------------------------------------------------------------------
// WorkerMlSession: MlSession over a live worker process connection
// -------------------------------------------------------------------------------------------------

private class WorkerMlSession(
    private val bridge: WiredWindowsDirectMlBridge,
    private val connection: FocusWorkerConnection,
    private val hello: FocusWorkerHello,
    private val limits: FocusWorkerLimits,
    private val model: VerifiedModel,
    private val device: ComputeDevice,
    private val options: LoadOptions,
    override val requested: RequestedPlacement,
    private val backend: String,
    private val resourceKey: String,
    private val generation: Long,
    private val clock: MonoClock,
    private val requestTimeoutMs: Long,
    private val placementGraceMs: Long,
) : MlSession {
    override val modelId: String = model.modelId
    override val modelVersion: String = model.version
    override val buffers: List<BufferSpec> = buildWorkerBuffers(model.descriptor.io)

    private val inputSpec: TensorSpec = model.descriptor.io.inputs[0]
    private val outputSpec: TensorSpec = model.descriptor.io.outputs[0]
    private val inputName: String = inputSpec.name
    private val outputName: String = outputSpec.name
    private val inputDims: List<Int> = inputSpec.shape
    internal val inputElements: Int = inputSpec.elementCountOrNull() ?: 0
    private val sessionId: String = "s-" + UUID.randomUUID().toString().replace("-", "").take(24)

    private data class RunInit(
        val requestId: Long,
        val epoch: Long,
        val startedAt: Long,
        val active: ActiveRun,
    )

    private class ActiveRun(
        val requestId: Long,
        val epoch: Long,
        val deadlineMonoMs: Long?,
    ) {
        var abortCode: MlErrorCode? = null
        var slot: Int = -1
    }

    private val lock = Any()
    private val sendLock = Any()
    private val runMutex = Mutex()
    private var epochValue: Long = 0L
    private var closed: Boolean = false
    private var releasing: Boolean = false
    private var activeCount: Int = 0
    private var idleSignal: CompletableDeferred<Unit>? = null
    private var nextRequestIdValue: Long = 1L
    private val activeRunList = ArrayList<ActiveRun>()
    @Volatile private var placementValue: PlacementReport = PlacementReport.assess(
        requested = requested,
        actual = ActualPlacement(),
        evidence = listOf(PlacementEvidence(PlacementEvidenceKind.NONE, "awaiting verified inference")),
    )
    @Volatile private var gateReleased: Boolean = false

    override val placement: PlacementReport get() = placementValue
    override val epoch: Long get() = platformLocked(lock) { epochValue }
    override val activeRuns: Int get() = platformLocked(lock) { activeCount }
    override val isClosed: Boolean get() = platformLocked(lock) { closed }
    override val isReleasing: Boolean get() = platformLocked(lock) { releasing }

    override suspend fun run(
        inputs: Map<String, FloatArray>,
        outputs: Map<String, FloatArray>,
        epoch: Long?,
        deadlineMonoMs: Long?,
    ): RunReport {
        platformLocked(lock) {
            if (closed || releasing) throw MlException(MlErrorCode.SESSION_CLOSED, "session $modelId@$modelVersion is closed")
        }
        validateIo(inputs, outputs)
        return runMutex.withLock { executeRun(inputs, outputs, epoch, deadlineMonoMs) }
    }

    private suspend fun executeRun(
        inputs: Map<String, FloatArray>,
        outputs: Map<String, FloatArray>,
        requestedEpoch: Long?,
        deadlineMonoMs: Long?,
    ): RunReport = withContext(Dispatchers.IO) {
        val inputArray = inputs.getValue(inputName)
        val outputArray = outputs.getValue(outputName)
        val init = platformLocked(lock) {
            if (closed || releasing) throw MlException(MlErrorCode.SESSION_CLOSED, "session $modelId@$modelVersion is closed")
            val current = epochValue
            if (requestedEpoch != null && requestedEpoch != current) {
                throw MlException(MlErrorCode.STALE_EPOCH, "run requested for epoch $requestedEpoch, current epoch is $current")
            }
            val now = clock()
            if (deadlineMonoMs != null && now >= deadlineMonoMs) {
                throw MlException(MlErrorCode.DEADLINE_EXCEEDED, "deadline $deadlineMonoMs already passed at $now")
            }
            val newRequestId = nextRequestIdValue++
            val newActive = ActiveRun(requestId = newRequestId, epoch = current, deadlineMonoMs = deadlineMonoMs)
            activeRunList.add(newActive)
            activeCount++
            RunInit(newRequestId, current, now, newActive)
        }
        val active = init.active
        val requestId = init.requestId
        val runEpoch = init.epoch
        val startedAt = init.startedAt
        try {
            ensureActiveRun(active)
            val deadlineValue = deadlineMonoMs ?: Long.MAX_VALUE
            val submit = buildJsonObject {
                put("type", "submitJob")
                put("requestId", requestId)
                put("sessionId", sessionId)
                put("trackEpoch", runEpoch)
                put("generation", generation)
                put("deadlineMonoMs", deadlineValue)
                put("sampleStart", 0L)
                put("sampleCount", minOf(inputElements, 1_000_000))
                putJsonArray("expectedDims") { inputDims.forEach { add(JsonPrimitive(it)) } }
                put("artifactSha256", model.modelArtifact.sha256)
            }
            sendControl(submit)

            val slot = awaitJobAccepted(active)
            active.slot = slot
            val inputBytes = FocusWorkerCodec.floatsToBytesLe(inputArray)
            val tensorFrame = FocusWorkerCodec.encodeTensor(
                requestId = requestId,
                slot = slot,
                epoch = runEpoch,
                generation = generation,
                sequence = 0L,
                dims = inputDims,
                data = inputBytes,
                limits = limits,
            )
            sendFrame(tensorFrame)

            var resultFloats: FloatArray? = null
            var placementReport: PlacementReport? = null
            var jobResultSeen = false
            val requestDeadline = deadlineMonoMs ?: (clock() + configRequestTimeout())
            while (resultFloats == null) {
                ensureActiveRun(active)
                val now = clock()
                if (deadlineMonoMs != null && now > deadlineMonoMs) {
                    throw MlException(MlErrorCode.DEADLINE_EXCEEDED, "run deadline exceeded at $now")
                }
                val read = connection.read(50L)
                when (read) {
                    is FocusWorkerReadResult.Timeout -> continue
                    is FocusWorkerReadResult.Eof -> throw MlException(MlErrorCode.RUN_FAILED, "Focus worker exited during inference")
                    is FocusWorkerReadResult.Failure -> throw MlException(MlErrorCode.RUN_FAILED, "Focus worker read failed: ${read.message}")
                    is FocusWorkerReadResult.Frame -> {
                        val incoming = try {
                            FocusWorkerCodec.decodeFrame(read.bytes, limits)
                        } catch (e: FocusWorkerProtocolException) {
                            throw MlException(MlErrorCode.RUN_FAILED, "Focus worker protocol error: ${e.message}")
                        }
                        when (incoming) {
                            is FocusWorkerIncoming.Tensor -> {
                                if (incoming.requestId != requestId) continue
                                if (!jobResultSeen) throw MlException(MlErrorCode.RUN_FAILED, "tensor arrived before jobResult")
                                if (incoming.slot != slot || incoming.epoch != runEpoch || incoming.generation != generation) {
                                    throw MlException(MlErrorCode.RUN_FAILED, "stale tensor identifiers")
                                }
                                if (incoming.dims != inputDims) throw MlException(MlErrorCode.RUN_FAILED, "output tensor dims mismatch")
                                resultFloats = FocusWorkerCodec.bytesToFloatsLe(incoming.data)
                            }
                            is FocusWorkerIncoming.Control -> {
                                val control = incoming.control
                                val typePrim = control["type"] as? JsonPrimitive
                                val typeName = if (typePrim != null && typePrim.isString) typePrim.content else ""
                                when (typeName) {
                                    "jobProgress", "heartbeatAck" -> Unit
                                    "jobAccepted" -> Unit
                                    "error" -> {
                                        val err = parseWorkerError(control)
                                        if (err.requestId == requestId || err.requestId == null) {
                                            throw mapWorkerError(err, runEpoch)
                                        }
                                    }
                                    "jobResult" -> {
                                        val parsed = parseJobResult(control)
                                        if (parsed.requestId != requestId) continue
                                        if (parsed.slot != slot || parsed.epoch != runEpoch || parsed.generation != generation) {
                                            throw MlException(MlErrorCode.RUN_FAILED, "stale jobResult identifiers")
                                        }
                                        if (parsed.dims != inputDims) throw MlException(MlErrorCode.RUN_FAILED, "jobResult dims mismatch")
                                        val expectedBytes = FocusWorkerCodec.tensorByteCount(inputDims) ?: 0L
                                        if (parsed.byteLength.toLong() != expectedBytes) {
                                            throw MlException(MlErrorCode.RUN_FAILED, "jobResult byteLength mismatch")
                                        }
                                        if (parsed.sequence != 0L) throw MlException(MlErrorCode.RUN_FAILED, "jobResult sequence mismatch")
                                        jobResultSeen = true
                                    }
                                    "placementReport" -> {
                                        placementReport = parsePlacementReport(control, runEpoch) ?: placementReport
                                    }
                                    else -> Unit
                                }
                            }
                        }
                    }
                }
                if (resultFloats == null) {
                    val timedOut = active.deadlineMonoMs == null && clock() > requestDeadline
                    if (timedOut) throw MlException(MlErrorCode.DEADLINE_EXCEEDED, "worker request timed out")
                }
            }
            // The worker emits placementReport right after the result tensor when negotiated.
            if (configPlacementGrace() > 0) {
                val graceDeadline = clock() + configPlacementGrace()
                while (placementReport == null && clock() < graceDeadline) {
                    val read = connection.read(minOf(configPlacementGrace(), 50L))
                    if (read is FocusWorkerReadResult.Frame) {
                        val incoming = try {
                            FocusWorkerCodec.decodeFrame(read.bytes, limits)
                        } catch (_: FocusWorkerProtocolException) {
                            break
                        }
                        if (incoming is FocusWorkerIncoming.Control) {
                            val typePrim = incoming.control["type"] as? JsonPrimitive
                            if (typePrim != null && typePrim.isString && typePrim.content == "placementReport") {
                                placementReport = parsePlacementReport(incoming.control, runEpoch)
                                break
                            }
                        }
                    } else if (read is FocusWorkerReadResult.Eof || read is FocusWorkerReadResult.Failure) {
                        break
                    }
                }
            }
            val result = resultFloats!!
            platformLocked(lock) {
                val abort = active.abortCode
                if (abort != null) throw MlException(abort, abortMessage(abort, runEpoch))
                if (epochValue != runEpoch) {
                    throw MlException(MlErrorCode.STALE_EPOCH, "epoch advanced from $runEpoch to $epochValue during run")
                }
                val now = clock()
                if (deadlineMonoMs != null && now > deadlineMonoMs) {
                    throw MlException(MlErrorCode.DEADLINE_EXCEEDED, "run finished at $now after deadline $deadlineMonoMs")
                }
                if (result.size != outputArray.size) {
                    throw MlException(
                        MlErrorCode.INVALID_OUTPUT,
                        "output tensor size mismatch: expected ${outputArray.size}, got ${result.size}",
                    )
                }
                if (options.validateFiniteOutputs) {
                    for (v in result) {
                        if (!v.isFinite()) throw MlException(MlErrorCode.NON_FINITE_OUTPUT, "output '$outputName' contains a non-finite value")
                    }
                }
                val finalReport = placementReport ?: defaultPlacementAfterRun()
                placementValue = finalReport
                result.copyInto(outputArray)
                bridge.onRunSucceeded(backend, finalReport)
            }
            val finished = clock()
            RunReport(modelId, modelVersion, runEpoch, startedAt, finished)
        } catch (e: MlException) {
            if (e.code == MlErrorCode.RUN_FAILED || e.code == MlErrorCode.LOAD_FAILED ||
                e.code == MlErrorCode.RUNTIME_UNAVAILABLE
            ) {
                bridge.onSessionClosed(backend)
            }
            throw e
        } catch (e: CancellationException) {
            val abort = platformLocked(lock) { active.abortCode }
            if (abort != null) throw MlException(abort, abortMessage(abort, runEpoch))
            throw e
        } catch (t: Throwable) {
            bridge.onSessionClosed(backend)
            throw MlException(MlErrorCode.RUN_FAILED, "run failed: ${t.message ?: t::class.simpleName}", t)
        } finally {
            platformLocked(lock) {
                activeRunList.remove(active)
                activeCount--
                val ownsGate = activeCount == 0
                if (activeCount == 0) {
                    val signal = idleSignal
                    idleSignal = null
                    signal?.complete(Unit)
                }
                // keep gate until session release
                if (ownsGate) Unit
            }
        }
    }

    private fun configRequestTimeout(): Long = requestTimeoutMs
    private fun configPlacementGrace(): Long = placementGraceMs

    private suspend fun ensureActiveRun(active: ActiveRun) {
        val abort = platformLocked(lock) {
            val now = clock()
            if (active.deadlineMonoMs != null && now > active.deadlineMonoMs && active.abortCode == null) {
                active.abortCode = MlErrorCode.DEADLINE_EXCEEDED
            }
            if (active.abortCode == null && epochValue != active.epoch) {
                active.abortCode = MlErrorCode.STALE_EPOCH
            }
            active.abortCode
        }
        if (abort != null) {
            sendCancelQuietly(active.requestId, if (abort == MlErrorCode.STALE_EPOCH) "stale_epoch" else if (abort == MlErrorCode.DEADLINE_EXCEEDED) "deadline" else "cancelled")
            if (abort == MlErrorCode.CANCELLED) {
                throw MlException(MlErrorCode.CANCELLED, abortMessage(abort, active.epoch))
            }
            if (abort == MlErrorCode.STALE_EPOCH) {
                throw MlException(MlErrorCode.STALE_EPOCH, abortMessage(abort, active.epoch))
            }
            if (abort == MlErrorCode.DEADLINE_EXCEEDED) {
                throw MlException(MlErrorCode.DEADLINE_EXCEEDED, abortMessage(abort, active.epoch))
            }
            throw MlException(abort, abortMessage(abort, active.epoch))
        }
    }

    private fun awaitJobAccepted(active: ActiveRun): Int {
        val deadline = active.deadlineMonoMs ?: (clock() + 30_000L)
        while (true) {
            val abort = platformLocked(lock) { active.abortCode }
            if (abort != null) throw MlException(abort, abortMessage(abort, active.epoch))
            val now = clock()
            if (active.deadlineMonoMs != null && now > active.deadlineMonoMs) {
                throw MlException(MlErrorCode.DEADLINE_EXCEEDED, "deadline exceeded waiting for jobAccepted")
            }
            if (active.deadlineMonoMs == null && now > deadline) {
                throw MlException(MlErrorCode.DEADLINE_EXCEEDED, "worker timeout waiting for jobAccepted")
            }
            when (val read = connection.read(50L)) {
                is FocusWorkerReadResult.Timeout -> continue
                is FocusWorkerReadResult.Eof -> throw MlException(MlErrorCode.RUN_FAILED, "Focus worker exited before jobAccepted")
                is FocusWorkerReadResult.Failure -> throw MlException(MlErrorCode.RUN_FAILED, "Focus worker read failed: ${read.message}")
                is FocusWorkerReadResult.Frame -> {
                    val incoming = try {
                        FocusWorkerCodec.decodeFrame(read.bytes, limits)
                    } catch (e: FocusWorkerProtocolException) {
                        throw MlException(MlErrorCode.RUN_FAILED, "Focus worker protocol error: ${e.message}")
                    }
                    if (incoming !is FocusWorkerIncoming.Control) {
                        throw MlException(MlErrorCode.RUN_FAILED, "unexpected tensor before jobAccepted")
                    }
                    val control = incoming.control
                    val typePrim = control["type"] as? JsonPrimitive
                    val typeName = if (typePrim != null && typePrim.isString) typePrim.content else ""
                    when (typeName) {
                        "jobAccepted" -> {
                            FocusWorkerJson.requireOnly(control, setOf("type", "requestId", "slot", "generation"))
                            val id = FocusWorkerJson.intVal(control, "requestId", 1L, Long.MAX_VALUE)
                            val slot = FocusWorkerJson.intVal(control, "slot", 0L, limits.maxSlots - 1L).toInt()
                            val gen = FocusWorkerJson.intVal(control, "generation", 0L, Long.MAX_VALUE)
                            if (id == active.requestId && gen == generation) return slot
                        }
                        "error" -> {
                            val err = parseWorkerError(control)
                            if (err.requestId == active.requestId || err.requestId == null) {
                                throw mapWorkerError(err, active.epoch)
                            }
                        }
                        "placementReport", "jobProgress", "heartbeatAck" -> Unit
                        else -> Unit
                    }
                }
            }
        }
    }

    private fun defaultPlacementAfterRun(): PlacementReport {
        return if (backend == "cpu") {
            PlacementReport.assess(
                requested = requested,
                actual = ActualPlacement(listOf(ProviderAssignment("CPUExecutionProvider", Accelerator.CPU))),
                evidence = listOf(PlacementEvidence(PlacementEvidenceKind.LOAD_SUCCEEDED, "worker completed CPU inference")),
            )
        } else {
            PlacementReport.assess(
                requested = requested,
                actual = ActualPlacement(),
                evidence = listOf(PlacementEvidence(PlacementEvidenceKind.PROVIDER_AVAILABLE, "DirectML provider available without profiler assignment")),
            )
        }
    }

    private fun parsePlacementReport(control: JsonObject, runEpoch: Long): PlacementReport? {
        val genPrim = control["generation"] as? JsonPrimitive ?: return null
        if (genPrim.isString) return null
        val genValue = genPrim.content.toLongOrNull() ?: return null
        if (genValue != generation) return null
        val assignments = ArrayList<ProviderAssignment>()
        val evidence = ArrayList<PlacementEvidence>()
        val rawAssignments = control["assignments"] as? JsonArray ?: JsonArray(emptyList<JsonElement>())
        for (el in rawAssignments) {
            val obj = el as? JsonObject ?: continue
            val provider = (obj["provider"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
            val accelName = (obj["accelerator"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
            val accelerator = when (accelName) {
                "CPU" -> Accelerator.CPU
                "GPU" -> Accelerator.GPU
                "NPU" -> Accelerator.NPU
                else -> continue
            }
            val nodeCount = (obj["nodeCount"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()?.let {
                if (it in 0L..Int.MAX_VALUE.toLong()) it.toInt() else null
            }
            val fraction = (obj["nodeFraction"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it in 0.0..1.0 }
            if (provider.length > 128) continue
            assignments.add(
                ProviderAssignment(
                    provider = provider,
                    accelerator = accelerator,
                    nodeCount = nodeCount,
                    nodeFraction = fraction,
                ),
            )
        }
        val rawEvidence = control["evidence"] as? JsonArray ?: JsonArray(emptyList<JsonElement>())
        for (el in rawEvidence) {
            val obj = el as? JsonObject ?: continue
            val kindName = (obj["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
            val kind = when (kindName) {
                "provider_available" -> PlacementEvidenceKind.PROVIDER_AVAILABLE
                "soc_detected" -> PlacementEvidenceKind.SOC_DETECTED
                "load_succeeded" -> PlacementEvidenceKind.LOAD_SUCCEEDED
                "profiler_node_assignment" -> PlacementEvidenceKind.PROFILER_NODE_ASSIGNMENT
                "strict_no_cpu_fallback" -> PlacementEvidenceKind.STRICT_NO_CPU_FALLBACK
                "none" -> PlacementEvidenceKind.NONE
                else -> PlacementEvidenceKind.NONE
            }
            val detail = (obj["detail"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.take(256).orEmpty()
            evidence.add(PlacementEvidence(kind, detail))
        }
        if (assignments.isEmpty() && evidence.isEmpty()) return null
        return PlacementReport.assess(requested, ActualPlacement(assignments), evidence)
    }

    private data class ParsedJobResult(
        val requestId: Long,
        val slot: Int,
        val epoch: Long,
        val generation: Long,
        val sequence: Long,
        val dims: List<Int>,
        val byteLength: Int,
    )

    private fun parseJobResult(control: JsonObject): ParsedJobResult {
        FocusWorkerJson.requireOnly(control, setOf("type", "requestId", "slot", "epoch", "generation", "sequence", "dims", "byteLength"))
        val dims = FocusWorkerJson.dims(control, "dims", limits.maxTensorBytes)
        val byteLength = FocusWorkerJson.intVal(control, "byteLength", 0L, Int.MAX_VALUE.toLong()).toInt()
        val expected = FocusWorkerCodec.tensorByteCount(dims)
            ?: throw FocusWorkerProtocolException("overflow", "jobResult dims overflow")
        if (expected > limits.maxTensorBytes.toLong()) throw FocusWorkerProtocolException("overflow", "jobResult exceeds maxTensorBytes")
        if (byteLength.toLong() != expected) throw FocusWorkerProtocolException("dimension_mismatch", "jobResult byteLength mismatch")
        return ParsedJobResult(
            requestId = FocusWorkerJson.intVal(control, "requestId", 1L, Long.MAX_VALUE),
            slot = FocusWorkerJson.intVal(control, "slot", 0L, limits.maxSlots - 1L).toInt(),
            epoch = FocusWorkerJson.intVal(control, "epoch", 0L, Long.MAX_VALUE),
            generation = FocusWorkerJson.intVal(control, "generation", 0L, Long.MAX_VALUE),
            sequence = FocusWorkerJson.intVal(control, "sequence", 0L, Long.MAX_VALUE),
            dims = dims,
            byteLength = byteLength,
        )
    }

    private fun parseWorkerError(control: JsonObject): FocusWorkerErrorControl {
        FocusWorkerJson.requireOnly(control, setOf("type", "requestId", "code", "message"))
        val raw = control["requestId"]
        val requestId: Long? = when {
            raw == null || raw is JsonNull -> null
            else -> {
                val prim = raw as? JsonPrimitive
                    ?: throw FocusWorkerProtocolException("invalid_field", "requestId must be an integer or null")
                if (prim.isString) throw FocusWorkerProtocolException("invalid_field", "requestId must be an integer or null")
                val value = prim.content.toLongOrNull() ?: throw FocusWorkerProtocolException("overflow", "requestId overflows")
                if (value < 1) throw FocusWorkerProtocolException("overflow", "requestId out of range")
                value
            }
        }
        return FocusWorkerErrorControl(
            requestId = requestId,
            code = FocusWorkerJson.str(control, "code", 64),
            message = FocusWorkerJson.str(control, "message", 512, allowEmpty = true),
        )
    }

    private fun mapWorkerError(err: FocusWorkerErrorControl, runEpoch: Long): MlException {
        val message = "worker error ${err.code} ${err.message}".trim()
        return when (err.code) {
            "deadline_expired" -> MlException(MlErrorCode.DEADLINE_EXCEEDED, message)
            "cancelled" -> MlException(MlErrorCode.CANCELLED, message)
            "stale_epoch" -> MlException(MlErrorCode.STALE_EPOCH, message)
            "invalid_output" -> MlException(MlErrorCode.INVALID_OUTPUT, message)
            "artifact_mismatch", "artifact_corrupt", "model_missing", "model_load_failed" ->
                MlException(MlErrorCode.LOAD_FAILED, message)
            "runtime_unavailable", "dml_unavailable", "ort_bridge_missing", "abi_incompatible" ->
                MlException(MlErrorCode.RUNTIME_UNAVAILABLE, message)
            else -> MlException(MlErrorCode.RUN_FAILED, message)
        }
    }

    private fun abortMessage(code: MlErrorCode, epoch: Long): String = when (code) {
        MlErrorCode.STALE_EPOCH -> "run from epoch $epoch was cancelled because the stream epoch advanced"
        MlErrorCode.CANCELLED -> "run from epoch $epoch was cancelled"
        MlErrorCode.DEADLINE_EXCEEDED -> "run from epoch $epoch exceeded its deadline"
        else -> "run from epoch $epoch aborted with $code"
    }

    private fun sendControl(control: JsonObject) {
        sendFrame(FocusWorkerCodec.encodeControl(control, limits))
    }

    private fun sendFrame(frame: ByteArray) {
        synchronized(sendLock) { connection.send(frame) }
    }

    private fun sendCancelQuietly(requestId: Long, reason: String) {
        runCatching {
            val cancel = buildJsonObject {
                put("type", "cancelJob")
                put("requestId", requestId)
                put("sessionId", sessionId)
                put("reason", reason.take(120).ifEmpty { "cancelled" })
            }
            sendControl(cancel)
        }
    }

    override fun advanceEpoch(newEpoch: Long) {
        val toCancel = ArrayList<Long>()
        platformLocked(lock) {
            if (closed) throw MlException(MlErrorCode.SESSION_CLOSED, "session $modelId@$modelVersion is closed")
            if (newEpoch <= epochValue) {
                throw MlException(MlErrorCode.INVALID_EPOCH, "new epoch $newEpoch must be greater than current epoch $epochValue")
            }
            epochValue = newEpoch
            for (r in activeRunList) {
                if (r.epoch < newEpoch && r.abortCode == null) {
                    r.abortCode = MlErrorCode.STALE_EPOCH
                    toCancel.add(r.requestId)
                }
            }
        }
        for (id in toCancel) sendCancelQuietly(id, "stale_epoch")
    }

    override suspend fun cancel() {
        val toCancel = ArrayList<Long>()
        val signal: CompletableDeferred<Unit>? = platformLocked(lock) {
            for (r in activeRunList) {
                if (r.abortCode == null) {
                    r.abortCode = MlErrorCode.CANCELLED
                    toCancel.add(r.requestId)
                }
            }
            if (activeCount == 0) null else (idleSignal ?: CompletableDeferred<Unit>().also { idleSignal = it })
        }
        for (id in toCancel) sendCancelQuietly(id, "cancelled")
        signal?.await()
    }

    override suspend fun release() {
        var alreadyReleased = false
        var signal: CompletableDeferred<Unit>? = null
        platformLocked(lock) {
            if (closed) {
                alreadyReleased = true
                return@platformLocked
            }
            releasing = true
            signal = if (activeCount == 0) null else (idleSignal ?: CompletableDeferred<Unit>().also { idleSignal = it })
        }
        if (alreadyReleased) return
        signal?.await()
        var doRelease = false
        platformLocked(lock) {
            if (!closed) {
                closed = true
                releasing = false
                doRelease = true
            }
        }
        if (!doRelease) return
        runCatching {
            val unload = buildJsonObject {
                put("type", "unloadModel")
                put("generation", 0L)
            }
            sendControl(unload)
        }
        runCatching { connection.close() }
        if (!gateReleased) {
            gateReleased = true
            bridge.releaseResource(resourceKey)
        }
        bridge.onSessionClosed(backend)
    }

    private fun validateIo(inputs: Map<String, FloatArray>, outputs: Map<String, FloatArray>) {
        val inputData = inputs[inputName]
            ?: throw MlException(MlErrorCode.INVALID_INPUT, "missing input tensor '$inputName'")
        if (inputData.size != inputElements) {
            throw MlException(
                MlErrorCode.INVALID_INPUT,
                "input '$inputName' expected $inputElements floats for shape ${inputSpec.shape}, got ${inputData.size}",
            )
        }
        val outputData = outputs[outputName]
            ?: throw MlException(MlErrorCode.INVALID_OUTPUT, "missing output tensor '$outputName'")
        val outputElements = outputSpec.elementCountOrNull() ?: 0
        if (outputData.size != outputElements) {
            throw MlException(
                MlErrorCode.INVALID_OUTPUT,
                "output '$outputName' expected $outputElements floats for shape ${outputSpec.shape}, got ${outputData.size}",
            )
        }
        val extraInput = inputs.keys.firstOrNull { it != inputName }
        if (extraInput != null) throw MlException(MlErrorCode.INVALID_INPUT, "unknown input tensor '$extraInput'")
        val extraOutput = outputs.keys.firstOrNull { it != outputName }
        if (extraOutput != null) throw MlException(MlErrorCode.INVALID_OUTPUT, "unknown output tensor '$extraOutput'")
    }

    private fun buildWorkerBuffers(io: IoSpec): List<BufferSpec> {
        val result = ArrayList<BufferSpec>(io.inputs.size + io.outputs.size)
        for (spec in io.inputs) {
            result.add(
                BufferSpec(
                    name = spec.name,
                    direction = TensorDirection.INPUT,
                    dtype = spec.dtype,
                    shape = spec.shape,
                    layout = spec.layout,
                    capacityElements = spec.elementCountOrNull(),
                    lifetime = BufferLifetime.PER_CALL,
                ),
            )
        }
        for (spec in io.outputs) {
            result.add(
                BufferSpec(
                    name = spec.name,
                    direction = TensorDirection.OUTPUT,
                    dtype = spec.dtype,
                    shape = spec.shape,
                    layout = spec.layout,
                    capacityElements = spec.elementCountOrNull(),
                    lifetime = BufferLifetime.PER_CALL,
                ),
            )
        }
        return result
    }
}
