package win.milmanart.xmusic.personalization

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Optional ownership-aware erase hook for durable stores. [eraseAllIfOwned] must check [guard] inside the store
 * lock immediately before committing the transaction; returning null means ownership was lost and nothing committed.
 */
interface EraseGuardedPersonalizationStore {
    fun eraseAllIfOwned(guard: () -> Boolean): Long?
}

/**
 * Coordinates the Home session recommendation slot:
 * - Fresh snapshot & score on each new Home session / foreground return (no 30-min lock).
 * - Reuses the process session id with [ChoiceTracker] so same-session choice linking works within 10 min.
 * - Freezes the shown recommendation for the duration of the current Home session (no late swaps).
 * - If the slot is still empty when the first candidate data arrives, fills it once (never replaces a shown card).
 * - Dismiss simply hides for this session (no 6h ban, no neutral placeholder, no negative vote).
 * - Logs at most ONE impression per predictionId across Compose recompositions.
 * - Shadow alpha is never promoted automatically: [ShadowMetrics.recommendedAlpha] is diagnostics only.
 */
class HomeSessionCoordinator(
    private val store: PersonalizationStore,
    private val registry: ModelRegistry,
    private val snapshotProvider: () -> ContextSnapshot,
    private val candidateProvider: (HabitSnapshot) -> List<RecommendationCandidate>,
    private val nowUtcMs: () -> Long,
    private val sessionProvider: () -> String = { ChoiceTracker.newId("home") },
    private val deviceIdProvider: () -> String = { "local-mobile" },
) {
    private val _ui = MutableStateFlow(HomeRecommendationUi())
    val ui: StateFlow<HomeRecommendationUi> = _ui.asStateFlow()

    private val _metrics = MutableStateFlow(ShadowMetrics())
    val metrics: StateFlow<ShadowMetrics> = _metrics.asStateFlow()

    private val _lastSnapshot = MutableStateFlow<ContextSnapshot?>(null)
    val lastSnapshot: StateFlow<ContextSnapshot?> = _lastSnapshot.asStateFlow()

    private val _lastPrediction = MutableStateFlow<PredictionRecord?>(null)
    val lastPrediction: StateFlow<PredictionRecord?> = _lastPrediction.asStateFlow()

    private var sessionActive = false
    private var currentHomeSessionId: String = ChoiceTracker.newId("home")
    private var emptySlotRefreshDone = false
    private var emptySlotRefreshInFlight = false
    private var stateEpoch = 0L
    private var currentAlpha = 0.0
    private var consecutiveWins = 0
    private var lastTrainUtcMs = 0L

    /** Starts a fresh Home session (call on foreground resume or entering Home from cold start). */
    fun startFreshSession(sessionId: String = sessionProvider()) {
        stateEpoch++
        sessionActive = true
        currentHomeSessionId = sessionId
        emptySlotRefreshDone = false
        // Logs are kept until the owner explicitly erases history (no automatic retention deletion).
        generatePrediction(sessionId, requireCandidates = false, expectedEpoch = stateEpoch)
        logModelMetrics("home_session")
    }

    /** Automatic model diagnostics snapshot (no manual Dev buttons: the log is the diagnostics surface). */
    private fun logModelMetrics(trigger: String) {
        val m = _metrics.value
        val gen = store.dataGeneration()
        Telemetry.log(
            "model_metrics",
            source = "MODEL",
            label = trigger,
            payload = buildJsonObject {
                put("trigger", trigger)
                put("dataGeneration", gen)
                put("schemaVersion", FeatureSchemaV2.VERSION)
                put("schemaHash", FeatureSchemaV2.SCHEMA_HASH)
                put("preferredModel", m.preferredModel)
                put("appliedAlpha", m.appliedAlpha)
                put("evaluationAlpha", if (m.appliedAlpha <= 0.0) 0.25 else ShadowEvaluator.MAX_ALPHA)
                put("recommendedAlpha", m.recommendedAlpha)
                put("gateReason", m.gateReason)
                put("rollbackTriggered", m.rollbackTriggered)
                put("totalChoices", m.totalChoices)
                put("qualifiedChoices", m.qualifiedChoices)
                put("effectiveN", m.effectiveN)
                put("spanDays", m.spanDays)
                put("candidateCoverage", m.candidateCoverage)
                put("rulesLogLoss", m.rulesLogLoss)
                put("linearLogLoss", m.linearLogLoss)
                put("nnLogLoss", m.nnLogLoss)
                put("rulesHitAt1", m.rulesHitAt1)
                put("linearHitAt1", m.linearHitAt1)
                put("nnHitAt1", m.nnHitAt1)
                put("abstainRate", m.abstainRate)
                put("ece", m.ece)
                put("rulesEce", m.rulesEce)
                put("organicEffectiveN", m.organicEffectiveN)
                put("promptedEffectiveN", m.promptedEffectiveN)
                put("historyEffectiveN", m.historyEffectiveN)
                put("historySpanDays", m.historySpanDays)
                put("unmatchedEffectiveN", m.unmatchedEffectiveN)
                put("trainingExamples", m.trainingExamples)
                put("examplesEffectiveN", m.examplesEffectiveN)
                put("coveredExamplesEffectiveN", m.coveredExamplesEffectiveN)
                put("window1Improvement", m.window1Improvement)
                put("window2Improvement", m.window2Improvement)
                m.ciLower?.let { put("ciLower", it) }
                put("servedLogLoss", m.servedLogLoss)
                put("servedHitAt1", m.servedHitAt1)
                put("coverageWindow1", m.coverageWindow1)
                put("coverageWindow2", m.coverageWindow2)
                put("nonAbstainedPredictions", m.nonAbstainedPredictions)
                put("impressionRate", m.impressionRate)
                put("consecutiveWins", consecutiveWins)
                put("lastTrainUtcMs", lastTrainUtcMs)
            },
        )
    }

    /**
     * When the first candidates arrive (Home shelves / Library) while this session's slot is still empty,
     * compute and show a recommendation once. A non-empty/dismissed slot is never replaced mid-session.
     * @return true when a fresh prediction was generated.
     */
    fun refreshIfEmpty(): Boolean {
        if (!sessionActive || emptySlotRefreshDone || emptySlotRefreshInFlight) return false
        val cur = _ui.value
        if (cur.dismissed || cur.candidate != null) return false
        emptySlotRefreshInFlight = true
        return try {
            val attempted = generatePrediction(currentHomeSessionId, requireCandidates = true, expectedEpoch = stateEpoch)
            if (attempted) emptySlotRefreshDone = true
            attempted
        } finally {
            emptySlotRefreshInFlight = false
        }
    }

    private fun generatePrediction(sessionId: String, requireCandidates: Boolean, expectedEpoch: Long): Boolean {
        val gen = store.dataGeneration()
        val snap = snapshotProvider()
        val habits = store.habitSnapshotBefore(snap.capturedUtcMs, snap.cellKey)
        val candidates = candidateProvider(habits)
        // The snapshot/candidate provider may take up to ~550 ms; re-check session state before committing.
        if (expectedEpoch != stateEpoch || !sessionActive) return false
        if (requireCandidates) {
            val cur = _ui.value
            if (cur.dismissed || cur.candidate != null) return false
            if (candidates.isEmpty()) return false
        }
        val ownDid = deviceIdProvider()
        val nowMs = nowUtcMs()
        val mergedMoods = MoodPriorV2.mergeAccountBuckets(
            store.mergedPreferenceBuckets(nowMs, ownDid),
            ownDid,
            nowMs,
        )
        val moodProbs = MoodPriorV2.scoreMobile(snap, mergedMoods, alpha = 0.0)
        val rules = RulesCountsPrior.score(snap, habits, candidates, moodProbs)

        val linArtifact = registry.active("residual_linear")?.takeIf {
            it.dataGeneration == gen && it.generatorVersion == CandidateGenerator.VERSION
        }
        val mlpArtifact = registry.active("residual_mlp")?.takeIf {
            it.dataGeneration == gen && it.generatorVersion == CandidateGenerator.VERSION
        }
        val linModel = linArtifact?.let(ResidualLinearModel::fromArtifact)
        val mlpModel = mlpArtifact?.let(ResidualMlpModel::fromArtifact)

        val linProbs = linModel?.scoreCandidates(snap, habits, candidates, rules.candidatePriors)
            ?: rules.candidatePriors
        val nnProbs = mlpModel?.scoreCandidates(snap, habits, candidates, rules.candidatePriors)
            ?: rules.candidatePriors
        // Prefer linear correction whenever it is not worse than the MLP on validation.
        val preferLinearForServing = linModel != null && (mlpModel == null ||
            (linArtifact?.valLogLoss ?: Double.MAX_VALUE) <= (mlpArtifact?.valLogLoss ?: Double.MAX_VALUE) + 1e-9)
        val modelProbs = if (preferLinearForServing) linProbs else nnProbs

        val servedProbs = serveProbabilities(rules.candidatePriors, modelProbs, currentAlpha)
        val bestIdx = servedProbs.indices.maxByOrNull { servedProbs[it] } ?: -1
        val chosenCand = if (!rules.abstained && bestIdx in candidates.indices) candidates[bestIdx] else null

        if (expectedEpoch != stateEpoch || !sessionActive) return false
        if (requireCandidates) {
            val cur = _ui.value
            if (cur.dismissed || cur.candidate != null) return false
        }
        _lastSnapshot.value = snap
        store.saveSnapshot(snap, gen)
        val pred = PredictionRecord(
            predictionId = ChoiceTracker.newId("pred"),
            sessionId = sessionId,
            snapshotId = snap.snapshotId,
            createdUtcMs = nowUtcMs(),
            generatorVersion = CandidateGenerator.VERSION,
            rulesVersion = RulesCountsPrior.VERSION,
            schemaHash = FeatureSchemaV2.SCHEMA_HASH,
            modelVersion = mlpArtifact?.version,
            linearModelVersion = linArtifact?.version,
            nnModelVersion = mlpArtifact?.version,
            contextSnapshot = snap,
            habitSnapshot = habits,
            alpha = currentAlpha,
            candidates = candidates,
            rulesProbs = rules.candidatePriors,
            linearProbs = linProbs,
            nnProbs = nnProbs,
            servedProbs = servedProbs,
            themeProbs = rules.themeProbs,
            moodProbs = moodProbs,
            recommendedCandidateId = chosenCand?.candidateId,
            recommendedTheme = if (chosenCand != null) rules.topTheme else null,
            abstained = chosenCand == null,
            abstainReason = rules.abstainReason,
            confidence = rules.topProb,
            margin = rules.margin,
            dataGeneration = gen,
        )
        store.savePrediction(pred, gen)
        val predEvent = AnalyticsEvent(
            eventId = ChoiceTracker.newId("ev"),
            sessionId = sessionId,
            predictionId = pred.predictionId,
            createdUtcMs = pred.createdUtcMs,
            type = "prediction_created",
            source = if (requireCandidates) "HOME_SLOT_EMPTY_REFRESH" else "HOME_SESSION",
            label = chosenCand?.candidateId,
            payloadJson = buildJsonObject {
                put("predictionId", pred.predictionId)
                put("sessionId", sessionId)
                put("recommendedCandidateId", chosenCand?.candidateId)
                put("recommendedPlaylistId", chosenCand?.playlistId)
                put("recommendedTitle", chosenCand?.title)
                put("recommendedTheme", pred.recommendedTheme?.name)
                put("abstained", pred.abstained)
                put("abstainReason", pred.abstainReason)
                put("confidence", pred.confidence)
                put("margin", pred.margin)
                put("reasonText", rules.reasonText)
                put("candidateCount", candidates.size)
                put("moodProbs", buildJsonObject { moodProbs.forEach { (key, value) -> put(key, value) } })
                put("alpha", pred.alpha)
                put("modelVersion", pred.modelVersion)
                put("linearModelVersion", pred.linearModelVersion)
                put("nnModelVersion", pred.nnModelVersion)
                put("generatorVersion", pred.generatorVersion)
                put("rulesVersion", pred.rulesVersion)
                put("schemaHash", pred.schemaHash)
                if (Telemetry.isDetailed()) {
                    put("candidateIds", buildJsonArray { candidates.forEach { add(JsonPrimitive(it.candidateId)) } })
                    put("themeProbs", telemetryJson.encodeToJsonElement(MapSerializer(String.serializer(), Double.serializer()), rules.themeProbs))
                    put("candidates", buildJsonArray { candidates.forEach { add(telemetryCandidateJson(it)) } })
                    put("rulesProbs", buildJsonArray { rules.candidatePriors.forEach { add(JsonPrimitive(it)) } })
                    put("linearProbs", buildJsonArray { linProbs.forEach { add(JsonPrimitive(it)) } })
                    put("nnProbs", buildJsonArray { nnProbs.forEach { add(JsonPrimitive(it)) } })
                    put("servedProbs", buildJsonArray { servedProbs.forEach { add(JsonPrimitive(it)) } })
                    put("context", telemetrySnapshotJson(snap))
                    put("habits", telemetryHabitsJson(habits))
                }
            }.toString(),
            dataGeneration = gen,
        )
        store.appendEvent(predEvent, gen)
        _lastPrediction.value = pred
        _ui.value = HomeRecommendationUi(
            predictionId = pred.predictionId,
            candidate = chosenCand,
            theme = pred.recommendedTheme,
            reasonText = rules.reasonText,
            dismissed = false,
            ready = true,
            sessionId = sessionId,
            themeProbs = rules.themeProbs,
            localHour = snap.localHour,
            dayOfWeek = snap.dayOfWeek,
            isWeekend = snap.isWeekend,
            motion = snap.motion,
            lightBucket = snap.lightBucket,
            audioRoute = snap.audioRoute,
            dnd = snap.dnd,
            charging = snap.charging,
            moodCategoryCounts = habits.moodCategoryCounts,
            moodCategoryCellCounts = habits.moodCategoryCellCounts,
            moodProbs = moodProbs,
        )
        refreshMetrics()
        return true
    }

    /** Logs impression at most once per predictionId (recomposition-safe). */
    fun markImpression(predictionId: String) {
        val pred = store.getPrediction(predictionId) ?: return
        if (pred.impressionLogged) return
        val gen = store.dataGeneration()
        store.updatePredictionFlags(predictionId, impressionLogged = true, expectedGeneration = gen)
        store.appendEvent(
            AnalyticsEvent(
                eventId = "imp_$predictionId",
                sessionId = pred.sessionId,
                predictionId = predictionId,
                createdUtcMs = nowUtcMs(),
                type = "impression",
                source = "HOME_SLOT",
                label = pred.recommendedTheme?.name,
                payloadJson = buildJsonObject {
                    put("predictionId", predictionId)
                    put("candidateId", pred.recommendedCandidateId)
                    put("playlistId", pred.candidates.firstOrNull { it.candidateId == pred.recommendedCandidateId }?.playlistId)
                    put("title", pred.candidates.firstOrNull { it.candidateId == pred.recommendedCandidateId }?.title)
                    put("theme", pred.recommendedTheme?.name)
                    put("confidence", pred.confidence)
                    put("margin", pred.margin)
                    put("alpha", pred.alpha)
                    put("abstained", pred.abstained)
                    put("abstainReason", pred.abstainReason)
                }.toString(),
                dataGeneration = gen,
            ),
            gen,
        )
    }

    /** Dismiss hides the recommendation for this Home session only — no 6h ban, no neutral stub, no negative vote. */
    fun dismissCurrent() {
        val cur = _ui.value
        val pid = cur.predictionId ?: return
        stateEpoch++
        _ui.value = cur.copy(dismissed = true)
        val gen = store.dataGeneration()
        val pred = store.getPrediction(pid) ?: return
        store.updatePredictionFlags(pid, dismissed = true, expectedGeneration = gen)
        store.appendEvent(
            AnalyticsEvent(
                eventId = ChoiceTracker.newId("ev"),
                sessionId = pred.sessionId,
                predictionId = pid,
                createdUtcMs = nowUtcMs(),
                type = "dismiss",
                source = "HOME_SLOT",
                label = pred.recommendedTheme?.name,
                payloadJson = buildJsonObject {
                    put("predictionId", pid)
                    put("candidateId", pred.recommendedCandidateId)
                    put("playlistId", pred.candidates.firstOrNull { it.candidateId == pred.recommendedCandidateId }?.playlistId)
                    put("title", pred.candidates.firstOrNull { it.candidateId == pred.recommendedCandidateId }?.title)
                    put("theme", pred.recommendedTheme?.name)
                    put("impressionLogged", pred.impressionLogged)
                }.toString(),
                dataGeneration = gen,
            ),
            gen,
        )
    }

    /** Dev feedback verdict: evaluation only, never a listening vote. */
    fun recordDevVerdict(predictionId: String, missed: Boolean) {
        val pred = store.getPrediction(predictionId) ?: return
        val gen = store.dataGeneration()
        store.appendEvent(
            AnalyticsEvent(
                eventId = ChoiceTracker.newId("ev"),
                sessionId = pred.sessionId,
                predictionId = predictionId,
                createdUtcMs = nowUtcMs(),
                type = "dev_verdict",
                source = "DEV_PANEL",
                label = if (missed) "missed" else "hit",
                payloadJson = buildJsonObject {
                    put("predictionId", predictionId)
                    put("missed", missed)
                    put("recommendedCandidateId", pred.recommendedCandidateId)
                    put("recommendedTheme", pred.recommendedTheme?.name)
                    put("abstained", pred.abstained)
                    put("impressionLogged", pred.impressionLogged)
                }.toString(),
                dataGeneration = gen,
            ),
            gen,
        )
    }

    fun onBackground() {
        stateEpoch++
        sessionActive = false
    }

    fun isSessionActive(): Boolean = sessionActive

    private fun activeArtifact(): ModelArtifact? {
        val gen = store.dataGeneration()
        val kinds = listOf("residual_mlp", "residual_linear")
        return kinds.mapNotNull { registry.active(it) }
            .filter { it.dataGeneration == gen }
            .maxByOrNull { it.createdUtcMs }
    }

    private fun isEligibleExample(ex: TrainingExample): Boolean =
        ex.candidateCovered &&
            ex.effectiveWeight > 0.0 &&
            ex.targetCandidateId != null &&
            ex.candidates.size >= 2 &&
            ex.priorProbs.size == ex.candidates.size

    /**
     * Retrains the linear model and MLP in shadow on prediction-time v2 features.
     * Automatic training runs at most once per 24h with 10 new eligible examples after the last observed sample.
     * The data generation is captured BEFORE reading examples and checked again before activation, so eraseAll
     * can never be undone by a late worker.
     * Alpha stays at its current applied value; [ShadowMetrics.recommendedAlpha] is never auto-applied.
     */
    fun maybeRetrain(force: Boolean = false): TrainResult? {
        val gen = store.dataGeneration()
        if (!store.historyEnabled()) return null
        val now = nowUtcMs()
        val examples = store.allTrainingExamples().filter { it.dataGeneration == gen }
        val persisted = activeArtifact()
        val boundary = persisted?.let {
            it.observedThroughUtcMs.takeIf { ts -> ts > 0L } ?: it.createdUtcMs
        }
        val trainExamples = examples.filter {
            it.generatorVersion == CandidateGenerator.VERSION &&
                ShadowTrainer.schemaSupportsExample(FeatureSchemaV2, it)
        }
        val freshEligible = trainExamples.count {
            isEligibleExample(it) && (boundary == null || it.createdUtcMs > boundary)
        }
        val lastTrainAt = maxOf(lastTrainUtcMs, persisted?.createdUtcMs ?: 0L)
        if (!force) {
            if (lastTrainAt > 0L && now - lastTrainAt < 86_400_000L) return null
            if (freshEligible < 10) return null
        }
        val prevWins = maxOf(consecutiveWins, persisted?.consecutiveWins ?: 0)
        val result = ShadowTrainer.train(
            examples = trainExamples,
            dataGeneration = gen,
            nowUtcMs = now,
            alpha = currentAlpha,
            consecutiveWins = prevWins,
            schema = FeatureSchemaV2,
            validationAfterUtcMs = boundary,
            shouldContinue = { store.historyEnabled() && store.dataGeneration() == gen },
        ) ?: return null

        if (!store.historyEnabled() || store.dataGeneration() != gen) return null

        val hadFreshValidation = freshEligible > 0 || persisted == null
        val won = hadFreshValidation && result.preferredValLoss < result.rulesValLoss * (1.0 - ShadowEvaluator.MIN_IMPROVEMENT_FRAC)
        consecutiveWins = when {
            won -> prevWins + 1
            hadFreshValidation -> 0
            else -> prevWins
        }
        applyRollbackIfNeeded()
        if (!store.historyEnabled() || store.dataGeneration() != gen) return null

        val linSaved = result.linear.copy(alpha = currentAlpha, consecutiveWins = consecutiveWins)
        val mlpSaved = result.mlp.copy(alpha = currentAlpha, consecutiveWins = consecutiveWins)
        if (registry.saveAndActivate(linSaved, gen) &&
            registry.saveAndActivate(mlpSaved, gen)
        ) {
            lastTrainUtcMs = now
        }
        val finalMetrics = refreshMetrics()
        Telemetry.log(
            "retrain",
            source = "TRAINER",
            label = result.preferredModel,
            payload = buildJsonObject {
                put("forced", force)
                put("sampleCount", result.sampleCount)
                put("effectiveN", result.effectiveN)
                put("rulesValLoss", result.rulesValLoss)
                put("linearValLoss", result.linearValLoss)
                put("mlpValLoss", result.mlpValLoss)
                put("preferredModel", result.preferredModel)
                put("schemaVersion", result.schemaVersion)
                put("consecutiveWins", consecutiveWins)
                put("appliedAlpha", currentAlpha)
                put("recommendedAlpha", finalMetrics.recommendedAlpha)
                put("gateReason", finalMetrics.gateReason)
                put("dataGeneration", gen)
            },
        )
        logModelMetrics("retrain")
        return result
    }

    /** Compare v1 vs v2 features on the same v2-capable examples (for diagnostics; does not activate anything). */
    fun compareFeatureSchemas(epochs: Int = 60): SchemaComparison {
        val gen = store.dataGeneration()
        val examples = store.allTrainingExamples().filter {
            it.habitsSchemaVersion == FeatureSchemaV2.HABITS_SCHEMA_VERSION
        }
        val cmp = ShadowTrainer.compareSchemas(
            examples = examples,
            dataGeneration = gen,
            nowUtcMs = nowUtcMs(),
            epochs = epochs,
            shouldContinue = { store.historyEnabled() && store.dataGeneration() == gen },
        )
        Telemetry.log(
            "compare_schemas",
            source = "DEV_PANEL",
            payload = buildJsonObject {
                put("exampleCount", examples.size)
                put("v1Available", cmp.v1 != null)
                put("v2Available", cmp.v2 != null)
                cmp.v1?.let { r ->
                    put("v1SampleCount", r.sampleCount)
                    put("v1RulesValLoss", r.rulesValLoss)
                    put("v1LinearValLoss", r.linearValLoss)
                    put("v1MlpValLoss", r.mlpValLoss)
                }
                cmp.v2?.let { r ->
                    put("v2SampleCount", r.sampleCount)
                    put("v2RulesValLoss", r.rulesValLoss)
                    put("v2LinearValLoss", r.linearValLoss)
                    put("v2MlpValLoss", r.mlpValLoss)
                }
            },
        )
        return cmp
    }

    fun resetModelsToShadow() {
        currentAlpha = 0.0
        consecutiveWins = 0
        lastTrainUtcMs = 0L
        registry.clearAll()
        Telemetry.log("reset_models", source = "DEV_PANEL")
        refreshMetrics()
        logModelMetrics("reset")
    }

    fun rollbackModels(): ModelArtifact? {
        registry.rollback("residual_linear")
        val rolled = registry.rollback("residual_mlp")
        currentAlpha = rolled?.alpha ?: 0.0
        Telemetry.log(
            "rollback_models",
            source = "DEV_PANEL",
            label = rolled?.version,
            payload = buildJsonObject {
                put("rolledVersion", rolled?.version)
                put("newAlpha", currentAlpha)
                put("consecutiveWins", consecutiveWins)
            },
        )
        refreshMetrics()
        logModelMetrics("rollback")
        return rolled
    }

    /**
     * Owner erase of local history and models. [guard] is checked before any mutation and inside the durable store
     * transaction immediately before commit; false rejects the operation without touching the current owner's data.
     * @return true only when the erase committed and local models/UI were reset.
     */
    fun eraseHistoryAndModels(guard: () -> Boolean = { true }): Boolean {
        if (!guard()) return false
        val guardedStore = store as? EraseGuardedPersonalizationStore
        if (guardedStore != null) {
            if (guardedStore.eraseAllIfOwned(guard) == null) return false
        } else {
            if (!guard()) return false
            store.eraseAll()
        }
        if (!guard()) return false
        stateEpoch++
        registry.clearAll()
        currentAlpha = 0.0
        consecutiveWins = 0
        lastTrainUtcMs = 0L
        emptySlotRefreshDone = false
        _lastPrediction.value = null
        _ui.value = HomeRecommendationUi(ready = true)
        // Deliberately no event here: "erase history" must leave the database empty.
        refreshMetrics()
        return true
    }

    /** Applies the 14-day rollback independently of retraining; diagnostics never promote alpha automatically. */
    private fun applyRollbackIfNeeded(): ShadowMetrics {
        val persisted = activeArtifact()
        val wins = maxOf(consecutiveWins, persisted?.consecutiveWins ?: 0)
        var m = ShadowEvaluator.evaluate(
            predictions = store.recentPredictions(5000),
            choices = store.recentChoices(5000),
            examples = store.allTrainingExamples(10_000),
            currentAlpha = currentAlpha,
            consecutiveWins = wins,
            nowUtcMs = nowUtcMs(),
        )
        if (m.rollbackTriggered && currentAlpha > 0.0) {
            currentAlpha = 0.0
            consecutiveWins = 0
            m = ShadowEvaluator.evaluate(
                predictions = store.recentPredictions(5000),
                choices = store.recentChoices(5000),
                examples = store.allTrainingExamples(10_000),
                currentAlpha = 0.0,
                consecutiveWins = 0,
                nowUtcMs = nowUtcMs(),
            )
        }
        _metrics.value = m
        return m
    }

    fun refreshMetrics(): ShadowMetrics = applyRollbackIfNeeded()

    fun exportTrainingExamplesJsonl(): String {
        val json = Json { encodeDefaults = true; explicitNulls = false }
        return store.allTrainingExamples().joinToString("\n") {
            json.encodeToString(TrainingExample.serializer(), it)
        }
    }

    /** Full local action log as JSONL (all events, in chronological order, no limit). */
    fun exportActionLogJsonl(): String {
        val json = Json { encodeDefaults = true; explicitNulls = false }
        return store.allEvents(limit = Int.MAX_VALUE).joinToString("\n") {
            json.encodeToString(AnalyticsEvent.serializer(), it)
        }
    }

    fun alpha(): Double = currentAlpha
}
