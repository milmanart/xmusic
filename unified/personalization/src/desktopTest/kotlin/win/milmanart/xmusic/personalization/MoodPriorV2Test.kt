package win.milmanart.xmusic.personalization

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class MoodPriorV2Test {
    /** The golden vectors live in desktopTest resources (copied from docs/mood_prior_v2_vectors.json), so the test
     * works from any working directory. */
    private fun loadVectorsText(): String {
        val stream = MoodPriorV2Test::class.java.getResourceAsStream("/mood_prior_v2_vectors.json")
            ?: error("mood_prior_v2_vectors.json is missing from the desktopTest resources")
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    @Test
    fun goldenVectorsMatchPythonWithin1e9() {
        val root = Json.parseToJsonElement(loadVectorsText()).jsonObject
        val keys = root["moodKeys"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(MoodPriorV2.MOOD_KEYS, keys)
        for (item in root["vectors"]!!.jsonArray) {
            val v = item.jsonObject
            val name = v["name"]!!.jsonPrimitive.content
            val cGlobal = v["cGlobal"]!!.jsonObject.mapValues { it.value.jsonPrimitive.double }
            val cHours = v["cHours"]!!.jsonObject.mapValues { (_, sub) ->
                sub.jsonObject.mapValues { it.value.jsonPrimitive.double }
            }
            val cMonths = v["cMonths"]!!.jsonObject.mapValues { (_, sub) ->
                sub.jsonObject.mapValues { it.value.jsonPrimitive.double }
            }
            val cImpressions = v["cImpressions"]!!.jsonObject.mapValues { it.value.jsonPrimitive.double }
            val expected = v["expected"]!!.jsonObject.mapValues { it.value.jsonPrimitive.double }

            val actual = MoodPriorV2.scoreBase(
                localHour = v["localHour"]!!.jsonPrimitive.int,
                dayOfWeek = v["dayOfWeek"]!!.jsonPrimitive.int,
                isWeekend = v["isWeekend"]!!.jsonPrimitive.boolean,
                month = v["month"]!!.jsonPrimitive.int,
                deviceKind = v["deviceKind"]!!.jsonPrimitive.content,
                focusMode = v["focusMode"]!!.jsonPrimitive.boolean,
                cGlobal = cGlobal,
                cHours = cHours,
                cMonths = cMonths,
                cImpressions = cImpressions,
            )
            assertTrue(abs(actual.values.sum() - 1.0) < 1e-9, "sum != 1 for $name")
            for (k in MoodPriorV2.MOOD_KEYS) {
                val diff = abs((actual[k] ?: 0.0) - (expected[k] ?: 0.0))
                assertTrue(diff < 1e-9, "mismatch at $name:$k diff=$diff actual=${actual[k]} expected=${expected[k]}")
            }
        }
    }

    @Test
    fun sensorResidualsAreStrictlyZeroCentered() {
        val snap = ContextSnapshot(
            snapshotId = "s1",
            capturedUtcMs = 1_766_700_000_000L,
            tzOffsetMin = 60,
            localDate = "2026-12-25",
            localHour = 23,
            localMinute = 15,
            dayOfWeek = 5,
            isWeekend = false,
            month = 12,
            season = Season.WINTER,
            lightBucket = LightBucket.DARK,
            motion = MotionClass.STILL,
            pose = PoseClass.SIDE_LEFT,
            dnd = DndState.RESTRICTED,
            charging = ChargingState.CHARGING,
            audioRoute = AudioRoute.WIRED_HEADSET,
            minutesToNextAlarm = 420,
            alarmMissing = false,
        )
        val res = MoodPriorV2.sensorMoodResiduals(snap)
        assertEquals(MoodPriorV2.MOOD_KEYS.size, res.size)
        assertTrue(abs(res.values.sum()) < 1e-9, "sensor residuals must be zero-centered, got ${res.values.sum()}")
        assertTrue(res.values.all { abs(it) <= 0.8 + 1e-9 }, "sensor residuals must stay within [-0.8, 0.8], got $res")
        assertTrue((res["sleep"] ?: 0.0) > (res["workout"] ?: 0.0))
        assertEquals("feel_good", HomeFilterRanker.canonicalMoodKey("feel_good"))
        assertEquals("podcasts", HomeFilterRanker.canonicalMoodKey("podcasts"))
    }

    @Test
    fun direct10MoodRankingPinsPodcastsLastAndUsesMoodProbs() {
        val probs = MoodPriorV2.MOOD_KEYS.associateWith { 0.05 }.toMutableMap().apply {
            this["focus"] = 0.48
            this["relax"] = 0.01
        }
        val rec = HomeRecommendationUi(ready = true, sessionId = "s1", moodProbs = probs)
        val ranked = HomeFilterRanker.rank(listOf("Podcasts", "Relax", "Focus", "Workout"), rec)
        assertEquals("focus", ranked.first().canonicalKey)
        assertEquals("podcasts", ranked.last().canonicalKey)
        assertTrue(ranked.last().isPodcast)
        assertEquals(0f, ranked.last().gradient)
        assertTrue(ranked.first().gradient > ranked[1].gradient)
    }

    @Test
    fun linearResidualIsZeroCenteredAndLearnsDirection() {
        val model = MoodResidualLinear()
        val gymSnap = ContextSnapshot(
            snapshotId = "g1", capturedUtcMs = 1_766_700_000_000L, tzOffsetMin = 0,
            localDate = "2026-12-25", localHour = 18, localMinute = 0, dayOfWeek = 5,
            isWeekend = false, month = 12, season = Season.WINTER,
            motion = MotionClass.VIGOROUS, lightBucket = LightBucket.BRIGHT,
        )
        model.train(List(20) { Triple(gymSnap, "workout", 1.0) })
        val res = model.residual(gymSnap)
        assertTrue(abs(res.values.sum()) < 1e-9)
        assertTrue((res["workout"] ?: 0.0) > (res["sleep"] ?: 0.0))
    }

    @Test
    fun inMemoryStoreSyncAndTombstoneWork() {
        val store = InMemoryPersonalizationStore()
        val now = 1_766_700_000_000L
        assertTrue(store.recordMoodImpression("sess1", "relax", 1, now))
        assertFalse(store.recordMoodImpression("sess1", "relax", 1, now))
        assertFalse(store.recordMoodImpression("sess1", "podcasts", 5, now))
        val local = store.buildLocalPreferenceBucket(now, "phone-1")
        assertTrue((local.impressions["relax"] ?: 0.0) > 0.0)

        // Newer remote eraseEpoch wipes local impressions and rejects older epoch state.
        assertTrue(store.applyRemotePreferenceState(AccountPreferenceState(eraseEpoch = 3L, devices = emptyMap())))
        assertEquals(3L, store.prefsEraseEpoch())
        assertTrue(store.buildLocalPreferenceBucket(now, "phone-1").impressions.isEmpty())
        assertFalse(store.applyRemotePreferenceState(AccountPreferenceState(eraseEpoch = 2L, devices = emptyMap())))
        assertEquals(3L, store.prefsEraseEpoch())
    }
}
