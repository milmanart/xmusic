package win.milmanart.xmusic.app

import android.content.Context
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.BuiltinNpuAcceleratorProvider
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.NpuCompatibilityChecker
import com.google.ai.edge.litert.TensorBuffer
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import win.milmanart.xmusic.xlog

/**
 * The Focus model on Google LiteRT: the accelerator path for every phone the Qualcomm QNN path does not cover
 * (MediaTek, Google Tensor, Samsung Exynos, older Snapdragon). A MediaTek Dimensity from LiteRT's list runs it on
 * its NPU (compiled on the phone); everything else runs it on the GPU (OpenCL / OpenGL), and LiteRT itself keeps
 * any operation the accelerator refuses on the CPU. Input and output are the same 1x4x2560x256 spectrogram the
 * ONNX model uses (the converted model keeps NCHW).
 */
class LiteRtFocus private constructor(
    /** The one thread every LiteRT call runs on: the GPU's OpenGL context belongs to the thread that made it. */
    private val thread: ExecutorService,
    private val env: Environment,
    private val model: CompiledModel,
    /** Short label for the badge and the diagnostics, e.g. "GPU LiteRT" or "NPU MediaTek". */
    val label: String,
    /** True when the NPU was requested and LiteRT reported it available. */
    val npu: Boolean,
    /** True when LiteRT opened the GPU accelerator (not the CPU-only fallback). */
    val gpu: Boolean,
) : AutoCloseable {
    private val inputs: List<TensorBuffer> = on(thread) { model.createInputBuffers() }
    private val outputs: List<TensorBuffer> = on(thread) { model.createOutputBuffers() }

    /** One spectrogram chunk through the model; [out] receives as many floats as it holds. */
    fun run(spec: FloatArray, out: FloatArray) {
        // A chunk that timed out is still running on the one thread: queueing behind it would only hang the caller.
        if (stuck) error("LiteRT is stuck")
        // A GPU driver that never returns must not hang Focus: the first run also compiles the GPU kernels.
        val limitMs = if (runs == 0) FIRST_RUN_MS else RUN_MS
        val task = thread.submit<FloatArray> {
            inputs[0].writeFloat(spec)
            model.run(inputs, outputs)
            outputs[0].readFloat()
        }
        val result = try {
            task.get(limitMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        } catch (e: java.util.concurrent.TimeoutException) {
            task.cancel(true)
            stuck = true
            error("LiteRT run took over ${limitMs / 1000} s")
        }
        require(result.size >= out.size) { "LiteRT output has ${result.size} floats, expected ${out.size}" }
        System.arraycopy(result, 0, out, 0, out.size)
        runs++
    }

    private var runs = 0

    /** A run that timed out left the LiteRT thread busy forever: this instance computes nothing more. */
    @Volatile private var stuck = false

    override fun close() {
        if (stuck) {
            // The one thread is stuck in a native call: closing on it would only wait for it.
            thread.shutdownNow()
            return
        }
        val release = {
            inputs.forEach { runCatching { it.close() } }
            outputs.forEach { runCatching { it.close() } }
            runCatching { model.close() }
            runCatching { env.close() }
            Unit
        }
        try {
            // Already on the LiteRT thread (the constructor runs inside open): no hop, or it would wait on itself.
            if (Thread.currentThread().name == THREAD_NAME) {
                release()
            } else {
                val task = thread.submit { release() }
                try {
                    // A driver that stopped answering must not keep the caller: the wait is bounded.
                    task.get(CLOSE_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (_: Exception) {
                    task.cancel(true)
                }
            }
        } finally {
            thread.shutdownNow()
        }
    }

    companion object {
        /** MediaTek Dimensity chips LiteRT compiles for on the phone (its MediaTek NPU page, Dec 2026). */
        private val MEDIATEK_NPU = setOf("MT6878", "MT6897", "MT6983", "MT6985", "MT6989", "MT6991", "MT6990")

        private fun cpuThreads(): Int = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)

        /** True when this SoC should try the NPU through LiteRT (Android 12+, a listed Dimensity). */
        fun mediatekNpu(device: FocusDevice): Boolean =
            android.os.Build.VERSION.SDK_INT >= 31 && device.vendor == SocVendor.MEDIATEK &&
                MEDIATEK_NPU.any { device.socModel.uppercase().startsWith(it) }

        /**
         * Opens [modelFile] on the NPU (MediaTek, when [tryNpu]) or the GPU, with the CPU as LiteRT's own fallback.
         * GPU kernels are cached in [cacheDir], so the second start is fast.
         */
        fun open(context: Context, modelFile: File, cacheDir: File, tryNpu: Boolean): LiteRtFocus {
            val thread = Executors.newSingleThreadExecutor { r -> Thread(r, THREAD_NAME).apply { isDaemon = true } }
            // The NPU compiles the model on the phone at open: a compiler that never returns must not hang Focus.
            val task = thread.submit<LiteRtFocus> { openOn(thread, context, modelFile, cacheDir, tryNpu) }
            return try {
                task.get(OPEN_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: java.util.concurrent.ExecutionException) {
                thread.shutdown()
                throw e.cause ?: e
            } catch (e: java.util.concurrent.TimeoutException) {
                task.cancel(true)
                // A compiler that never returns keeps the thread: do not leave it waiting in the pool.
                thread.shutdownNow()
                error("LiteRT did not open in ${OPEN_MS / 1000} s")
            }
        }

        /** Runs [block] on [thread] and waits; exceptions come back as they were. */
        private fun <T> on(thread: ExecutorService, block: () -> T): T {
            // Already on the LiteRT thread (the constructor runs inside open): no hop, or it would wait on itself.
            if (Thread.currentThread().name == THREAD_NAME) return block()
            return try {
                thread.submit<T> { block() }.get()
            } catch (e: java.util.concurrent.ExecutionException) {
                throw e.cause ?: e
            }
        }

        private const val THREAD_NAME = "xmusic-litert"
        private const val OPEN_MS = 180_000L
        private const val CLOSE_MS = 10_000L
        private const val FIRST_RUN_MS = 90_000L
        private const val RUN_MS = 30_000L

        private fun openOn(thread: ExecutorService, context: Context, modelFile: File, cacheDir: File, tryNpu: Boolean): LiteRtFocus {
            if (tryNpu) {
                runCatching { openNpu(thread, context, modelFile) }
                    .onSuccess { return it }
                    .onFailure { xlog("liteRt: NPU unavailable (${it.message}), trying the GPU") }
            }
            val env = Environment.create(context)
            try {
                val available = runCatching { env.getAvailableAccelerators() }.getOrDefault(emptySet())
                cacheDir.mkdirs()
                val options = CompiledModel.Options(Accelerator.GPU, Accelerator.CPU).apply {
                    // What the GPU does not take runs on the CPU: on every core, not on LiteRT's default single thread.
                    cpuOptions = CompiledModel.CpuOptions(numThreads = cpuThreads())
                    gpuOptions = CompiledModel.GpuOptions(
                        precision = CompiledModel.GpuOptions.Precision.FP16,
                        serializationDir = cacheDir.absolutePath,
                        modelCacheKey = "focus-${modelFile.length()}-${modelFile.lastModified()}",
                        serializeProgramCache = true,
                    )
                }
                val model = CompiledModel.create(modelFile.absolutePath, options, env)
                val gpu = Accelerator.GPU in available
                xlog("liteRt: model open (accelerators ${available.joinToString()})")
                return LiteRtFocus(thread, env, model, if (gpu) "GPU LiteRT" else "CPU LiteRT", npu = false, gpu = gpu)
            } catch (t: Throwable) {
                runCatching { env.close() }
                throw t
            }
        }

        private fun openNpu(thread: ExecutorService, context: Context, modelFile: File): LiteRtFocus {
            // The MediaTek dispatch and compiler plugin ship in the APK (litert-npu-runtime-mediatek); the provider
            // points LiteRT at nativeLibraryDir, no Google Play delivery involved.
            val provider = BuiltinNpuAcceleratorProvider(context, NpuCompatibilityChecker.Mediatek)
            if (!provider.isDeviceSupported()) error("MediaTek NPU not supported on this device")
            val env = Environment.create(context, provider)
            try {
                val available = env.getAvailableAccelerators()
                if (Accelerator.NPU !in available) error("no NPU accelerator (${available.joinToString()})")
                val model = CompiledModel.create(
                    modelFile.absolutePath,
                    CompiledModel.Options(Accelerator.NPU, Accelerator.GPU, Accelerator.CPU).apply {
                        cpuOptions = CompiledModel.CpuOptions(numThreads = cpuThreads())
                    },
                    env,
                )
                xlog("liteRt: model open on the MediaTek NPU")
                return LiteRtFocus(thread, env, model, "NPU MediaTek", npu = true, gpu = false)
            } catch (t: Throwable) {
                runCatching { env.close() }
                throw t
            }
        }
    }
}
