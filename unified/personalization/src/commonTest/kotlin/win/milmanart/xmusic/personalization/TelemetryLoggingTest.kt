package win.milmanart.xmusic.personalization

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class TelemetryLoggingTest {
    private fun snapshot(
        hour: Int = 8,
        light: LightBucket = LightBucket.BRIGHT,
        route: AudioRoute = AudioRoute.WIRED_HEADSET,
        pose: PoseClass = PoseClass.UPRIGHT,
        utcMs: Long = 1_765_500_000_000L,
    ): ContextSnapshot = ContextSnapshot(
        snapshotId = "s_${hour}_${light}_$utcMs",
        capturedUtcMs = utcMs,
        tzOffsetMin = 60,
        localDate = "2026-12-20",
        localHour = hour,
        localMinute = 0,
        dayOfWeek = 2,
        isWeekend = false,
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
        dnd = DndState.NORMAL,
        minutesToNextAlarm = null,
        alarmMissing = true,
        charging = ChargingState.DISCHARGING,
    )

    private val candidates = listOf(
        RecommendationCandidate("curated:chill", CandidateKind.CURATED_MOOD, "PL_CHILL", "Chill", themeHint = ThemeClass.CALM),
        RecommendationCandidate("curated:energy", CandidateKind.CURATED_MOOD, "PL_ENERGY", "Energy", themeHint = ThemeClass.ENERGY),
        RecommendationCandidate("own:mix", CandidateKind.OWN_PLAYLIST, "PL_OWN", "My Mix", themeHint = ThemeClass.NEUTRAL),
    )

    @Test
    fun telemetryFiltersDetailedEventsAndSwallowsWriterErrors() {
        val events = mutableListOf<AnalyticsEvent>()
        var detailed = false
        var now = 12_345L
        Telemetry.install(
            Telemetry.Config(
                detailed = { detailed },
                now = { now },
                sessionId = { "sess_telemetry_test" },
                writer = { events.add(it) },
            ),
        )
        try {
            Telemetry.log("basic_action", payload = buildJsonObject { put("x", 1) })
            Telemetry.log("flagged_detail", payload = buildJsonObject { put("x", 2) }, basic = false)
            Telemetry.detail("detail_action", payload = buildJsonObject { put("x", 3) })
            assertEquals(1, events.size)
            val basic = events.single()
            assertEquals("basic_action", basic.type)
            assertEquals("sess_telemetry_test", basic.sessionId)
            assertEquals(12_345L, basic.createdUtcMs)
            assertEquals(1, basic.schemaVersion)
            assertEquals(1, Json.parseToJsonElement(basic.payloadJson!!).jsonObject["x"]!!.jsonPrimitive.content.toInt())

            detailed = true
            now = 23_456L
            Telemetry.detail("detail_action", payload = buildJsonObject { put("y", 2) })
            assertEquals(2, events.size)
            assertEquals("detail_action", events.last().type)
            assertEquals(23_456L, events.last().createdUtcMs)

            // A failing disk/store must never crash playback or UI code.
            Telemetry.install(Telemetry.Config(writer = { error("disk full") }))
            Telemetry.log("must_not_throw")
        } finally {
            Telemetry.uninstall()
        }
        // With no host installed (e.g. pure tests), detailed logging is off by default.
        assertFalse(Telemetry.isDetailed())
    }

    @Test
    fun predictionOutcomeEventsCoverHitAndUnshownAndRespectDetailedFlag() {
        val store = InMemoryPersonalizationStore()
        val registry = InMemoryModelRegistry()
        var now = 1_765_500_000_000L
        Telemetry.install(
            Telemetry.Config(
                detailed = { false },
                now = { now },
                sessionId = { "sess_telemetry_test" },
                writer = { store.appendEvent(it) },
            ),
        )
        try {
            val coord = HomeSessionCoordinator(
                store = store,
                registry = registry,
                snapshotProvider = { snapshot(utcMs = now) },
                candidateProvider = { candidates },
                nowUtcMs = { now },
            )
            val tracker = ChoiceTracker(store, { snapshot(utcMs = now) }, { now })
            coord.startFreshSession("home_sess")
            val predId = coord.ui.value.predictionId
            assertNotNull(predId)
            val pred = coord.lastPrediction.value
            assertNotNull(pred)
            assertFalse(pred.abstained)
            val rec = pred.candidates.first { it.candidateId == pred.recommendedCandidateId }

            // Shown prediction -> hit.
            coord.markImpression(predId)
            now += 1_000L
            val hit = tracker.onChoice(
                "track_hit", "Hit Song", 180_000L, ChoiceOrigin.PHONE_LOCAL,
                SelectionMeta(
                    source = ChoiceSource.HOME_CHIP,
                    playlistId = rec.playlistId,
                    playlistTitle = rec.title,
                    predictionId = predId,
                    candidateId = rec.candidateId,
                    prompted = true,
                ),
            )
            assertNotNull(hit)
            val hitChoiceEvents = store.eventsForChoice(hit.choiceId)
            val hitOutcome = hitChoiceEvents.single { it.type == "prediction_outcome" }
            assertEquals(predId, hitOutcome.predictionId)
            assertEquals("hit", hitOutcome.label)
            val hitPayload = Json.parseToJsonElement(hitOutcome.payloadJson!!).jsonObject
            assertEquals("hit", hitPayload["outcome"]!!.jsonPrimitive.content)
            assertEquals("true", hitPayload["predictionShown"]!!.jsonPrimitive.content)
            assertEquals(rec.candidateId, hitPayload["chosenCandidateId"]!!.jsonPrimitive.content)
            assertNull(hitPayload["prediction"], "detailed payload must be omitted when detailed=false")

            val created = store.allEvents().single { it.type == "prediction_created" && it.predictionId == predId }
            val createdPayload = Json.parseToJsonElement(created.payloadJson!!).jsonObject
            assertFalse("candidates" in createdPayload)
            assertFalse("servedProbs" in createdPayload)
            assertFalse("context" in createdPayload)
            assertEquals(predId, createdPayload["predictionId"]!!.jsonPrimitive.content)

            val choiceEvent = hitChoiceEvents.single { it.type == "choice" || it.type == "chip_tap" }
            val choicePayload = Json.parseToJsonElement(choiceEvent.payloadJson!!).jsonObject
            assertEquals("hit", choicePayload["outcome"]!!.jsonPrimitive.content)
            assertFalse("context" in choicePayload)
            assertFalse("prediction" in choicePayload)

            // Unshown prediction (no impression) -> outcome unshown, never hit/miss.
            now += 60_000L
            coord.startFreshSession("home_sess_2")
            val pred2Id = coord.ui.value.predictionId
            assertNotNull(pred2Id)
            val pred2 = coord.lastPrediction.value!!
            val rec2 = pred2.candidates.first { it.candidateId == pred2.recommendedCandidateId }
            now += 1_000L
            val unshown = tracker.onChoice(
                "track_unshown", "Unshown Song", 180_000L, ChoiceOrigin.PHONE_LOCAL,
                SelectionMeta(
                    source = ChoiceSource.PLAYLIST,
                    playlistId = rec2.playlistId,
                    playlistTitle = rec2.title,
                    predictionId = pred2Id,
                    candidateId = rec2.candidateId,
                ),
            )
            assertNotNull(unshown)
            val unshownEvents = store.eventsForChoice(unshown.choiceId)
            val unshownOutcome = unshownEvents.single { it.type == "prediction_outcome" }
            assertEquals("unshown", unshownOutcome.label)
            assertEquals("unshown", Json.parseToJsonElement(unshownOutcome.payloadJson!!).jsonObject["outcome"]!!.jsonPrimitive.content)
            assertFalse(store.allEvents().any { it.type == "impression" && it.predictionId == pred2Id })

            // Shown prediction but a different available playlist chosen -> miss.
            now += 60_000L
            coord.startFreshSession("home_sess_3")
            val pred3Id = coord.ui.value.predictionId
            assertNotNull(pred3Id)
            val pred3 = coord.lastPrediction.value!!
            val other = pred3.candidates.first { it.candidateId != pred3.recommendedCandidateId }
            coord.markImpression(pred3Id)
            now += 1_000L
            val missed = tracker.onChoice(
                "track_miss", "Miss Song", 180_000L, ChoiceOrigin.PHONE_LOCAL,
                SelectionMeta(
                    source = ChoiceSource.PLAYLIST,
                    playlistId = other.playlistId,
                    playlistTitle = other.title,
                    predictionId = pred3Id,
                    candidateId = other.candidateId,
                ),
            )
            assertNotNull(missed)
            val missOutcome = store.eventsForChoice(missed.choiceId).single { it.type == "prediction_outcome" }
            assertEquals("miss", missOutcome.label)
            assertEquals("miss", Json.parseToJsonElement(missOutcome.payloadJson!!).jsonObject["outcome"]!!.jsonPrimitive.content)
        } finally {
            Telemetry.uninstall()
        }
    }

    @Test
    fun abstainedPredictionOutcomeIsRecorded() {
        val store = InMemoryPersonalizationStore()
        var now = 1_765_500_000_000L
        Telemetry.install(
            Telemetry.Config(
                detailed = { true },
                now = { now },
                sessionId = { "sess_abstain" },
                writer = { store.appendEvent(it) },
            ),
        )
        try {
            val coord = HomeSessionCoordinator(
                store = store,
                registry = InMemoryModelRegistry(),
                snapshotProvider = { snapshot(hour = 15, light = LightBucket.NORMAL, route = AudioRoute.SPEAKER, pose = PoseClass.UNKNOWN, utcMs = now) },
                candidateProvider = { candidates },
                nowUtcMs = { now },
            )
            coord.startFreshSession("home_abstain")
            val predId = coord.ui.value.predictionId
            assertNotNull(predId)
            assertTrue(coord.lastPrediction.value!!.abstained)
            val tracker = ChoiceTracker(store, { snapshot(utcMs = now) }, { now })
            val choice = tracker.onChoice(
                "track_abstain", "Whatever", 180_000L, ChoiceOrigin.PHONE_LOCAL,
                SelectionMeta(source = ChoiceSource.PLAYLIST, playlistId = "PL_X", playlistTitle = "Mix", predictionId = predId),
            )
            assertNotNull(choice)
            val outcome = store.eventsForChoice(choice.choiceId).single { it.type == "prediction_outcome" }
            val payload = Json.parseToJsonElement(outcome.payloadJson!!).jsonObject
            assertEquals("abstain", payload["outcome"]!!.jsonPrimitive.content)
            assertEquals("true", payload["predictionAbstained"]!!.jsonPrimitive.content)
            assertFalse("prediction" in payload, "nested duplicate prediction stays out of event payloads")
            val createdPayload = Json.parseToJsonElement(
                store.allEvents().single { it.type == "prediction_created" && it.predictionId == predId }.payloadJson!!,
            ).jsonObject
            assertTrue("candidates" in createdPayload)
            assertTrue("servedProbs" in createdPayload)
            assertTrue("context" in createdPayload)
            assertTrue("habits" in createdPayload)
            assertFalse("prediction" in createdPayload)
        } finally {
            Telemetry.uninstall()
        }
    }

    @Test
    fun freshSessionKeepsOldLogsAndExportReturnsEveryEvent() {
        val store = InMemoryPersonalizationStore()
        var now = 1_765_500_000_000L
        // Older than the former 90-day prune window.
        store.appendEvent(
            AnalyticsEvent(
                eventId = "ev_old",
                sessionId = "old_sess",
                createdUtcMs = now - 200L * 86_400_000L,
                type = "old_event",
            ),
        )
        val coord = HomeSessionCoordinator(
            store = store,
            registry = InMemoryModelRegistry(),
            snapshotProvider = { snapshot(utcMs = now) },
            candidateProvider = { candidates },
            nowUtcMs = { now },
        )
        coord.startFreshSession("home_keep")
        assertTrue(store.allEvents(limit = Int.MAX_VALUE).any { it.eventId == "ev_old" })

        val exported = coord.exportActionLogJsonl()
        val lines = exported.lines().filter { it.isNotBlank() }
        assertEquals(store.allEvents(limit = Int.MAX_VALUE).size, lines.size)
        val parsedTypes = lines.map { Json.parseToJsonElement(it).jsonObject["type"]!!.jsonPrimitive.content }
        assertTrue("old_event" in parsedTypes)
        assertTrue("prediction_created" in parsedTypes)
        // Limit keeps the newest tail; export ignores any cap.
        assertEquals("prediction_created", store.allEvents(limit = 1).single().type)

        // Erase history must leave zero events (no audit row resurrected after erase).
        coord.eraseHistoryAndModels()
        assertTrue(store.allEvents(limit = Int.MAX_VALUE).isEmpty())
    }
}
