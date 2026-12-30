package win.milmanart.xmusic.desktop

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.audio.ADTS_LC
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.FLAC
import win.milmanart.xmusic.audio.MP3
import win.milmanart.xmusic.audio.MP4_LC
import win.milmanart.xmusic.audio.OGG_OPUS
import win.milmanart.xmusic.audio.OGG_VORBIS
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.audio.TrackInfo
import win.milmanart.xmusic.audio.WAV
import win.milmanart.xmusic.audio.WEBM_OPUS
import win.milmanart.xmusic.audio.createAudioEngine
import win.milmanart.xmusic.audio.probeDesktopDecoders
import win.milmanart.xmusic.innertube.AudioTier
import win.milmanart.xmusic.innertube.FileIdentity
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.StreamInfo
import win.milmanart.xmusic.player.FolderStatus
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.Player
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Comparator
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class DesktopOfflineEndToEndTest {
    private fun tempDir(prefix: String): Path = Files.createTempDirectory(prefix)

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        runCatching {
            Files.walk(dir).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
            }
        }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 15_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            delay(20)
        }
        return condition()
    }

    private fun partCount(profile: Path): Long {
        val dir = profile.resolve("downloads")
        if (!Files.isDirectory(dir)) return 0L
        return Files.list(dir).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".part") }.count()
        }
    }

    private fun xcoreDir(): File {
        val raw = System.getProperty("xmusic.xcore.dir")?.trim()?.takeIf { it.isNotEmpty() }
            ?: fail("xmusic.xcore.dir is not set: run with -PxcoreDir=native/xcore/build/windows-x64")
        return File(raw)
    }

    private fun requireFullRig(): Boolean {
        fun truthy(value: String?): Boolean {
            val v = value?.trim()
            return v == "1" || v.equals("true", ignoreCase = true)
        }
        return truthy(System.getProperty("xmusic.require.fullRig")) ||
            truthy(System.getProperty("xmusic.require.lc")) ||
            truthy(System.getenv("XMUSIC_REQUIRE_FULL_RIG")) ||
            truthy(System.getenv("XMUSIC_REQUIRE_LC"))
    }

    private fun generateFixtures(media: Path, work: Path): String {
        val exe = File(xcoreDir(), "xcore_tests.exe")
        assertTrue(exe.isFile, "xcore fixture writer is missing at ${exe.absolutePath}")
        val pb = ProcessBuilder(listOf(exe.absolutePath))
        pb.directory(work.toFile())
        pb.environment()["XMUSIC_TEST_MEDIA_DIR"] = media.toString()
        if (requireFullRig()) {
            pb.environment()["XMUSIC_REQUIRE_FULL_RIG"] = "1"
            pb.environment()["XMUSIC_REQUIRE_LC"] = "1"
        }
        pb.redirectErrorStream(true)
        val log = Files.createTempFile("xmusic-w3j-fixture-", ".log")
        pb.redirectOutput(log.toFile())
        val proc = pb.start()
        val done = proc.waitFor(180, TimeUnit.SECONDS)
        if (!done) {
            proc.destroyForcibly()
            Files.deleteIfExists(log)
            fail("fixture writer timed out")
        }
        val text = if (Files.exists(log)) String(Files.readAllBytes(log), Charsets.ISO_8859_1) else ""
        Files.deleteIfExists(log)
        assertEquals(0, proc.exitValue(), "fixture writer failed: $text")
        return text
    }

    private class FakeSecretStore : DesktopSecretStore {
        @Volatile var stored: String? = null
        override val isPersistent: Boolean = true
        override fun get(): String? = stored
        override fun put(json: String) { stored = json }
        override fun clear() { stored = null }
        override fun close() { stored = null }
    }

    private class FakeProtector : SecretProtector {
        override fun protect(plain: ByteArray, entropy: ByteArray, description: String): ByteArray {
            val key = MessageDigest.getInstance("SHA-256").digest(entropy)
            val out = ByteArray(5 + plain.size + 4)
            "FAKE1".toByteArray(Charsets.US_ASCII).copyInto(out)
            for (i in plain.indices) out[5 + i] = (plain[i].toInt() xor key[i % key.size].toInt()).toByte()
            val tag = plain.fold(0x1F123BB5) { acc, b -> (acc * 31) xor (b.toInt() and 0xFF) }
            for (i in 0 until 4) out[5 + plain.size + i] = (tag shr (8 * i)).toByte()
            return out
        }

        override fun unprotect(blob: ByteArray, entropy: ByteArray): ByteArray {
            if (blob.size < 9 || !blob.copyOfRange(0, 5).contentEquals("FAKE1".toByteArray(Charsets.US_ASCII))) {
                throw IllegalArgumentException("bad blob")
            }
            val key = MessageDigest.getInstance("SHA-256").digest(entropy)
            val size = blob.size - 9
            val body = blob.copyOfRange(5, 5 + size)
            for (i in body.indices) body[i] = (body[i].toInt() xor key[i % key.size].toInt()).toByte()
            val expected = body.fold(0x1F123BB5) { acc, b -> (acc * 31) xor (b.toInt() and 0xFF) }
            var actual = 0
            for (i in 0 until 4) actual = actual or ((blob[5 + size + i].toInt() and 0xFF) shl (8 * i))
            if (actual != expected) throw IllegalArgumentException("bad tag")
            return body
        }
    }

    private fun fieldOf(target: Any, name: String): Any? {
        var cls: Class<*>? = target::class.java
        while (cls != null) {
            try {
                val field = cls.getDeclaredField(name)
                field.isAccessible = true
                return field.get(target)
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        error("field $name not found on ${target::class.java.name}")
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

    /**
     * Real native xcore engine wrapper for output-device-independent playback tests. Track creation (sparse and
     * cached local), feeding, decoding, setTrack/setNext/seek/close all delegate to the real native engine; only the
     * output device state/cursor is simulated so CI does not require a physical speaker.
     */
    private class NativePlaybackSeam : AutoCloseable {
        private val native: AudioEngine = createAudioEngine()
        private val handleInterface: Class<*> = Class.forName("win.milmanart.xmusic.audio.XCoreEngineHandle")
        private val lock = Any()
        @Volatile var lastTrack: AudioTrack? = null
            private set
        @Volatile var lastStartSample: Long = -1L
            private set
        @Volatile private var state: PlayState = PlayState.STOPPED
        @Volatile private var trackId: Long = 0L
        private var baseCursor: Long = 0L
        private var baseNanos: Long = System.nanoTime()
        @Volatile private var closed = false
        val isClosed: Boolean get() = closed
        val seekSamples = AtomicReference<Long?>(null)
        val playCalls = AtomicInteger()

        val engine: AudioEngine = Proxy.newProxyInstance(
            handleInterface.classLoader ?: javaClass.classLoader,
            arrayOf(AudioEngine::class.java, handleInterface),
            InvocationHandler { proxy, method, rawArgs ->
                val args: Array<Any?> = if (rawArgs == null) {
                    emptyArray()
                } else {
                    Array(rawArgs.size) { index -> rawArgs[index] }
                }
                invoke(proxy, method, args)
            },
        ) as AudioEngine

        private fun invokeNative(name: String, vararg args: Any?): Any? {
            val method: Method = native.javaClass.methods.firstOrNull {
                (it.name == name || it.name.startsWith("$name\$")) && it.parameterCount == args.size
            } ?: error("native engine method $name not found")
            return try {
                method.isAccessible = true
                method.invoke(native, *args)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }

        /** Underlying native engine status (real track id/cursor), independent of the simulated device cursor. */
        fun nativeStatus(): EngineStatus = invokeNative("status") as EngineStatus

        private fun invoke(proxy: Any, method: Method, args: Array<Any?>): Any? {
            return when (method.name) {
                "isOpen" -> invokeNative("isOpen")
                "createCachedTrack" -> invokeNative("createCachedTrack", *args)
                "createTrack" -> invokeNative("createTrack", *args)
                "setTrack" -> {
                    val track = args[0] as? AudioTrack
                    synchronized(lock) {
                        lastTrack = track
                        trackId = track?.id ?: 0L
                        lastStartSample = (args[1] as Number).toLong().coerceAtLeast(0L)
                        baseCursor = lastStartSample
                        baseNanos = System.nanoTime()
                        if (track == null) {
                            state = PlayState.STOPPED
                        } else if (state != PlayState.PLAYING) {
                            state = PlayState.PAUSED
                        }
                    }
                    invokeNative("setTrack", *args)
                }
                "setNext" -> invokeNative("setNext", *args)
                "play" -> {
                    playCalls.incrementAndGet()
                    synchronized(lock) {
                        state = PlayState.PLAYING
                        baseNanos = System.nanoTime()
                    }
                    Unit
                }
                "pause" -> {
                    synchronized(lock) { state = PlayState.PAUSED }
                    Unit
                }
                "seek" -> {
                    val sample = (args[0] as Number).toLong()
                    seekSamples.set(sample)
                    synchronized(lock) {
                        baseCursor = sample
                        baseNanos = System.nanoTime()
                    }
                    invokeNative("seek", *args)
                    Unit
                }
                "status" -> {
                    val nowState: PlayState
                    val cursor: Long
                    val id: Long
                    synchronized(lock) {
                        nowState = state
                        id = trackId
                        cursor = if (nowState == PlayState.PLAYING) {
                            baseCursor + ((System.nanoTime() - baseNanos) / 1_000_000L) * 48L
                        } else {
                            baseCursor
                        }
                    }
                    EngineStatus(nowState, false, cursor, 0, 0, 48_000, 0, id, 0, -1)
                }
                "pollEvent" -> null
                "stopDevice" -> Unit
                "setVolume" -> { invokeNative("setVolume", *args); Unit }
                "setVocalOff" -> { invokeNative("setVocalOff", *args); Unit }
                "getVersion" -> native.version
                "listOutputDevices" -> emptyList<Any>()
                "setOutputDevice" -> true
                "setEqTaps" -> true
                "setEqProfile" -> true
                "close" -> {
                    if (!closed) {
                        closed = true
                        runCatching { invokeNative("close") }
                    }
                    Unit
                }
                "equals" -> proxy === args[0]
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "NativePlaybackSeam"
                else -> invokeNative(method.name, *args)
            }
        }

        override fun close() {
            engine.close()
        }
    }

    private inner class NetworkGuard {
        val httpRequests = AtomicInteger()
        val resolverCalls = AtomicInteger()
        val radioCalls = AtomicInteger()
        val warmCalls = AtomicInteger()
        val client: HttpClient = HttpClient(OkHttp) {
            engine {
                addInterceptor { _ ->
                    httpRequests.incrementAndGet()
                    throw java.io.IOException("offline e2e HTTP guard")
                }
            }
        }

        fun install(player: Player) {
            val resolver: suspend (String, Quality, AudioTier, Set<String>, StreamInfo?, Set<FileIdentity>, Boolean) -> StreamInfo =
                { _, _, _, _, _, _, _ ->
                    resolverCalls.incrementAndGet()
                    throw IllegalStateException("offline resolver guard")
                }
            setField(player, "streamResolverDetailed", resolver)
            val radio: suspend (String) -> List<Song> = { _ ->
                radioCalls.incrementAndGet()
                emptyList()
            }
            setField(player, "radioProvider", radio)
            player.streamWarmer = { _, _, _ -> warmCalls.incrementAndGet() }
        }

        fun assertNoNetwork() {
            assertEquals(0, httpRequests.get(), "HTTP requests must stay zero")
            assertEquals(0, resolverCalls.get(), "resolver calls must stay zero")
            assertEquals(0, radioCalls.get(), "radio calls must stay zero")
            assertEquals(0, warmCalls.get(), "warming calls must stay zero")
        }
    }

    private data class FixtureSpec(
        val videoId: String,
        val fileName: String,
        val fixtureName: String,
        val codec: String,
        val container: String,
        val profile: String,
        val bit: Int,
        val silent: Boolean = false,
    )

    private fun createGraph(
        profile: Path,
        seam: NativePlaybackSeam,
        guard: NetworkGuard,
        protector: SecretProtector,
    ): DesktopGraph = DesktopGraph.create(
        profileDir = profile,
        audioEngineFactory = { seam.engine },
        connectConfig = DesktopConnectConfig.Disabled,
        solverFactory = { DesktopJsSolver(denoPath = null) },
        youtubeSecretsFactory = { FakeSecretStore() },
        innerTubeFactory = { http, prefs, solver -> InnerTube(http, prefs, solver) },
        folderSecretProtector = protector,
        httpClientFactory = { guard.client },
        playerConfigurator = { player -> guard.install(player) },
    )

    private fun readPcm(track: AudioTrack, frames: Int = 480, offset: Long = 0L): Int {
        val pcm = ShortArray(frames * 2)
        return track.origRead(offset, pcm, frames)
    }

    private fun assertNoReaderLeasesOrDeferredCacheFiles(graph: DesktopGraph, profile: Path) {
        val downloads = graph.downloads
        assertTrue(
            (fieldOf(downloads, "activeHandles") as Map<*, *>).isEmpty(),
            "shutdown must close every offline reader lease",
        )
        assertTrue((fieldOf(downloads, "pendingReplace") as Map<*, *>).isEmpty(), "deferred replacements remain")
        assertTrue((fieldOf(downloads, "pendingDelete") as Map<*, *>).isEmpty(), "deferred deletes remain")
        assertTrue((fieldOf(downloads, "pendingTrash") as Collection<*>).isEmpty(), "deferred trash remains")
        assertTrue((fieldOf(downloads, "ownedParts") as Collection<*>).isEmpty(), "owned parts remain")
        val dir = profile.resolve("downloads")
        if (Files.isDirectory(dir)) {
            val leftovers = Files.list(dir).use { stream ->
                stream.map { it.fileName.toString() }.filter { name ->
                    name.endsWith(".part") || name.endsWith(".remove") ||
                        name.endsWith(".rollback") || name.endsWith(".tmp")
                }.toList()
            }
            assertTrue(leftovers.isEmpty(), "deferred cache files remain after shutdown: $leftovers")
        }
    }

    @Test
    fun allEightGeneratedFormatsPlaySeekRestorePausedOfflineAndCleanUp() = runBlocking<Unit> {
        val profile = tempDir("xmusic-offline-e2e-profile-")
        val base = tempDir("xmusic-offline-e2e-library-")
        val libraryRoot = Files.createDirectory(base.resolve("Музыка-音"))
        val fixturesWork = tempDir("xmusic-offline-e2e-fixtures-")
        val fixturesMedia = Files.createDirectories(fixturesWork.resolve("媒体"))
        val work = tempDir("xmusic-offline-e2e-work-")
        val protector = FakeProtector()
        try {
            val fixtureLog = generateFixtures(fixturesMedia, work)
            val probeEngine = createAudioEngine()
            val mask = try {
                probeDesktopDecoders(probeEngine)
            } finally {
                probeEngine.close()
            }
            val mandatoryBits = WEBM_OPUS or WAV or FLAC or MP3 or OGG_OPUS or OGG_VORBIS
            assertEquals(
                mandatoryBits,
                mask and mandatoryBits,
                "real native decoder mask must include mandatory formats: $mask; fixture writer log: $fixtureLog",
            )
            val canPlayMp4Lc = Files.isRegularFile(fixturesMedia.resolve("tone_48_stereo.mp4")) &&
                (mask and MP4_LC) != 0
            val canPlayAdtsLc = Files.isRegularFile(fixturesMedia.resolve("silent_44_stereo.aac")) &&
                (mask and ADTS_LC) != 0
            if (requireFullRig()) {
                assertTrue(
                    canPlayMp4Lc && canPlayAdtsLc,
                    "full-rig requires generated MP4/AAC fixtures and MP4_LC/ADTS_LC decoder bits: mask=$mask; " +
                        "fixture writer log: $fixtureLog",
                )
            } else {
                if (!canPlayMp4Lc) {
                    println("SKIP MP4/AAC offline playback: fixture or decoder unavailable (mask=$mask): $fixtureLog")
                }
                if (!canPlayAdtsLc) {
                    println("SKIP ADTS/AAC offline playback: fixture or decoder unavailable (mask=$mask)")
                }
            }
            if (canPlayMp4Lc && canPlayAdtsLc) {
                val fullMask = WEBM_OPUS or MP4_LC or ADTS_LC or WAV or FLAC or MP3 or OGG_OPUS or OGG_VORBIS
                assertEquals(fullMask, mask and fullMask, "real native decoder mask must include all eight formats: $mask")
            }
            val specs = listOf(
                FixtureSpec("webm-fixture", "webm-fixture.webm", "tone_48_stereo.webm", "opus", "webm", "", WEBM_OPUS),
                FixtureSpec("mp4-fixture", "mp4-fixture.m4a", "tone_48_stereo.mp4", "aac", "mp4", "lc", MP4_LC),
                FixtureSpec("adts-fixture", "adts-fixture.aac", "silent_44_stereo.aac", "aac", "adts", "lc", ADTS_LC, silent = true),
                FixtureSpec("wav-fixture", "wav-fixture.wav", "tone_44_mono.wav", "pcm", "wav", "", WAV),
                FixtureSpec("flac-fixture", "flac-fixture.flac", "tone_44_mono_24.flac", "flac", "flac", "", FLAC),
                FixtureSpec("mp3-fixture", "mp3-fixture.mp3", "tone_44_mono.mp3", "mp3", "mp3", "", MP3),
                FixtureSpec("ogg-opus-fixture", "ogg-opus-fixture.opus", "tone_48_stereo.ogg", "opus", "ogg", "", OGG_OPUS),
                FixtureSpec("ogg-vorbis-fixture", "ogg-vorbis-fixture.ogg", "tone_44_mono.ogg", "vorbis", "ogg", "", OGG_VORBIS),
            ).filter { spec ->
                when (spec.bit) {
                    MP4_LC -> canPlayMp4Lc
                    ADTS_LC -> canPlayAdtsLc
                    else -> true
                }
            }
            for (spec in specs) {
                val fixture = fixturesMedia.resolve(spec.fixtureName)
                assertTrue(
                    Files.isRegularFile(fixture),
                    "generated fixture missing: ${spec.fixtureName}; fixture writer log: $fixtureLog",
                )
                Files.copy(fixture, libraryRoot.resolve(spec.fileName))
            }
            val sourceBytes = specs.associate { spec ->
                val file = libraryRoot.resolve(spec.fileName)
                spec.videoId to (Files.readAllBytes(file) to Files.getLastModifiedTime(file))
            }
            val libraryDisplayName = libraryRoot.toRealPath().fileName.toString()

            val guard1 = NetworkGuard()
            var shutdownPositionMs = 0L
            try {
                guard1.client.get("https://offline.invalid/guard-probe")
            } catch (_: Throwable) {
            }
            assertTrue(guard1.httpRequests.get() > 0, "offline HTTP guard must be instrumented")
            guard1.httpRequests.set(0)
            val seam1 = NativePlaybackSeam()
            val graph1 = createGraph(profile, seam1, guard1, protector)
            val songs = specs.map { spec ->
                Song(
                    spec.videoId,
                    "Generated ${spec.codec}/${spec.container}",
                    artists = listOf("Tone Artist"),
                    durationMs = 1_000,
                    thumb = "https://offline.invalid/thumb-${spec.videoId}.jpg",
                )
            }
            try {
                assertEquals(DownloadsInitState.READY, graph1.downloads.awaitInitialized())
                val graphMask = probeDesktopDecoders(seam1.engine)
                assertEquals(mask, graphMask, "graph engine decoder mask must match fixture probe: $graphMask vs $mask")
                for (spec in specs) {
                    assertTrue((graphMask and spec.bit) != 0, "${spec.videoId} decoder bit missing: mask=$graphMask")
                }

                graph1.selectMusicFolder(libraryRoot)
                assertTrue(awaitTrue {
                    val snapshot = graph1.folderSnapshot.value
                    snapshot.folder.status == FolderStatus.READY && snapshot.folder.name == libraryDisplayName
                })
                graph1.downloads.save(songs)
                graph1.downloads.awaitIdle()
                val saved = graph1.downloads.state.value.saved.associateBy { it.song.videoId }
                assertEquals(specs.map { it.videoId }.toSet(), saved.keys)
                for (spec in specs) {
                    val row = assertNotNull(saved[spec.videoId])
                    assertEquals("folder", row.source, "${spec.videoId} source")
                    assertTrue(row.manual)
                    val format = assertNotNull(row.format, "${spec.videoId} format")
                    assertEquals(spec.codec, format.codec)
                    assertEquals(spec.container, format.container)
                    assertEquals(spec.profile, format.profile)
                    assertEquals(0, format.itag)
                    assertFalse(format.premium)
                    val source = libraryRoot.resolve(spec.fileName)
                    val (bytes, modified) = assertNotNull(sourceBytes[spec.videoId])
                    assertTrue(Files.readAllBytes(source).contentEquals(bytes), "${spec.fileName} bytes untouched")
                    assertEquals(modified, Files.getLastModifiedTime(source), "${spec.fileName} timestamp untouched")
                }
                assertEquals(0L, partCount(profile))
                val indexText = Files.readString(profile.resolve("downloads/index.json"))
                assertFalse(indexText.contains(libraryRoot.toString()), "index stores no folder path")
                val prefsText = Files.readString(profile.resolve("prefs.json"))
                assertFalse(prefsText.contains(libraryRoot.toString()), "prefs store no plaintext path")
                assertFalse(prefsText.contains("Музыка-音"), "prefs store no raw folder name")

                // Play every generated format through the real native playback/decoder paths (all eight when MF LC exists).
                val sanitizedSongs = songs.map { it.copy(thumb = null) }
                for ((index, spec) in specs.withIndex()) {
                    graph1.player.playQueue(listOf(sanitizedSongs[index]), 0, context = "downloads")
                    assertTrue(
                        awaitTrue {
                            val ui = graph1.player.ui.value
                            ui.queueContext == "downloads" &&
                                ui.current?.videoId == spec.videoId &&
                                ui.load == Load.Idle &&
                                ui.playing
                        },
                        "${spec.videoId} did not reach Idle/playing: ${graph1.player.ui.value}",
                    )
                    val track = awaitTrackReady(seam1, spec.videoId)
                    val info = track.info()
                    assertTrue(info.headerReady, "${spec.videoId} header not ready: $info")
                    assertFalse(info.error, "${spec.videoId} native track error: $info")
                    assertTrue(info.durationSamples > 0, "${spec.videoId} duration: $info")
                    assertTrue(
                        awaitTrue { readPcm(track) > 0 },
                        "${spec.videoId} produced no decoded PCM: ${track.info()}",
                    )
                    if (!spec.silent) {
                        val pcm = ShortArray(960)
                        val got = track.origRead(0, pcm, 480)
                        assertTrue(got > 0 && pcm.any { it != 0.toShort() }, "${spec.videoId} decoded PCM was silent")
                    }
                    val durationMs = (info.durationSamples / 48L).coerceAtLeast(0L)
                    // Match Player.seekPosition's clamp (duration - 200 ms) so short fixtures seek to the same target.
                    val targetMs = minOf(400L, (durationMs - 200L).coerceAtLeast(0L))
                    seam1.seekSamples.set(null)
                    graph1.player.seekTo(targetMs)
                    assertTrue(
                        awaitTrue {
                            seam1.seekSamples.get() == targetMs * 48L &&
                                graph1.player.progress.value.positionMs in (targetMs - 60L)..(targetMs + 60L)
                        },
                        "${spec.videoId} seek did not reach ${targetMs}ms: ${seam1.seekSamples.get()} / ${graph1.player.progress.value.positionMs}",
                    )
                    // Verify real decoded output at the post-seek sample position, not just the simulated cursor.
                    val postSeekPcm = ShortArray(960)
                    val postSeekSample = targetMs * 48L
                    assertTrue(
                        awaitTrue {
                            val got = track.origRead(postSeekSample, postSeekPcm, 480)
                            got > 0 && (spec.silent || postSeekPcm.any { it != 0.toShort() })
                        },
                        "${spec.videoId} post-seek decoded output failed: ${track.info()}",
                    )
                    // Assert the real native engine cursor/track id as well as decoded PCM: a silently no-op seek
                    // must fail even though origRead is an absolute cached-buffer read.
                    assertTrue(
                        awaitTrue {
                            val st = seam1.nativeStatus()
                            st.trackId == track.id && st.cursor == postSeekSample
                        },
                        "${spec.videoId} native seek state mismatch: ${seam1.nativeStatus()} (track ${track.id}, " +
                            "expected cursor $postSeekSample)",
                    )
                    graph1.player.pause()
                    assertTrue(awaitTrue { !graph1.player.ui.value.wantPlay })
                    assertTrue(awaitTrue { seam1.engine.status().state == PlayState.PAUSED })
                    guard1.assertNoNetwork()
                    assertTrue(graph1.yt.playbackDiagnostics().isBlank(), "no resolver diagnostics: ${graph1.yt.playbackDiagnostics()}")
                }
                assertNotNull(fieldOf(graph1.player, "offload"), "desktop graph attaches local Focus offload even without Connect")
                assertTrue(graph1.player.ui.value.queue.all { it.thumb == null })
                assertEquals(0L, partCount(profile))

                // Preserve the real nonzero shutdown point written by graph shutdown (never a synthetic zero record).
                val lastSpec = specs.last()
                val shutdownPoint = assertNotNull(graph1.player.resumePoint(), "resume point before shutdown")
                assertEquals("downloads", shutdownPoint.context)
                assertEquals(listOf(lastSpec.videoId), shutdownPoint.queue.map { it.videoId })
                assertTrue(shutdownPoint.positionMs > 0L, "shutdown point must be nonzero: ${shutdownPoint.positionMs}")
                shutdownPositionMs = shutdownPoint.positionMs
            } finally {
                assertTrue(graph1.shutdown())
            }
            guard1.assertNoNetwork()
            assertTrue(seam1.isClosed)
            assertEquals(0L, partCount(profile))
            assertTrue(Files.exists(profile.resolve("downloads/index.json")))
            assertNoReaderLeasesOrDeferredCacheFiles(graph1, profile)

            // Detach the source audio from the configured folder before restart: cached copies must stand alone.
            val detachedSource = Files.createDirectories(base.resolve("detached-source"))
            for (spec in specs) {
                val source = libraryRoot.resolve(spec.fileName)
                Files.move(source, detachedSource.resolve(spec.fileName))
                assertFalse(Files.exists(source), "${spec.fileName} source must be detached before restart")
            }

            val guard2 = NetworkGuard()
            val seam2 = NativePlaybackSeam()
            val graph2 = createGraph(profile, seam2, guard2, protector)
            try {
                assertEquals(DownloadsInitState.READY, graph2.downloads.awaitInitialized())
                graph2.downloads.awaitIdle()
                assertTrue(awaitTrue {
                    val snapshot = graph2.folderSnapshot.value
                    snapshot.folder.status == FolderStatus.READY && snapshot.folder.name == libraryDisplayName
                })
                val lastVideoId = specs.last().videoId
                assertTrue(
                    awaitTrue {
                        val ui = graph2.player.ui.value
                        ui.queueContext == "downloads" && ui.queue.size == 1 &&
                            ui.current?.videoId == lastVideoId &&
                            graph2.player.progress.value.positionMs == shutdownPositionMs
                    },
                    "paused downloads queue must restore the actual shutdown point: ${graph2.player.ui.value} / " +
                        "${graph2.player.progress.value.positionMs} vs $shutdownPositionMs",
                )
                val restoredUi = graph2.player.ui.value
                assertFalse(restoredUi.wantPlay, "restored playback stays paused")
                assertTrue(shutdownPositionMs > 0L)
                assertTrue(
                    restoredUi.queue.all { it.thumb == null },
                    "restored downloads queue must drop thumbnail URLs: ${restoredUi.queue.map { it.thumb }}",
                )
                guard2.assertNoNetwork()

                // Resume the actual nonzero point rather than replaying a fresh queue from zero.
                graph2.player.play()
                assertTrue(
                    awaitTrue {
                        val ui = graph2.player.ui.value
                        ui.current?.videoId == lastVideoId && ui.load == Load.Idle && ui.playing
                    },
                )
                val resumedTrack = awaitTrackReady(seam2, lastVideoId)
                val resumeSample = shutdownPositionMs * 48L
                assertTrue(
                    awaitTrue { readPcm(resumedTrack, offset = resumeSample) > 0 },
                    "$lastVideoId produced no decoded PCM at resumed sample $resumeSample: ${resumedTrack.info()}",
                )
                assertEquals(
                    shutdownPositionMs * 48L,
                    seam2.lastStartSample,
                    "resume must start the local track at the preserved nonzero position",
                )
                assertTrue(
                    awaitTrue {
                        val st = seam2.nativeStatus()
                        st.trackId == resumedTrack.id && st.cursor == resumeSample
                    },
                    "$lastVideoId native resume state mismatch: ${seam2.nativeStatus()} (track ${resumedTrack.id}, " +
                        "expected cursor $resumeSample)",
                )
                guard2.assertNoNetwork()
                graph2.player.pause()
                assertTrue(awaitTrue { !graph2.player.ui.value.wantPlay })

                // Cleanup: remove all cached rows (including the still-open reader), leave no parts/leases/deferred files.
                for (song in songs) graph2.downloads.remove(song.videoId)
                graph2.downloads.awaitIdle()
                assertTrue(graph2.downloads.state.value.saved.isEmpty())
                for (song in songs) assertNull(graph2.downloads.open(song.videoId))
                assertEquals(0L, partCount(profile))
            } finally {
                assertTrue(graph2.shutdown())
            }
            guard2.assertNoNetwork()
            assertTrue(seam2.isClosed)
            assertEquals(0L, partCount(profile))
            assertNoReaderLeasesOrDeferredCacheFiles(graph2, profile)
            val audioFilesLeft = Files.list(profile.resolve("downloads")).use { stream ->
                stream.filter { it.fileName.toString().endsWith(".audio") }.count()
            }
            assertEquals(0L, audioFilesLeft, "removed download files must be gone after shutdown")
            val finalPrefs = Files.readString(profile.resolve("prefs.json"))
            assertFalse(finalPrefs.contains("offline.invalid"), "resume prefs retain no artwork URL")
        } finally {
            deleteRecursively(profile)
            deleteRecursively(base)
            deleteRecursively(fixturesWork)
            deleteRecursively(fixturesMedia)
            deleteRecursively(work)
            runCatching { deleteRecursively(libraryRoot) }
        }
    }

    private suspend fun awaitTrackReady(seam: NativePlaybackSeam, videoId: String): AudioTrack {
        assertTrue(awaitTrue { seam.lastTrack != null }, "$videoId track was not published")
        val started = assertNotNull(seam.lastTrack)
        assertTrue(
            awaitTrue {
                val info = started.info()
                info.headerReady && !info.error
            },
            "$videoId native track not ready: ${started.info()}",
        )
        return started
    }
}
