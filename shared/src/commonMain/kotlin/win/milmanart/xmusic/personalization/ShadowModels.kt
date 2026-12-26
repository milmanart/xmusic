package win.milmanart.xmusic.personalization

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.math.tanh
import kotlin.random.Random

/**
 * Residual linear conditional logit scorer:
 *   logit_i = log(max(p0_i, eps)) + clamp(w . x_i + b, -4, 4)
 */
class ResidualLinearModel(
    val dim: Int = FeatureSchemaV1.DIMENSION,
    val weights: DoubleArray = DoubleArray(dim),
    var bias: Double = 0.0,
    val schema: FeatureSchema = FeatureSchemaV1,
) {
    fun residual(x: FloatArray): Double {
        var dot = bias
        val n = minOf(dim, x.size)
        for (i in 0 until n) dot += weights[i] * x[i].toDouble()
        return clampFinite(dot, -4.0, 4.0)
    }

    fun scoreCandidates(
        snapshot: ContextSnapshot,
        habits: HabitSnapshot,
        candidates: List<RecommendationCandidate>,
        priors: List<Double>,
    ): List<Double> {
        if (candidates.isEmpty()) return emptyList()
        val logits = DoubleArray(candidates.size) { i ->
            val p0 = priors.getOrElse(i) { 1.0 / candidates.size }
            val x = schema.extract(snapshot, habits, candidates[i], p0)
            safeLog(p0) + residual(x)
        }
        return softmax(logits).toList()
    }

    fun toArtifact(
        version: String,
        generatorVersion: String,
        createdUtcMs: Long,
        cutoffUtcMs: Long,
        dataGeneration: Long,
        alpha: Double,
        seed: Long,
        sampleCount: Int,
        effectiveN: Double,
        valLoss: Double,
        rulesValLoss: Double,
        consecutiveWins: Int,
    ): ModelArtifact = ModelArtifact(
        version = version,
        kind = "residual_linear",
        schemaVersion = schema.version,
        schemaHash = schema.hash,
        generatorVersion = generatorVersion,
        createdUtcMs = createdUtcMs,
        trainingCutoffUtcMs = cutoffUtcMs,
        dataGeneration = dataGeneration,
        alpha = alpha,
        seed = seed,
        sampleCount = sampleCount,
        effectiveN = effectiveN,
        valLogLoss = valLoss,
        rulesValLogLoss = rulesValLoss,
        weights = weights.toList(),
        biases = listOf(bias),
        hiddenSize = 0,
        consecutiveWins = consecutiveWins,
    )

    companion object {
        fun fromArtifact(artifact: ModelArtifact): ResidualLinearModel? {
            if (artifact.kind != "residual_linear") return null
            val schema = FeatureSchemas.byHash(artifact.schemaHash) ?: return null
            if (artifact.weights.size != schema.dimension) return null
            return ResidualLinearModel(
                dim = schema.dimension,
                weights = artifact.weights.toDoubleArray(),
                bias = artifact.biases.firstOrNull() ?: 0.0,
                schema = schema,
            )
        }
    }
}

/**
 * Small residual MLP (D=66 -> H=24 tanh -> 1 = 1,633 params).
 * W1 uses deterministic seeded Xavier initialization; output layer (W2, b2) is ZERO-INITIALIZED
 * so an untrained model outputs an exact 0.0 residual and equals the rules/counts prior.
 */
class ResidualMlpModel(
    val dim: Int = FeatureSchemaV1.DIMENSION,
    val hidden: Int = DEFAULT_HIDDEN,
    val w1: DoubleArray,
    val b1: DoubleArray,
    val w2: DoubleArray,
    var b2: Double,
    val schema: FeatureSchema = FeatureSchemaV1,
) {
    fun residual(x: FloatArray): Double {
        var out = b2
        for (h in 0 until hidden) {
            var z = b1[h]
            val row = h * dim
            val n = minOf(dim, x.size)
            for (i in 0 until n) z += w1[row + i] * x[i].toDouble()
            out += w2[h] * tanh(z)
        }
        return clampFinite(out, -4.0, 4.0)
    }

    fun scoreCandidates(
        snapshot: ContextSnapshot,
        habits: HabitSnapshot,
        candidates: List<RecommendationCandidate>,
        priors: List<Double>,
    ): List<Double> {
        if (candidates.isEmpty()) return emptyList()
        val logits = DoubleArray(candidates.size) { i ->
            val p0 = priors.getOrElse(i) { 1.0 / candidates.size }
            val x = schema.extract(snapshot, habits, candidates[i], p0)
            safeLog(p0) + residual(x)
        }
        return softmax(logits).toList()
    }

    fun toArtifact(
        version: String,
        generatorVersion: String,
        createdUtcMs: Long,
        cutoffUtcMs: Long,
        dataGeneration: Long,
        alpha: Double,
        seed: Long,
        sampleCount: Int,
        effectiveN: Double,
        valLoss: Double,
        rulesValLoss: Double,
        consecutiveWins: Int,
    ): ModelArtifact = ModelArtifact(
        version = version,
        kind = "residual_mlp",
        schemaVersion = schema.version,
        schemaHash = schema.hash,
        generatorVersion = generatorVersion,
        createdUtcMs = createdUtcMs,
        trainingCutoffUtcMs = cutoffUtcMs,
        dataGeneration = dataGeneration,
        alpha = alpha,
        seed = seed,
        sampleCount = sampleCount,
        effectiveN = effectiveN,
        valLogLoss = valLoss,
        rulesValLogLoss = rulesValLoss,
        weights = w1.toList() + w2.toList(),
        biases = b1.toList() + listOf(b2),
        hiddenSize = hidden,
        consecutiveWins = consecutiveWins,
    )

    companion object {
        const val DEFAULT_HIDDEN = 24

        fun zeroResidual(
            seed: Long = 42L,
            dim: Int = FeatureSchemaV1.DIMENSION,
            hidden: Int = DEFAULT_HIDDEN,
            schema: FeatureSchema = FeatureSchemaV1,
        ): ResidualMlpModel {
            val rng = Random(seed)
            val scale = sqrt(2.0 / (dim + hidden))
            val w1 = DoubleArray(hidden * dim) { (rng.nextDouble() * 2.0 - 1.0) * scale }
            return ResidualMlpModel(dim, hidden, w1, DoubleArray(hidden), DoubleArray(hidden), 0.0, schema)
        }

        fun fromArtifact(artifact: ModelArtifact): ResidualMlpModel? {
            if (artifact.kind != "residual_mlp") return null
            val schema = FeatureSchemas.byHash(artifact.schemaHash) ?: return null
            val h = artifact.hiddenSize
            val d = schema.dimension
            if (h <= 0 || artifact.weights.size != h * d + h || artifact.biases.size != h + 1) return null
            val w1 = DoubleArray(h * d) { artifact.weights[it] }
            val w2 = DoubleArray(h) { artifact.weights[h * d + it] }
            val b1 = DoubleArray(h) { artifact.biases[it] }
            val b2 = artifact.biases[h]
            return ResidualMlpModel(d, h, w1, b1, w2, b2, schema)
        }
    }
}

/** Scale the learned residual in logit space. pModel is softmax(log(p0) + residual). */
fun serveProbabilities(p0: List<Double>, pModel: List<Double>, alpha: Double): List<Double> {
    if (p0.isEmpty()) return emptyList()
    val a = alpha.takeIf { it.isFinite() }?.coerceIn(0.0, 0.5) ?: 0.0
    if (a == 0.0 || pModel.size != p0.size) return p0
    return softmax(DoubleArray(p0.size) { i ->
        (1.0 - a) * safeLog(p0[i]) + a * safeLog(pModel[i])
    }).toList()
}

data class TrainResult(
    val linear: ModelArtifact,
    val mlp: ModelArtifact,
    val rulesValLoss: Double,
    val linearValLoss: Double,
    val mlpValLoss: Double,
    val effectiveN: Double,
    val sampleCount: Int,
) {
    val schemaVersion: String get() = mlp.schemaVersion
    val preferredValLoss: Double get() = minOf(linearValLoss, mlpValLoss)
    val preferredModel: String get() = if (linearValLoss <= mlpValLoss + 1e-9) "residual_linear" else "residual_mlp"
}

data class SchemaComparison(val v1: TrainResult?, val v2: TrainResult?)

/**
 * Deterministic full-batch Adam trainer with L2 regularization and chronological train/val split.
 * Checks [shouldContinue] every epoch so erase/cancellation aborts immediately.
 */
object ShadowTrainer {
    private data class Prepared(
        val xs: Array<FloatArray>,
        val priors: DoubleArray,
        val targetIdx: Int,
        val weight: Double,
        val ts: Long,
        val session: String,
    )

    fun train(
        examples: List<TrainingExample>,
        dataGeneration: Long,
        nowUtcMs: Long,
        generatorVersion: String = CandidateGenerator.VERSION,
        epochs: Int = 60,
        lr: Double = 0.04,
        l2: Double = 0.02,
        seed: Long = 42L,
        alpha: Double = 0.0,
        consecutiveWins: Int = 0,
        schema: FeatureSchema = FeatureSchemaV1,
        validationAfterUtcMs: Long? = null,
        shouldContinue: () -> Boolean = { true },
    ): TrainResult? {
        val eligible = examples
            .filter {
                it.candidateCovered &&
                    it.effectiveWeight > 0.0 &&
                    it.targetCandidateId != null &&
                    it.candidates.size >= 2 &&
                    it.priorProbs.size == it.candidates.size &&
                    schemaSupportsExample(schema, it)
            }
            .sortedBy { it.createdUtcMs }
        if (eligible.isEmpty() || !shouldContinue()) return null

        val prepared = eligible.mapNotNull { ex ->
            val idx = ex.candidates.indexOfFirst { it.candidateId == ex.targetCandidateId }
            if (idx < 0) return@mapNotNull null
            val xs = Array(ex.candidates.size) { i ->
                schema.extract(ex.snapshot, ex.habits, ex.candidates[i], ex.priorProbs[i])
            }
            Prepared(
                xs = xs,
                priors = ex.priorProbs.toDoubleArray(),
                targetIdx = idx,
                weight = ex.effectiveWeight,
                ts = ex.createdUtcMs,
                session = ex.sessionId ?: ex.predictionId ?: ex.choiceId,
            )
        }
        if (prepared.size < 2) return null

        // Validation must be a set of later complete sessions; never train==val and never split one session.
        val orderedSessions = prepared.groupBy { it.session }
            .mapValues { (_, rows) -> rows.minOf { it.ts } }
            .entries.sortedBy { it.value }
            .map { it.key }
        if (orderedSessions.size < 2) return null
        val valSessionCount = max(1, orderedSessions.size / 5)
        val firstBySession = prepared.groupBy { it.session }.mapValues { (_, rows) -> rows.minOf { it.ts } }
        val valSessions = orderedSessions.filter {
            validationAfterUtcMs == null || firstBySession.getValue(it) > validationAfterUtcMs
        }.takeLast(valSessionCount).toSet()
        val valSet = prepared.filter { it.session in valSessions }
        val firstValidation = valSet.minOfOrNull { it.ts } ?: return null
        val trainSet = prepared.groupBy { it.session }.values
            .filter { rows -> rows.all { it.ts < firstValidation } }.flatten()
        if (trainSet.isEmpty() || valSet.isEmpty()) return null

        val effectiveN = prepared.sumOf { it.weight }
        // The stored cutoff is the last timestamp actually used for training, excluding validation rows.
        val cutoff = trainSet.maxOf { it.ts }
        val rulesValLoss = evalLoss(valSet) { _, p0 -> safeLog(p0) }

        val linear = trainLinear(trainSet, schema, epochs, lr, l2, shouldContinue) ?: return null
        val mlp = trainMlp(trainSet, schema, epochs, lr * 0.6, l2, seed, shouldContinue) ?: return null

        val linValLoss = evalLoss(valSet) { x, p0 -> safeLog(p0) + linear.residual(x) }
        val mlpValLoss = evalLoss(valSet) { x, p0 -> safeLog(p0) + mlp.residual(x) }
        val tag = "shadow-$nowUtcMs"

        return TrainResult(
            linear = linear.toArtifact(
                "$tag-lin", generatorVersion, nowUtcMs, cutoff, dataGeneration, alpha, seed,
                prepared.size, effectiveN, linValLoss, rulesValLoss, consecutiveWins,
            ).copy(observedThroughUtcMs = prepared.maxOf { it.ts }),
            mlp = mlp.toArtifact(
                "$tag-mlp", generatorVersion, nowUtcMs, cutoff, dataGeneration, alpha, seed,
                prepared.size, effectiveN, mlpValLoss, rulesValLoss, consecutiveWins,
            ).copy(observedThroughUtcMs = prepared.maxOf { it.ts }),
            rulesValLoss = rulesValLoss,
            linearValLoss = linValLoss,
            mlpValLoss = mlpValLoss,
            effectiveN = effectiveN,
            sampleCount = prepared.size,
        )
    }

    internal fun schemaSupportsExample(schema: FeatureSchema, example: TrainingExample): Boolean = when (schema.version) {
        FeatureSchemaV1.VERSION -> true
        FeatureSchemaV2.VERSION -> example.habitsSchemaVersion == FeatureSchemaV2.HABITS_SCHEMA_VERSION
        else -> false
    }

    /** Trains v1 and v2 on the same v2-capable examples for an apples-to-apples chronological comparison. */
    fun compareSchemas(
        examples: List<TrainingExample>,
        dataGeneration: Long,
        nowUtcMs: Long,
        epochs: Int = 60,
        seed: Long = 42L,
        shouldContinue: () -> Boolean = { true },
    ): SchemaComparison {
        // Historical examples without v2 habit statistics are not backfilled: compare on v2-capable ones only.
        val usable = examples.filter { it.habitsSchemaVersion == FeatureSchemaV2.HABITS_SCHEMA_VERSION }
        return SchemaComparison(
            v1 = train(usable, dataGeneration, nowUtcMs, epochs = epochs, seed = seed, schema = FeatureSchemaV1, shouldContinue = shouldContinue),
            v2 = train(usable, dataGeneration, nowUtcMs, epochs = epochs, seed = seed, schema = FeatureSchemaV2, shouldContinue = shouldContinue),
        )
    }

    private fun evalLoss(data: List<Prepared>, logitFn: (FloatArray, Double) -> Double): Double {
        var loss = 0.0; var wSum = 0.0
        for (ex in data) {
            val logits = DoubleArray(ex.xs.size) { i -> logitFn(ex.xs[i], ex.priors[i]) }
            val probs = softmax(logits)
            loss += ex.weight * (-safeLog(probs[ex.targetIdx]))
            wSum += ex.weight
        }
        return if (wSum > 0.0) loss / wSum else 0.0
    }

    private fun trainLinear(
        data: List<Prepared>,
        schema: FeatureSchema,
        epochs: Int,
        lr: Double,
        l2: Double,
        shouldContinue: () -> Boolean,
    ): ResidualLinearModel? {
        val d = schema.dimension
        val model = ResidualLinearModel(d, schema = schema)
        val mW = DoubleArray(d); val vW = DoubleArray(d)
        var mB = 0.0; var vB = 0.0
        val b1 = 0.9; val b2 = 0.999; val eps = 1e-8
        val totalW = data.sumOf { it.weight }.coerceAtLeast(1e-9)

        for (ep in 1..epochs) {
            if (!shouldContinue()) return null
            val gW = DoubleArray(d)
            var gB = 0.0
            for (ex in data) {
                val logits = DoubleArray(ex.xs.size) { i -> safeLog(ex.priors[i]) + model.residual(ex.xs[i]) }
                val probs = softmax(logits)
                for (i in ex.xs.indices) {
                    val diff = (probs[i] - (if (i == ex.targetIdx) 1.0 else 0.0)) * ex.weight / totalW
                    gB += diff
                    val xi = ex.xs[i]
                    for (j in 0 until d) gW[j] += diff * xi[j].toDouble()
                }
            }
            val b1c = 1.0 - pow(b1, ep); val b2c = 1.0 - pow(b2, ep)
            for (j in 0 until d) {
                val g = gW[j] + l2 * model.weights[j]
                mW[j] = b1 * mW[j] + (1.0 - b1) * g
                vW[j] = b2 * vW[j] + (1.0 - b2) * g * g
                model.weights[j] -= lr * (mW[j] / b1c) / (sqrt(vW[j] / b2c) + eps)
            }
            mB = b1 * mB + (1.0 - b1) * gB
            vB = b2 * vB + (1.0 - b2) * gB * gB
            model.bias -= lr * (mB / b1c) / (sqrt(vB / b2c) + eps)
        }
        return model
    }

    private fun trainMlp(
        data: List<Prepared>,
        schema: FeatureSchema,
        epochs: Int,
        lr: Double,
        l2: Double,
        seed: Long,
        shouldContinue: () -> Boolean,
    ): ResidualMlpModel? {
        val d = schema.dimension
        val hSize = ResidualMlpModel.DEFAULT_HIDDEN
        val model = ResidualMlpModel.zeroResidual(seed, d, hSize, schema)
        val mW1 = DoubleArray(hSize * d); val vW1 = DoubleArray(hSize * d)
        val mB1 = DoubleArray(hSize); val vB1 = DoubleArray(hSize)
        val mW2 = DoubleArray(hSize); val vW2 = DoubleArray(hSize)
        var mB2 = 0.0; var vB2 = 0.0
        val beta1 = 0.9; val beta2 = 0.999; val eps = 1e-8
        val totalW = data.sumOf { it.weight }.coerceAtLeast(1e-9)

        for (ep in 1..epochs) {
            if (!shouldContinue()) return null
            val gW1 = DoubleArray(hSize * d)
            val gB1 = DoubleArray(hSize)
            val gW2 = DoubleArray(hSize)
            var gB2 = 0.0
            val hiddenActs = DoubleArray(hSize)

            for (ex in data) {
                val logits = DoubleArray(ex.xs.size)
                val cachedActs = Array(ex.xs.size) { DoubleArray(hSize) }
                for (i in ex.xs.indices) {
                    val xi = ex.xs[i]
                    var out = model.b2
                    for (h in 0 until hSize) {
                        var z = model.b1[h]
                        val row = h * d
                        for (j in 0 until d) z += model.w1[row + j] * xi[j].toDouble()
                        val a = tanh(z)
                        cachedActs[i][h] = a
                        out += model.w2[h] * a
                    }
                    logits[i] = safeLog(ex.priors[i]) + clampFinite(out, -4.0, 4.0)
                }
                val probs = softmax(logits)
                for (i in ex.xs.indices) {
                    val diff = (probs[i] - (if (i == ex.targetIdx) 1.0 else 0.0)) * ex.weight / totalW
                    if (abs(diff) < 1e-12) continue
                    val acts = cachedActs[i]
                    val xi = ex.xs[i]
                    gB2 += diff
                    for (h in 0 until hSize) {
                        hiddenActs[h] = acts[h]
                        gW2[h] += diff * acts[h]
                        val dz = diff * model.w2[h] * (1.0 - acts[h] * acts[h])
                        gB1[h] += dz
                        val row = h * d
                        for (j in 0 until d) gW1[row + j] += dz * xi[j].toDouble()
                    }
                }
            }
            val b1c = 1.0 - pow(beta1, ep); val b2c = 1.0 - pow(beta2, ep)
            for (k in gW1.indices) {
                val g = gW1[k] + l2 * model.w1[k]
                mW1[k] = beta1 * mW1[k] + (1.0 - beta1) * g
                vW1[k] = beta2 * vW1[k] + (1.0 - beta2) * g * g
                model.w1[k] -= lr * (mW1[k] / b1c) / (sqrt(vW1[k] / b2c) + eps)
            }
            for (h in 0 until hSize) {
                val g1 = gB1[h]
                mB1[h] = beta1 * mB1[h] + (1.0 - beta1) * g1
                vB1[h] = beta2 * vB1[h] + (1.0 - beta2) * g1 * g1
                model.b1[h] -= lr * (mB1[h] / b1c) / (sqrt(vB1[h] / b2c) + eps)

                val g2 = gW2[h] + l2 * model.w2[h]
                mW2[h] = beta1 * mW2[h] + (1.0 - beta1) * g2
                vW2[h] = beta2 * vW2[h] + (1.0 - beta2) * g2 * g2
                model.w2[h] -= lr * (mW2[h] / b1c) / (sqrt(vW2[h] / b2c) + eps)
            }
            mB2 = beta1 * mB2 + (1.0 - beta1) * gB2
            vB2 = beta2 * vB2 + (1.0 - beta2) * gB2 * gB2
            model.b2 -= lr * (mB2 / b1c) / (sqrt(vB2 / b2c) + eps)
        }
        return model
    }

    private fun pow(base: Double, exp: Int): Double {
        var r = 1.0
        repeat(exp) { r *= base }
        return r
    }
}
