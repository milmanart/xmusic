package win.milmanart.xmusic.ml

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Task a model performs. Providers for each task live in [SeparatorProvider]/future provider contracts. */
@Serializable
enum class ModelTask {
    VOCAL_SEPARATION,
    AUDIO_FEATURE_EXTRACTION,
    AUDIO_MOOD,
    EMBEDDING,
    RANKING,
    OTHER,
}

/**
 * Role of a file inside a model bundle.
 *
 * - [MODEL]: primary model weights/container; required and hash/size-pinned by the descriptor.
 * - [RUNTIME_PLUGIN]: native library / EP plugin / skel required by a backend (e.g. QNN skel `.so`).
 *   Required unless [ModelFile.optional] is set; may be architecture-specific via [ModelFile.arch].
 * - [DERIVED_CACHE]: locally generated cache (compiled GPU kernels, QNN context binary, ...). Never
 *   downloaded as part of a bundle and not required to exist; a runtime may regenerate or discard it.
 */
@Serializable
enum class ArtifactRole { MODEL, RUNTIME_PLUGIN, DERIVED_CACHE }

/** Tensor element type in an I/O spec or buffer descriptor. */
@Serializable
enum class DataType { FLOAT32, FLOAT16, BF16, INT8, UINT8, INT16, INT32, INT64, BOOL, UNKNOWN }

/** Tensor memory layout hint. [UNKNOWN] is allowed in specs, but callers must not guess. */
@Serializable
enum class TensorLayout { NCHW, NHWC, NCDHW, NF, NW, FLAT, UNKNOWN }

/**
 * One file of a model bundle. [name] is a flat relative file name (no directories, no `..`, no
 * drive letters) validated by [ArtifactNames]. [sizeBytes] and [sha256] are the trusted size and
 * lowercase hex SHA-256 of the exact file bytes. [arch] optionally restricts an architecture-specific
 * file (ABI, NPU arch via [ComputeDevice.NPU_ARCH_KEY], or SoC model; see
 * [ComputeDevice.matchesFileArch]).
 */
@Serializable
data class ModelFile(
    val name: String,
    val role: ArtifactRole = ArtifactRole.MODEL,
    val sizeBytes: Long,
    val sha256: String,
    val arch: String? = null,
    val optional: Boolean = false,
) {
    /** True when the registry must install and verify this file. Derived caches are never required. */
    val required: Boolean get() = role != ArtifactRole.DERIVED_CACHE && !optional
}

/** Description of one model input or output tensor. Shape `-1` denotes a dynamic dimension. */
@Serializable
data class TensorSpec(
    val name: String,
    val dtype: DataType,
    val shape: List<Int> = emptyList(),
    val layout: TensorLayout = TensorLayout.UNKNOWN,
    val description: String = "",
) {
    /** Static element count, or `null` when the shape contains a dynamic (`-1`) dimension or overflows. */
    fun elementCountOrNull(): Int? {
        var total = 1
        for (dim in shape) {
            if (dim <= 0) return null
            if (total > Int.MAX_VALUE / dim) return null
            total *= dim
        }
        return total
    }
}

/** Model I/O contract: named inputs and outputs with dtype, shape and layout. */
@Serializable
data class IoSpec(
    val inputs: List<TensorSpec> = emptyList(),
    val outputs: List<TensorSpec> = emptyList(),
) {
    fun input(name: String): TensorSpec? = inputs.firstOrNull { it.name == name }
    fun output(name: String): TensorSpec? = outputs.firstOrNull { it.name == name }

    /** Structural validation of the I/O contract; empty list = valid. */
    fun structuralErrors(): List<String> {
        val errors = ArrayList<String>()
        if (inputs.isEmpty()) errors.add("no inputs declared")
        if (outputs.isEmpty()) errors.add("no outputs declared")
        validateSide("input", inputs, errors)
        validateSide("output", outputs, errors)
        return errors
    }

    private fun validateSide(label: String, tensors: List<TensorSpec>, errors: MutableList<String>) {
        val seen = HashSet<String>()
        for (t in tensors) {
            if (t.name.isBlank()) {
                errors.add("$label has an empty tensor name")
            } else if (t.name.length > 64 || t.name.any { it.isWhitespace() || it.code < 0x20 }) {
                errors.add("$label tensor name '${t.name}' is not a clean identifier")
            }
            if (!seen.add(t.name)) errors.add("duplicate $label tensor name '${t.name}'")
            if (t.dtype == DataType.UNKNOWN) errors.add("$label '${t.name}' has UNKNOWN dtype")
            if (t.shape.any { it == 0 || it < -1 }) {
                errors.add("$label '${t.name}' has invalid shape ${t.shape}")
            }
            if (t.shape.size > 8) errors.add("$label '${t.name}' has too many dimensions (${t.shape.size})")
        }
    }
}

/**
 * Audio front-end/grid parameters for audio models (Focus MDX default matches `HostGrid`:
 * 48 kHz stereo, CHUNK_48 = 284214 frames, STEP_48 = 278640 frames, TRIM_48 = 2787 frames per side).
 * [windowFrames] is the model window; [stepFrames] is the useful advance per window; trims are
 * discarded context frames on each side. [normalization]/[postprocessing] identify preprocessing
 * semantics (together with [ModelDescriptor.preprocessingVersion] they are pinned in placement caches).
 */
@Serializable
data class AudioSpec(
    val sampleRate: Int = 48_000,
    val channels: Int = 2,
    val windowFrames: Int = 284_214,
    val stepFrames: Int = 278_640,
    val trimStartFrames: Int = 2_787,
    val trimEndFrames: Int = 2_787,
    val normalization: String = "none",
    val postprocessing: String = "",
) {
    fun structuralErrors(): List<String> {
        val errors = ArrayList<String>()
        if (sampleRate <= 0) errors.add("sampleRate must be positive, got $sampleRate")
        if (channels !in 1..8) errors.add("channels must be in 1..8, got $channels")
        if (windowFrames <= 0) errors.add("windowFrames must be positive, got $windowFrames")
        if (stepFrames <= 0) errors.add("stepFrames must be positive, got $stepFrames")
        if (stepFrames > windowFrames) {
            errors.add("stepFrames ($stepFrames) must not exceed windowFrames ($windowFrames)")
        }
        if (trimStartFrames < 0) errors.add("trimStartFrames must be >= 0, got $trimStartFrames")
        if (trimEndFrames < 0) errors.add("trimEndFrames must be >= 0, got $trimEndFrames")
        if (trimStartFrames.toLong() + trimEndFrames.toLong() >= windowFrames) {
            errors.add("trims ($trimStartFrames + $trimEndFrames) must be smaller than windowFrames ($windowFrames)")
        }
        return errors
    }

    companion object {
        /** Focus MDX grid (48 kHz stereo, STEP_48/TRIM_48/CHUNK_48). */
        val Mdx48k: AudioSpec = AudioSpec()
    }
}

/**
 * Runtime/OS/ABI/memory constraints of a model descriptor. Empty strings/sets mean "unconstrained".
 *
 * - [runtime] matches [Backend.provider] (or `device.extra["runtime"]`) case-insensitively by substring,
 *   e.g. `"onnxruntime"` matches `onnxruntime-qnn`, `"litert"` matches `litert-gpu`.
 * - [minRuntimeVersion]/[maxRuntimeVersion] are inclusive, compared numerically component-wise
 *   (`1.10.0 > 1.9.0`).
 * - [os] entries match `device.os` or its prefix before `-` (`"windows"` matches `"windows-11"`).
 * - [abis] matches `device.arch` (`"x86_64"`, `"arm64-v8a"`, ...). Architecture-specific plugin files
 *   additionally use [ModelFile.arch].
 * - [minMemoryBytes], when both it and [ComputeDevice.memoryLimitBytes] are known, must fit.
 */
@Serializable
data class RuntimeConstraints(
    val runtime: String = "",
    val minRuntimeVersion: String = "",
    val maxRuntimeVersion: String = "",
    val os: Set<String> = emptySet(),
    val abis: Set<String> = emptySet(),
    val minMemoryBytes: Long? = null,
) {
    fun structuralErrors(): List<String> {
        val errors = ArrayList<String>()
        if (minRuntimeVersion.isNotBlank() && maxRuntimeVersion.isNotBlank() &&
            MlVersion.compare(minRuntimeVersion, maxRuntimeVersion) > 0
        ) {
            errors.add("minRuntimeVersion ($minRuntimeVersion) exceeds maxRuntimeVersion ($maxRuntimeVersion)")
        }
        if (minMemoryBytes != null && minMemoryBytes <= 0) errors.add("minMemoryBytes must be positive")
        if (os.any { it.isBlank() }) errors.add("os constraints must not contain blank entries")
        if (abis.any { it.isBlank() }) errors.add("abis constraints must not contain blank entries")
        return errors
    }
}

/**
 * Complete, data-only description of one model version (trusted manifest entry).
 *
 * [sizeBytes] and [sha256] describe the primary model file. [files] is the full bundle layout; when
 * empty, the descriptor implicitly declares one [ArtifactRole.MODEL] file named
 * `format.defaultFileName` with [sizeBytes]/[sha256]. When [files] is non-empty it must contain
 * exactly one required [ArtifactRole.MODEL] entry matching [sizeBytes]/[sha256] and whose name has
 * an extension accepted by [format]. Plugin files ([ArtifactRole.RUNTIME_PLUGIN]) and derived caches
 * ([ArtifactRole.DERIVED_CACHE]) are listed here too; derived caches are never downloaded.
 *
 * [dependencies] lists external runtime/plugin/version identifiers (e.g. `"qnn-plugin:2.8.0"`) for
 * diagnostics and adapter checks; they are not downloaded by the registry.
 *
 * Obtain a [VerifiedModel] from [MlModelRegistry] before loading it into a [MlRuntime].
 */
@Serializable
data class ModelDescriptor(
    val id: String,
    val version: String,
    val task: ModelTask,
    val format: ModelFormat,
    val precision: Precision,
    val sizeBytes: Long,
    val sha256: String,
    val files: List<ModelFile> = emptyList(),
    val dependencies: List<String> = emptyList(),
    val runtimeConstraints: RuntimeConstraints = RuntimeConstraints(),
    val allowedAccelerators: Set<Accelerator> = setOf(Accelerator.CPU),
    val allowedBackends: Set<Backend> = emptySet(),
    val allowedDevices: Set<String> = emptySet(),
    val io: IoSpec = IoSpec(),
    val preprocessingVersion: String = "1",
    val audio: AudioSpec? = null,
    val metadata: Map<String, String> = emptyMap(),
) {
    /**
     * Full bundle file list. When [files] is empty, returns the single implicit primary model file
     * derived from [format], [sizeBytes] and [sha256].
     */
    fun effectiveFiles(): List<ModelFile> =
        if (files.isNotEmpty()) {
            files
        } else {
            listOf(
                ModelFile(
                    name = format.defaultFileName,
                    role = ArtifactRole.MODEL,
                    sizeBytes = sizeBytes,
                    sha256 = sha256,
                )
            )
        }

    /** Primary model artifact (first [ArtifactRole.MODEL] file, or the implicit one). */
    fun primaryModelFile(): ModelFile? = effectiveFiles().firstOrNull { it.role == ArtifactRole.MODEL }

    /** Structural validation of the descriptor; empty list = valid. */
    fun structuralErrors(): List<String> {
        val errors = ArrayList<String>()
        if (!isSafeIdentifier(id)) errors.add("id '$id' is not a clean identifier")
        if (!isSafeIdentifier(version)) errors.add("version '$version' is not a clean identifier")
        if (preprocessingVersion.isBlank()) errors.add("preprocessingVersion must not be blank")
        if (format == ModelFormat.UNKNOWN) errors.add("format must be known (not UNKNOWN)")
        if (precision == Precision.UNKNOWN) errors.add("precision must be known (not UNKNOWN)")
        if (sizeBytes <= 0L) errors.add("sizeBytes must be positive, got $sizeBytes")
        if (!SHA256_HEX.matches(sha256)) errors.add("sha256 must be 64 lowercase hex characters")
        if (allowedAccelerators.isEmpty()) errors.add("allowedAccelerators must not be empty")
        if (dependencies.any { it.isBlank() }) errors.add("dependencies must not contain blank entries")

        val allFiles = effectiveFiles()
        var total = 0L
        if (files.isNotEmpty()) {
            val seenNames = HashSet<String>()
            var modelFiles = 0
            for (file in files) {
                val nameProblem = ArtifactNames.problem(file.name)
                if (nameProblem != null) errors.add("unsafe file name: $nameProblem")
                if (!seenNames.add(file.name.lowercase())) {
                    errors.add("duplicate file name '${file.name}' (case-insensitive)")
                }
                if (file.sizeBytes <= 0L) errors.add("file '${file.name}' sizeBytes must be positive")
                if (!SHA256_HEX.matches(file.sha256)) {
                    errors.add("file '${file.name}' sha256 must be 64 lowercase hex characters")
                }
                if (file.role == ArtifactRole.MODEL) {
                    modelFiles++
                    if (file.optional) errors.add("primary model file '${file.name}' must not be optional")
                    if (file.sizeBytes != sizeBytes) {
                        errors.add("model file '${file.name}' sizeBytes (${file.sizeBytes}) != descriptor sizeBytes ($sizeBytes)")
                    }
                    if (file.sha256 != sha256) {
                        errors.add("model file '${file.name}' sha256 does not match descriptor sha256")
                    }
                    if (!format.acceptsFileName(file.name)) {
                        errors.add("model file '${file.name}' extension is incompatible with format $format")
                    }
                }
            }
            if (modelFiles != 1) {
                errors.add("files must contain exactly one MODEL entry, found $modelFiles")
            }
        } else if (!format.acceptsFileName(allFiles.single().name)) {
            errors.add("implicit model file name is incompatible with format $format")
        }
        for (file in allFiles) {
            if (file.role != ArtifactRole.DERIVED_CACHE) {
                if (file.sizeBytes > Long.MAX_VALUE - total) {
                    errors.add("bundle size overflow")
                } else {
                    total += file.sizeBytes
                }
            }
        }
        if (total <= 0L && errors.isEmpty()) errors.add("bundle declares zero bytes")

        for (e in runtimeConstraints.structuralErrors()) errors.add("runtimeConstraints: $e")
        for (e in io.structuralErrors()) errors.add("io: $e")
        audio?.let { spec ->
            for (e in spec.structuralErrors()) errors.add("audio: $e")
        }
        return errors
    }

    private fun isSafeIdentifier(value: String): Boolean =
        value.isNotEmpty() && value.length <= 96 &&
            value.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' || it == '+' } &&
            value.first().isLetterOrDigit()

    companion object {
        private val SHA256_HEX = Regex("^[0-9a-f]{64}$")
    }
}

/**
 * Trusted manifest: the authoritative, app-bundled list of model descriptors the app is allowed to
 * install or load. `MlModelRegistry` refuses descriptors that are absent from this manifest.
 *
 * Parse from a bundled JSON asset with [parse]; unknown JSON keys are ignored for forward
 * compatibility. Descriptors that fail [ModelDescriptor.structuralErrors] stay visible in [models]
 * for diagnostics but are treated as untrusted/not installable by the registry.
 */
@Serializable
data class ModelManifest(
    val schemaVersion: Int = 1,
    val models: List<ModelDescriptor> = emptyList(),
) {
    /** Structural validation of the whole manifest; empty list = valid. */
    fun structuralErrors(): List<String> {
        val errors = ArrayList<String>()
        if (schemaVersion != SCHEMA_VERSION) errors.add("unsupported schemaVersion $schemaVersion (expected $SCHEMA_VERSION)")
        val seen = HashSet<String>()
        models.forEachIndexed { index, d ->
            for (e in d.structuralErrors()) errors.add("models[$index] ${d.id}@${d.version}: $e")
            val key = "${d.id}@${d.version}"
            if (!seen.add(key)) errors.add("duplicate model $key")
        }
        return errors
    }

    fun find(id: String, version: String): ModelDescriptor? =
        models.firstOrNull { it.id == id && it.version == version }

    fun versions(id: String): List<ModelDescriptor> =
        models.filter { it.id == id }.sortedWith { a, b -> MlVersion.compare(a.version, b.version) }

    fun latest(id: String): ModelDescriptor? = versions(id).lastOrNull()

    companion object {
        const val SCHEMA_VERSION: Int = 1

        /** JSON codec for manifests: tolerant to unknown keys, strict about malformed data. */
        val json: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            isLenient = false
        }

        /** Parses a trusted manifest JSON. Throws [kotlinx.serialization.SerializationException] on bad JSON. */
        fun parse(text: String): ModelManifest = json.decodeFromString(serializer(), text)

        /** Encodes this manifest back to JSON (useful for fixtures/diagnostics). */
        fun encode(manifest: ModelManifest): String = json.encodeToString(serializer(), manifest)
    }
}

/** Numeric dotted-version comparison shared by runtime/OS compatibility and candidate sorting. */
object MlVersion {
    /**
     * Compares dotted numeric versions component-wise, ignoring `v` prefix and `-`/`+` suffixes:
     * `"1.10.0" > "1.9.9"`, `"2.8.0" == "2.8"`. Non-numeric prefixes yield 0 for that component.
     */
    fun compare(a: String, b: String): Int {
        val pa = components(a)
        val pb = components(b)
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrElse(i) { 0L }
            val y = pb.getOrElse(i) { 0L }
            if (x != y) return if (x < y) -1 else 1
        }
        return 0
    }

    private fun components(version: String): List<Long> {
        val core = version.trim().removePrefix("v").substringBefore('-').substringBefore('+')
        if (core.isEmpty()) return listOf(0L)
        return core.split('.').map { seg ->
            val digits = seg.takeWhile { it.isDigit() }
            digits.toLongOrNull() ?: 0L
        }
    }
}
