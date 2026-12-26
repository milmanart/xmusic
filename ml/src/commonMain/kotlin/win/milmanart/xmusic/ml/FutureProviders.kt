package win.milmanart.xmusic.ml

/**
 * Future task provider contracts layered over [MlRuntime]/[MlSession] (not over player types or
 * the MDX separator format). Each provider owns an [MlSession], so epoch/cancel/release semantics
 * are the runtime's semantics. Inputs/outputs are named FLOAT32 tensors already preprocessed by the
 * caller according to the model's `IoSpec`; no PCM/audio/player dependency is implied.
 */

/** Generic named-tensor inference request. */
data class TensorRequest(
    val inputs: Map<String, FloatArray>,
    val epoch: Long? = null,
    val deadlineMonoMs: Long? = null,
)

/** Generic named-tensor inference response. */
data class TensorResponse(
    val outputs: Map<String, FloatArray>,
    val report: RunReport,
)

/**
 * Provider for audio feature extraction models (spectral/temporal features computed from already
 * windowed/preprocessed feature tensors; raw PCM decoding is not part of this contract).
 */
interface AudioFeatureProvider {
    val modelId: String
    val modelVersion: String
    val device: ComputeDevice
    val session: MlSession

    /** Runs the feature model on [request]; the first output tensor (or [AudioFeatureRequest.outputName]) is returned as features. */
    suspend fun extract(request: AudioFeatureRequest): AudioFeatureResult

    /** Releases the underlying session. */
    suspend fun close()
}

data class AudioFeatureRequest(
    val features: FloatArray,
    val inputName: String = "input",
    val outputName: String? = null,
    val epoch: Long? = null,
    val deadlineMonoMs: Long? = null,
)

data class AudioFeatureResult(
    val features: FloatArray,
    val outputs: Map<String, FloatArray>,
    val report: RunReport,
)

/** Provider for embedding models (e.g. track/artist/user embedding vectors). */
interface EmbeddingProvider {
    val modelId: String
    val modelVersion: String
    val device: ComputeDevice
    val session: MlSession

    suspend fun embed(request: EmbeddingRequest): EmbeddingResult

    suspend fun close()
}

data class EmbeddingRequest(
    val input: FloatArray,
    val inputName: String = "input",
    val outputName: String? = null,
    val epoch: Long? = null,
    val deadlineMonoMs: Long? = null,
)

data class EmbeddingResult(
    val embedding: FloatArray,
    val report: RunReport,
)

/** Provider for ranking/scoring models (e.g. personalization candidate scoring). */
interface RankerProvider {
    val modelId: String
    val modelVersion: String
    val device: ComputeDevice
    val session: MlSession

    suspend fun rank(request: RankRequest): RankResult

    suspend fun close()
}

data class RankRequest(
    val inputs: Map<String, FloatArray>,
    /** Output tensor carrying scores; null = first output declared by [MlSession.buffers]. */
    val outputName: String? = null,
    val epoch: Long? = null,
    val deadlineMonoMs: Long? = null,
)

data class RankResult(
    val scores: FloatArray,
    val outputs: Map<String, FloatArray>,
    val report: RunReport,
)

/** Shared helpers for providers that allocate reusable output buffers from [MlSession.buffers]. */
object MlSessionBuffers {
    /** Name of the first OUTPUT buffer declared by [session]. */
    fun firstOutputName(session: MlSession): String =
        session.buffers.firstOrNull { it.direction == TensorDirection.OUTPUT }?.name
            ?: throw MlException(MlErrorCode.INVALID_OUTPUT, "session ${session.modelId}@${session.modelVersion} declares no output buffers")

    /**
     * Allocates zero-filled FLOAT32 output arrays matching every static OUTPUT buffer of [session].
     * Throws [MlException] with [MlErrorCode.INVALID_OUTPUT] for dynamic (`-1`) output shapes that
     * need explicit sizing by the caller.
     */
    fun allocateOutputs(session: MlSession): MutableMap<String, FloatArray> {
        val result = LinkedHashMap<String, FloatArray>()
        for (spec in session.buffers) {
            if (spec.direction != TensorDirection.OUTPUT) continue
            val capacity = spec.capacityElements
                ?: throw MlException(
                    MlErrorCode.INVALID_OUTPUT,
                    "output buffer '${spec.name}' has dynamic shape ${spec.shape}; allocate it explicitly",
                )
            result[spec.name] = FloatArray(capacity)
        }
        if (result.isEmpty()) {
            throw MlException(MlErrorCode.INVALID_OUTPUT, "session ${session.modelId}@${session.modelVersion} declares no output buffers")
        }
        return result
    }
}
