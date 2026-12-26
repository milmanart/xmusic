package win.milmanart.xmusic.personalization

import kotlin.random.Random
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.buildJsonObject
import win.milmanart.xmusic.platformLocked

/**
 * Tracks one active choice episode end-to-end (attribution, strict delta audible accumulation, single qualification).
 * - Seeking forward (e.g. jump to 60 s) resets cursor baseline and adds 0 ms.
 * - Autoplay and PC-originated selections always receive weight 0.0.
 * - Unverified phone->PC selections are saved as UNVERIFIED_REMOTE with weight 0.0 (no fake vote).
 * - Transfer preserves the active choiceId and origin without duplicating the choice.
 */
class ChoiceTracker(
    private val store: PersonalizationStore,
    private val snapshotProvider: () -> ContextSnapshot,
    private val nowUtcMs: () -> Long,
) {
    private data class Episode(
        val choice: ChoiceRecord,
        val generation: Long,
        val prediction: PredictionRecord?,
        var lastCursorMs: Long = -1L,
        var lastTickMonoMs: Long = -1L,
        var finalized: Boolean = false,
    )

    private val lock = Any()
    private var active: Episode? = null
    private var epoch = 0L
    private var sessionId = newId("sess")
    private var playbackSessionId = newId("ps")
    private var lastActivityUtcMs = 0L

    fun currentChoiceId(): String? = platformLocked(lock) { active?.choice?.choiceId }
    fun currentEpoch(): Long = platformLocked(lock) { epoch }
    fun currentSessionId(): String = platformLocked(lock) { sessionId }

    fun ensureSession(entrySource: String = "app"): String =
        platformLocked(lock) { ensureSessionLocked(entrySource) }

    private fun ensureSessionLocked(entrySource: String): String {
        val now = nowUtcMs()
        if (lastActivityUtcMs > 0L && now - lastActivityUtcMs > SESSION_TIMEOUT_MS) {
            sessionId = newId("sess")
        }
        lastActivityUtcMs = now
        store.saveSession(sessionId, now, entrySource)
        return sessionId
    }

    /** Records an explicit user choice (local or phone->PC) or non-voting PC/autoplay transition. */
    fun onChoice(
        trackId: String,
        trackTitle: String,
        trackDurationMs: Long,
        origin: ChoiceOrigin,
        meta: SelectionMeta,
        remoteConfirmed: Boolean = false,
    ): ChoiceRecord? = platformLocked(lock) {
        onChoiceLocked(trackId, trackTitle, trackDurationMs, origin, meta, remoteConfirmed)
    }

    private fun onChoiceLocked(
        trackId: String,
        trackTitle: String,
        trackDurationMs: Long,
        origin: ChoiceOrigin,
        meta: SelectionMeta,
        remoteConfirmed: Boolean,
    ): ChoiceRecord? {
        val gen = store.dataGeneration()
        val now = nowUtcMs()
        val sess = ensureSessionLocked(meta.source.name.lowercase())
        val prev = active
        if (prev != null && !prev.finalized && prev.choice.qualificationStatus == QualificationStatus.PENDING) {
            finalizeSkipIfEarly(prev, now)
        }
        epoch++
        playbackSessionId = newId("ps")
        val snap = if (origin != ChoiceOrigin.PC_REMOTE) snapshotProvider() else null
        if (snap != null) store.saveSnapshot(snap, gen)
        // Freeze habits at decision time: later qualifications must not rewrite this example's features.
        val habitsAtDecision = snap?.let { store.habitSnapshotBefore(now, it.cellKey) }

        val (pred, attribution) = resolvePrediction(meta, sess, now)
        val metaPlaylistCanonical = meta.playlistId?.takeIf { it.isNotBlank() }?.let(CandidateGenerator::canonicalPlaylistId)
        val candidateId = pred?.let { p ->
            val explicit = meta.candidateId?.let { cid -> p.candidates.firstOrNull { it.candidateId == cid } }
                ?.takeIf { c ->
                    metaPlaylistCanonical == null ||
                        CandidateGenerator.canonicalPlaylistId(c.playlistId) == metaPlaylistCanonical
                }
            explicit?.candidateId ?: metaPlaylistCanonical?.let { canonical ->
                p.candidates.firstOrNull {
                    CandidateGenerator.canonicalPlaylistId(it.playlistId) == canonical
                }?.candidateId
            }
        }
        val theme = resolveTheme(trackId, meta, pred)
        val moodSrc = resolveMoodSource(trackId, meta)
        val threshold = qualificationThresholdMs(trackDurationMs)
        val initialStatus = when {
            origin == ChoiceOrigin.PC_REMOTE -> QualificationStatus.INELIGIBLE
            meta.source == ChoiceSource.AUTOPLAY -> QualificationStatus.INELIGIBLE
            origin == ChoiceOrigin.PHONE_TO_PC && !remoteConfirmed -> QualificationStatus.UNVERIFIED_REMOTE
            else -> QualificationStatus.PENDING
        }
        val effWeight = computeEffectiveWeight(origin, meta.source, meta.prompted, remoteConfirmed)
        val predictionShown = pred?.impressionLogged == true
        val outcome = when {
            pred == null || pred.abstained -> "abstain"
            !predictionShown -> "unshown"
            candidateId != null && candidateId == pred.recommendedCandidateId -> "hit"
            candidateId != null && pred.recommendedCandidateId != null -> "miss"
            pred.recommendedTheme != null && theme == pred.recommendedTheme -> "hit"
            theme == ThemeClass.NEUTRAL -> "unmapped"
            else -> "miss"
        }
        val record = ChoiceRecord(
            choiceId = newId("ch"),
            sessionId = sess,
            playbackSessionId = playbackSessionId,
            playbackEpoch = epoch,
            snapshotId = snap?.snapshotId,
            predictionId = pred?.predictionId,
            createdUtcMs = now,
            origin = origin,
            source = meta.source,
            prompted = meta.prompted || meta.source == ChoiceSource.HOME_CHIP,
            trackId = trackId,
            trackTitle = trackTitle,
            playlistId = meta.playlistId,
            playlistTitle = meta.playlistTitle,
            shelfTitle = meta.shelfTitle,
            moodCategoryId = meta.moodCategoryId,
            candidateId = candidateId,
            trackDurationMs = trackDurationMs,
            thresholdMs = threshold,
            audibleMs = 0L,
            qualificationStatus = initialStatus,
            remoteConfirmed = remoteConfirmed,
            effectiveWeight = if (initialStatus == QualificationStatus.QUALIFIED) effWeight else 0.0,
            resolvedTheme = theme,
            moodSource = moodSrc,
            outcome = outcome,
            decisionSnapshot = snap,
            decisionHabits = habitsAtDecision,
            predictionShown = predictionShown,
            predictionAttribution = attribution,
            dataGeneration = gen,
        )
        store.saveChoice(record, gen)
        store.appendEvent(
            AnalyticsEvent(
                eventId = newId("ev"),
                sessionId = sess,
                choiceId = record.choiceId,
                predictionId = pred?.predictionId,
                createdUtcMs = now,
                type = if (meta.prompted || meta.source == ChoiceSource.HOME_CHIP) "chip_tap" else "choice",
                source = meta.source.name,
                label = theme.name,
                payloadJson = buildJsonObject {
                    put("trackId", trackId)
                    put("trackTitle", trackTitle)
                    put("trackDurationMs", trackDurationMs)
                    put("origin", origin.name)
                    put("source", meta.source.name)
                    put("prompted", meta.prompted || meta.source == ChoiceSource.HOME_CHIP)
                    put("playlistId", meta.playlistId)
                    put("playlistTitle", meta.playlistTitle)
                    put("shelfTitle", meta.shelfTitle)
                    put("moodCategoryId", meta.moodCategoryId)
                    put("candidateId", candidateId)
                    put("canonicalPlaylistId", candidateHistoryKey(meta.playlistId, candidateId))
                    put("predictionId", pred?.predictionId)
                    put("outcome", outcome)
                    put("predictionShown", predictionShown)
                    put("predictionAttribution", attribution)
                    put("resolvedTheme", theme.name)
                    put("moodSource", moodSrc.name)
                    put("thresholdMs", threshold)
                    put("initialStatus", initialStatus.name)
                    put("remoteConfirmed", remoteConfirmed)
                    put("playbackSessionId", playbackSessionId)
                    put("playbackEpoch", epoch)
                    if (Telemetry.isDetailed()) {
                        snap?.let { put("context", telemetrySnapshotJson(it)) }
                        habitsAtDecision?.let { put("habits", telemetryHabitsJson(it)) }
                    }
                }.toString(),
                dataGeneration = gen,
            ),
            gen,
        )
        if (pred != null) {
            store.appendEvent(
                AnalyticsEvent(
                    eventId = newId("ev"),
                    sessionId = sess,
                    choiceId = record.choiceId,
                    predictionId = pred.predictionId,
                    createdUtcMs = now,
                    type = "prediction_outcome",
                    source = meta.source.name,
                    label = outcome,
                    payloadJson = buildJsonObject {
                        put("predictionId", pred.predictionId)
                        put("choiceId", record.choiceId)
                        put("outcome", outcome)
                        put("predictionShown", predictionShown)
                        put("attribution", attribution)
                        put("predictionAbstained", pred.abstained)
                        put("predictionAbstainReason", pred.abstainReason)
                        put("recommendedCandidateId", pred.recommendedCandidateId)
                        put("recommendedTheme", pred.recommendedTheme?.name)
                        put("chosenCandidateId", candidateId)
                        put("chosenTheme", theme.name)
                        put("chosenSource", meta.source.name)
                        put("chosenOrigin", origin.name)
                        put("prompted", record.prompted)
                        put("alpha", pred.alpha)
                        put("modelVersion", pred.modelVersion)
                        put("generatorVersion", pred.generatorVersion)
                        put("rulesVersion", pred.rulesVersion)
                    }.toString(),
                    dataGeneration = gen,
                ),
                gen,
            )
        }
        active = Episode(record, gen, pred)
        return record
    }

    /** Seek or discontinuity resets cursor baseline and advances epoch so jumps never add audible time. */
    fun onSeek() = platformLocked(lock) {
        epoch++
        active?.let {
            it.lastCursorMs = -1L
            it.lastTickMonoMs = -1L
        }
    }

    /** Playback transfer keeps the existing choice episode & origin (no duplicate choice created). */
    fun onTransfer(newOrigin: ChoiceOrigin, remoteConfirmed: Boolean = false) =
        platformLocked(lock) {
            val ep = active ?: return@platformLocked
            ep.lastCursorMs = -1L
            ep.lastTickMonoMs = -1L
            val status = when {
                ep.choice.qualificationStatus == QualificationStatus.QUALIFIED -> QualificationStatus.QUALIFIED
                ep.choice.origin == ChoiceOrigin.PC_REMOTE -> QualificationStatus.INELIGIBLE
                newOrigin == ChoiceOrigin.PHONE_TO_PC && !remoteConfirmed -> QualificationStatus.UNVERIFIED_REMOTE
                else -> ep.choice.qualificationStatus
            }
            val updated = ep.choice.copy(
                remoteConfirmed = ep.choice.remoteConfirmed || remoteConfirmed,
                qualificationStatus = status,
            )
            active = ep.copy(choice = updated)
            store.saveChoice(updated, ep.generation)
        }

    /** Explicit user skip or track switch before qualification marks an early skip event (NOT negative CE target). */
    fun onUserSkip() = platformLocked(lock) {
        val ep = active ?: return@platformLocked
        if (!ep.finalized && ep.choice.qualificationStatus == QualificationStatus.PENDING) {
            finalizeSkipIfEarly(ep, nowUtcMs())
        }
    }

    /**
     * Accumulates strictly real contiguous audible playback delta.
     * Forward seeks (> MAX_DELTA_MS) or paused/buffering/muted ticks contribute 0 ms.
     */
    fun onTick(
        trackId: String,
        playing: Boolean,
        buffering: Boolean,
        volume: Float,
        cursorMs: Long,
        durationMs: Long,
        nowMonoMs: Long,
    ): ChoiceRecord? = platformLocked(lock) {
        onTickLocked(trackId, playing, buffering, volume, cursorMs, durationMs, nowMonoMs)
    }

    private fun onTickLocked(
        trackId: String,
        playing: Boolean,
        buffering: Boolean,
        volume: Float,
        cursorMs: Long,
        durationMs: Long,
        nowMonoMs: Long,
    ): ChoiceRecord? {
        val ep = active ?: return null
        if (ep.choice.trackId != trackId) return null
        if (ep.choice.qualificationStatus != QualificationStatus.PENDING) return ep.choice
        if (!playing || buffering || volume <= 0.001f || cursorMs < 0L) {
            ep.lastCursorMs = -1L
            ep.lastTickMonoMs = -1L
            return ep.choice
        }
        if (ep.lastCursorMs >= 0L && ep.lastTickMonoMs >= 0L) {
            val cursorDelta = cursorMs - ep.lastCursorMs
            val wallDelta = nowMonoMs - ep.lastTickMonoMs
            if (cursorDelta in 1L..MAX_CONTIGUOUS_DELTA_MS && wallDelta in 1L..MAX_WALL_DELTA_MS) {
                val credited = minOf(cursorDelta, wallDelta + 80L)
                val newAudible = ep.choice.audibleMs + credited
                val thr = if (durationMs > 0L) qualificationThresholdMs(durationMs) else ep.choice.thresholdMs
                var updated = ep.choice.copy(
                    audibleMs = newAudible,
                    trackDurationMs = if (durationMs > 0L) durationMs else ep.choice.trackDurationMs,
                    thresholdMs = thr,
                )
                if (newAudible >= thr) {
                    val now = nowUtcMs()
                    val weight = computeEffectiveWeight(updated.origin, updated.source, updated.prompted, updated.remoteConfirmed)
                    updated = updated.copy(
                        qualificationStatus = QualificationStatus.QUALIFIED,
                        qualifiedUtcMs = now,
                        effectiveWeight = weight,
                    )
                    ep.finalized = true
                    store.saveChoice(updated, ep.generation)
                    store.appendEvent(
                        AnalyticsEvent(
                            eventId = newId("ev"),
                            sessionId = updated.sessionId,
                            choiceId = updated.choiceId,
                            predictionId = updated.predictionId,
                            createdUtcMs = now,
                            type = "qualified",
                            source = updated.source.name,
                            audibleDeltaMs = newAudible,
                            label = updated.resolvedTheme.name,
                            payloadJson = buildJsonObject {
                                put("trackId", updated.trackId)
                                put("trackTitle", updated.trackTitle)
                                put("playlistId", updated.playlistId)
                                put("playlistTitle", updated.playlistTitle)
                                put("candidateId", updated.candidateId)
                                put("origin", updated.origin.name)
                                put("prompted", updated.prompted)
                                put("remoteConfirmed", updated.remoteConfirmed)
                                put("audibleMs", newAudible)
                                put("thresholdMs", thr)
                                put("durationMs", updated.trackDurationMs)
                                put("effectiveWeight", weight)
                                put("outcome", updated.outcome)
                                put("predictionShown", updated.predictionShown)
                                put("resolvedTheme", updated.resolvedTheme.name)
                                put("moodSource", updated.moodSource.name)
                                if (Telemetry.isDetailed()) {
                                    updated.decisionSnapshot?.let { put("context", telemetrySnapshotJson(it)) }
                                }
                            }.toString(),
                            dataGeneration = ep.generation,
                        ),
                        ep.generation,
                    )
                    saveTrainingExampleIfEligible(updated, ep.prediction, ep.generation)
                } else {
                    store.saveChoice(updated, ep.generation)
                }
                active = ep.copy(choice = updated).also {
                    it.lastCursorMs = cursorMs
                    it.lastTickMonoMs = nowMonoMs
                }
                return updated
            }
        }
        ep.lastCursorMs = cursorMs
        ep.lastTickMonoMs = nowMonoMs
        return ep.choice
    }

    private fun finalizeSkipIfEarly(ep: Episode, now: Long) {
        ep.finalized = true
        val updated = ep.choice.copy(qualificationStatus = QualificationStatus.EARLY_SKIP, effectiveWeight = 0.0)
        store.saveChoice(updated, ep.generation)
        store.appendEvent(
            AnalyticsEvent(
                eventId = newId("ev"),
                sessionId = updated.sessionId,
                choiceId = updated.choiceId,
                predictionId = updated.predictionId,
                createdUtcMs = now,
                type = "skip",
                source = updated.source.name,
                audibleDeltaMs = updated.audibleMs,
                label = updated.resolvedTheme.name,
                payloadJson = buildJsonObject {
                    put("trackId", updated.trackId)
                    put("trackTitle", updated.trackTitle)
                    put("playlistId", updated.playlistId)
                    put("candidateId", updated.candidateId)
                    put("origin", updated.origin.name)
                    put("audibleMs", updated.audibleMs)
                    put("thresholdMs", updated.thresholdMs)
                    put("durationMs", updated.trackDurationMs)
                    put("outcome", updated.outcome)
                    put("predictionShown", updated.predictionShown)
                    put("resolvedTheme", updated.resolvedTheme.name)
                }.toString(),
                dataGeneration = ep.generation,
            ),
            ep.generation,
        )
        // Store early skip separately for analysis; NOT a negative CE training vote.
        active = ep.copy(choice = updated)
    }

    private fun resolvePrediction(meta: SelectionMeta, sessionId: String, now: Long): Pair<PredictionRecord?, String> {
        if (meta.predictionId != null) {
            val explicit = store.getPrediction(meta.predictionId)
            return if (explicit != null && explicit.createdUtcMs <= now) explicit to "explicit" else null to "none"
        }
        // Only an ordinary playlist/chip choice may fall back to the latest prediction, and only in the
        // same session, before any newer prediction, within 10 minutes of it.
        if (meta.source != ChoiceSource.PLAYLIST && meta.source != ChoiceSource.HOME_CHIP) return null to "none"
        val latest = store.recentPredictions(1).firstOrNull() ?: return null to "none"
        if (latest.sessionId != sessionId) return null to "none"
        if (latest.createdUtcMs > now) return null to "none"
        if (now - latest.createdUtcMs > PREDICTION_MATCH_WINDOW_MS) return null to "none"
        return latest to "session_latest"
    }

    private fun saveTrainingExampleIfEligible(choice: ChoiceRecord, pred: PredictionRecord?, gen: Long) {
        if (choice.effectiveWeight <= 0.0) return
        if (choice.origin == ChoiceOrigin.PC_REMOTE) return
        val prediction = pred ?: return
        if (choice.playlistId.isNullOrBlank()) return
        val cands = prediction.candidates
        if (cands.isEmpty()) return
        // First qualified playlist choice per prediction only: one training example per predictionId.
        if (store.allTrainingExamples(10_000).any { it.predictionId == prediction.predictionId }) return
        // Feature inputs must be frozen prediction-time snapshot + habits matching the recorded probabilities;
        // legacy predictions without them are not backfilled from today's data.
        val context = prediction.contextSnapshot ?: return
        val habits = prediction.habitSnapshot ?: return
        val covered = choice.candidateId != null && cands.any { it.candidateId == choice.candidateId }
        val priors = if (prediction.rulesProbs.size == cands.size) {
            prediction.rulesProbs
        } else {
            List(cands.size) { 1.0 / cands.size }
        }
        val ex = TrainingExample(
            exampleId = "ex_${choice.choiceId}",
            choiceId = choice.choiceId,
            createdUtcMs = choice.createdUtcMs,
            tzOffsetMin = context.tzOffsetMin,
            schemaVersion = FeatureSchemaV2.VERSION,
            schemaHash = FeatureSchemaV2.SCHEMA_HASH,
            generatorVersion = prediction.generatorVersion,
            modelVersionAtChoice = prediction.modelVersion,
            predictionId = prediction.predictionId,
            sessionId = choice.sessionId,
            snapshot = context,
            habits = habits,
            candidates = cands,
            targetCandidateId = if (covered) choice.candidateId else null,
            candidateCovered = covered,
            priorProbs = priors,
            effectiveWeight = choice.effectiveWeight,
            prompted = choice.prompted,
            origin = choice.origin,
            predictionShown = choice.predictionShown,
            earlySkip = false,
            habitsSchemaVersion = FeatureSchemaV2.HABITS_SCHEMA_VERSION,
            dataGeneration = gen,
        )
        store.saveTrainingExample(ex, gen)
    }

    private fun resolveTheme(trackId: String, meta: SelectionMeta, pred: PredictionRecord?): ThemeClass {
        store.latestCorrection(trackId)?.let { return it.theme }
        meta.moodCategoryId?.let { return CandidateGenerator.moodThemeHint(it) }
        meta.playlistTitle?.let {
            val h = CandidateGenerator.moodThemeHint(it)
            if (h != ThemeClass.NEUTRAL) return h
        }
        val curated = store.curatedLabelsForTrack(trackId)
        if (curated.isNotEmpty()) {
            val top = curated.groupBy { it.theme }.maxByOrNull { it.value.size }?.key
            if (top != null) return top
        }
        meta.candidateId?.let { cid ->
            pred?.candidates?.firstOrNull { it.candidateId == cid }?.themeHint?.let { return it }
        }
        // Acoustic labels are NOT automatically used as ContextPredictor training target until validated.
        return ThemeClass.NEUTRAL
    }

    private fun resolveMoodSource(trackId: String, meta: SelectionMeta): MoodSource = when {
        store.latestCorrection(trackId) != null -> MoodSource.CORRECTION
        meta.moodCategoryId != null || store.curatedLabelsForTrack(trackId).isNotEmpty() -> MoodSource.CURATED
        else -> MoodSource.UNKNOWN
    }

    companion object {
        const val MAX_CONTIGUOUS_DELTA_MS = 600L
        const val MAX_WALL_DELTA_MS = 1_500L
        const val SESSION_TIMEOUT_MS = 30L * 60L * 1000L
        const val PREDICTION_MATCH_WINDOW_MS = 10L * 60L * 1000L

        fun newId(prefix: String): String =
            "${prefix}_${Random.nextLong(100_000_000L, 999_999_999L).toString(36)}_${Random.nextInt(1000, 9999).toString(36)}"
    }
}
