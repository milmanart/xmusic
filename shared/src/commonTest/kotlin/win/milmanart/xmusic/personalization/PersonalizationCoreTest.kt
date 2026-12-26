package win.milmanart.xmusic.personalization

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PersonalizationCoreTest {
    private fun snapshot(
        hour: Int = 8,
        minute: Int = 0,
        dow: Int = 2,
        weekend: Boolean = false,
        pose: PoseClass = PoseClass.UPRIGHT,
        light: LightBucket = LightBucket.BRIGHT,
        route: AudioRoute = AudioRoute.WIRED_HEADSET,
        dnd: DndState = DndState.NORMAL,
        alarmMin: Int? = null,
        charging: ChargingState = ChargingState.DISCHARGING,
        utcMs: Long = 1_765_500_000_000L,
    ): ContextSnapshot = ContextSnapshot(
        snapshotId = "s_${hour}_${dow}_$utcMs",
        capturedUtcMs = utcMs,
        tzOffsetMin = 60,
        localDate = "2026-12-20",
        localHour = hour,
        localMinute = minute,
        dayOfWeek = dow,
        isWeekend = weekend,
        month = 12,
        season = Season.WINTER,
        pose = pose,
        poseQuality = if (pose == PoseClass.UNKNOWN) 0f else 1f,
        poseMissing = pose == PoseClass.UNKNOWN,
        lightLux = when (light) {
            LightBucket.DARK -> 2f
            LightBucket.DIM -> 30f
            LightBucket.NORMAL -> 200f
            LightBucket.BRIGHT -> 900f
            LightBucket.UNKNOWN -> null
        },
        lightBucket = light,
        lightMissing = light == LightBucket.UNKNOWN,
        audioRoute = route,
        dnd = dnd,
        minutesToNextAlarm = alarmMin,
        alarmMissing = alarmMin == null,
        charging = charging,
    )

    private val testCandidates = listOf(
        RecommendationCandidate("curated:chill", CandidateKind.CURATED_MOOD, "PL_CHILL", "Chill", themeHint = ThemeClass.CALM),
        RecommendationCandidate("curated:energy", CandidateKind.CURATED_MOOD, "PL_ENERGY", "Energy", themeHint = ThemeClass.ENERGY),
        RecommendationCandidate("own:mix", CandidateKind.OWN_PLAYLIST, "PL_OWN", "My Mix", themeHint = ThemeClass.NEUTRAL),
    )

    @Test
    fun featureSchemaHashMatchesCanonicalJson() {
        assertEquals(66, FeatureSchemaV1.DIMENSION)
        assertEquals(66, FeatureSchemaV1.FEATURES.size)
        assertEquals("a46b119d377ff43f573620934fc5c9b5380b7d668b7cf0632cddb4b6d105e75f", FeatureSchemaV1.SCHEMA_HASH)

        val x = FeatureSchemaV1.extract(snapshot(), HabitSnapshot(), testCandidates[0], 0.5)
        assertEquals(66, x.size)
        assertTrue(x.all { it.isFinite() })

        assertEquals(79, FeatureSchemaV2.DIMENSION)
        assertEquals(79, FeatureSchemaV2.FEATURES.size)
        assertEquals("1a3059ea77dace30161bfbf3d100d8596812f5bbdfab3e9925f77362495507ca", FeatureSchemaV2.SCHEMA_HASH)
        val x2 = FeatureSchemaV2.extract(snapshot(), HabitSnapshot(), testCandidates[0], 0.5)
        assertEquals(79, x2.size)
        assertTrue(x2.all { it.isFinite() })
        assertEquals(x.toList().subList(0, 66), x2.toList().subList(0, 66))
    }

    @Test
    fun ultraShortTrackThresholdUsesMinOfFiveSecondsAndDuration() {
        assertEquals(3_000L, qualificationThresholdMs(3_000L))
        assertEquals(5_000L, qualificationThresholdMs(7_000L))
        assertEquals(20_000L, qualificationThresholdMs(40_000L))
        assertEquals(30_000L, qualificationThresholdMs(180_000L))
    }

    @Test
    fun quickMotionDistinguishesStillMovingAndMissingSignal() {
        assertEquals(MotionClass.UNKNOWN, classifyQuickMotion(listOf(Vec3(0f, 9.81f, 0f))))
        assertEquals(MotionClass.UNKNOWN, classifyQuickMotion(List(16) { Vec3(0f, 0f, 0f) }))
        val still = List(20) { Vec3(0.02f * (it % 2), 9.81f, 0.03f * (it % 3)) }
        assertEquals(MotionClass.STILL, classifyQuickMotion(still))
        val moving = List(20) { i -> Vec3(if (i % 2 == 0) 11.3f else 8.3f, 0f, 0f) }
        assertEquals(MotionClass.MOVING, classifyQuickMotion(moving))
        val vigorous = List(20) { i -> Vec3(if (i % 2 == 0) 20f else 0f, 0f, 0f) }
        assertEquals(MotionClass.VIGOROUS, classifyQuickMotion(vigorous))
    }

    @Test
    fun candidateGeneratorMergesByCanonicalPlaylistId() {
        val own = RecommendationCandidate("own:PL1", CandidateKind.OWN_PLAYLIST, "VLPL1", "My List", thumb = "own.jpg")
        val curated = RecommendationCandidate("curated:PL1", CandidateKind.CURATED_MOOD, "PL1", "Chill Mix", themeHint = ThemeClass.CALM)
        val other = RecommendationCandidate("curated:PL2", CandidateKind.CURATED_MOOD, "PL2", "Energy", themeHint = ThemeClass.ENERGY)
        val merged = CandidateGenerator.generate(listOf(own), listOf(curated, other), HabitSnapshot())
        assertEquals(2, merged.size)
        val first = merged.first { it.playlistId == "PL1" }
        assertEquals(CandidateKind.OWN_PLAYLIST, first.kind)
        assertEquals("own:PL1", first.candidateId)
        val mergedAgain = CandidateGenerator.merge(listOf(other), listOf(curated), maxCandidates = 10)
        assertEquals(2, mergedAgain.size)
        assertEquals(1, mergedAgain.count { it.playlistId == "PL1" })
    }

    @Test
    fun predictionChoiceLinkRequiresSameSessionAndTenMinuteWindowAndFreezesHabits() {
        var now = 1_000_000L
        val store = InMemoryPersonalizationStore()
        val coord = HomeSessionCoordinator(
            store = store,
            registry = InMemoryModelRegistry(),
            snapshotProvider = { snapshot(hour = 8, light = LightBucket.BRIGHT) },
            candidateProvider = { listOf(testCandidates[0], testCandidates[1]) },
            nowUtcMs = { now },
            sessionProvider = { "sess-home" },
        )
        coord.startFreshSession("sess-home")
        val pred = store.recentPredictions(1).first()!!
        // A prediction that was not shown must not count as a shown hit.
        coord.markImpression(pred.predictionId)
        val tracker = ChoiceTracker(store, { snapshot(hour = 8, utcMs = now) }, { now })
        // Same process session must be reused explicitly when the choice comes from another flow.
        val choice = tracker.onChoice(
            "t1", "S1", 180_000L, ChoiceOrigin.PHONE_LOCAL,
            SelectionMeta(source = ChoiceSource.PLAYLIST, playlistId = "PL_CHILL", predictionId = pred.predictionId),
        )!!
        assertEquals(pred.predictionId, choice.predictionId)
        assertTrue(choice.predictionShown)
        assertNotNull(choice.decisionHabits)
        assertNotNull(choice.decisionSnapshot)

        // Fallback: no explicit id, same session and <=10 min links to latest prediction.
        now += 60_000L
        val tracker2 = ChoiceTracker(store, { snapshot(hour = 8, utcMs = now) }, { now })
        val sess = tracker2.ensureSession("home")
        val pred2 = pred.copy(predictionId = "pred_same", sessionId = sess, createdUtcMs = now, impressionLogged = true)
        store.savePrediction(pred2)
        val fallback = tracker2.onChoice("t2", "S2", 180_000L, ChoiceOrigin.PHONE_LOCAL, SelectionMeta(source = ChoiceSource.PLAYLIST, playlistId = "PL_CHILL"))!!
        assertEquals("pred_same", fallback.predictionId)

        // Older than 10 minutes must not link (same session, latest prediction, but the window expired).
        now += 11 * 60_000L
        val tracker3 = ChoiceTracker(store, { snapshot(hour = 8, utcMs = now) }, { now })
        val sess3 = tracker3.ensureSession("home")
        val predOld = pred.copy(predictionId = "pred_old", sessionId = sess3, createdUtcMs = now, impressionLogged = true)
        store.savePrediction(predOld)
        now += 11 * 60_000L
        val late = tracker3.onChoice("t3", "S3", 180_000L, ChoiceOrigin.PHONE_LOCAL, SelectionMeta(source = ChoiceSource.PLAYLIST, playlistId = "PL_CHILL"))!!
        assertNull(late.predictionId)
        // PC-originated choices are never linked/weighted.
        val pc = tracker3.onChoice("t4", "S4", 180_000L, ChoiceOrigin.PC_REMOTE, SelectionMeta(source = ChoiceSource.REMOTE_PC))!!
        assertEquals(0.0, pc.effectiveWeight)
        assertNull(pc.predictionId)
    }

    @Test
    fun firstQualifiedPlaylistChoicePerPredictionOnlyAndUncoveredCountsForCoverage() {
        var now = 2_000_000L
        val store = InMemoryPersonalizationStore()
        val tracker = ChoiceTracker(store, { snapshot(utcMs = now) }, { now })
        tracker.ensureSession("test")
        val predSnap = snapshot(utcMs = now)
        val pred = PredictionRecord(
            predictionId = "p1", sessionId = "test", snapshotId = "snap", createdUtcMs = now,
            generatorVersion = CandidateGenerator.VERSION, rulesVersion = RulesCountsPrior.VERSION,
            schemaHash = FeatureSchemaV2.SCHEMA_HASH, candidates = testCandidates,
            linearModelVersion = "lin-v1", nnModelVersion = "nn-v1",
            contextSnapshot = predSnap, habitSnapshot = HabitSnapshot(),
            rulesProbs = listOf(0.2, 0.6, 0.2), linearProbs = listOf(0.2, 0.6, 0.2),
            nnProbs = listOf(0.2, 0.6, 0.2), servedProbs = listOf(0.2, 0.6, 0.2),
            recommendedCandidateId = "curated:energy", impressionLogged = true,
        )
        store.savePrediction(pred)
        fun qualify(choice: ChoiceRecord): ChoiceRecord {
            var c = choice
            var cursor = 0L
            var mono = 1_000L
            while (c.qualificationStatus == QualificationStatus.PENDING && cursor <= 31_000L) {
                c = tracker.onTick(choice.trackId, true, false, 1f, cursor, 180_000L, mono) ?: c
                cursor += 250L; mono += 250L; now += 250L
            }
            return c
        }
        val first = tracker.onChoice("t1", "Song", 180_000L, ChoiceOrigin.PHONE_LOCAL,
            SelectionMeta(source = ChoiceSource.PLAYLIST, playlistId = "PL_CHILL", predictionId = "p1"))!!
        val q = qualify(first)
        assertEquals(QualificationStatus.QUALIFIED, q.qualificationStatus)
        assertEquals(1, store.allTrainingExamples().size)
        val ex = store.allTrainingExamples().single()
        assertEquals("p1", ex.predictionId)
        assertTrue(ex.candidateCovered)
        // Second qualified choice on same prediction does not create a second training example.
        val second = tracker.onChoice("t2", "Song 2", 180_000L, ChoiceOrigin.PHONE_LOCAL,
            SelectionMeta(source = ChoiceSource.PLAYLIST, playlistId = "PL_ENERGY", predictionId = "p1"))!!
        qualify(second)
        assertEquals(1, store.allTrainingExamples().size)

        // Uncovered playlist choice on a fresh prediction is stored with covered=false for coverage stats.
        val pred2 = pred.copy(predictionId = "p2", createdUtcMs = now, impressionLogged = true)
        store.savePrediction(pred2)
        val third = tracker.onChoice("t3", "Song 3", 180_000L, ChoiceOrigin.PHONE_LOCAL,
            SelectionMeta(source = ChoiceSource.PLAYLIST, playlistId = "PL_NOT_IN_LIST", predictionId = "p2"))!!
        val q3 = qualify(third)
        assertEquals(QualificationStatus.QUALIFIED, q3.qualificationStatus)
        val uncovered = store.allTrainingExamples().first { it.predictionId == "p2" }
        assertFalse(uncovered.candidateCovered)
        assertNull(uncovered.targetCandidateId)
    }

    @Test
    fun evaluatorSeparatesHistoryFromComparableAndSessionClusteredMetrics() {
        val basePred = PredictionRecord(
            predictionId = "p1", sessionId = "sess-1", snapshotId = "snap", createdUtcMs = 1_000L,
            generatorVersion = CandidateGenerator.VERSION, rulesVersion = RulesCountsPrior.VERSION,
            schemaHash = FeatureSchemaV2.SCHEMA_HASH, candidates = testCandidates,
            linearModelVersion = "lin-v1", nnModelVersion = "nn-v1",
            rulesProbs = listOf(0.3, 0.4, 0.3), linearProbs = listOf(0.2, 0.7, 0.1),
            nnProbs = listOf(0.25, 0.65, 0.10), servedProbs = listOf(0.3, 0.4, 0.3),
            recommendedCandidateId = "curated:energy", impressionLogged = true,
        )
        fun choice(id: String, predId: String? = null, cid: String? = "curated:energy", weight: Double = 1.0, ts: Long = 2_000L, sess: String = "sess-1") =
            ChoiceRecord(
                choiceId = id, sessionId = sess, playbackSessionId = "ps", playbackEpoch = 1,
                predictionId = predId, createdUtcMs = ts, origin = ChoiceOrigin.PHONE_LOCAL,
                source = ChoiceSource.PLAYLIST, trackId = "t", playlistId = "PL", candidateId = cid,
                qualificationStatus = QualificationStatus.QUALIFIED, qualifiedUtcMs = ts + 30_000,
                effectiveWeight = weight, dataGeneration = 1L,
            )
        val choices = listOf(
            choice("c1", "p1", weight = 1.0, ts = 2_000L),
            choice("c2", null, weight = 1.0, ts = 3_000L, sess = "sess-2"), // history only, no prediction
        )
        val examples = listOf(
            TrainingExample(
                exampleId = "ex1", choiceId = "c1", createdUtcMs = 2_000L, tzOffsetMin = 60,
                schemaVersion = FeatureSchemaV2.VERSION, schemaHash = FeatureSchemaV2.SCHEMA_HASH,
                generatorVersion = CandidateGenerator.VERSION, predictionId = "p1", sessionId = "sess-1",
                snapshot = snapshot(), habits = HabitSnapshot(), candidates = testCandidates,
                targetCandidateId = "curated:energy", candidateCovered = true,
                priorProbs = listOf(0.3, 0.4, 0.3), effectiveWeight = 1.0, prompted = false,
                origin = ChoiceOrigin.PHONE_LOCAL, predictionShown = true, habitsSchemaVersion = "v2", dataGeneration = 1L,
            ),
        )
        val m = ShadowEvaluator.evaluate(listOf(basePred), choices, examples, currentAlpha = 0.0, nowUtcMs = 100_000_000L)
        assertEquals(2, m.qualifiedChoices)
        assertEquals(2.0, m.historyEffectiveN)
        assertEquals(1.0, m.effectiveN)
        assertEquals(1.0, m.unmatchedEffectiveN)
        assertEquals(1.0, m.candidateCoverage)
        assertEquals(0.0, m.appliedAlpha)
        assertTrue(m.recommendedAlpha == 0.0)
        assertEquals("need_more_comparable_n", m.gateReason)
    }

    @Test
    fun seekTo60sDoesNotQualifyAndShortTrackUsesHalfDuration() {
        var now = 1_000_000L
        val store = InMemoryPersonalizationStore()
        val tracker = ChoiceTracker(store, { snapshot(utcMs = now) }, { now })

        // Regular 180s track: threshold = 30s.
        val ch = tracker.onChoice("t1", "Song 1", 180_000L, ChoiceOrigin.PHONE_LOCAL, SelectionMeta(source = ChoiceSource.SEARCH))!!
        assertEquals(30_000L, ch.thresholdMs)
        // Jump cursor from 0 -> 60_000 ms in one tick (seek): MUST contribute 0 ms.
        tracker.onTick("t1", true, false, 1f, 0L, 180_000L, 100L)
        val afterSeek = tracker.onTick("t1", true, false, 1f, 60_000L, 180_000L, 200L)!!
        assertEquals(0L, afterSeek.audibleMs)
        assertEquals(QualificationStatus.PENDING, afterSeek.qualificationStatus)

        // Short 40s track: threshold = 20s.
        val shortCh = tracker.onChoice("t2", "Short", 40_000L, ChoiceOrigin.PHONE_LOCAL, SelectionMeta(source = ChoiceSource.LIBRARY))!!
        assertEquals(20_000L, shortCh.thresholdMs)
        var cursor = 0L
        var mono = 1_000L
        var last = shortCh
        while (cursor <= 20_500L) {
            last = tracker.onTick("t2", true, false, 1f, cursor, 40_000L, mono)!!
            cursor += 250L
            mono += 250L
            now += 250L
        }
        assertEquals(QualificationStatus.QUALIFIED, last.qualificationStatus)
        assertEquals(1.0, last.effectiveWeight)
    }

    @Test
    fun autoplayPcRemoteUnverifiedRemoteAndTransferWeights() {
        assertEquals(0.0, computeEffectiveWeight(ChoiceOrigin.PC_REMOTE, ChoiceSource.REMOTE_PC, false, true))
        assertEquals(0.0, computeEffectiveWeight(ChoiceOrigin.PHONE_LOCAL, ChoiceSource.AUTOPLAY, false, true))
        assertEquals(0.0, computeEffectiveWeight(ChoiceOrigin.PHONE_TO_PC, ChoiceSource.PLAYLIST, false, false))
        assertEquals(0.5, computeEffectiveWeight(ChoiceOrigin.PHONE_TO_PC, ChoiceSource.PLAYLIST, false, true))
        assertEquals(0.25, computeEffectiveWeight(ChoiceOrigin.PHONE_TO_PC, ChoiceSource.HOME_CHIP, true, true))

        val store = InMemoryPersonalizationStore()
        val tracker = ChoiceTracker(store, { snapshot() }, { 1_000_000L })
        val first = tracker.onChoice("t1", "S1", 180_000L, ChoiceOrigin.PHONE_LOCAL, SelectionMeta(source = ChoiceSource.PLAYLIST))!!
        tracker.onTransfer(ChoiceOrigin.PHONE_TO_PC, remoteConfirmed = false)
        assertEquals(first.choiceId, tracker.currentChoiceId())
        assertEquals(1, store.recentChoices(10).size)
        assertEquals(QualificationStatus.UNVERIFIED_REMOTE, store.getChoice(first.choiceId)?.qualificationStatus)
    }

    @Test
    fun localCalendarAndQuickPoseClassification() {
        // 2026-12-31 23:30 UTC with +01:00 offset -> 2027-01-01 00:30 (Friday = 5)
        val utcNewYearEve = 1_798_759_800_000L
        val cal = localCalendarOf(utcNewYearEve, 60)
        assertEquals("2027-01-01", cal.localDate)
        assertEquals(0, cal.localHour)
        assertEquals(30, cal.localMinute)
        assertEquals(5, cal.dayOfWeek)
        assertEquals(Season.WINTER, cal.season)

        val leftSamples = List(10) { Vec3(9.81f, 0f, 0f) }
        assertEquals(PoseClass.SIDE_LEFT, classifyQuickPose(leftSamples).pose)
        val rightSamples = List(10) { Vec3(-9.81f, 0f, 0f) }
        assertEquals(PoseClass.SIDE_RIGHT, classifyQuickPose(rightSamples).pose)
        val overhead = List(10) { Vec3(0f, 0f, -9.81f) }
        assertEquals(PoseClass.FACE_DOWN_OVERHEAD, classifyQuickPose(overhead).pose)
        val noisy = List(10) { i -> Vec3(if (i % 2 == 0) 12f else -12f, 0f, 0f) }
        assertEquals(PoseClass.UNKNOWN, classifyQuickPose(noisy).pose)
        // Landscape-native maps (-y, x, z): raw (0, -9.81, 0) -> (+9.81, 0, 0) = SIDE_LEFT
        val landscape = List(10) { Vec3(0f, -9.81f, 0f) }
        assertEquals(PoseClass.SIDE_LEFT, classifyQuickPose(landscape, isLandscapeNative = true).pose)
    }

    @Test
    fun rulesColdStartEnergyCalmAndAbstain() {
        val empty = HabitSnapshot()
        // Cold-start Energy WITHOUT motion: weekday morning + bright + headset.
        val morning = RulesCountsPrior.score(
            snapshot(hour = 8, weekend = false, light = LightBucket.BRIGHT, route = AudioRoute.WIRED_HEADSET),
            empty,
            testCandidates,
        )
        assertFalse(morning.abstained)
        assertEquals(ThemeClass.ENERGY, morning.topTheme)

        // Calm: night + dark + DND + alarm soon + resting pose.
        val night = RulesCountsPrior.score(
            snapshot(hour = 23, light = LightBucket.DARK, dnd = DndState.RESTRICTED, alarmMin = 420, pose = PoseClass.SIDE_LEFT, charging = ChargingState.CHARGING),
            empty,
            testCandidates,
        )
        assertFalse(night.abstained)
        assertEquals(ThemeClass.CALM, night.topTheme)

        // Weak ambiguous signals -> abstain (NONE reject).
        val weak = RulesCountsPrior.score(
            snapshot(hour = 15, light = LightBucket.NORMAL, route = AudioRoute.SPEAKER, pose = PoseClass.UNKNOWN),
            empty,
            testCandidates,
        )
        assertTrue(weak.abstained)
    }

    @Test
    fun zeroInitMlpAndShadowTrainerAndServeAlphaZero() {
        val snap = snapshot(hour = 8, light = LightBucket.BRIGHT)
        val priors = listOf(0.2, 0.6, 0.2)
        val zeroMlp = ResidualMlpModel.zeroResidual(seed = 42L)
        val out = zeroMlp.scoreCandidates(snap, HabitSnapshot(), testCandidates, priors)
        for (i in priors.indices) assertTrue(abs(out[i] - priors[i]) < 1e-6)
        assertEquals(priors, serveProbabilities(priors, listOf(0.9, 0.05, 0.05), alpha = 0.0))

        // Build separable training examples where candidate 0 always wins in night/dark, candidate 1 in morning/bright.
        val examples = (0 until 20).map { i ->
            val calmCtx = i % 2 == 0
            TrainingExample(
                exampleId = "ex_$i",
                choiceId = "ch_$i",
                createdUtcMs = 1_765_000_000_000L + i * 3_600_000L,
                tzOffsetMin = 60,
                schemaVersion = FeatureSchemaV1.VERSION,
                schemaHash = FeatureSchemaV1.SCHEMA_HASH,
                generatorVersion = CandidateGenerator.VERSION,
                snapshot = if (calmCtx) snapshot(hour = 23, light = LightBucket.DARK) else snapshot(hour = 8, light = LightBucket.BRIGHT),
                habits = HabitSnapshot(),
                candidates = testCandidates,
                targetCandidateId = if (calmCtx) testCandidates[0].candidateId else testCandidates[1].candidateId,
                candidateCovered = true,
                priorProbs = listOf(1.0 / 3.0, 1.0 / 3.0, 1.0 / 3.0),
                effectiveWeight = 1.0,
                prompted = false,
                origin = ChoiceOrigin.PHONE_LOCAL,
            )
        }
        val trained = ShadowTrainer.train(examples, dataGeneration = 1L, nowUtcMs = 1_765_100_000_000L, epochs = 50, seed = 42L)
        assertNotNull(trained)
        assertTrue(trained.linearValLoss < trained.rulesValLoss)
        assertTrue(trained.mlpValLoss < trained.rulesValLoss)
    }

    @Test
    fun eraseBlocksLateWorkerAndHomeSessionDedupsImpression() {
        val store = InMemoryPersonalizationStore()
        val registry = InMemoryModelRegistry()
        val oldGen = store.dataGeneration()
        val coord = HomeSessionCoordinator(
            store = store,
            registry = registry,
            snapshotProvider = { snapshot(hour = 23, light = LightBucket.DARK, dnd = DndState.RESTRICTED) },
            candidateProvider = { testCandidates },
            nowUtcMs = { 1_765_500_000_000L },
        )
        coord.startFreshSession("h1")
        val predId = coord.ui.value.predictionId!!
        // Recomposition calling markImpression multiple times logs only 1 event.
        coord.markImpression(predId)
        coord.markImpression(predId)
        assertTrue(store.getPrediction(predId)!!.impressionLogged)

        coord.dismissCurrent()
        assertTrue(coord.ui.value.dismissed)
        assertEquals(0, store.recentChoices(10).size) // dismiss never writes negative choice

        coord.eraseHistoryAndModels()
        assertTrue(store.dataGeneration() > oldGen)
        // Late worker with old generation cannot resurrect choice or model artifact.
        store.saveChoice(
            ChoiceRecord("stale", "s", "p", 1, createdUtcMs = 1L, origin = ChoiceOrigin.PHONE_LOCAL, source = ChoiceSource.SEARCH, trackId = "t"),
            expectedGeneration = oldGen,
        )
        assertNull(store.getChoice("stale"))
        val staleArtifact = ModelArtifact(
            "v_stale", "residual_mlp", FeatureSchemaV1.VERSION, FeatureSchemaV1.SCHEMA_HASH,
            CandidateGenerator.VERSION, 1L, 1L, oldGen, weights = emptyList(),
        )
        assertFalse(registry.saveAndActivate(staleArtifact, store.dataGeneration()))
    }

    @Test
    fun playlistMoodProfileDistinguishesMixedAndUnknown() {
        val mixed = PlaylistMoodProfile.aggregate(
            listOf(
                TrackMoodInput("a", 0.15f, 1f),
                TrackMoodInput("b", 0.85f, 1f),
            ),
        )
        assertEquals(PlaylistMoodState.MIXED, mixed.state)

        val unknown = PlaylistMoodProfile.aggregate(
            listOf(
                TrackMoodInput("a", 0.8f, 1f),
                TrackMoodInput("b", null, 0f),
                TrackMoodInput("c", null, 0f),
                TrackMoodInput("d", null, 0f),
            ),
        )
        assertEquals(PlaylistMoodState.UNKNOWN, unknown.state)
        assertEquals(0.25f, unknown.coverage)
    }

    @Test
    fun emptySlotFillsOnceWhenFirstCandidatesArriveAndNeverReplacesShownCard() {
        val store = InMemoryPersonalizationStore()
        var candidates: List<RecommendationCandidate> = emptyList()
        val coord = HomeSessionCoordinator(
            store = store,
            registry = InMemoryModelRegistry(),
            snapshotProvider = { snapshot(hour = 8, light = LightBucket.BRIGHT, route = AudioRoute.WIRED_HEADSET) },
            candidateProvider = { candidates },
            nowUtcMs = { 1_765_500_000_000L },
            sessionProvider = { "home-sess" },
        )
        coord.startFreshSession("home-sess")
        assertNull(coord.ui.value.candidate)
        // Data arrives later in the same session: empty slot is filled once.
        candidates = listOf(testCandidates[1], testCandidates[0])
        assertTrue(coord.refreshIfEmpty())
        val shown = coord.ui.value.candidate
        assertNotNull(shown)
        // Later candidates must not swap an already shown recommendation.
        candidates = listOf(testCandidates[2])
        assertFalse(coord.refreshIfEmpty())
        assertEquals(shown, coord.ui.value.candidate)
    }

    @Test
    fun evaluatorPromotesRecommendedAlphaOnlyDiagnosticallyWithTwoWindowsAndSessionCi() {
        val base = 1_700_000_000_000L
        val predictions = ArrayList<PredictionRecord>()
        val choices = ArrayList<ChoiceRecord>()
        val examples = ArrayList<TrainingExample>()
        val n = 160
        for (i in 0 until n) {
            val ts = base + i * 2L * 86_400_000L
            val pid = "p${i}"
            val session = "s${i}"
            val pred = PredictionRecord(
                predictionId = pid, sessionId = session, snapshotId = "snap$i", createdUtcMs = ts,
                generatorVersion = CandidateGenerator.VERSION, rulesVersion = RulesCountsPrior.VERSION,
                schemaHash = FeatureSchemaV2.SCHEMA_HASH, candidates = testCandidates,
                linearModelVersion = "lin-v1", nnModelVersion = "nn-v1",
                rulesProbs = listOf(0.30, 0.45, 0.25), linearProbs = listOf(0.10, 0.80, 0.10),
                nnProbs = listOf(0.10, 0.80, 0.10), servedProbs = listOf(0.30, 0.45, 0.25),
                recommendedCandidateId = "curated:energy", impressionLogged = true,
            )
            predictions += pred
            choices += ChoiceRecord(
                choiceId = "c$i", sessionId = session, playbackSessionId = "ps", playbackEpoch = 1,
                snapshotId = "snap$i", predictionId = pid, createdUtcMs = ts + 30_000L,
                origin = ChoiceOrigin.PHONE_LOCAL, source = ChoiceSource.PLAYLIST, trackId = "t$i",
                playlistId = "PL_ENERGY", candidateId = "curated:energy",
                qualificationStatus = QualificationStatus.QUALIFIED, qualifiedUtcMs = ts + 60_000L,
                effectiveWeight = 1.0, predictionShown = true, dataGeneration = 1L,
            )
            examples += TrainingExample(
                exampleId = "ex$i", choiceId = "c$i", createdUtcMs = ts + 30_000L, tzOffsetMin = 60,
                schemaVersion = FeatureSchemaV2.VERSION, schemaHash = FeatureSchemaV2.SCHEMA_HASH,
                generatorVersion = CandidateGenerator.VERSION, predictionId = pid, sessionId = session,
                snapshot = snapshot(utcMs = ts), habits = HabitSnapshot(), candidates = testCandidates,
                targetCandidateId = "curated:energy", candidateCovered = true,
                priorProbs = listOf(0.30, 0.45, 0.25), effectiveWeight = 1.0, prompted = false,
                origin = ChoiceOrigin.PHONE_LOCAL, predictionShown = true, habitsSchemaVersion = "v2", dataGeneration = 1L,
            )
        }
        val m = ShadowEvaluator.evaluate(
            predictions, choices, examples, currentAlpha = 0.0, consecutiveWins = 2,
            nowUtcMs = base + n * 2L * 86_400_000L + 86_400_000L,
        )
        assertEquals(160.0, m.effectiveN)
        assertTrue(m.spanDays >= 28.0)
        assertTrue(m.window1Improvement >= 0.05 && m.window2Improvement >= 0.05)
        val ciLower = m.ciLower
        assertNotNull(ciLower)
        assertTrue(ciLower > 0.0)
        assertEquals("residual_linear", m.preferredModel)
        assertEquals(0.25, m.recommendedAlpha)
        assertEquals("promote_to_0.25", m.gateReason)
        // Coordinator does not apply diagnostics automatically: appliedAlpha stays 0.
        assertEquals(0.0, m.appliedAlpha)

        // The raw correction wins, but at 25% the replacement is underconfident.
        // Promoting a different distribution than the one tested would hide this.
        val caution = ShadowEvaluator.evaluate(
            predictions.map { it.copy(rulesProbs = listOf(0.45, 0.30, 0.25)) }, choices, examples,
            currentAlpha = 0.0, consecutiveWins = 2,
        )
        assertEquals(0.0, caution.recommendedAlpha)
        assertEquals("calibration_degraded", caution.gateReason)
    }

    @Test
    fun v1AndV2ComparisonUsesSameV2CapableExamplesAndKeepsAlphaZero() {
        val examples = (0 until 24).map { i ->
            val evening = i % 2 == 0
            val snap = if (evening) snapshot(hour = 22, light = LightBucket.DARK, pose = PoseClass.SIDE_LEFT)
            else snapshot(hour = 8, light = LightBucket.BRIGHT, pose = PoseClass.UPRIGHT)
            val habits = HabitSnapshot(
                candidateCounts = mapOf("PL_ENERGY" to 6.0, "PL_CHILL" to 2.0),
                candidateTotalWeight = 8.0,
                candidateObservationCounts = mapOf("PL_ENERGY" to 6, "PL_CHILL" to 2),
                candidateLastChoiceAgeMin = mapOf("PL_ENERGY" to 30, "PL_CHILL" to 300),
                candidateCellCounts = mapOf("11_wd|PL_ENERGY" to 5.0, "11_wd|PL_CHILL" to 1.0),
                candidateCellTotals = mapOf("11_wd" to 6.0),
            )
            TrainingExample(
                exampleId = "exv2_$i", choiceId = "ch$i", createdUtcMs = 1_765_000_000_000L + i * 3_600_000L,
                tzOffsetMin = 60, schemaVersion = FeatureSchemaV2.VERSION,
                schemaHash = FeatureSchemaV2.SCHEMA_HASH, generatorVersion = CandidateGenerator.VERSION,
                predictionId = "p$i", sessionId = "s$i", snapshot = snap, habits = habits,
                candidates = testCandidates,
                targetCandidateId = if (evening) "curated:chill" else "curated:energy",
                candidateCovered = true, priorProbs = listOf(0.34, 0.33, 0.33), effectiveWeight = 1.0,
                prompted = false, origin = ChoiceOrigin.PHONE_LOCAL, predictionShown = true,
                habitsSchemaVersion = FeatureSchemaV2.HABITS_SCHEMA_VERSION, dataGeneration = 1L,
            )
        }
        val cmp = ShadowTrainer.compareSchemas(examples, dataGeneration = 1L, nowUtcMs = 1_765_100_000_000L, epochs = 30)
        assertNotNull(cmp.v1)
        assertNotNull(cmp.v2)
        assertEquals(FeatureSchemaV1.VERSION, cmp.v1!!.linear.schemaVersion)
        assertEquals(FeatureSchemaV2.VERSION, cmp.v2!!.linear.schemaVersion)
        assertEquals(FeatureSchemaV2.DIMENSION * 24 + 24, cmp.v2!!.mlp.weights.size)
    }

    @Test
    fun featureSchemaV2GoldenVectorMatchesPythonContract() {
        val snap = snapshot(hour = 8, weekend = false, pose = PoseClass.UNKNOWN, light = LightBucket.NORMAL)
        val cand = RecommendationCandidate("own:A", CandidateKind.OWN_PLAYLIST, "A", "A", themeHint = ThemeClass.NEUTRAL)
        val habits = HabitSnapshot(
            candidateCounts = mapOf("A" to 6.0, "B" to 2.0),
            candidateTotalWeight = 8.0,
            candidateCellCounts = mapOf("4_wd|A" to 3.0, "4_we|A" to 1.0),
            candidateCellTotals = mapOf("4_wd" to 5.0, "4_we" to 3.0),
            candidateObservationCounts = mapOf("A" to 6),
            candidateLastChoiceAgeMin = mapOf("A" to 120),
        )
        val x = FeatureSchemaV2.extract(snap, habits, cand, 0.5)
        val expected = doubleArrayOf(
            0.0, 0.0, 1.0,
            120.0 / 43200.0, 0.0,
            0.675, 0.59375,
            kotlin.math.ln(7.0) / kotlin.math.ln(51.0), -0.075,
            0.0, 0.0,
            1.0, 0.0,
        )
        for (i in expected.indices) {
            assertTrue(abs(x[66 + i] - expected[i].toFloat()) < 1e-6f, "v2 extra[$i]=${x[66 + i]} expected ${expected[i]}")
        }
    }

    @Test
    fun trainerRefusesValidationOnSingleSessionOrTrainingSet() {
        val one = (0 until 12).map { i ->
            TrainingExample(
                exampleId = "e$i", choiceId = "c$i", createdUtcMs = 1_765_000_000_000L + i * 1_000L,
                tzOffsetMin = 60, schemaVersion = FeatureSchemaV1.VERSION, schemaHash = FeatureSchemaV1.SCHEMA_HASH,
                generatorVersion = CandidateGenerator.VERSION, sessionId = "same-session",
                snapshot = snapshot(hour = if (i % 2 == 0) 23 else 8), habits = HabitSnapshot(),
                candidates = testCandidates, targetCandidateId = testCandidates[0].candidateId,
                candidateCovered = true, priorProbs = listOf(0.34, 0.33, 0.33), effectiveWeight = 1.0,
                prompted = false, origin = ChoiceOrigin.PHONE_LOCAL,
            )
        }
        assertNull(ShadowTrainer.train(one, dataGeneration = 1L, nowUtcMs = 1_765_100_000_000L))
        assertNull(ShadowTrainer.train(one.take(1), dataGeneration = 1L, nowUtcMs = 1_765_100_000_000L))
    }
}
