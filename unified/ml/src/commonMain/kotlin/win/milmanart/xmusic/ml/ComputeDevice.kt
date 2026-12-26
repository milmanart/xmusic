package win.milmanart.xmusic.ml

import kotlinx.serialization.Serializable

/** Compute class of an accelerator. Placement must be proven per model, not assumed from the class. */
@Serializable
enum class Accelerator { CPU, GPU, NPU }

/**
 * Backend / execution-provider identity, separate from [Accelerator].
 *
 * [accelerator] is the accelerator class the backend is designed for; it is a *request*, never proof
 * that the model actually ran there. Use [PlacementReport] evidence to classify real placement.
 * [provider] names the runtime/EP family and is matched by [RuntimeConstraints.runtime].
 */
@Serializable
enum class Backend(val accelerator: Accelerator, val provider: String) {
    /** ONNX Runtime + DirectML EP (Windows GPU). */
    ORT_DML(Accelerator.GPU, "onnxruntime-directml"),

    /** ONNX Runtime + QNN EP targeting Hexagon HTP (strict or hybrid). */
    ORT_QNN_HTP(Accelerator.NPU, "onnxruntime-qnn"),

    /** ONNX Runtime + QNN EP GPU path. */
    ORT_QNN_GPU(Accelerator.GPU, "onnxruntime-qnn"),

    /** ONNX Runtime + NNAPI EP (Android; accelerator chosen by NNAPI, placement must be verified). */
    ORT_NNAPI(Accelerator.NPU, "onnxruntime-nnapi"),

    /** ONNX Runtime + XNNPACK CPU EP. */
    ORT_XNNPACK(Accelerator.CPU, "onnxruntime-xnnpack"),

    /** ONNX Runtime default CPU EP. */
    ORT_CPU(Accelerator.CPU, "onnxruntime-cpu"),

    /** Google LiteRT GPU delegate (OpenCL/OpenGL). */
    LITERT_GPU(Accelerator.GPU, "litert-gpu"),

    /** Google LiteRT MediaTek NPU runtime. */
    LITERT_NPU_MEDIATEK(Accelerator.NPU, "litert-npu-mediatek"),

    /** Google LiteRT CPU. */
    LITERT_CPU(Accelerator.CPU, "litert-cpu"),

    /** Apple Core ML Neural Engine. */
    COREML_NEURAL_ENGINE(Accelerator.NPU, "coreml"),

    /** Apple Core ML GPU / Metal. */
    COREML_GPU(Accelerator.GPU, "coreml"),

    /** Apple Core ML CPU. */
    COREML_CPU(Accelerator.CPU, "coreml"),

    /** Plain CPU fallback (adapter-specific implementation). */
    CPU(Accelerator.CPU, "cpu"),

    /** Unknown/unclassified backend; never assume acceleration. */
    UNKNOWN(Accelerator.CPU, "unknown");

    /** Human-readable identifier for diagnostics; same as enum [name]. */
    val displayName: String get() = name
}

/** Numeric precision / quantization of model weights and primary compute. */
@Serializable
enum class Precision { FP32, FP16, BF16, INT8, UINT8, INT16, MIXED, UNKNOWN }

/** Model artifact container format. */
@Serializable
enum class ModelFormat(val extensions: List<String>, val defaultFileName: String) {
    ONNX(listOf(".onnx"), "model.onnx"),
    TFLITE(listOf(".tflite"), "model.tflite"),
    COREML(listOf(".mlmodel", ".mlpackage", ".mlmodelc"), "model.mlmodel"),
    PTE(listOf(".pte"), "model.pte"),
    OTHER(emptyList(), "model.bin"),
    UNKNOWN(emptyList(), "model.bin");

    /** True when [fileName] ends with one of the accepted extensions (any name for OTHER/UNKNOWN). */
    fun acceptsFileName(fileName: String): Boolean {
        if (extensions.isEmpty()) return true
        val lower = fileName.lowercase()
        return extensions.any { lower.endsWith(it) }
    }
}

/**
 * A concrete compute device known to the app.
 *
 * [id] is a stable *local* identifier (never a hardware serial or personal id), e.g.
 * `"windows:gpu:0:dml"` or `"android:npu:qnn:htp73"`. [arch] is the CPU ABI/architecture
 * (`"x86_64"`, `"arm64-v8a"`, `"aarch64"`...). [os] is a lowercase OS tag optionally with a version
 * (`"windows-11"`, `"android-15"`, `"macos-15"`, `"ios-18"`); constraints match on the part before
 * `-` or the full string. [driverVersion] and [runtimeVersion] identify the loaded driver and ML
 * runtime (ORT, LiteRT, Core ML...) and are part of placement-pin fingerprints.
 *
 * [supportedPrecisions] and [supportedFormats] describe what this device/backend can execute;
 * compatibility is checked before a model is installed or a runtime session is created.
 * [memoryLimitBytes] is the working-set limit for a session (null = unknown, do not assume enough);
 * [dedicatedMemoryBytes] is dedicated VRAM/NPU memory when known. [socModel] and [extra] carry
 * extra identifiers such as `extra["npu.arch"] = "73"` used to pick architecture-specific plugin files.
 */
@Serializable
data class ComputeDevice(
    val id: String,
    val vendor: String = "",
    val arch: String = "",
    val os: String = "",
    val driverVersion: String = "",
    val runtimeVersion: String = "",
    val supportedPrecisions: Set<Precision> = setOf(Precision.FP32),
    val supportedFormats: Set<ModelFormat> = setOf(ModelFormat.ONNX),
    val backend: Backend = Backend.CPU,
    val accelerator: Accelerator = Accelerator.CPU,
    val memoryLimitBytes: Long? = null,
    val dedicatedMemoryBytes: Long? = null,
    val socModel: String = "",
    val fingerprint: String = "",
    val extra: Map<String, String> = emptyMap(),
) {
    /** True when a file architecture tag matches this device's ABI, NPU arch or SoC model. */
    fun matchesFileArch(fileArch: String?): Boolean {
        if (fileArch == null) return true
        return fileArch.equals(arch, ignoreCase = true) ||
            fileArch.equals(extra[NPU_ARCH_KEY], ignoreCase = true) ||
            fileArch.equals(socModel, ignoreCase = true)
    }

    /** Requested placement on this device (backend override allowed); never proof of actual placement. */
    fun requestedPlacement(
        backend: Backend = this.backend,
        strict: Boolean = false,
        acceleratorOverride: Accelerator? = null,
    ): RequestedPlacement = RequestedPlacement(
        deviceId = id,
        accelerator = acceleratorOverride ?: if (backend != this.backend) backend.accelerator else accelerator,
        backend = backend,
        provider = backend.provider,
        strict = strict,
    )

    companion object {
        /** Key in [extra] holding the NPU architecture tag matched against [ModelFile.arch]. */
        const val NPU_ARCH_KEY: String = "npu.arch"
    }
}
