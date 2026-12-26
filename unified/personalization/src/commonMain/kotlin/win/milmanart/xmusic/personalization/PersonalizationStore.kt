package win.milmanart.xmusic.personalization

import win.milmanart.xmusic.platformLocked
import kotlin.math.exp
import kotlin.math.ln

/**
 * Pure Kotlin interface for local personalization persistence.
 * Every write checks [historyEnabled] and [expectedGeneration] so late workers cannot resurrect erased data.
 */
interface PersonalizationStore {
    fun historyEnabled(): Boolean
    fun setHistoryEnabled(enabled: Boolean)
    fun dataGeneration(): Long
    /** Cancels eligibility of any older in-flight workers, clears all analytics/caches, returns new generation. */
    fun eraseAll(): Long

    fun saveSession(sessionId: String, startedUtcMs: Long, entrySource: String, expectedGeneration: Long? = null)
    fun saveSnapshot(snapshot: ContextSnapshot, expectedGeneration: Long? = null)
    fun getSnapshot(snapshotId: String): ContextSnapshot?
    fun savePrediction(prediction: PredictionRecord, expectedGeneration: Long? = null)
    fun updatePredictionFlags(predictionId: String, impressionLogged: Boolean? = null, dismissed: Boolean? = null, expectedGeneration: Long? = null)
    fun getPrediction(predictionId: String): PredictionRecord?
    fun recentPredictions(limit: Int = 20): List<PredictionRecord>

    fun saveChoice(choice: ChoiceRecord, expectedGeneration: Long? = null)
    fun getChoice(choiceId: String): ChoiceRecord?
    fun recentChoices(limit: Int = 100): List<ChoiceRecord>

    fun appendEvent(event: AnalyticsEvent, expectedGeneration: Long? = null)
    fun eventsForChoice(choiceId: String): List<AnalyticsEvent>
    fun allEvents(limit: Int = 50_000): List<AnalyticsEvent>

    fun saveTrainingExample(example: TrainingExample, expectedGeneration: Long? = null)
    fun allTrainingExamples(limit: Int = 10_000): List<TrainingExample>

    fun saveCuratedLabel(label: TrackCuratedLabel, expectedGeneration: Long? = null)
    fun curatedLabelsForTrack(trackId: String, provider: String = "ytmusic"): List<TrackCuratedLabel>
    fun saveAudioFeatures(record: TrackAudioFeatureRecord, expectedGeneration: Long? = null)
    fun saveTrackMood(record: TrackMoodRecord, expectedGeneration: Long? = null)
    fun getTrackMood(trackId: String, provider: String = "ytmusic"): TrackMoodRecord?
    fun saveCorrection(record: TrackCorrectionRecord, expectedGeneration: Long? = null)
    fun latestCorrection(trackId: String, provider: String = "ytmusic"): TrackCorrectionRecord?

    fun habitSnapshotBefore(beforeUtcMs: Long, cellKey: String, halfLifeDays: Double = 49.0): HabitSnapshot
    fun pruneExpired(nowUtcMs: Long, rawEventDays: Int = 90, exampleMonths: Int = 24)
    fun exportSnapshot(nowUtcMs: Long): AnalyticsSnapshot
    fun importSnapshot(snapshot: AnalyticsSnapshot): ImportResult

    fun recordMoodImpression(sessionId: String, canonicalKey: String, rank: Int, tsUtcMs: Long): Boolean = false
    fun prefsEraseEpoch(): Long = 0L
    fun prefsSeq(): Long = 0L
    fun pendingClearEpoch(): Long = 0L
    fun confirmPrefsClear(serverEpoch: Long, serverRev: Long = 0L) {}
    fun setAccountId(accountId: String?): Boolean = false
    fun buildLocalPreferenceBucket(nowUtcMs: Long, deviceId: String = "local-mobile"): DevicePreferenceBucket =
        DevicePreferenceBucket(refUtcMs = maxOf(1L, nowUtcMs))
    fun applyRemotePreferenceState(state: AccountPreferenceState): Boolean = false
    fun mergedPreferenceBuckets(nowUtcMs: Long, ownDeviceId: String = "local-mobile"): Map<String, DevicePreferenceBucket> =
        emptyMap()
}

/** Thread-safe in-memory store for host unit tests and fallback when disk store is unavailable. */
class InMemoryPersonalizationStore : PersonalizationStore {
    private val lock = Any()
    private fun <T> locked(block: () -> T): T = platformLocked(lock, block)

    private var enabled = true
    private var generation = 1L
    private val sessions = LinkedHashMap<String, Pair<Long, String>>()
    private val snapshots = LinkedHashMap<String, ContextSnapshot>()
    private val predictions = LinkedHashMap<String, PredictionRecord>()
    private val choices = LinkedHashMap<String, ChoiceRecord>()
    private val events = LinkedHashMap<String, AnalyticsEvent>()
    private val examples = LinkedHashMap<String, TrainingExample>()
    private val curated = LinkedHashMap<String, TrackCuratedLabel>()
    private val features = LinkedHashMap<String, TrackAudioFeatureRecord>()
    private val moods = LinkedHashMap<String, TrackMoodRecord>()
    private val corrections = LinkedHashMap<String, TrackCorrectionRecord>()
    private val moodImpressions = LinkedHashMap<String, Triple<String, Double, Long>>()
    private var localPrefsSeq = 0L
    private var localEraseEpoch = 0L
    private var localPendingClearEpoch = 0L
    private var localStateRev = 0L
    private var localAccountId = ""
    private var remotePrefsDevices: Map<String, DevicePreferenceBucket> = emptyMap()

    // Callers must hold [lock] (every public method below does).
    private fun canWrite(expectedGen: Long?): Boolean =
        enabled && (expectedGen == null || expectedGen == generation)

    override fun historyEnabled(): Boolean = locked { enabled }
    override fun setHistoryEnabled(enabled: Boolean) = locked { this.enabled = enabled }
    override fun dataGeneration(): Long = locked { generation }

    override fun eraseAll(): Long = locked {
        generation++
        localEraseEpoch++
        localPendingClearEpoch = localEraseEpoch
        localStateRev = 0L
        localPrefsSeq = 0L
        remotePrefsDevices = emptyMap()
        sessions.clear(); snapshots.clear(); predictions.clear()
        choices.clear(); events.clear(); examples.clear()
        curated.clear(); features.clear(); moods.clear(); corrections.clear()
        moodImpressions.clear()
        generation
    }

    override fun saveSession(sessionId: String, startedUtcMs: Long, entrySource: String, expectedGeneration: Long?) =
        locked {
            if (!canWrite(expectedGeneration)) return@locked
            sessions[sessionId] = startedUtcMs to entrySource
        }

    override fun saveSnapshot(snapshot: ContextSnapshot, expectedGeneration: Long?) = locked {
        if (!canWrite(expectedGeneration)) return@locked
        snapshots[snapshot.snapshotId] = snapshot
    }

    override fun getSnapshot(snapshotId: String): ContextSnapshot? = locked { snapshots[snapshotId] }

    override fun savePrediction(prediction: PredictionRecord, expectedGeneration: Long?) = locked {
        if (!canWrite(expectedGeneration)) return@locked
        predictions[prediction.predictionId] = prediction.copy(dataGeneration = generation)
    }

    override fun updatePredictionFlags(
        predictionId: String,
        impressionLogged: Boolean?,
        dismissed: Boolean?,
        expectedGeneration: Long?,
    ) = locked {
        if (!canWrite(expectedGeneration)) return@locked
        val cur = predictions[predictionId] ?: return@locked
        predictions[predictionId] = cur.copy(
            impressionLogged = impressionLogged ?: cur.impressionLogged,
            dismissed = dismissed ?: cur.dismissed,
        )
    }

    override fun getPrediction(predictionId: String): PredictionRecord? = locked { predictions[predictionId] }
    override fun recentPredictions(limit: Int): List<PredictionRecord> = locked {
        predictions.values.sortedByDescending { it.createdUtcMs }.take(limit)
    }

    override fun saveChoice(choice: ChoiceRecord, expectedGeneration: Long?) = locked {
        if (!canWrite(expectedGeneration)) return@locked
        val prev = choices[choice.choiceId]
        choices[choice.choiceId] = choice.copy(dataGeneration = generation)
        if (choice.qualificationStatus == QualificationStatus.QUALIFIED && choice.effectiveWeight > 0.0 &&
            prev?.qualificationStatus != QualificationStatus.QUALIFIED
        ) {
            localPrefsSeq++
        }
    }

    override fun getChoice(choiceId: String): ChoiceRecord? = locked { choices[choiceId] }
    override fun recentChoices(limit: Int): List<ChoiceRecord> = locked {
        choices.values.sortedByDescending { it.createdUtcMs }.take(limit)
    }

    override fun appendEvent(event: AnalyticsEvent, expectedGeneration: Long?) = locked {
        if (!canWrite(expectedGeneration)) return@locked
        if (event.eventId in events) return@locked
        events[event.eventId] = event.copy(dataGeneration = generation)
    }

    override fun eventsForChoice(choiceId: String): List<AnalyticsEvent> = locked {
        events.values.filter { it.choiceId == choiceId }.sortedBy { it.createdUtcMs }
    }

    override fun allEvents(limit: Int): List<AnalyticsEvent> = locked {
        events.values.sortedBy { it.createdUtcMs }.let { if (limit <= 0) emptyList() else it.takeLast(limit) }
    }

    override fun saveTrainingExample(example: TrainingExample, expectedGeneration: Long?) = locked {
        if (!canWrite(expectedGeneration)) return@locked
        examples[example.exampleId] = example.copy(dataGeneration = generation)
    }

    override fun allTrainingExamples(limit: Int): List<TrainingExample> = locked {
        examples.values.sortedBy { it.createdUtcMs }.take(limit)
    }

    override fun saveCuratedLabel(label: TrackCuratedLabel, expectedGeneration: Long?) = locked {
        if (!canWrite(expectedGeneration)) return@locked
        val k = "${label.provider}|${label.trackId}|${label.moodCategoryId}|${label.playlistId}|${label.taxonomyVersion}"
        curated[k] = label
    }

    override fun curatedLabelsForTrack(trackId: String, provider: String): List<TrackCuratedLabel> = locked {
        curated.values.filter { it.provider == provider && it.trackId == trackId }
    }

    override fun saveAudioFeatures(record: TrackAudioFeatureRecord, expectedGeneration: Long?) = locked {
        if (!canWrite(expectedGeneration)) return@locked
        features[record.featureId] = record
    }

    override fun saveTrackMood(record: TrackMoodRecord, expectedGeneration: Long?) = locked {
        if (!canWrite(expectedGeneration)) return@locked
        moods["${record.provider}|${record.trackId}"] = record
    }

    override fun getTrackMood(trackId: String, provider: String): TrackMoodRecord? = locked {
        moods["$provider|$trackId"]
    }

    override fun saveCorrection(record: TrackCorrectionRecord, expectedGeneration: Long?) = locked {
        if (!canWrite(expectedGeneration)) return@locked
        corrections[record.correctionId] = record
    }

    override fun latestCorrection(trackId: String, provider: String): TrackCorrectionRecord? = locked {
        corrections.values.filter { it.provider == provider && it.trackId == trackId }
            .maxByOrNull { it.createdAtUtcMs }
    }

    override fun habitSnapshotBefore(beforeUtcMs: Long, cellKey: String, halfLifeDays: Double): HabitSnapshot = locked {
        val global = linkedMapOf(
            ThemeClass.CALM.name to 1.0,
            ThemeClass.ENERGY.name to 1.0,
            ThemeClass.NEUTRAL.name to 1.0,
        )
        val cell = linkedMapOf(
            ThemeClass.CALM.name to 0.0,
            ThemeClass.ENERGY.name to 0.0,
            ThemeClass.NEUTRAL.name to 0.0,
        )
        val candCounts = linkedMapOf<String, Double>()
        val candCellCounts = linkedMapOf<String, Double>()
        val candCellTotals = linkedMapOf<String, Double>()
        val candLastAge = linkedMapOf<String, Int>()
        val candObs = linkedMapOf<String, Int>()
        val moodCounts = linkedMapOf<String, Double>()
        val moodCellCounts = linkedMapOf<String, Double>()
        var candTotal = 0.0
        val ln2 = ln(2.0)
        var lastChoice: ChoiceRecord? = null
        val cellSessionThemes = mutableSetOf<Pair<String, ThemeClass>>()
        val cellSessionMoods = mutableSetOf<Pair<String, String>>()
        val targetBucket = cellBucketOf(cellKey)

        val eligible = choices.values
            .filter {
                it.qualificationStatus == QualificationStatus.QUALIFIED &&
                    it.effectiveWeight > 0.0 &&
                    it.createdUtcMs < beforeUtcMs &&
                    (it.qualifiedUtcMs ?: it.createdUtcMs) < beforeUtcMs
            }
            .sortedBy { it.qualifiedUtcMs ?: it.createdUtcMs }

        for (c in eligible) {
            val ageDays = ((beforeUtcMs - c.createdUtcMs).coerceAtLeast(0L)).toDouble() / 86_400_000.0
            val decay = exp(-ln2 * ageDays / halfLifeDays.coerceAtLeast(1.0))
            val w = c.effectiveWeight * decay
            val tKey = c.resolvedTheme.name
            global[tKey] = (global[tKey] ?: 0.0) + w
            val snapCell = c.snapshotId?.let { snapshots[it]?.cellKey }
            if (snapCell == cellKey) {
                val capKey = c.sessionId to c.resolvedTheme
                if (cellSessionThemes.add(capKey)) {
                    cell[tKey] = (cell[tKey] ?: 0.0) + w
                }
            }
            // Candidate habits aggregate all confirmed playlist choices, including uncovered ones, by canonical id.
            val cid = candidateHistoryKey(c.playlistId, c.candidateId)
            if (cid != null) {
                candCounts[cid] = (candCounts[cid] ?: 0.0) + w
                candTotal += w
                candObs[cid] = (candObs[cid] ?: 0) + 1
                candLastAge[cid] = ((beforeUtcMs - c.createdUtcMs).coerceAtLeast(0L) / 60_000L).toInt()
                if (snapCell != null && cellBucketOf(snapCell) == targetBucket) {
                    val cellKeyCid = "$snapCell|$cid"
                    candCellCounts[cellKeyCid] = (candCellCounts[cellKeyCid] ?: 0.0) + w
                    candCellTotals[snapCell] = (candCellTotals[snapCell] ?: 0.0) + w
                }
            }
            val moodKey = c.moodCategoryId?.let(HomeFilterRanker::canonicalMoodKey)?.takeIf { it != "podcasts" }
            if (moodKey != null) {
                moodCounts[moodKey] = (moodCounts[moodKey] ?: 0.0) + w
                if (snapCell == cellKey && cellSessionMoods.add(c.sessionId to moodKey)) {
                    moodCellCounts[moodKey] = (moodCellCounts[moodKey] ?: 0.0) + w
                }
            }
            lastChoice = c
        }
        val gSum = global.values.sum().coerceAtLeast(1e-9)
        val cSum = cell.values.sum()
        val lastAgeMin = lastChoice?.let { ((beforeUtcMs - it.createdUtcMs).coerceAtLeast(0L) / 60_000L).toInt() }
        HabitSnapshot(
            globalThemeShares = global.mapValues { it.value / gSum },
            cellThemeCounts = cell,
            cellTotalWeight = cSum,
            lastTheme = lastChoice?.resolvedTheme,
            lastChoiceAgeMin = lastAgeMin,
            candidateCounts = candCounts,
            candidateCellCounts = candCellCounts,
            candidateCellTotals = candCellTotals,
            candidateLastChoiceAgeMin = candLastAge,
            candidateObservationCounts = candObs,
            candidateTotalWeight = candTotal,
            moodCategoryCounts = moodCounts,
            moodCategoryCellCounts = moodCellCounts,
        )
    }

    override fun pruneExpired(nowUtcMs: Long, rawEventDays: Int, exampleMonths: Int): Unit = locked {
        val rawCutoff = nowUtcMs - rawEventDays.toLong() * 86_400_000L
        val exCutoff = nowUtcMs - exampleMonths.toLong() * 30L * 86_400_000L
        events.entries.removeAll { it.value.createdUtcMs < rawCutoff }
        examples.entries.removeAll { it.value.createdUtcMs < exCutoff }
    }

    override fun exportSnapshot(nowUtcMs: Long): AnalyticsSnapshot = locked {
        AnalyticsSnapshot(
            formatVersion = 1,
            exportedAtUtcMs = nowUtcMs,
            schemaHash = FeatureSchemaV2.SCHEMA_HASH,
            dataGeneration = generation,
            snapshots = snapshots.values.toList(),
            predictions = predictions.values.toList(),
            choices = choices.values.toList(),
            events = events.values.toList(),
            trainingExamples = examples.values.toList(),
            curatedLabels = curated.values.toList(),
            audioFeatures = features.values.toList(),
            trackMoods = moods.values.toList(),
            corrections = corrections.values.toList(),
            moodImpressions = moodImpressions.entries.map { (id, v) -> MoodImpressionRecord(id, v.first, v.second, v.third) },
        )
    }

    override fun importSnapshot(snapshot: AnalyticsSnapshot): ImportResult = locked {
        var added = 0; var dup = 0
        for (s in snapshot.snapshots) {
            if (s.snapshotId in snapshots) dup++ else { snapshots[s.snapshotId] = s; added++ }
        }
        for (p in snapshot.predictions) {
            if (p.predictionId in predictions) dup++ else { predictions[p.predictionId] = p.copy(dataGeneration = generation); added++ }
        }
        for (c in snapshot.choices) {
            if (c.choiceId in choices) dup++ else { choices[c.choiceId] = c.copy(dataGeneration = generation); added++ }
        }
        for (e in snapshot.events) {
            if (e.eventId in events) dup++ else { events[e.eventId] = e.copy(dataGeneration = generation); added++ }
        }
        for (ex in snapshot.trainingExamples) {
            if (ex.exampleId in examples) dup++ else { examples[ex.exampleId] = ex.copy(dataGeneration = generation); added++ }
        }
        for (cl in snapshot.curatedLabels) {
            val k = "${cl.provider}|${cl.trackId}|${cl.moodCategoryId}|${cl.playlistId}|${cl.taxonomyVersion}"
            if (k in curated) dup++ else { curated[k] = cl; added++ }
        }
        for (af in snapshot.audioFeatures) {
            if (af.featureId in features) dup++ else { features[af.featureId] = af; added++ }
        }
        for (tm in snapshot.trackMoods) {
            val k = "${tm.provider}|${tm.trackId}"
            if (k in moods) dup++ else { moods[k] = tm; added++ }
        }
        for (tc in snapshot.corrections) {
            if (tc.correctionId in corrections) dup++ else { corrections[tc.correctionId] = tc; added++ }
        }
        for (imp in snapshot.moodImpressions) {
            if (imp.impId in moodImpressions) dup++ else {
                moodImpressions[imp.impId] = Triple(imp.categoryId, imp.weight, imp.tsUtcMs)
                added++
            }
        }
        if (added > 0) localPrefsSeq++
        ImportResult(added, dup)
    }

    override fun recordMoodImpression(sessionId: String, canonicalKey: String, rank: Int, tsUtcMs: Long): Boolean = locked {
        if (!enabled || canonicalKey == "podcasts" || canonicalKey !in MoodPriorV2.MOOD_KEYS) return@locked false
        val id = "${sessionId}|$canonicalKey"
        if (id in moodImpressions) return@locked false
        moodImpressions[id] = Triple(canonicalKey, 1.0, tsUtcMs)
        localPrefsSeq++
        true
    }

    override fun prefsEraseEpoch(): Long = locked { localEraseEpoch }
    override fun prefsSeq(): Long = locked { localPrefsSeq }
    override fun pendingClearEpoch(): Long = locked { localPendingClearEpoch }

    override fun confirmPrefsClear(serverEpoch: Long, serverRev: Long) = locked {
        if (serverEpoch >= localPendingClearEpoch && localPendingClearEpoch > 0L) {
            localPendingClearEpoch = 0L
        }
        if (serverEpoch > localEraseEpoch) {
            localEraseEpoch = serverEpoch
        }
        if (serverRev > 0L && serverEpoch >= localEraseEpoch) {
            localStateRev = serverRev
        }
    }

    override fun setAccountId(accountId: String?): Boolean = locked {
        val aid = accountId?.trim().orEmpty()
        if (aid == localAccountId) return@locked false
        val switched = localAccountId.isNotEmpty() && aid.isNotEmpty() && localAccountId != aid
        if (localAccountId.isNotEmpty() && aid != localAccountId) {
            remotePrefsDevices = emptyMap()
            localStateRev = 0L
            localEraseEpoch = 0L
            localPendingClearEpoch = 0L
        }
        if (switched) {
            generation++
            localPrefsSeq = 0L
            sessions.clear(); snapshots.clear(); predictions.clear()
            choices.clear(); events.clear(); examples.clear()
            moodImpressions.clear()
        }
        localAccountId = aid
        switched
    }

    override fun buildLocalPreferenceBucket(nowUtcMs: Long, deviceId: String): DevicePreferenceBucket = locked {
        val gMap = LinkedHashMap<String, Double>()
        val hMap = LinkedHashMap<String, MutableMap<String, Double>>()
        val mMap = LinkedHashMap<String, MutableMap<String, Double>>()
        val iMap = LinkedHashMap<String, Double>()
        val cutoff = nowUtcMs - (MoodPriorV2.MAX_BUCKET_AGE_DAYS * MoodPriorV2.MS_PER_DAY).toLong()
        for (c in choices.values) {
            if (c.qualificationStatus != QualificationStatus.QUALIFIED || c.effectiveWeight <= 0.0 ||
                c.origin == ChoiceOrigin.PC_REMOTE || c.createdUtcMs < cutoff
            ) continue
            val key = c.moodCategoryId?.let(HomeFilterRanker::canonicalMoodKey) ?: continue
            if (key !in MoodPriorV2.MOOD_KEYS) continue
            val age = (nowUtcMs - c.createdUtcMs).coerceAtLeast(0L).toDouble()
            gMap[key] = (gMap[key] ?: 0.0) + c.effectiveWeight * MoodPriorV2.decay(age, MoodPriorV2.HALF_LIFE_GLOBAL_DAYS)
            val snap = c.snapshotId?.let { snapshots[it] }
            val cal = if (snap != null) null else localCalendarOf(c.createdUtcMs, 0)
            val hour = snap?.localHour ?: cal!!.localHour
            val isWe = snap?.isWeekend ?: cal!!.isWeekend
            val month = snap?.month ?: cal!!.month
            val hKey = "${if (isWe) "we" else "wd"}:$hour"
            val hSub = hMap.getOrPut(hKey) { LinkedHashMap() }
            hSub[key] = (hSub[key] ?: 0.0) + c.effectiveWeight * MoodPriorV2.decay(age, MoodPriorV2.HALF_LIFE_HOUR_DAYS)
            val mSub = mMap.getOrPut(month.toString()) { LinkedHashMap() }
            mSub[key] = (mSub[key] ?: 0.0) + c.effectiveWeight * MoodPriorV2.decay(age, MoodPriorV2.HALF_LIFE_MONTH_DAYS)
        }
        for ((key, w, ts) in moodImpressions.values) {
            if (ts < cutoff) continue
            val age = (nowUtcMs - ts).coerceAtLeast(0L).toDouble()
            iMap[key] = (iMap[key] ?: 0.0) + w * MoodPriorV2.decay(age, MoodPriorV2.HALF_LIFE_IMPRESSION_DAYS)
        }
        DevicePreferenceBucket(
            seq = localPrefsSeq,
            eraseEpoch = localEraseEpoch,
            deviceKind = "mobile",
            refUtcMs = maxOf(1L, nowUtcMs),
            global = gMap,
            hours = hMap,
            months = mMap,
            impressions = iMap,
        )
    }

    override fun applyRemotePreferenceState(state: AccountPreferenceState): Boolean = locked {
        if (localPendingClearEpoch > 0L && state.eraseEpoch < localPendingClearEpoch) return@locked false
        if (state.eraseEpoch < localEraseEpoch) return@locked false
        if (state.eraseEpoch == localEraseEpoch && state.stateRev > 0L && state.stateRev < localStateRev) return@locked false
        var wiped = false
        if (state.eraseEpoch > localEraseEpoch) {
            generation++
            localEraseEpoch = state.eraseEpoch
            if (state.eraseEpoch >= localPendingClearEpoch) localPendingClearEpoch = 0L
            localPrefsSeq = 0L
            choices.clear(); snapshots.clear(); predictions.clear()
            events.clear(); examples.clear(); moodImpressions.clear()
            wiped = true
        }
        remotePrefsDevices = state.devices
        if (state.stateRev > 0L) localStateRev = state.stateRev else if (wiped) localStateRev = 0L
        wiped
    }

    override fun mergedPreferenceBuckets(nowUtcMs: Long, ownDeviceId: String): Map<String, DevicePreferenceBucket> = locked {
        val out = LinkedHashMap<String, DevicePreferenceBucket>()
        for ((did, b) in remotePrefsDevices) {
            if (did == ownDeviceId || b.eraseEpoch < localEraseEpoch) continue
            out[did] = b
        }
        val local = buildLocalPreferenceBucket(nowUtcMs, ownDeviceId)
        if (local.global.isNotEmpty() || local.impressions.isNotEmpty()) {
            out[ownDeviceId] = local
        }
        out
    }
}
