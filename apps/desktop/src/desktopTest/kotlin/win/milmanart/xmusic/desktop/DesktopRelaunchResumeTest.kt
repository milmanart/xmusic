package win.milmanart.xmusic.desktop

import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.innertube.AudioTier
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.StreamInfo
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.ResumePoint
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
private data class RawResumeTestRecord(
    val v: Int,
    val kind: String,
    val at: Long,
    val point: ResumePoint,
)

private val rawResumeJson = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

class DesktopRelaunchResumeTest {
    private class FakeEngine : AudioEngine {
        val playCalls = AtomicInteger()
        override val version = "fake-resume-engine"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no tracks")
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

    private class PlayerFixture(val http: HttpClient, val engine: FakeEngine, val player: Player) : AutoCloseable {
        override fun close() {
            runCatching { runBlocking { player.shutdown() } }
            runCatching { http.close() }
        }
    }

    private fun setField(target: Any, name: String, value: Any?) {
        var cls: Class<*>? = target::class.java
        while (cls != null) {
            try {
                val field = cls.getDeclaredField(name)
                field.isAccessible = true
                field.set(target, value)
                return
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        error("field $name not found on ${target::class.java.name}")
    }

    private fun newPlayer(): PlayerFixture {
        val http = HttpClient()
        val engine = FakeEngine()
        val player = Player(InnerTube(http, null, jsSolver = null), http, engine)
        val resolver: suspend (String, Quality, AudioTier) -> StreamInfo = { _, _, _ ->
            CompletableDeferred<StreamInfo>().await()
        }
        setField(player, "streamResolver", resolver)
        return PlayerFixture(http, engine, player)
    }

    private suspend fun awaitTrue(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            delay(15)
        }
        return condition()
    }

    private suspend fun loadPlayingQueue(fixture: PlayerFixture, prefs: UpdateMapPrefs): List<Song> {
        val queue = listOf(
            Song("a", "A", durationMs = 120_000),
            Song("b", "B", durationMs = 180_000),
        )
        fixture.player.restore(ResumePoint(queue, 1, 4_000L, playing = true))
        assertTrue(
            awaitTrue {
                val ui = fixture.player.ui.value
                ui.current?.videoId == "b" && ui.wantPlay
            },
            "player should hold the playing queue while the stream open is suspended",
        )
        return queue
    }

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-relaunch-resume-test-")

    private fun deleteTree(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private fun rawRecord(kind: String, at: Long, point: ResumePoint): String =
        rawResumeJson.encodeToString(RawResumeTestRecord.serializer(), RawResumeTestRecord(1, kind, at, point))

    @Test
    fun explicitRecordsUse600sTtlRewindOneSecondAndPreservePlayingWhileAutoStaysPausedAnd24h() {
        val prefs = UpdateMapPrefs()
        val queue = listOf(Song("a", "A", durationMs = 120_000), Song("b", "B", durationMs = 180_000))
        val now = Platform.nowMs()

        DesktopResume.save(prefs, ResumePoint(queue, 1, 4_000L, playing = true, context = "downloads"), DesktopResume.KIND_UPDATE)
        val taken = assertNotNull(DesktopResume.take(prefs, nowMs = Platform.nowMs()))
        assertEquals(3_000L, taken.first.positionMs, "explicit records rewind by 1000 ms")
        assertEquals(1, taken.first.index)
        assertEquals("downloads", taken.first.context)
        assertTrue(taken.first.playing, "explicit records preserve the playing flag")
        assertNull(prefs.get("resume.record.v1"))

        // Rewind clamps at zero.
        DesktopResume.save(prefs, ResumePoint(queue, 0, 500L, playing = true), DesktopResume.KIND_RESTART)
        assertEquals(0L, assertNotNull(DesktopResume.take(prefs, nowMs = Platform.nowMs())).first.positionMs)

        // Explicit TTL is 600 s (age < 600 000 ms valid; exact boundary and older are dropped).
        val point = ResumePoint(queue, 1, 5_000L, playing = true)
        prefs.put("resume.record.v1", rawRecord("update", now - DesktopResume.EXPLICIT_MAX_AGE_MS + 1L, point))
        val fresh = assertNotNull(DesktopResume.take(prefs, nowMs = now), "record under 600 s is valid")
        assertEquals(4_000L, fresh.first.positionMs)
        assertTrue(fresh.first.playing)
        prefs.put("resume.record.v1", rawRecord("restart", now - DesktopResume.EXPLICIT_MAX_AGE_MS, point))
        assertNull(DesktopResume.take(prefs, nowMs = now), "600 s boundary is expired")
        prefs.put("resume.record.v1", rawRecord("restart", now - DesktopResume.EXPLICIT_MAX_AGE_MS - 1L, point))
        assertNull(DesktopResume.take(prefs, nowMs = now), "explicit record older than 600 s is dropped")
        assertNull(prefs.get("resume.record.v1"))

        // Auto records still use the 24 h TTL, never rewind and always restore paused.
        DesktopResume.saveAuto(prefs, ResumePoint(queue, 1, 4_000L, playing = true))
        val auto = assertNotNull(DesktopResume.take(prefs, nowMs = Platform.nowMs()))
        assertEquals(4_000L, auto.first.positionMs)
        assertFalse(auto.first.playing)
        prefs.put("resume.record.v1", rawRecord("auto", now - 601_000L, point))
        val freshAuto = assertNotNull(DesktopResume.take(prefs, nowMs = now))
        assertEquals(5_000L, freshAuto.first.positionMs, "auto records are not rewound")
        assertFalse(freshAuto.first.playing)
        prefs.put("resume.record.v1", rawRecord("auto", now - DesktopResume.MAX_AGE_MS, point))
        assertNotNull(DesktopResume.take(prefs, nowMs = now), "auto 24 h boundary kept")
        prefs.put("resume.record.v1", rawRecord("auto", now - DesktopResume.MAX_AGE_MS - 1L, point))
        assertNull(DesktopResume.take(prefs, nowMs = now), "auto older than 24 h is dropped")

        // Legacy six-key auto migration stays paused with 24 h TTL.
        val legacyPrefs = UpdateMapPrefs()
        val queueJson = rawResumeJson.encodeToString(kotlinx.serialization.builtins.ListSerializer(Song.serializer()), queue)
        legacyPrefs.put("resume.queue", queueJson)
        legacyPrefs.put("resume.index", "1")
        legacyPrefs.put("resume.position", "9000")
        legacyPrefs.put("resume.playing", "1")
        legacyPrefs.put("resume.at", (now - 601_000L).toString())
        legacyPrefs.put("resume.kind", "auto")
        val legacy = assertNotNull(DesktopResume.take(legacyPrefs, nowMs = now))
        assertEquals(9_000L, legacy.first.positionMs)
        assertFalse(legacy.first.playing)
    }

    @Test
    fun restorePendingAutoStaysPausedWhileFreshExplicitPlayingStartsAndExpiredIsDropped() = runBlocking<Unit> {
        val queue = listOf(Song("a", "A", durationMs = 120_000), Song("b", "B", durationMs = 180_000))

        // Auto: always parked paused even if the stored point asked to play.
        newPlayer().use { fixture ->
            val prefs = UpdateMapPrefs()
            DesktopResume.saveAuto(prefs, ResumePoint(queue, 1, 4_000L, playing = true))
            assertTrue(DesktopResume.restorePending(prefs, fixture.player, null, false))
            assertEquals(listOf("a", "b"), fixture.player.ui.value.queue.map { it.videoId })
            assertEquals(1, fixture.player.ui.value.index)
            assertEquals(4_000L, fixture.player.progress.value.positionMs)
            assertFalse(fixture.player.ui.value.wantPlay)
            assertFalse(fixture.player.ui.value.playing)
            assertEquals(0, fixture.engine.playCalls.get())
            assertNull(prefs.get("resume.record.v1"), "record consumed only after successful park")
        }

        // Explicit with playing=false: parked paused.
        newPlayer().use { fixture ->
            val prefs = UpdateMapPrefs()
            DesktopResume.save(prefs, ResumePoint(queue, 0, 4_000L, playing = false), DesktopResume.KIND_RESTART)
            assertTrue(DesktopResume.restorePending(prefs, fixture.player, null, false))
            assertEquals(3_000L, fixture.player.progress.value.positionMs)
            assertFalse(fixture.player.ui.value.wantPlay)
            assertEquals(0, fixture.engine.playCalls.get())
            assertNull(prefs.get("resume.record.v1"))
        }

        // Explicit update with playing=true and fresh age: parked at rewound position and playback starts.
        newPlayer().use { fixture ->
            val prefs = UpdateMapPrefs()
            DesktopResume.save(
                prefs,
                ResumePoint(queue, 1, 4_000L, playing = true, context = "radio"),
                DesktopResume.KIND_UPDATE,
            )
            assertTrue(DesktopResume.restorePending(prefs, fixture.player, null, false))
            assertTrue(awaitTrue { fixture.player.ui.value.wantPlay }, "explicit playing restore must start playback")
            assertEquals("b", fixture.player.ui.value.current?.videoId)
            assertEquals("radio", fixture.player.ui.value.queueContext)
            assertEquals(3_000L, fixture.player.progress.value.positionMs)
            assertNull(prefs.get("resume.record.v1"), "record consumed only after successful park")
        }

        // Explicit record older than 600 s is dropped and never parked/played.
        newPlayer().use { fixture ->
            val prefs = UpdateMapPrefs()
            val now = Platform.nowMs()
            prefs.put(
                "resume.record.v1",
                rawRecord("update", now - DesktopResume.EXPLICIT_MAX_AGE_MS - 1L, ResumePoint(queue, 0, 4_000L, true)),
            )
            assertFalse(DesktopResume.restorePending(prefs, fixture.player, null, false, nowMs = now))
            assertNull(fixture.player.ui.value.current)
            assertFalse(fixture.player.ui.value.wantPlay)
            assertNull(prefs.get("resume.record.v1"), "expired record is removed")
        }

        // A failed park (player already has a selection) leaves the explicit record untouched.
        newPlayer().use { fixture ->
            val prefs = UpdateMapPrefs()
            fixture.player.restore(ResumePoint(listOf(Song("other", "Other", durationMs = 60_000)), 0, 1_000L, false))
            assertTrue(awaitTrue { fixture.player.ui.value.current?.videoId == "other" })
            DesktopResume.save(prefs, ResumePoint(queue, 1, 4_000L, true), DesktopResume.KIND_UPDATE)
            val raw = assertNotNull(prefs.get("resume.record.v1"))
            assertFalse(DesktopResume.restorePending(prefs, fixture.player, null, false))
            assertEquals(raw, prefs.get("resume.record.v1"), "failed park must not consume the record")
            assertEquals("other", fixture.player.ui.value.current?.videoId)
        }
    }

    @Test
    fun captureForRelaunchHoldsAutoSavesThroughShutdownAndClearsOnFailure() = runBlocking<Unit> {
        newPlayer().use { fixture ->
            val prefs = UpdateMapPrefs()
            loadPlayingQueue(fixture, prefs)
            val saved = assertNotNull(
                DesktopResume.captureForRelaunch(prefs, fixture.player, DesktopResume.KIND_UPDATE),
            )
            assertTrue(saved.playing)
            assertEquals(4_000L, saved.positionMs)
            val rawBefore = assertNotNull(prefs.get("resume.record.v1"))
            val decoded = rawResumeJson.decodeFromString(RawResumeTestRecord.serializer(), rawBefore)
            assertEquals("update", decoded.kind)
            assertTrue(decoded.point.playing)
            assertEquals(4_000L, decoded.point.positionMs)

            // Graph shutdown's final serial auto-save must not overwrite the explicit relaunch intent.
            DesktopResume.saveCurrentSerial(prefs, fixture.player)
            assertEquals(rawBefore, prefs.get("resume.record.v1"))
            DesktopResume.saveAuto(prefs, ResumePoint(listOf(Song("x", "X")), 0, 100L, false))
            assertEquals(rawBefore, prefs.get("resume.record.v1"))
            DesktopResume.saveAutoPosition(prefs, 9_999L)
            assertEquals(rawBefore, prefs.get("resume.record.v1"))

            val taken = assertNotNull(DesktopResume.take(prefs, nowMs = Platform.nowMs()))
            assertEquals(3_000L, taken.first.positionMs)
            assertTrue(taken.first.playing)
            // Hold released after consumption: normal auto-save works again.
            DesktopResume.saveAuto(prefs, ResumePoint(listOf(Song("x", "X")), 0, 100L, false))
            assertNotNull(prefs.get("resume.record.v1"))

            DesktopResume.captureForRelaunch(prefs, fixture.player, DesktopResume.KIND_RESTART)
            DesktopResume.clearExplicit(prefs)
            assertNull(prefs.get("resume.record.v1"), "failed relaunch clears the explicit resume record")
            DesktopResume.saveAuto(prefs, ResumePoint(listOf(Song("y", "Y")), 0, 200L, false))
            assertNotNull(prefs.get("resume.record.v1"), "clearing releases the auto-save hold")
        }
    }

    @Test
    fun desktopRelaunchRestartSavesRestartResumeRunsCommandAndShutsDownInOrder() = runBlocking<Unit> {
        val dir = tempDir()
        newPlayer().use { fixture ->
            try {
                val root = TestZips.createInstalledRoot(dir, version = "0.5.0-unified")
                val prefs = UpdateMapPrefs()
                loadPlayingQueue(fixture, prefs)
                val events = CopyOnWriteArrayList<String>()
                val commands = CopyOnWriteArrayList<RelaunchCommand>()
                val relaunch = DesktopRelaunch(
                    prefs = prefs,
                    player = fixture.player,
                    installRoot = root,
                    runningVersion = "0.5.0-unified",
                    processLauncher = RelaunchProcessLauncher { command ->
                        commands.add(command)
                        events.add("launch")
                        true
                    },
                )
                val ok = relaunch.restart(
                    shutdown = {
                        // Simulate graph cleanup's final auto-save racing the explicit restart record.
                        DesktopResume.saveCurrentSerial(prefs, fixture.player)
                        events.add("shutdown")
                        true
                    },
                    releaseLock = { events.add("releaseLock") },
                    exitApp = { events.add("exit") },
                )
                assertTrue(ok)
                assertEquals(listOf("launch", "shutdown", "releaseLock", "exit"), events.toList())
                val command = commands.single()
                assertEquals(root.resolve("xMusic.exe").toAbsolutePath().normalize(), command.executable)
                assertEquals(listOf("--after-update"), command.arguments)
                assertEquals(root.toAbsolutePath().normalize(), command.workingDirectory)

                val raw = assertNotNull(prefs.get("resume.record.v1"))
                val record = rawResumeJson.decodeFromString(RawResumeTestRecord.serializer(), raw)
                assertEquals("restart", record.kind)
                assertTrue(record.point.playing, "restart preserves the actual playing state")
                assertEquals(4_000L, record.point.positionMs)
                val taken = assertNotNull(DesktopResume.take(prefs, nowMs = Platform.nowMs()))
                assertEquals(3_000L, taken.first.positionMs)
                assertTrue(taken.first.playing)
            } finally {
                deleteTree(dir)
            }
        }
    }

    @Test
    fun desktopRelaunchLaunchFailureClearsResumeAndSkipsShutdownAndExit() = runBlocking<Unit> {
        val dir = tempDir()
        newPlayer().use { fixture ->
            try {
                val prefs = UpdateMapPrefs()
                loadPlayingQueue(fixture, prefs)
                val events = CopyOnWriteArrayList<String>()
                val relaunch = DesktopRelaunch(
                    prefs = prefs,
                    player = fixture.player,
                    installRoot = dir,
                    processLauncher = RelaunchProcessLauncher {
                        events.add("launch-fail")
                        false
                    },
                )
                val ok = relaunch.restart(
                    shutdown = {
                        events.add("shutdown")
                        true
                    },
                    releaseLock = { events.add("releaseLock") },
                    exitApp = { events.add("exit") },
                )
                assertFalse(ok)
                assertEquals(listOf("launch-fail"), events.toList())
                assertNull(prefs.get("resume.record.v1"))
                assertEquals("b", fixture.player.ui.value.current?.videoId)
            } finally {
                deleteTree(dir)
            }
        }
    }

    @Test
    fun desktopRelaunchUsesInjectedLauncherPathArgsAndProductionFallback() = runBlocking<Unit> {
        newPlayer().use { fixture ->
            val dir = tempDir()
            try {
                val root = TestZips.createInstalledRoot(dir, version = "0.5.0-unified")
                val prefs = UpdateMapPrefs()
                val commands = ArrayList<RelaunchCommand>()
                val relaunch = DesktopRelaunch(
                    prefs = prefs,
                    player = fixture.player,
                    installRoot = root,
                    processLauncher = RelaunchProcessLauncher { commands.add(it); true },
                )
                val installed = assertNotNull(relaunch.resolveCommand())
                assertEquals(root.resolve("xMusic.exe").toAbsolutePath().normalize(), installed.executable)
                assertEquals(listOf("--after-update"), installed.arguments)
                assertTrue(relaunch.launchAfterUpdate())
                assertEquals(1, commands.size)

                val customPath = dir.resolve("custom-launcher.exe")
                val injected = DesktopRelaunch(
                    prefs = prefs,
                    player = fixture.player,
                    launcherPath = customPath,
                    launcherArguments = listOf("--after-update", "--extra"),
                    processLauncher = RelaunchProcessLauncher { commands.add(it); true },
                )
                val custom = assertNotNull(injected.resolveCommand())
                assertEquals(customPath.toAbsolutePath().normalize(), custom.executable)
                assertEquals(listOf("--after-update", "--extra"), custom.arguments)

                // Without an installed xMusic.exe, production resolution falls back to relaunching the current JVM.
                val fallback = DesktopRelaunch(
                    prefs = prefs,
                    player = fixture.player,
                    installRoot = dir.resolve("not-installed"),
                    processLauncher = RelaunchProcessLauncher { commands.add(it); true },
                )
                val fallbackCommand = assertNotNull(fallback.resolveCommand())
                assertTrue(fallbackCommand.executable.fileName.toString().let { it == "java" || it == "java.exe" || it == "javaw.exe" })
                assertTrue(fallbackCommand.arguments.contains("win.milmanart.xmusic.desktop.MainKt"))
                assertTrue(fallbackCommand.arguments.contains("--after-update"))

                assertTrue(DesktopRelaunch.parseAfterUpdate(arrayOf("--foo", "--after-update", "bar")))
                assertFalse(DesktopRelaunch.parseAfterUpdate(arrayOf("--foo", "bar")))
                assertFalse(DesktopRelaunch.parseAfterUpdate(emptyArray()))
            } finally {
                deleteTree(dir)
            }
        }
    }
}
