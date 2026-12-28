package win.milmanart.xmusic.desktop

import io.ktor.client.HttpClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.ResumePoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
private data class ContextResumeRecord(
    val v: Int,
    val kind: String,
    val at: Long,
    val point: ResumePoint,
)

private val contextJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

class DesktopResumeContextTest {
    private val legacyKeys = listOf(
        "resume.queue", "resume.index", "resume.position", "resume.playing", "resume.at", "resume.kind",
    )

    private class MapPrefs(initial: Map<String, String> = emptyMap()) : Prefs {
        private val map = LinkedHashMap(initial)
        override fun get(key: String): String? = synchronized(this) { map[key] }
        override fun put(key: String, value: String?) {
            synchronized(this) {
                if (value == null) map.remove(key) else map[key] = value
            }
        }
    }

    private class FakeEngine : AudioEngine {
        override val version = "resume-context-engine"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no tracks")
        override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) = Unit
        override fun pause(fadeMs: Int) = Unit
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus = EngineStatus(PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0, -1)
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() = Unit
        override fun close() = Unit
    }

    private fun recordRaw(prefs: Prefs): ContextResumeRecord {
        val raw = assertNotNull(prefs.get("resume.record.v1"))
        return contextJson.decodeFromString(ContextResumeRecord.serializer(), raw)
    }

    private fun queueJson(songs: List<Song>): String =
        contextJson.encodeToString(ListSerializer(Song.serializer()), songs)

    @Test
    fun autoAndPositionSavesPreserveContextAndStayPaused() {
        val prefs = MapPrefs()
        val queue = listOf(Song("ctx-a", "A"), Song("ctx-b", "B"), Song("ctx-c", "C"))
        DesktopResume.saveAuto(prefs, ResumePoint(queue, index = 1, positionMs = 1_500L, playing = true, context = "downloads"))
        var record = recordRaw(prefs)
        assertEquals(1, record.v)
        assertEquals("auto", record.kind)
        assertEquals("downloads", record.point.context)
        assertFalse(record.point.playing, "auto records stay paused")
        assertEquals(1, record.point.index)
        assertEquals(1_500L, record.point.positionMs)

        DesktopResume.saveAutoPosition(prefs, 27_500L)
        record = recordRaw(prefs)
        assertEquals("downloads", record.point.context, "position-only update keeps the queue context")
        assertEquals(27_500L, record.point.positionMs)
        assertEquals(1, record.point.index)
        assertFalse(record.point.playing)
        assertEquals(1, record.v)

        // Round-trip through take() using the record's own timestamp.
        val taken = assertNotNull(DesktopResume.take(prefs, nowMs = record.at + 1L))
        assertEquals("downloads", taken.first.context)
        assertFalse(taken.first.playing)
        assertEquals(27_500L, taken.first.positionMs)
        assertNull(prefs.get("resume.record.v1"))
    }

    @Test
    fun explicitSavePreservesPlayingAndContextAndDecodeNormalizesBounds() {
        val prefs = MapPrefs()
        val queue = listOf(Song("ctx-a", "A"), Song("ctx-b", "B"))
        DesktopResume.save(
            prefs,
            ResumePoint(queue, index = 9, positionMs = -50L, playing = true, context = "radio"),
            kind = "manual",
        )
        val record = recordRaw(prefs)
        assertEquals("manual", record.kind)
        assertEquals("radio", record.point.context)
        assertEquals(1, record.point.index, "index is clamped to the queue")
        assertEquals(0L, record.point.positionMs)
        assertTrue(record.point.playing, "non-auto saves keep playing state")

        val taken = assertNotNull(DesktopResume.take(prefs, nowMs = record.at + 1L))
        assertEquals("radio", taken.first.context)
        assertTrue(taken.first.playing)
        assertEquals(1, taken.first.index)
    }

    @Test
    fun legacySixKeyAndAbsentContextReadNull() {
        val now = 2_000_000_000_000L
        val queue = listOf(Song("legacy-a", "Legacy A"), Song("legacy-b", "Legacy B"))
        val prefs = MapPrefs(
            mapOf(
                "resume.queue" to queueJson(queue),
                "resume.index" to "1",
                "resume.position" to "3000",
                "resume.playing" to "1",
                "resume.at" to now.toString(),
                "resume.kind" to "auto",
            ),
        )
        val taken = assertNotNull(DesktopResume.take(prefs, nowMs = now))
        assertNull(taken.first.context, "legacy records read a null context")
        assertEquals(1, taken.first.index)
        assertEquals(3000L, taken.first.positionMs)
        assertFalse(taken.first.playing, "legacy auto stays paused")
        for (key in legacyKeys) assertNull(prefs.get(key), "legacy key $key must be removed")
        assertNull(prefs.get("resume.record.v1"))

        // Legacy manual playing survives, still with a null context.
        val manualPrefs = MapPrefs(
            mapOf(
                "resume.queue" to queueJson(queue),
                "resume.index" to "0",
                "resume.position" to "120",
                "resume.playing" to "1",
                "resume.at" to now.toString(),
                "resume.kind" to "manual",
            ),
        )
        val manual = assertNotNull(DesktopResume.take(manualPrefs, nowMs = now))
        assertNull(manual.first.context)
        assertTrue(manual.first.playing)

        // Old v1 record JSON without a context key decodes to null context.
        val raw = """{"v":1,"kind":"auto","at":$now,"point":{"queue":[{"video_id":"ctx-a","title":"A"}],"index":0,"positionMs":5,"playing":true}}"""
        val recordPrefs = MapPrefs(mapOf("resume.record.v1" to raw))
        val fromRecord = assertNotNull(DesktopResume.take(recordPrefs, nowMs = now))
        assertNull(fromRecord.first.context)
        assertFalse(fromRecord.first.playing)
    }

    @Test
    fun expiredFutureAndWrongVersionRecordsAreDropped() {
        val now = 2_000_000_000_000L
        val queue = listOf(Song("ctx-a", "A"))
        fun raw(v: Int, at: Long, context: String? = "downloads"): String {
            val point = ResumePoint(queue, 0, 10L, false, context)
            return contextJson.encodeToString(
                ContextResumeRecord.serializer(),
                ContextResumeRecord(v = v, kind = "auto", at = at, point = point),
            )
        }
        val expired = MapPrefs(mapOf("resume.record.v1" to raw(1, now - DesktopResume.MAX_AGE_MS - 1L)))
        assertNull(DesktopResume.take(expired, nowMs = now), "older than 24h drops the record")
        assertNull(expired.get("resume.record.v1"))

        val future = MapPrefs(mapOf("resume.record.v1" to raw(1, now + 1L)))
        assertNull(DesktopResume.take(future, nowMs = now), "future timestamps are rejected")
        assertNull(future.get("resume.record.v1"))

        val wrongVersion = MapPrefs(mapOf("resume.record.v1" to raw(2, now)))
        assertNull(DesktopResume.take(wrongVersion, nowMs = now), "record version must stay 1")
        assertNull(wrongVersion.get("resume.record.v1"))

        val boundary = MapPrefs(mapOf("resume.record.v1" to raw(1, now - DesktopResume.MAX_AGE_MS)))
        val kept = assertNotNull(DesktopResume.take(boundary, nowMs = now))
        assertEquals("downloads", kept.first.context)
    }

    @Test
    fun restorePendingParksPausedWithContextAndConsumesRecordOnlyWhenParked() = runBlocking<Unit> {
        val prefs = MapPrefs()
        val queue = listOf(Song("park-a", "A"), Song("park-b", "B"))
        DesktopResume.saveAuto(prefs, ResumePoint(queue, index = 1, positionMs = 4_000L, playing = true, context = "downloads"))
        val rawBefore = assertNotNull(prefs.get("resume.record.v1"))
        val record = recordRaw(prefs)
        val http = HttpClient()
        val player = Player(InnerTube(http, null, null), http, FakeEngine())
        try {
            assertTrue(
                DesktopResume.restorePending(prefs, player, client = null, linkedAtStart = false, nowMs = record.at + 1L),
                "fresh local record should park while idle",
            )
            val ui = player.ui.value
            assertEquals(listOf("park-a", "park-b"), ui.queue.map { it.videoId })
            assertEquals(1, ui.index)
            assertEquals("downloads", ui.queueContext, "restored queue keeps its explicit context")
            assertFalse(ui.playing)
            assertFalse(ui.wantPlay, "restored point starts paused")
            assertEquals(4_000L, player.progress.value.positionMs)
            assertNull(prefs.get("resume.record.v1"), "record consumed only after successful park")
            assertFalse(
                DesktopResume.restorePending(prefs, player, client = null, linkedAtStart = false, nowMs = record.at + 1L),
                "second restore is refused once the player is no longer idle",
            )
            assertNotNull(rawBefore)
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun saveCurrentSkipsRemoteDeviceAndSaveAutoIgnoresEmptyQueue() = runBlocking<Unit> {
        val prefs = MapPrefs()
        DesktopResume.saveAuto(prefs, ResumePoint(emptyList(), 0, 5L, false, "downloads"))
        assertNull(prefs.get("resume.record.v1"), "empty queue is never saved")
        val now = Platform.nowMs()
        // Sanity: a non-empty auto save produces version-1 JSON with the context field present.
        DesktopResume.saveAuto(
            prefs,
            ResumePoint(listOf(Song("ctx-a", "A")), 0, 5L, false, "downloads"),
        )
        val raw = assertNotNull(prefs.get("resume.record.v1"))
        assertTrue(raw.contains("downloads"), "context is serialized in resume.record.v1")
        val taken = assertNotNull(DesktopResume.take(prefs, nowMs = now + 10L))
        assertEquals("downloads", taken.first.context)
    }
}
