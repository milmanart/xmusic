package win.milmanart.xmusic.personalization

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Chronological evaluator over pre-decision predictions & qualified choices.
 *
 * Separates:
 * - history counts (all qualified choices, including choices without a comparable prediction),
 * - eligible training examples (playlist choices with a matched prediction; uncovered ones count in coverage),
 * - comparable covered pairs used for rules / linear / MLP gates.
 *
 * Promotion gates: 150 weight comparable choices, 28 days, >=5% log-loss improvement against rules on two
 * consecutive disjoint chronological windows, positive session-clustered 95% CI, no calibration degradation,
 * two consecutive winning retrains. The recommended alpha is diagnostics only; the coordinator applies alpha=0.
 */
object ShadowEvaluator {
    const val MIN_EFFECTIVE_N = 150.0
    const val MIN_SPAN_DAYS = 28.0
    const val MIN_IMPROVEMENT_FRAC = 0.05
    const val MAX_ALPHA = 0.50
    const val ROLLBACK_WINDOW_MS = 14L * 86_400_000L
    const val MAX_CALIBRATION_WORSE = 0.02

    fun evaluate(
        predictions: List<PredictionRecord>,
        choices: List<ChoiceRecord>,
        examples: List<TrainingExample>,
        currentAlpha: Double = 0.0,
        consecutiveWins: Int = 0,
        nowUtcMs: Long = 0L,
    ): ShadowMetrics {
        val qualified = choices
            .filter { it.qualificationStatus == QualificationStatus.QUALIFIED && it.effectiveWeight > 0.0 }
            .sortedBy { it.createdUtcMs }
        val historyEffectiveN = qualified.sumOf { it.effectiveWeight }
        val historyMinTs = qualified.minOfOrNull { it.createdUtcMs } ?: 0L
        val historyMaxTs = qualified.maxOfOrNull { it.createdUtcMs } ?: 0L
        val historySpanDays = if (qualified.size >= 2) {
            (historyMaxTs - historyMinTs).coerceAtLeast(0L) / 86_400_000.0
        } else 0.0

        val choiceIds = choices.mapTo(mutableSetOf()) { it.choiceId }
        val eligibleExamples = examples.filter { it.effectiveWeight > 0.0 && it.choiceId in choiceIds }
        val examplesEffectiveN = eligibleExamples.sumOf { it.effectiveWeight }
        val coveredExamplesEffectiveN = eligibleExamples.filter { it.candidateCovered }.sumOf { it.effectiveWeight }
        val coverage = if (examplesEffectiveN > 1e-9) {
            (coveredExamplesEffectiveN / examplesEffectiveN).coerceIn(0.0, 1.0)
        } else 0.0

        val nonAbstained = predictions.filter { !it.abstained && it.recommendedCandidateId != null }
        val abstainRate = if (predictions.isNotEmpty()) {
            predictions.count { it.abstained }.toDouble() / predictions.size
        } else 0.0
        val impressionRate = if (nonAbstained.isNotEmpty()) {
            nonAbstained.count { it.impressionLogged }.toDouble() / nonAbstained.size
        } else 0.0

        val evaluationAlpha = if (currentAlpha <= 0.0) 0.25 else MAX_ALPHA
        val predById = predictions.associateBy { it.predictionId }
        val pairs = mutableListOf<EvalPair>()
        val seenPredictions = mutableSetOf<String>()
        for (c in qualified) {
            val pid = c.predictionId ?: continue
            // Only qualified playlist choices participate; an offline/no-playlist play must not consume the prediction.
            if (c.playlistId.isNullOrBlank()) continue
            if (!seenPredictions.add(pid)) continue // first qualified playlist choice per prediction
            val p = predById[pid] ?: continue
            // Comparable gate pairs require actual model outputs and >=2 alternatives; no rules fallback.
            if (p.candidates.size < 2) continue
            if (p.linearModelVersion == null || p.nnModelVersion == null) continue
            val nCands = p.candidates.size
            if (p.rulesProbs.size != nCands || p.linearProbs.size != nCands ||
                p.nnProbs.size != nCands || p.servedProbs.size != nCands
            ) continue
            if (c.createdUtcMs < p.createdUtcMs) continue
            val cid = c.candidateId ?: continue // uncovered playlist choice still consumed the prediction above
            val idx = p.candidates.indexOfFirst { it.candidateId == cid }
            if (idx < 0) continue
            val rProbs = p.rulesProbs
            val lProbs = serveProbabilities(rProbs, p.linearProbs, evaluationAlpha)
            val nProbs = serveProbabilities(rProbs, p.nnProbs, evaluationAlpha)
            val sProbs = p.servedProbs
            val rp = rProbs[idx]
            val lp = lProbs[idx]
            val np = nProbs[idx]
            val sp = sProbs[idx]
            pairs += EvalPair(
                ts = c.createdUtcMs,
                sessionId = c.sessionId,
                weight = c.effectiveWeight,
                prompted = c.prompted,
                rulesP = rp,
                linearP = lp,
                nnP = np,
                servedP = sp,
                rulesHit = argmax(rProbs) == idx,
                linearHit = argmax(lProbs) == idx,
                nnHit = argmax(nProbs) == idx,
                servedHit = argmax(sProbs) == idx,
                rulesTopConf = rProbs.maxOrNull() ?: rp,
                linearTopConf = lProbs.maxOrNull() ?: rp,
                nnTopConf = nProbs.maxOrNull() ?: rp,
            )
        }
        pairs.sortBy { it.ts }

        val pairsWeight = pairs.sumOf { it.weight }
        val effectiveN = pairsWeight
        val comparableSpanDays = if (pairs.size >= 2) {
            (pairs.last().ts - pairs.first().ts).coerceAtLeast(0L) / 86_400_000.0
        } else 0.0
        val organicN = pairs.filter { !it.prompted }.sumOf { it.weight }
        val promptedN = pairs.filter { it.prompted }.sumOf { it.weight }

        val rulesLoss = weightedLoss(pairs) { -safeLog(it.rulesP) }
        val linearLoss = weightedLoss(pairs) { -safeLog(it.linearP) }
        val nnLoss = weightedLoss(pairs) { -safeLog(it.nnP) }
        // Prefer the simpler linear correction when it is not worse than the MLP.
        val preferLinear = linearLoss <= nnLoss + 1e-9
        val preferredModel = if (preferLinear) "residual_linear" else "residual_mlp"
        val preferredLoss = if (preferLinear) linearLoss else nnLoss
        val rulesEce = computeEce(pairs, rules = true)
        val preferredEce = computeEce(pairs, rules = false, linear = preferLinear)

        val rulesHit = weightedHit(pairs) { it.rulesHit }
        val linearHit = weightedHit(pairs) { it.linearHit }
        val nnHit = weightedHit(pairs) { it.nnHit }
        val servedLoss = weightedLoss(pairs) { -safeLog(it.servedP) }
        val servedHit = weightedHit(pairs) { it.servedHit }

        val sortedExamples = eligibleExamples.sortedBy { it.createdUtcMs }
        val (coverage1, coverage2) = if (sortedExamples.size >= 2) {
            val mid = sortedExamples.size / 2
            coverageOf(sortedExamples.subList(0, mid)) to coverageOf(sortedExamples.subList(mid, sortedExamples.size))
        } else coverage to coverage

        val diffs = pairs.map { (-safeLog(it.rulesP)) - (-safeLog(if (preferLinear) it.linearP else it.nnP)) }
        val meanDiff = if (diffs.isNotEmpty()) {
            pairs.indices.sumOf { pairs[it].weight * diffs[it] } / pairsWeight.coerceAtLeast(1e-9)
        } else 0.0
        // Session-clustered standard error: choices inside one session are not independent.
        val ciLower = clusterCiLower(pairs, diffs, meanDiff)

        // Two consecutive non-overlapping chronological windows must both improve >= 5% vs rules.
        val (window1Imp, window2Imp) = if (pairs.size >= 2) {
            val mid = pairs.size / 2
            val w1 = pairs.subList(0, mid)
            val w2 = pairs.subList(mid, pairs.size)
            windowImprovement(w1, preferLinear) to windowImprovement(w2, preferLinear)
        } else 0.0 to 0.0

        // 14-day auto-rollback evaluates the ACTUAL served mixture vs rules, independent of retraining.
        val recentCutoff = if (nowUtcMs > 0L) nowUtcMs - ROLLBACK_WINDOW_MS else 0L
        val recent = if (recentCutoff > 0L) pairs.filter { it.ts >= recentCutoff } else emptyList()
        val rollback = currentAlpha > 0.0 && recent.size >= 10 && run {
            val rRules = weightedLoss(recent) { -safeLog(it.rulesP) }
            val rServed = weightedLoss(recent) { -safeLog(it.servedP) }
            rServed > rRules
        }

        val improvement = if (rulesLoss > 1e-6) (rulesLoss - preferredLoss) / rulesLoss else 0.0
        val calibrationOk = preferredEce <= rulesEce + MAX_CALIBRATION_WORSE
        val coverageOk = coverage2 >= coverage1 - 0.02
        val (recAlpha, reason) = when {
            rollback -> 0.0 to "rollback_14d_worse"
            effectiveN < MIN_EFFECTIVE_N -> currentAlpha to "need_more_comparable_n"
            comparableSpanDays < MIN_SPAN_DAYS -> currentAlpha to "need_28_days"
            window1Imp < MIN_IMPROVEMENT_FRAC || window2Imp < MIN_IMPROVEMENT_FRAC -> currentAlpha to "need_2_windows_5pct_gain"
            improvement < MIN_IMPROVEMENT_FRAC -> currentAlpha to "need_5pct_logloss_gain"
            ciLower == null || ciLower <= 0.0 -> currentAlpha to "ci_includes_degradation"
            !calibrationOk -> currentAlpha to "calibration_degraded"
            !coverageOk -> currentAlpha to "coverage_degraded"
            consecutiveWins < 2 -> currentAlpha to "need_2_consecutive_retrains"
            currentAlpha <= 0.0 -> 0.25 to "promote_to_0.25"
            currentAlpha < MAX_ALPHA -> MAX_ALPHA to "promote_to_0.50"
            else -> MAX_ALPHA to "at_max_alpha"
        }

        return ShadowMetrics(
            totalChoices = choices.size,
            qualifiedChoices = qualified.size,
            effectiveN = effectiveN,
            spanDays = comparableSpanDays,
            candidateCoverage = coverage,
            rulesLogLoss = rulesLoss,
            linearLogLoss = linearLoss,
            nnLogLoss = nnLoss,
            rulesHitAt1 = rulesHit,
            linearHitAt1 = linearHit,
            nnHitAt1 = nnHit,
            abstainRate = abstainRate,
            ece = preferredEce,
            organicEffectiveN = organicN,
            promptedEffectiveN = promptedN,
            recommendedAlpha = recAlpha,
            appliedAlpha = currentAlpha,
            gateReason = reason,
            rollbackTriggered = rollback,
            historyEffectiveN = historyEffectiveN,
            historySpanDays = historySpanDays,
            unmatchedEffectiveN = (historyEffectiveN - examplesEffectiveN).coerceAtLeast(0.0),
            trainingExamples = examples.size,
            examplesEffectiveN = examplesEffectiveN,
            coveredExamplesEffectiveN = coveredExamplesEffectiveN,
            preferredModel = preferredModel,
            rulesEce = rulesEce,
            window1Improvement = window1Imp,
            window2Improvement = window2Imp,
            ciLower = ciLower,
            servedLogLoss = servedLoss,
            servedHitAt1 = servedHit,
            coverageWindow1 = coverage1,
            coverageWindow2 = coverage2,
            nonAbstainedPredictions = nonAbstained.size,
            impressionRate = impressionRate,
        )
    }

    private fun coverageOf(examples: List<TrainingExample>): Double {
        val w = examples.sumOf { it.effectiveWeight }
        if (w <= 1e-9) return 0.0
        return (examples.filter { it.candidateCovered }.sumOf { it.effectiveWeight } / w).coerceIn(0.0, 1.0)
    }

    private data class EvalPair(
        val ts: Long,
        val sessionId: String,
        val weight: Double,
        val prompted: Boolean,
        val rulesP: Double,
        val linearP: Double,
        val nnP: Double,
        val servedP: Double,
        val rulesHit: Boolean,
        val linearHit: Boolean,
        val nnHit: Boolean,
        val servedHit: Boolean,
        val rulesTopConf: Double,
        val linearTopConf: Double,
        val nnTopConf: Double,
    )

    private fun weightedLoss(data: List<EvalPair>, loss: (EvalPair) -> Double): Double {
        val wSum = data.sumOf { it.weight }.coerceAtLeast(1e-9)
        return data.sumOf { it.weight * loss(it) } / wSum
    }

    private fun weightedHit(data: List<EvalPair>, hit: (EvalPair) -> Boolean): Double {
        val wSum = data.sumOf { it.weight }.coerceAtLeast(1e-9)
        return data.sumOf { if (hit(it)) it.weight else 0.0 } / wSum
    }

    private fun windowImprovement(data: List<EvalPair>, preferLinear: Boolean): Double {
        if (data.isEmpty()) return 0.0
        val rules = weightedLoss(data) { -safeLog(it.rulesP) }
        val preferred = weightedLoss(data) { -safeLog(if (preferLinear) it.linearP else it.nnP) }
        return if (rules > 1e-6) (rules - preferred) / rules else 0.0
    }

    private fun clusterCiLower(pairs: List<EvalPair>, diffs: List<Double>, meanDiff: Double): Double? {
        val totalW = pairs.sumOf { it.weight }
        if (pairs.isEmpty() || totalW <= 1e-9) return null
        val bySession = linkedMapOf<String, Double>()
        for (i in pairs.indices) {
            val key = pairs[i].sessionId.ifBlank { "pred_$i" }
            bySession[key] = (bySession[key] ?: 0.0) + pairs[i].weight * (diffs[i] - meanDiff)
        }
        val g = bySession.size
        if (g < 2) return null
        var sumSq = 0.0
        for (score in bySession.values) sumSq += score * score
        val correction = g.toDouble() / (g - 1).toDouble()
        val se = sqrt((sumSq * correction)) / totalW
        return meanDiff - 1.96 * se
    }

    private fun argmax(list: List<Double>): Int {
        var best = 0
        var bestV = Double.NEGATIVE_INFINITY
        for (i in list.indices) {
            if (list[i] > bestV) {
                bestV = list[i]
                best = i
            }
        }
        return best
    }

    private fun computeEce(pairs: List<EvalPair>, rules: Boolean, linear: Boolean = false, bins: Int = 5): Double {
        if (pairs.isEmpty()) return 0.0
        val binW = DoubleArray(bins)
        val binConf = DoubleArray(bins)
        val binAcc = DoubleArray(bins)
        var total = 0.0
        for (p in pairs) {
            val conf = when {
                rules -> p.rulesTopConf
                linear -> p.linearTopConf
                else -> p.nnTopConf
            }
            val hit = when {
                rules -> p.rulesHit
                linear -> p.linearHit
                else -> p.nnHit
            }
            val b = (conf * bins).toInt().coerceIn(0, bins - 1)
            binW[b] += p.weight
            binConf[b] += p.weight * conf
            binAcc[b] += p.weight * (if (hit) 1.0 else 0.0)
            total += p.weight
        }
        if (total <= 0.0) return 0.0
        var ece = 0.0
        for (b in 0 until bins) {
            if (binW[b] > 0.0) ece += (binW[b] / total) * abs((binAcc[b] / binW[b]) - (binConf[b] / binW[b]))
        }
        return ece
    }
}
