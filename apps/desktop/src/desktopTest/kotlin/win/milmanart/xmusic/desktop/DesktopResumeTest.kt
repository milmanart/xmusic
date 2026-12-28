package win.milmanart.xmusic.desktop

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.DeviceInfo
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.DownloadState
import win.milmanart.xmusic.player.Downloads
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.OfflineFile
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.ResumePoint
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val LEGACY_KEYS = listOf(
    "resume.queue", "resume.index", "resume.position", "resume.playing", "resume.at", "resume.kind",
)

@Serializable
private data class TestResumeRecord(
    val v: Int,
    val kind: String,
    val at: Long,
    val point: ResumePoint,
)

private val testJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

class DesktopResumeTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-resume-test-")

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            delay(20)
        }
        return condition()
    }

    private class MapPrefs(initial: Map<String, String> = emptyMap()) : Prefs {
        private val map = LinkedHashMap(initial)
        override fun get(key: String): String? = synchronized(this) { map[key] }
        override fun put(key: String, value: String?) {
            synchronized(this) {
                if (value == null) map.remove(key) else map[key] = value
            }
        }
    }

    private class SignalingPrefs(
        private val delegate: Prefs,
        private val onV1Read: () -> Unit,
    ) : Prefs {
        override fun get(key: String): String? {
            val value = delegate.get(key)
            if (key == "resume.record.v1") onV1Read()
            return value
        }
        override fun put(key: String, value: String?) = delegate.put(key, value)
    }

    private class FakeEngine : AudioEngine {
        val playCalls = AtomicInteger()
        val createTrackCalls = AtomicInteger()
        override val version = "fake-engine"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack {
            createTrackCalls.incrementAndGet()
            error("no tracks")
        }
        override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) { playCalls.incrementAndGet() }
        override fun pause(fadeMs: Int) = Unit
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus = EngineStatus(PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0, -1)
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() = Unit
        override fun close() = Unit
    }

    /** Holds the player's serial dispatcher inside ticker `status()` until [release] is completed. */
    private class BlockingStatusEngine : AudioEngine {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val playCalls = AtomicInteger()
        val createTrackCalls = AtomicInteger()
        override val version = "blocking-status-engine"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack {
            createTrackCalls.incrementAndGet()
            error("no track in this test")
        }
        override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) { playCalls.incrementAndGet() }
        override fun pause(fadeMs: Int) = Unit
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus {
            entered.complete(Unit)
            runBlocking { release.await() }
            return EngineStatus(PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0, -1)
        }
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() = Unit
        override fun close() = Unit
    }

    private class FakeDownloads : Downloads {
        override val state: StateFlow<DownloadState> = MutableStateFlow(DownloadState())
        override fun refreshStorage() = Unit
        override fun smart(enabled: Boolean) = Unit
        override fun setMaxBytes(bytes: Long) = Unit
        override fun save(songs: List<Song>, group: String, title: String) = Unit
        override fun remove(id: String) = Unit
        override fun heard(song: Song) = Unit
        override fun open(id: String): OfflineFile = object : OfflineFile {
            override val length: Long = 128L
            override fun read(offset: Long, buffer: ByteArray, count: Int) = Unit
            override fun close() = Unit
        }
    }

    private fun decodeRecord(raw: String): TestResumeRecord =
        testJson.decodeFromString(TestResumeRecord.serializer(), raw)

    private fun legacyQueueJson(songs: List<Song>): String =
        testJson.encodeToString(ListSerializer(Song.serializer()), songs)

    private fun seedLegacy(
        prefs: Prefs,
        queueJson: String,
        at: Long,
        kind: String?,
        index: Int,
        position: Long,
        playing: Boolean = true,
    ) {
        prefs.put("resume.queue", queueJson)
        prefs.put("resume.index", index.toString())
        prefs.put("resume.position", position.toString())
        prefs.put("resume.playing", if (playing) "1" else "0")
        prefs.put("resume.at", at.toString())
        prefs.put("resume.kind", kind)
    }

    @Test
    fun savedAutoQueueIsRestoredPausedAndKeysAreCleared() {
        val dir = tempDir()
        try {
            val file = dir.resolve("prefs.json")
            val prefs = FilePrefs(file)
            val queue = listOf(Song("a", "A"), Song("b", "B"), Song("c", "C"))
            DesktopResume.saveAuto(prefs, ResumePoint(queue, index = 1, positionMs = 42_000L, playing = true))
            val raw = assertNotNull(prefs.get("resume.record.v1"), "v1 record must be stored on disk")
            val rec = decodeRecord(raw)
            assertEquals(1, rec.v)
            assertEquals("auto", rec.kind)
            assertTrue(rec.at <= Platform.nowMs())
            assertEquals(queue.map { it.videoId }, rec.point.queue.map { it.videoId })
            assertEquals(1, rec.point.index)
            assertEquals(42_000L, rec.point.positionMs)
            assertFalse(rec.point.playing, "auto saves are always stored paused")
            for (key in LEGACY_KEYS) assertNull(prefs.get(key), "save must not write legacy key $key")
            val fresh = FilePrefs(file)
            assertEquals(raw, fresh.get("resume.record.v1"), "one atomic record on disk")
            for (key in LEGACY_KEYS) assertNull(fresh.get(key))

            val taken = assertNotNull(DesktopResume.take(prefs, nowMs = Platform.nowMs()))
            assertEquals(queue.map { it.videoId }, taken.first.queue.map { it.videoId })
            assertEquals(1, taken.first.index)
            assertEquals(42_000L, taken.first.positionMs)
            assertFalse(taken.first.playing, "auto saves are always restored paused")
            assertEquals(rec.at, taken.second)
            assertNull(prefs.get("resume.record.v1"), "take must clear the v1 record")
            for (key in LEGACY_KEYS) assertNull(prefs.get(key), "take must clear legacy key $key")
            assertNull(FilePrefs(file).get("resume.record.v1"), "consumption must be persisted")
            assertNull(DesktopResume.take(prefs), "second take returns null")
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun staleOrCorruptSavesAreDropped() {
        val dir = tempDir()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            DesktopResume.saveAuto(prefs, ResumePoint(listOf(Song("old", "Old")), 0, 10L, false))
            assertNull(
                DesktopResume.take(prefs, nowMs = Platform.nowMs() + DesktopResume.MAX_AGE_MS + 1),
                "saves older than 24h are dropped",
            )
            assertNull(prefs.get("resume.record.v1"), "expired record is cleared")

            DesktopResume.saveAuto(prefs, ResumePoint(listOf(Song("future", "Future")), 0, 10L, false))
            assertNull(DesktopResume.take(prefs, nowMs = Platform.nowMs() - 60_000L), "future record is rejected")
            assertNull(prefs.get("resume.record.v1"), "future record is cleared")

            prefs.put("resume.record.v1", "not-json")
            assertNull(DesktopResume.take(prefs), "corrupt v1 JSON is dropped")
            assertNull(prefs.get("resume.record.v1"))

            val unknownVersion = testJson.encodeToString(
                TestResumeRecord.serializer(),
                TestResumeRecord(2, "auto", Platform.nowMs(), ResumePoint(listOf(Song("x", "X")), 0, 10L, false)),
            )
            prefs.put("resume.record.v1", unknownVersion)
            assertNull(DesktopResume.take(prefs), "unknown v is rejected")
            assertNull(prefs.get("resume.record.v1"))

            seedLegacy(
                prefs,
                queueJson = "not-json",
                at = Platform.nowMs(),
                kind = "auto",
                index = 0,
                position = 10L,
            )
            assertNull(DesktopResume.take(prefs), "corrupt legacy JSON is dropped")
            for (key in LEGACY_KEYS) assertNull(prefs.get(key), "corrupt legacy keys are cleared")
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun emptyQueueIsNeverSaved() {
        val dir = tempDir()
        try {
            val file = dir.resolve("prefs.json")
            val prefs = FilePrefs(file)
            DesktopResume.saveAuto(prefs, ResumePoint(emptyList(), 0, 1000L, false))
            DesktopResume.save(prefs, ResumePoint(emptyList(), 0, 1000L, true), kind = "update")
            DesktopResume.saveAutoPosition(prefs, 500L)
            assertNull(prefs.get("resume.record.v1"), "empty queue must not create a v1 record")
            for (key in LEGACY_KEYS) assertNull(prefs.get(key), "empty queue must not create legacy key $key")
            assertFalse(Files.exists(file), "empty save is a complete no-op")
            assertNull(DesktopResume.take(prefs))
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun legacyResumeMigratesWithoutRevivingStaleKeys() {
        val dir = tempDir()
        try {
            val queue = listOf(Song("a", "A", durationMs = 1_000), Song("b", "B", durationMs = 2_000))
            val queueJson = legacyQueueJson(queue)

            // Valid legacy auto record migrates in one batch on a non-destructive position update, clamping and pausing.
            val file = dir.resolve("migrate.json")
            val prefs = FilePrefs(file)
            val now = Platform.nowMs()
            seedLegacy(prefs, queueJson, at = now - 5_000L, kind = "auto", index = 99, position = -7L)
            DesktopResume.saveAutoPosition(prefs, -123L)
            val raw = assertNotNull(prefs.get("resume.record.v1"), "legacy save must migrate to v1")
            val rec = decodeRecord(raw)
            assertEquals(1, rec.v)
            assertEquals("auto", rec.kind)
            assertTrue(rec.at >= now, "position-only update refreshes timestamp")
            assertEquals(listOf("a", "b"), rec.point.queue.map { it.videoId })
            assertEquals(1, rec.point.index, "legacy index is clamped to the queue")
            assertEquals(0L, rec.point.positionMs, "position is clamped to zero")
            assertFalse(rec.point.playing, "auto record is always paused")
            for (key in LEGACY_KEYS) assertNull(prefs.get(key), "migration removes legacy key $key")
            val fresh = FilePrefs(file)
            assertEquals(raw, fresh.get("resume.record.v1"), "migrated record persisted")
            for (key in LEGACY_KEYS) assertNull(fresh.get(key), "fresh FilePrefs has no legacy key $key")

            // Corrupt v1 wins over valid legacy keys: legacy is never revived and is cleaned up.
            val corruptFile = dir.resolve("corrupt.json")
            val corruptPrefs = FilePrefs(corruptFile)
            seedLegacy(corruptPrefs, queueJson, at = Platform.nowMs(), kind = "auto", index = 0, position = 10L)
            corruptPrefs.put("resume.record.v1", "{broken")
            assertNull(DesktopResume.take(corruptPrefs), "corrupt v1 must not fall back to valid legacy")
            assertNull(corruptPrefs.get("resume.record.v1"))
            for (key in LEGACY_KEYS) assertNull(corruptPrefs.get(key), "stale legacy key $key cleared")

            seedLegacy(corruptPrefs, queueJson, at = Platform.nowMs(), kind = "auto", index = 0, position = 10L)
            corruptPrefs.put("resume.record.v1", "{broken")
            DesktopResume.saveAutoPosition(corruptPrefs, 5_000L)
            assertNull(corruptPrefs.get("resume.record.v1"), "position update must not revive legacy behind corrupt v1")
            for (key in LEGACY_KEYS) assertNull(corruptPrefs.get(key))

            // Stale and future legacy records are rejected and removed, never migrated with a fresh timestamp.
            val stalePrefs = FilePrefs(dir.resolve("stale-legacy.json"))
            seedLegacy(
                stalePrefs, queueJson, at = Platform.nowMs() - DesktopResume.MAX_AGE_MS - 1L,
                kind = "auto", index = 0, position = 10L,
            )
            DesktopResume.saveAutoPosition(stalePrefs, 1_000L)
            assertNull(stalePrefs.get("resume.record.v1"), "stale legacy must not be migrated")
            for (key in LEGACY_KEYS) assertNull(stalePrefs.get(key), "stale legacy keys removed")

            val futurePrefs = FilePrefs(dir.resolve("future-legacy.json"))
            seedLegacy(futurePrefs, queueJson, at = Platform.nowMs() + 60_000L, kind = "auto", index = 0, position = 10L)
            assertNull(DesktopResume.take(futurePrefs), "future legacy is rejected")
            for (key in LEGACY_KEYS) assertNull(futurePrefs.get(key), "future legacy keys removed")

            // Position-only update replaces the full auto record and never another kind.
            val posPrefs = FilePrefs(dir.resolve("position.json"))
            val autoQueue = listOf(Song("x", "X", durationMs = 1_000), Song("y", "Y", durationMs = 2_000))
            DesktopResume.saveAuto(posPrefs, ResumePoint(autoQueue, index = 1, positionMs = 100L, playing = true))
            DesktopResume.saveAutoPosition(posPrefs, 7_500L)
            val auto = decodeRecord(assertNotNull(posPrefs.get("resume.record.v1")))
            assertEquals("auto", auto.kind)
            assertEquals(listOf("x", "y"), auto.point.queue.map { it.videoId })
            assertEquals(1, auto.point.index)
            assertEquals(7_500L, auto.point.positionMs)
            assertFalse(auto.point.playing)

            DesktopResume.save(
                posPrefs,
                ResumePoint(autoQueue, index = 0, positionMs = 1_000L, playing = true),
                kind = "update",
            )
            val updateRaw = assertNotNull(posPrefs.get("resume.record.v1"))
            DesktopResume.saveAutoPosition(posPrefs, 99_000L)
            assertEquals(updateRaw, posPrefs.get("resume.record.v1"), "position-only update must not touch another kind")

            val legacyUpdatePrefs = FilePrefs(dir.resolve("legacy-update.json"))
            seedLegacy(legacyUpdatePrefs, queueJson, at = Platform.nowMs(), kind = "update", index = 0, position = 10L)
            val before = legacyUpdatePrefs.snapshot()
            DesktopResume.saveAutoPosition(legacyUpdatePrefs, 55_000L)
            assertEquals(before, legacyUpdatePrefs.snapshot(), "legacy non-auto record is untouched")
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun concurrentPositionAndQueueSaveAlwaysDecodeOneRecord() {
        val dir = tempDir()
        try {
            val file = dir.resolve("prefs.json")
            val prefs = FilePrefs(file)
            val queueA = listOf(Song("a1", "A1", durationMs = 90_000))
            val queueB = listOf(
                Song("b1", "B1", durationMs = 90_000),
                Song("b2", "B2", durationMs = 90_000),
                Song("b3", "B3", durationMs = 90_000),
            )
            DesktopResume.saveAuto(prefs, ResumePoint(queueA, 0, 1_000L, false))
            val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
            repeat(40) { iteration ->
                val barrier = CyclicBarrier(2)
                val position = 3_333L + iteration
                val t1 = thread(name = "resume-save-$iteration") {
                    try {
                        barrier.await(5, TimeUnit.SECONDS)
                        DesktopResume.saveAuto(prefs, ResumePoint(queueB, 2, 777L, true))
                    } catch (t: Throwable) {
                        failures.add(t)
                    }
                }
                val t2 = thread(name = "resume-position-$iteration") {
                    try {
                        barrier.await(5, TimeUnit.SECONDS)
                        DesktopResume.saveAutoPosition(prefs, position)
                    } catch (t: Throwable) {
                        failures.add(t)
                    }
                }
                t1.join(5_000)
                t2.join(5_000)
                assertTrue(failures.isEmpty(), "concurrent save failed: $failures")
                val fresh = FilePrefs(file)
                val raw = assertNotNull(fresh.get("resume.record.v1"), "record missing after iteration $iteration")
                val rec = decodeRecord(raw)
                assertEquals(1, rec.v)
                assertEquals("auto", rec.kind)
                assertEquals(
                    listOf("b1", "b2", "b3"),
                    rec.point.queue.map { it.videoId },
                    "final record must be the whole new queue (no mixed fields)",
                )
                assertEquals(2, rec.point.index, "index must belong to the new queue")
                assertTrue(
                    rec.point.positionMs == 777L || rec.point.positionMs == position,
                    "position must be one complete save, was ${rec.point.positionMs}",
                )
                assertFalse(rec.point.playing)
                for (key in LEGACY_KEYS) assertNull(fresh.get(key), "no legacy key may appear")
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun successfulParkCannotConsumeNewerSave() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val file = dir.resolve("prefs.json")
            val prefs = FilePrefs(file)
            val oldPoint = ResumePoint(listOf(Song("old1", "Old", durationMs = 100_000)), 0, 42_000L, playing = false)
            DesktopResume.saveAuto(prefs, oldPoint)
            val engine = BlockingStatusEngine()
            val http = HttpClient()
            val player = Player(InnerTube(http, null, jsSolver = null), http, engine)
            try {
                assertTrue(awaitTrue { engine.entered.isCompleted }, "ticker should occupy the serial dispatcher")
                val readSignal = CompletableDeferred<Unit>()
                val wrapper = SignalingPrefs(prefs) { readSignal.complete(Unit) }
                val restore = async(Dispatchers.IO) {
                    DesktopResume.restorePending(wrapper, player, client = null, linkedAtStart = false)
                }
                assertTrue(awaitTrue { readSignal.isCompleted }, "restorePending should read the record")
                val newerPoint = ResumePoint(listOf(Song("new1", "New", durationMs = 100_000)), 0, 88_000L, false)
                DesktopResume.saveAuto(prefs, newerPoint)
                engine.release.complete(Unit)
                val restored = withTimeout(5_000) { restore.await() }
                assertTrue(restored, "park succeeded on the old point")
                assertEquals(listOf("old1"), player.ui.value.queue.map { it.videoId })
                assertEquals(42_000L, player.progress.value.positionMs)

                val fresh = FilePrefs(file)
                val rec = decodeRecord(assertNotNull(fresh.get("resume.record.v1"), "newer record must survive"))
                assertEquals(listOf("new1"), rec.point.queue.map { it.videoId })
                assertEquals(88_000L, rec.point.positionMs)
            } finally {
                engine.release.complete(Unit)
                player.shutdown()
                http.close()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    private class LinkedClientFixture(
        val http: HttpClient,
        val client: ConnectClient,
    ) : AutoCloseable {
        override fun close() {
            client.close()
            http.close()
        }
    }

    private fun linkedOfflineClient(brokerUrl: String, linked: Boolean): LinkedClientFixture {
        val http = HttpClient { install(WebSockets) }
        val secrets = InMemorySecretStore()
        if (linked) {
            secrets.put("""{"device_token":"tok-secret","account_id":"a1","device_id":"me"}""")
        }
        val client = ConnectClient(
            http = http,
            secrets = secrets,
            prefs = MapPrefs(),
            device = { DeviceInfo("pc", "windows", "model", "1.0") },
            urlProvider = { brokerUrl },
            userAgent = "xMusic/test",
        )
        return LinkedClientFixture(http, client)
    }

    @Test
    fun linkedOfflineFallbackParksPausedOnly() = runBlocking<Unit> {
        val dir = tempDir()
        DesktopTestBroker().use { broker ->
            try {
                val prefs = FilePrefs(dir.resolve("prefs.json"))
                val queue = listOf(
                    Song("a", "A", durationMs = 100_000),
                    Song("b", "B", durationMs = 200_000),
                )
                DesktopResume.saveAuto(prefs, ResumePoint(queue, index = 1, positionMs = 42_000L, playing = true))
                linkedOfflineClient(broker.url(), linked = true).use { fixture ->
                    val client = fixture.client
                    assertTrue(client.ui.value.linked)
                    assertFalse(client.ui.value.ready)
                    val engine = FakeEngine()
                    val http = HttpClient()
                    val player = Player(InnerTube(http, null, jsSolver = null), http, engine)
                    try {
                        assertTrue(DesktopResume.restorePending(prefs, player, client, linkedAtStart = true))
                        val ui = player.ui.value
                        assertEquals(queue.map { it.videoId }, ui.queue.map { it.videoId })
                        assertEquals(1, ui.index)
                        assertEquals("b", ui.current?.videoId)
                        assertEquals(42_000L, player.progress.value.positionMs)
                        assertEquals(200_000L, player.progress.value.durationMs)
                        assertFalse(ui.wantPlay)
                        assertFalse(ui.playing)
                        assertIs<Load.Idle>(ui.load)
                        assertEquals(0, engine.playCalls.get(), "fallback must never start audio")
                        assertEquals(0, engine.createTrackCalls.get(), "park must not load a stream")
                        assertEquals(0, broker.connections.get(), "offline fallback must not reach the broker")
                        assertEquals(0, broker.prefsPutCount.get())
                        assertEquals(0, broker.prefsGetCount.get())
                        assertEquals(0, broker.analyticsBatches.get())
                        assertNull(prefs.get("resume.record.v1"), "successful park consumes the record")
                        assertNull(DesktopResume.take(prefs))
                    } finally {
                        player.shutdown()
                        http.close()
                    }
                }
            } finally {
                deleteRecursively(dir)
            }
        }
    }

    @Test
    fun readyEmptyWelcomeAndUnlinkSuppressFallback() = runBlocking<Unit> {
        val dir = tempDir()
        DesktopTestBroker().use { broker ->
            try {
                // 1) Linked offline start, then a ready welcome with an empty account queue before the serial check.
                val readyFile = dir.resolve("ready.json")
                val readyPrefs = FilePrefs(readyFile)
                DesktopResume.saveAuto(readyPrefs, ResumePoint(listOf(Song("p1", "Pending")), 0, 12_000L, true))
                val readyRaw = assertNotNull(readyPrefs.get("resume.record.v1"))
                linkedOfflineClient(broker.url(), linked = true).use { fixture ->
                    val engine = BlockingStatusEngine()
                    val http = HttpClient()
                    val player = Player(InnerTube(http, null, jsSolver = null), http, engine)
                    try {
                        assertTrue(awaitTrue { engine.entered.isCompleted }, "ticker should occupy the serial dispatcher")
                        val readSignal = CompletableDeferred<Unit>()
                        val wrapper = SignalingPrefs(readyPrefs) { readSignal.complete(Unit) }
                        val restore = async(Dispatchers.IO) {
                            DesktopResume.restorePending(wrapper, player, fixture.client, linkedAtStart = true)
                        }
                        assertTrue(awaitTrue { readSignal.isCompleted }, "restorePending should read the record")
                        fixture.client.start()
                        assertTrue(
                            awaitTrue { fixture.client.ui.value.ready && fixture.client.ui.value.linked },
                            "loopback broker should deliver a ready welcome",
                        )
                        assertTrue(fixture.client.ui.value.devices.isEmpty())
                        assertTrue(fixture.client.queue.value.items.isEmpty())
                        engine.release.complete(Unit)
                        assertFalse(withTimeout(5_000) { restore.await() }, "ready empty welcome must suppress fallback")
                        assertNull(player.ui.value.current)
                        assertTrue(player.ui.value.queue.isEmpty())
                        assertFalse(player.ui.value.wantPlay)
                        assertEquals(0, engine.playCalls.get())
                        assertEquals(0, engine.createTrackCalls.get())
                        assertEquals(readyRaw, readyPrefs.get("resume.record.v1"), "failed guard leaves saved point unchanged")
                        assertEquals(readyRaw, FilePrefs(readyFile).get("resume.record.v1"))
                        assertNull(broker.lastPutBucket)
                        assertEquals(0, broker.prefsPutCount.get())
                    } finally {
                        engine.release.complete(Unit)
                        player.shutdown()
                        http.close()
                    }
                }

                // 2) Linked offline start, then explicit unlink before the serial check.
                val unlinkFile = dir.resolve("unlink.json")
                val unlinkPrefs = FilePrefs(unlinkFile)
                DesktopResume.saveAuto(unlinkPrefs, ResumePoint(listOf(Song("p2", "Pending2")), 0, 13_000L, true))
                val unlinkRaw = assertNotNull(unlinkPrefs.get("resume.record.v1"))
                linkedOfflineClient(broker.url(), linked = true).use { fixture ->
                    val engine = BlockingStatusEngine()
                    val http = HttpClient()
                    val player = Player(InnerTube(http, null, jsSolver = null), http, engine)
                    try {
                        assertTrue(awaitTrue { engine.entered.isCompleted }, "ticker should occupy the serial dispatcher")
                        val readSignal = CompletableDeferred<Unit>()
                        val wrapper = SignalingPrefs(unlinkPrefs) { readSignal.complete(Unit) }
                        val restore = async(Dispatchers.IO) {
                            DesktopResume.restorePending(wrapper, player, fixture.client, linkedAtStart = true)
                        }
                        assertTrue(awaitTrue { readSignal.isCompleted }, "restorePending should read the record")
                        fixture.client.signOut()
                        assertTrue(awaitTrue { !fixture.client.ui.value.linked }, "sign-out unlinks the client")
                        engine.release.complete(Unit)
                        assertFalse(withTimeout(5_000) { restore.await() }, "unlink must suppress the linked fallback")
                        assertNull(player.ui.value.current)
                        assertTrue(player.ui.value.queue.isEmpty())
                        assertEquals(0, engine.playCalls.get())
                        assertEquals(unlinkRaw, unlinkPrefs.get("resume.record.v1"), "failed guard leaves saved point unchanged")
                    } finally {
                        engine.release.complete(Unit)
                        player.shutdown()
                        http.close()
                    }
                }

                // 3) Initially unlinked start, then pairing/link before the serial check: immediate restore refused.
                val pairFile = dir.resolve("pair.json")
                val pairPrefs = FilePrefs(pairFile)
                DesktopResume.saveAuto(pairPrefs, ResumePoint(listOf(Song("p3", "Pending3")), 0, 14_000L, true))
                val pairRaw = assertNotNull(pairPrefs.get("resume.record.v1"))
                linkedOfflineClient(broker.url(), linked = false).use { fixture ->
                    val engine = BlockingStatusEngine()
                    val http = HttpClient()
                    val player = Player(InnerTube(http, null, jsSolver = null), http, engine)
                    try {
                        assertTrue(awaitTrue { engine.entered.isCompleted }, "ticker should occupy the serial dispatcher")
                        val readSignal = CompletableDeferred<Unit>()
                        val wrapper = SignalingPrefs(pairPrefs) { readSignal.complete(Unit) }
                        val restore = async(Dispatchers.IO) {
                            DesktopResume.restorePending(wrapper, player, fixture.client, linkedAtStart = false)
                        }
                        assertTrue(awaitTrue { readSignal.isCompleted }, "restorePending should read the record")
                        assertTrue(fixture.client.pair("123456").isSuccess)
                        assertTrue(
                            awaitTrue { fixture.client.ui.value.linked && fixture.client.ui.value.ready },
                            "pairing links the client before the serial check",
                        )
                        engine.release.complete(Unit)
                        assertFalse(
                            withTimeout(5_000) { restore.await() },
                            "initially unlinked restore must be refused after the account linked",
                        )
                        assertNull(player.ui.value.current)
                        assertTrue(player.ui.value.queue.isEmpty())
                        assertEquals(0, engine.playCalls.get())
                        assertEquals(pairRaw, pairPrefs.get("resume.record.v1"))
                    } finally {
                        engine.release.complete(Unit)
                        player.shutdown()
                        http.close()
                    }
                }
            } finally {
                deleteRecursively(dir)
            }
        }
    }

    @Test
    fun openingOrSelectionWinsAgainstPendingPark() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            // 1) A user selection parked before the pending park reaches the serial dispatcher wins.
            val selectionPrefs = FilePrefs(dir.resolve("selection-prefs.json"))
            val pendingQueue = listOf(Song("p1", "Pending", durationMs = 90_000))
            DesktopResume.saveAuto(selectionPrefs, ResumePoint(pendingQueue, 0, 11_000L, playing = true))
            val selectionPendingRaw = assertNotNull(selectionPrefs.get("resume.record.v1"))
            val selectedQueue = listOf(
                Song("s1", "Sel1", durationMs = 100_000),
                Song("s2", "Sel2", durationMs = 200_000),
            )
            val selectionEngine = BlockingStatusEngine()
            val selectionHttp = HttpClient()
            val selectionPlayer = Player(
                InnerTube(selectionHttp, null, jsSolver = null), selectionHttp, selectionEngine,
            )
            try {
                assertTrue(awaitTrue { selectionEngine.entered.isCompleted }, "ticker should occupy the serial dispatcher")
                selectionPlayer.restore(ResumePoint(selectedQueue, 1, 5_000L, playing = false))
                val signal = CompletableDeferred<Unit>()
                val wrapper = SignalingPrefs(selectionPrefs) { signal.complete(Unit) }
                val restore = async(Dispatchers.IO) {
                    DesktopResume.restorePending(wrapper, selectionPlayer, client = null, linkedAtStart = false)
                }
                assertTrue(awaitTrue { signal.isCompleted }, "pending park should read the record")
                selectionEngine.release.complete(Unit)
                assertFalse(withTimeout(5_000) { restore.await() }, "selection must win against a pending park")
                assertEquals(selectedQueue.map { it.videoId }, selectionPlayer.ui.value.queue.map { it.videoId })
                assertEquals(1, selectionPlayer.ui.value.index)
                assertEquals("s2", selectionPlayer.ui.value.current?.videoId)
                assertEquals(5_000L, selectionPlayer.progress.value.positionMs)
                assertFalse(selectionPlayer.ui.value.wantPlay)
                assertEquals(0, selectionEngine.playCalls.get())
                assertEquals(0, selectionEngine.createTrackCalls.get())
                assertEquals(
                    selectionPendingRaw,
                    selectionPrefs.get("resume.record.v1"),
                    "failed guard leaves the saved point unchanged",
                )
            } finally {
                selectionEngine.release.complete(Unit)
                selectionPlayer.shutdown()
                selectionHttp.close()
            }

            // 2) A competing open (selection playing) wins and is never cancelled by the pending park.
            val openPrefs = FilePrefs(dir.resolve("open-prefs.json"))
            DesktopResume.saveAuto(openPrefs, ResumePoint(pendingQueue, 0, 15_000L, playing = true))
            val openPendingRaw = assertNotNull(openPrefs.get("resume.record.v1"))
            val openQueue = listOf(
                Song("o1", "Open1", durationMs = 100_000),
                Song("o2", "Open2", durationMs = 200_000),
            )
            val openEngine = BlockingStatusEngine()
            val openHttp = HttpClient()
            val openPlayer = Player(InnerTube(openHttp, null, jsSolver = null), openHttp, openEngine)
            try {
                openPlayer.downloads = FakeDownloads()
                assertTrue(awaitTrue { openEngine.entered.isCompleted }, "ticker should occupy the serial dispatcher")
                openPlayer.restore(ResumePoint(openQueue, 0, 0L, playing = true))
                val signal = CompletableDeferred<Unit>()
                val wrapper = SignalingPrefs(openPrefs) { signal.complete(Unit) }
                val restore = async(Dispatchers.IO) {
                    DesktopResume.restorePending(wrapper, openPlayer, client = null, linkedAtStart = false)
                }
                assertTrue(awaitTrue { signal.isCompleted }, "pending park should read the record")
                openEngine.release.complete(Unit)
                assertFalse(withTimeout(5_000) { restore.await() }, "opening selection must win against a pending park")
                // createTrackCalls increments before the open completes; wait for its terminal outcome so the
                // Resolving -> Error transition cannot race this assertion under load.
                assertTrue(
                    awaitTrue(5_000) { openEngine.createTrackCalls.get() >= 1 && openPlayer.ui.value.load is Load.Error },
                    "competing open must proceed and reach its error state",
                )
                assertEquals(openQueue.map { it.videoId }, openPlayer.ui.value.queue.map { it.videoId })
                assertEquals(0, openPlayer.ui.value.index)
                assertEquals("o1", openPlayer.ui.value.current?.videoId)
                assertTrue(openPlayer.ui.value.wantPlay)
                assertIs<Load.Error>(openPlayer.ui.value.load)
                assertEquals(0, openEngine.playCalls.get(), "failed open must not play")
                assertEquals(
                    openPendingRaw,
                    openPrefs.get("resume.record.v1"),
                    "failed guard leaves the saved point unchanged",
                )
            } finally {
                openEngine.release.complete(Unit)
                openPlayer.shutdown()
                openHttp.close()
            }
        } finally {
            deleteRecursively(dir)
        }
    }
}
