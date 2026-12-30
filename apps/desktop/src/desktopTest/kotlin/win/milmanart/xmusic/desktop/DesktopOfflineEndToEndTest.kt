package win.milmanart.xmusic.desktop

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.ClusterInfo
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.audio.TrackInfo
import win.milmanart.xmusic.audio.WEBM_OPUS
import win.milmanart.xmusic.innertube.AudioTier
import win.milmanart.xmusic.innertube.FileIdentity
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.StreamInfo
import win.milmanart.xmusic.player.FolderStatus
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.Player
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Comparator
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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

    private suspend fun awaitTrue(timeoutMs: Long = 6_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            delay(15)
        }
        return condition()
    }

    private fun webmBytes(tag: String): ByteArray =
        byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) +
            "A_OPUS".toByteArray(Charsets.US_ASCII) +
            tag.toByteArray(Charsets.US_ASCII) +
            ByteArray(96) { (it * 5).toByte() }

    private fun partCount(profile: Path): Long {
        val dir = profile.resolve("downloads")
        if (!Files.isDirectory(dir)) return 0L
        return Files.list(dir).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".part") }.count()
        }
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

    private class FakeAudioTrack(
        private val trackId: Long,
        private val contentLength: Long,
        private val released: AtomicInteger,
    ) : AudioTrack {
        override val id: Long = trackId
        @Volatile private var isReleased = false
        override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Int = 0
        override fun nextFetch(maxLen: Int): LongRange? = null
        override fun setFetchLimitMs(ms: Long) = Unit
        override fun info(): TrackInfo = TrackInfo(
            headerReady = true,
            error = false,
            sampleRate = 48_000,
            channels = 2,
            preSkip = 0,
            clusters = 0,
            durationSamples = 96_000,
            contentLength = contentLength,
            bytesResident = 0,
            pcmBytes = 0,
            decodedUntil = 0,
        )
        override fun release() {
            if (!isReleased) {
                isReleased = true
                released.incrementAndGet()
            }
        }
        override fun readBytes(offset: Long, dst: ByteArray, len: Int): Int = 0
        override fun clusterAt(sample: Long): ClusterInfo? = null
        override fun instWrite(epoch: Int, firstSample: Long, pcm: ShortArray, frames: Int, host: Boolean): Boolean = false
        override fun instReset(host: Boolean): Int = 0
        override fun instReadyUntil(from: Long, host: Boolean): Long = 0
        override fun hostInstSelected(): Boolean = false
    }

    private class PlaybackEngine : AudioEngine {
        override val version: String = "offline-e2e-engine"
        val setTrackCalls = AtomicInteger()
        val playCalls = AtomicInteger()
        val pauseCalls = AtomicInteger()
        val closeCalls = AtomicInteger()
        val releasedTracks = AtomicInteger()
        private val nextId = AtomicLong(10L)
        @Volatile private var currentTrackId = 0L
        @Volatile private var currentState = PlayState.STOPPED

        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack {
            val track = FakeAudioTrack(nextId.incrementAndGet(), contentLength, releasedTracks)
            currentTrackId = track.id
            return track
        }
        override fun setTrack(track: AudioTrack?, startSample: Long) {
            setTrackCalls.incrementAndGet()
            if (track != null) currentTrackId = track.id
        }
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) {
            playCalls.incrementAndGet()
            currentState = PlayState.PLAYING
        }
        override fun pause(fadeMs: Int) {
            pauseCalls.incrementAndGet()
            currentState = PlayState.PAUSED
        }
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status() = EngineStatus(
            state = currentState,
            buffering = false,
            cursor = 0,
            framesPlayed = 0,
            underruns = 0,
            sampleRate = 48_000,
            vocalMix = 0,
            trackId = currentTrackId,
            softPauses = 0,
        )
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() = Unit
        override fun close() { closeCalls.incrementAndGet() }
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

    private fun installOfflineSeams(
        player: Player,
        resolverCalls: AtomicInteger,
        radioCalls: AtomicInteger,
        warmCalls: AtomicInteger,
    ) {
        val resolver: suspend (String, Quality, AudioTier, Set<String>, StreamInfo?, Set<FileIdentity>, Boolean) -> StreamInfo =
            { _, _, _, _, _, _, _ ->
                resolverCalls.incrementAndGet()
                throw IllegalStateException("online resolver must not be called for downloads playback")
            }
        setField(player, "streamResolverDetailed", resolver)
        val radio: suspend (String) -> List<Song> = { _ ->
            radioCalls.incrementAndGet()
            emptyList()
        }
        setField(player, "radioProvider", radio)
        player.streamWarmer = { _, _, _ -> warmCalls.incrementAndGet() }
    }

    private fun createGraph(
        profile: Path,
        engine: PlaybackEngine,
        protector: SecretProtector,
    ): DesktopGraph = DesktopGraph.create(
        profileDir = profile,
        audioEngineFactory = { engine },
        connectConfig = DesktopConnectConfig.Disabled,
        solverFactory = { DesktopJsSolver(denoPath = null) },
        youtubeSecretsFactory = { FakeSecretStore() },
        innerTubeFactory = { http, prefs, solver -> InnerTube(http, prefs, solver) },
        folderSecretProtector = protector,
    )

    @Test
    fun folderBackedTrackPlaysOfflineAcrossPauseRestartUnplugUnavailableAndCleanup() = runBlocking<Unit> {
        val profile = tempDir("xmusic-offline-e2e-profile-")
        val base = tempDir("xmusic-offline-e2e-library-")
        val libraryRoot = Files.createDirectory(base.resolve("Музыка"))
        val bytes = webmBytes("folder-track")
        val source = libraryRoot.resolve("offline-track.webm")
        Files.write(source, bytes)
        val sourceModified = Files.getLastModifiedTime(source)
        val protector = FakeProtector()
        val song = Song("offline-track", "Folder Track", artists = listOf("Folder Artist"), durationMs = 120_000)
        try {
            val resolver1 = AtomicInteger()
            val radio1 = AtomicInteger()
            val warm1 = AtomicInteger()
            val engine1 = PlaybackEngine()
            val graph1 = createGraph(profile, engine1, protector)
            try {
                assertEquals(DownloadsInitState.READY, graph1.downloads.awaitInitialized())
                graph1.downloads.selectMusicFolder(libraryRoot)
                graph1.downloads.awaitIdle()
                assertTrue(awaitTrue { graph1.folderState.value.status == FolderStatus.READY })
                assertEquals("Музыка", graph1.folderState.value.name)

                graph1.downloads.save(listOf(song))
                graph1.downloads.awaitIdle()
                val row = assertNotNull(graph1.downloads.state.value.saved.singleOrNull())
                assertEquals("offline-track", row.song.videoId)
                assertEquals("folder", row.source)
                assertTrue(row.manual)
                assertNotNull(row.format)
                assertTrue(Files.readAllBytes(source).contentEquals(bytes), "source bytes are untouched")
                assertEquals(sourceModified, Files.getLastModifiedTime(source), "source timestamps are untouched")
                assertEquals(0L, partCount(profile), "no owned temporary parts remain")

                val indexText = Files.readString(profile.resolve("downloads/index.json"))
                assertFalse(indexText.contains(libraryRoot.toString()), "index never stores folder paths")
                assertFalse(indexText.contains(source.fileName.toString()), "index never stores source names")
                val prefsText = Files.readString(profile.resolve("prefs.json"))
                assertFalse(prefsText.contains(libraryRoot.toString()), "prefs never store folder paths in plaintext")
                assertFalse(prefsText.contains("Музыка"), "prefs never store the raw folder name")

                installOfflineSeams(graph1.player, resolver1, radio1, warm1)
                graph1.player.playQueue(listOf(row.song), 0, context = "downloads")
                assertTrue(
                    awaitTrue {
                        graph1.player.ui.value.queueContext == "downloads" &&
                            graph1.player.ui.value.current?.videoId == "offline-track" &&
                            engine1.setTrackCalls.get() > 0
                    },
                    "folder-backed track must open locally",
                )
                assertFalse(graph1.player.ui.value.load is Load.Error)
                assertNotNull(fieldOf(graph1.player, "offload"), "desktop graph attaches local Focus offload even without Connect")
                assertEquals(0, resolver1.get(), "no stream resolver call")
                assertEquals(0, radio1.get(), "no radio call")
                assertEquals(0, warm1.get(), "no warming call")
                assertTrue(graph1.yt.playbackDiagnostics().isBlank(), "no resolver diagnostics")
                assertEquals(0L, partCount(profile))

                // Warming is explicitly ignored while the queue context is downloads.
                graph1.player.warmTrack("offline-track")
                delay(120)
                assertEquals(0, warm1.get(), "downloads-context playback never warms")

                // Pause keeps the local slot and context without any network.
                graph1.player.pause()
                assertTrue(awaitTrue { !graph1.player.ui.value.wantPlay })
                assertEquals("downloads", graph1.player.ui.value.queueContext)
                assertEquals(0, resolver1.get())
                assertEquals(0, radio1.get())
                assertEquals(0, warm1.get())
            } finally {
                assertTrue(graph1.shutdown())
            }
            assertTrue(engine1.closeCalls.get() >= 1)
            assertTrue(engine1.releasedTracks.get() >= 1, "slot/track released during shutdown")
            assertEquals(0L, partCount(profile))
            assertTrue(Files.exists(profile.resolve("downloads/index.json")))

            // Restart paused: persisted folder/settings and paused downloads-context queue restore without resolving.
            val resolver2 = AtomicInteger()
            val radio2 = AtomicInteger()
            val warm2 = AtomicInteger()
            val engine2 = PlaybackEngine()
            val graph2 = createGraph(profile, engine2, protector)
            try {
                assertEquals(DownloadsInitState.READY, graph2.downloads.awaitInitialized())
                graph2.downloads.awaitIdle()
                assertTrue(awaitTrue { graph2.folderState.value.status == FolderStatus.READY })
                assertEquals("Музыка", graph2.folderState.value.name)
                assertTrue(
                    awaitTrue {
                        graph2.player.ui.value.queueContext == "downloads" &&
                            graph2.player.ui.value.current?.videoId == "offline-track"
                    },
                    "paused downloads-context queue must restore on restart",
                )
                assertFalse(graph2.player.ui.value.wantPlay, "restored playback stays paused")
                assertEquals(0, resolver2.get(), "restore must not resolve a stream")
                val row2 = assertNotNull(graph2.downloads.state.value.saved.singleOrNull())
                assertEquals("folder", row2.source)
                installOfflineSeams(graph2.player, resolver2, radio2, warm2)

                graph2.player.playQueue(listOf(row2.song), 0, context = "downloads")
                assertTrue(
                    awaitTrue {
                        graph2.player.ui.value.current?.videoId == "offline-track" &&
                            engine2.setTrackCalls.get() > 0
                    },
                )
                assertEquals(0, resolver2.get())
                assertEquals(0, radio2.get())
                assertEquals(0, warm2.get())
                graph2.player.pause()
                assertTrue(awaitTrue { !graph2.player.ui.value.wantPlay })

                // Unplug the source tree: rescan reports UNAVAILABLE, cached copy stays readable and playable.
                deleteRecursively(libraryRoot)
                graph2.downloads.rescanMusicFolder()
                graph2.downloads.awaitIdle()
                assertTrue(awaitTrue { graph2.folderState.value.status == FolderStatus.UNAVAILABLE })
                assertEquals("Музыка", graph2.folderState.value.name)
                assertNotNull(graph2.folderState.value.issue)
                assertFalse(graph2.folderState.value.toString().contains(libraryRoot.toString()))
                assertEquals("offline-track", graph2.downloads.state.value.saved.single().song.videoId)
                val cachedHandle = assertNotNull(graph2.downloads.open("offline-track"))
                try {
                    val read = ByteArray(bytes.size)
                    cachedHandle.read(0, read, bytes.size)
                    assertTrue(read.contentEquals(bytes), "cached copy remains intact after source removal")
                } finally {
                    cachedHandle.close()
                }
                graph2.player.playQueue(listOf(row2.song), 0, context = "downloads")
                assertTrue(
                    awaitTrue {
                        graph2.player.ui.value.queueContext == "downloads" &&
                            graph2.player.ui.value.current?.videoId == "offline-track" &&
                            graph2.player.ui.value.wantPlay
                    },
                )
                assertEquals(0, resolver2.get())
                assertEquals(0, radio2.get())
                assertEquals(0, warm2.get())

                // Temporary decoder loss marks the row unavailable (still visible) and playback fails closed.
                graph2.downloads.refreshDecoderAvailability(0)
                graph2.downloads.awaitIdle()
                assertTrue(awaitTrue { graph2.downloads.state.value.unavailableIds.contains("offline-track") })
                assertEquals("offline-track", graph2.downloads.state.value.saved.single().song.videoId)
                assertNull(graph2.downloads.open("offline-track"))
                graph2.player.playQueue(listOf(row2.song), 0, context = "downloads")
                assertTrue(
                    awaitTrue { graph2.player.ui.value.load is Load.Error },
                    "unavailable row must fail closed instead of using the network",
                )
                assertEquals(0, resolver2.get(), "unavailable local row never falls back to the resolver")
                assertEquals(0, radio2.get())
                assertEquals(0, warm2.get())

                // Capability restoration revalidates cached availability without re-importing.
                graph2.downloads.refreshDecoderAvailability(WEBM_OPUS)
                graph2.downloads.awaitIdle()
                assertTrue(awaitTrue { graph2.downloads.state.value.unavailableIds.isEmpty() })
                assertNotNull(graph2.downloads.open("offline-track")).close()

                // Cleanup: remove releases the row and leaves no owned parts.
                graph2.downloads.remove("offline-track")
                graph2.downloads.awaitIdle()
                assertTrue(graph2.downloads.state.value.saved.isEmpty())
                assertEquals(0L, partCount(profile))
            } finally {
                assertTrue(graph2.shutdown())
            }
            assertTrue(engine2.closeCalls.get() >= 1)
            assertEquals(0L, partCount(profile))
        } finally {
            deleteRecursively(profile)
            deleteRecursively(base)
            runCatching { deleteRecursively(libraryRoot) }
        }
    }
}
