package win.milmanart.xmusic.desktop

import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.ClusterInfo
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.audio.TrackInfo
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.DOWNLOAD_HEADROOM_BYTES
import win.milmanart.xmusic.player.MONTH_MS
import win.milmanart.xmusic.player.Player
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopDownloadsTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-desktop-downloads-test-")

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private fun fileKey(id: String): String =
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun audioFile(dir: Path, id: String): Path = dir.resolve("downloads").resolve("${fileKey(id)}.audio")

    /** Minimal valid WebM/Opus header (EBML magic + Opus audio track id) followed by deterministic payload. */
    private fun webmOpus(tag: String, payloadSize: Int = 64): ByteArray {
        val header = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + "A_OPUS".toByteArray(Charsets.US_ASCII)
        val tagBytes = tag.toByteArray(Charsets.US_ASCII)
        val body = ByteArray(payloadSize) { i -> ((tag.hashCode() + i) and 0xFF).toByte() }
        return header + tagBytes + body
    }

    private class RecordingDownloader(
        private val bytesFor: (String) -> ByteArray,
        private val writeChunk: Int = 32,
    ) {
        val requested = Collections.synchronizedList(ArrayList<String>())
        val calls = AtomicInteger()

        suspend fun download(
            videoId: String,
            quality: Quality,
            maxBytes: Long,
            write: (ByteArray, Int) -> Unit,
        ): Long {
            calls.incrementAndGet()
            requested.add(videoId)
            val data = bytesFor(videoId)
            if (data.size > maxBytes) return 0L
            var off = 0
            while (off < data.size) {
                val n = minOf(writeChunk, data.size - off)
                write(data.copyOfRange(off, off + n), n)
                off += n
            }
            return data.size.toLong()
        }
    }

    private fun store(
        dir: Path,
        downloader: suspend (String, Quality, Long, (ByteArray, Int) -> Unit) -> Long,
        toasts: MutableList<String> = ArrayList(),
        nowMs: () -> Long = { System.currentTimeMillis() },
        freeSpace: () -> Long = { 10L * 1024 * 1024 * 1024 + DOWNLOAD_HEADROOM_BYTES },
        perTrackMaxBytes: Long = DesktopDownloads.MAX_TRACK_FILE_BYTES,
    ): DesktopDownloads = DesktopDownloads(
        profileDir = dir,
        downloadAudio = downloader,
        qualityProvider = { Quality.HIGH },
        toast = { toasts.add(it) },
        nowMs = nowMs,
        freeSpace = { freeSpace() },
        perTrackMaxBytes = perTrackMaxBytes,
    )

    @Test
    fun saveValidatesAndPersistsTracksGroupsAndReadsRangesAfterRestart() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val downloader = RecordingDownloader({ id -> webmOpus(id) })
            val store = store(dir, downloader::download)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                assertTrue(store.state.value.saved.isEmpty())

                val a = Song("vid-a", "Track A")
                val b = Song("vid-b", "Track B")
                store.save(listOf(a, b, a), group = "pl1", title = "My Playlist")
                store.awaitIdle()

                val state = store.state.value
                assertEquals(listOf("vid-a", "vid-b"), state.saved.map { it.song.videoId }, "duplicate ids must be saved once")
                assertEquals(setOf("pl1"), state.groups.keys)
                assertEquals(listOf("vid-a", "vid-b"), state.groups["pl1"]?.ids)
                assertEquals("My Playlist", state.groups["pl1"]?.title)
                assertTrue(state.saved.all { it.manual }, "manual saves are pinned")
                assertEquals(2, downloader.calls.get())
                assertTrue(Files.isRegularFile(dir.resolve("downloads").resolve("index.json")))
                val parts = Files.list(dir.resolve("downloads")).use { s -> s.filter { it.fileName.toString().endsWith(".part") }.count() }
                assertEquals(0L, parts, "no partial files after success")

                val fileA = audioFile(dir, "vid-a")
                assertTrue(Files.isRegularFile(fileA))
                val rawA = Files.readAllBytes(fileA)
                assertTrue(isOpusWebmHeader(rawA.take(64).toByteArray()))

                // Reopen from disk without any network re-download.
                val offlineDownloader = RecordingDownloader({ error("network must not be used for saved tracks") })
                val reopened = store(dir, offlineDownloader::download)
                try {
                    assertEquals(DownloadsInitState.READY, reopened.awaitInitialized())
                    val restored = reopened.state.value
                    assertEquals(state.saved.map { it.song.videoId }, restored.saved.map { it.song.videoId })
                    assertEquals(listOf("vid-a", "vid-b"), restored.groups["pl1"]?.ids)
                    assertEquals(0, offlineDownloader.calls.get())

                    val handle = assertNotNull(reopened.open("vid-a"))
                    assertEquals(rawA.size.toLong(), handle.length)
                    val whole = ByteArray(rawA.size)
                    handle.read(0, whole, rawA.size)
                    assertTrue(whole.contentEquals(rawA))

                    val slice = ByteArray(16)
                    handle.read(5, slice, 16)
                    assertTrue(slice.contentEquals(rawA.copyOfRange(5, 21)))

                    // Bounds and closed-handle checks.
                    assertFailsWith<IllegalArgumentException> { handle.read(-1, ByteArray(4), 4) }
                    assertFailsWith<IllegalArgumentException> { handle.read(0, ByteArray(4), 5) }
                    assertFailsWith<IllegalArgumentException> { handle.read(rawA.size.toLong() - 2, ByteArray(4), 4) }
                    handle.close()
                    handle.close() // idempotent
                    assertFailsWith<IllegalStateException> { handle.read(0, ByteArray(1), 1) }
                } finally {
                    reopened.closeAndJoin()
                }
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun rejectsVideoOrInvalidContainersAndCleansPartialFiles() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val toasts = ArrayList<String>()
            val bad = RecordingDownloader({ id ->
                when (id) {
                    "video" -> byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + "A_OPUS".toByteArray() + "V_VP9".toByteArray()
                    "not-webm" -> "A_OPUS".toByteArray() + ByteArray(32)
                    else -> webmOpus(id)
                }
            })
            val store = store(dir, { id, q, max, write ->
                when (id) {
                    "throws" -> throw IllegalStateException("network failed")
                    "short" -> {
                        val data = webmOpus(id)
                        write(data, 8) // writes 8 bytes but falsely reports more
                        data.size.toLong() + 10
                    }
                    else -> bad.download(id, q, max, write)
                }
            }, toasts)
            try {
                store.awaitInitialized()
                store.save(listOf(Song("video", "Video"), Song("not-webm", "Not WebM"), Song("throws", "Throws"), Song("short", "Short")))
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty(), "invalid/partial downloads must never be published")
                val leftovers = Files.list(dir.resolve("downloads")).use { s ->
                    s.filter { it.fileName.toString().endsWith(".audio") || it.fileName.toString().endsWith(".part") }.count()
                }
                assertEquals(0L, leftovers, "no audio/part files may remain after failed downloads")
                assertTrue(toasts.isNotEmpty(), "user gets a result/failure toast")
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun startupRecoveryRemovesStalePartsOrphansBadEntriesAndFixesGroups() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            // Seed a healthy library of two tracks in one group.
            val seed = store(dir, RecordingDownloader({ id -> webmOpus(id) })::download)
            seed.awaitInitialized()
            seed.save(listOf(Song("keep", "Keep"), Song("truncate", "Truncate")), group = "g1", title = "Group")
            seed.awaitIdle()
            seed.closeAndJoin()

            val downloads = dir.resolve("downloads")
            // Corrupt one file's length, add a stale part and an orphan audio file.
            val broken = audioFile(dir, "truncate")
            Files.write(broken, Files.readAllBytes(broken).copyOf(10))
            Files.write(downloads.resolve("stale.part"), ByteArray(20))
            val orphan = downloads.resolve("${"0".repeat(64)}.audio")
            Files.write(orphan, webmOpus("orphan"))

            val recovered = store(dir, { _, _, _, _ -> error("no downloads expected during recovery") })
            try {
                assertEquals(DownloadsInitState.READY, recovered.awaitInitialized())
                val state = recovered.state.value
                assertEquals(listOf("keep"), state.saved.map { it.song.videoId }, "wrong-size entry must be dropped")
                assertEquals(listOf("keep"), state.groups["g1"]?.ids, "broken group must lose the missing track")
                assertFalse(Files.exists(broken), "corrupted file is removed")
                assertFalse(Files.exists(downloads.resolve("stale.part")), "stale part is removed")
                assertFalse(Files.exists(orphan), "orphan audio is removed")
                assertEquals(1, state.saved.size)
                assertNotNull(recovered.open("keep")).close()
            } finally {
                recovered.closeAndJoin()
            }

            // Corrupt index: quarantined, library starts empty and the orphaned media is preserved for recovery.
            Files.write(downloads.resolve("index.json"), "{ not json".toByteArray())
            val reopened = store(dir, { _, _, _, _ -> error("no downloads expected") })
            try {
                assertEquals(DownloadsInitState.READY, reopened.awaitInitialized())
                assertTrue(reopened.state.value.saved.isEmpty())
                val quarantined = Files.list(downloads).use { s ->
                    s.filter { it.fileName.toString().startsWith("index.json.corrupt-") }.count()
                }
                assertEquals(1L, quarantined, "corrupt index must be moved aside")
                assertTrue(Files.exists(audioFile(dir, "keep")), "orphaned audio must be preserved after index loss")
                assertTrue(
                    Files.exists(downloads.resolve(DesktopDownloads.RECOVERY_MARKER_NAME)),
                    "malformed index quarantine must leave a persistent recovery marker",
                )
            } finally {
                reopened.closeAndJoin()
            }

            // Restart safety: the persistent recovery marker keeps orphaned media isolated across every startup.
            val restarted = store(dir, { _, _, _, _ -> error("no downloads expected") })
            try {
                assertEquals(DownloadsInitState.READY, restarted.awaitInitialized())
                assertTrue(restarted.state.value.saved.isEmpty())
                assertTrue(
                    Files.exists(audioFile(dir, "keep")),
                    "restart must not sweep isolated media while the recovery marker exists",
                )
                assertTrue(Files.exists(downloads.resolve(DesktopDownloads.RECOVERY_MARKER_NAME)))
            } finally {
                restarted.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun smartModeAutoKeepsRepeatedTracksPrunesExpiredAndNeverEvictsManual() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val now = AtomicLong(2_000_000_000_000L)
            val downloader = RecordingDownloader({ id -> webmOpus(id) })
            val store = store(dir, downloader::download, nowMs = { now.get() })
            try {
                store.awaitInitialized()
                store.smart(true)
                store.awaitIdle()
                assertTrue(store.state.value.smart)

                val a = Song("smart-a", "Smart A")
                repeat(3) { store.heard(a); store.awaitIdle() }
                assertTrue(store.state.value.saved.isEmpty(), "needs 4 plays before smart save")
                store.heard(a)
                store.awaitIdle()
                assertEquals(listOf("smart-a"), store.state.value.saved.map { it.song.videoId })
                assertFalse(store.state.value.saved.single().manual, "smart download is not manual")
                assertEquals(1, downloader.calls.get())
                assertTrue(Files.isRegularFile(audioFile(dir, "smart-a")))

                // One play keeps an existing smart track across the month window.
                now.addAndGet(MONTH_MS / 2)
                store.heard(a)
                store.awaitIdle()
                assertTrue(Files.exists(audioFile(dir, "smart-a")))
                assertEquals(1, downloader.calls.get(), "existing smart track is kept without re-download")

                // A manual save of a smart track promotes it to pinned and does not re-download it.
                store.save(listOf(a))
                store.awaitIdle()
                assertTrue(store.state.value.saved.single().manual)
                assertEquals(1, downloader.calls.get())

                // Another manual track is always kept; after 31 days a non-manual smart track with no recent plays is pruned.
                val manual = Song("manual-b", "Manual B")
                store.save(listOf(manual))
                store.awaitIdle()
                assertEquals(setOf("smart-a", "manual-b"), store.state.value.saved.map { it.song.videoId }.toSet())

                // Turn smart off, then on with a fresh track to trigger a prune of plays older than 30 days.
                val fresh = Song("smart-c", "Smart C")
                now.addAndGet(MONTH_MS + 60_000L)
                // smart-a is manual now, so it must survive; drop its manual flag via remove+smart re-add is not
                // possible through the public API, so verify a separate non-manual track is pruned using smart-b.
                store.heard(fresh)
                store.awaitIdle()
                repeat(3) { store.heard(fresh); store.awaitIdle() }
                assertEquals(setOf("smart-a", "manual-b", "smart-c"), store.state.value.saved.map { it.song.videoId }.toSet())
                assertTrue(Files.exists(audioFile(dir, "smart-a")), "manual track survives expiry")
                assertTrue(Files.exists(audioFile(dir, "manual-b")), "manual track survives expiry")
                assertTrue(Files.exists(audioFile(dir, "smart-c")), "fresh smart track is kept")

                // A new smart track that is never kept: listen once (below 4) and advance 31 days; a different track's
                // refresh must prune it. First make smart-c non-manual by removing and re-adding through smart mode:
                store.remove("smart-c")
                store.awaitIdle()
                assertFalse(Files.exists(audioFile(dir, "smart-c")))
                // Re-hear smart-c 4 times (auto) with a fresh clock, then expire it and trigger refresh with another track.
                val t0 = now.get() + MONTH_MS + 60_000L
                now.set(t0)
                repeat(4) { store.heard(fresh); store.awaitIdle() }
                assertEquals(setOf("smart-a", "manual-b", "smart-c"), store.state.value.saved.map { it.song.videoId }.toSet())
                assertFalse(store.state.value.saved.first { it.song.videoId == "smart-c" }.manual)
                now.set(t0 + MONTH_MS + 60_000L)
                val trigger = Song("trigger", "Trigger")
                repeat(4) { store.heard(trigger); store.awaitIdle() }
                val ids = store.state.value.saved.map { it.song.videoId }.toSet()
                assertEquals(setOf("smart-a", "manual-b", "trigger"), ids)
                assertFalse(Files.exists(audioFile(dir, "smart-c")), "expired non-manual smart track is removed")
                assertTrue(Files.exists(audioFile(dir, "manual-b")), "manual pin is never auto-evicted")
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun removingOpenTrackDefersFileDeletionUntilLastReaderCloses() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val store = store(dir, RecordingDownloader({ id -> webmOpus(id) })::download)
            try {
                store.awaitInitialized()
                store.save(listOf(Song("busy", "Busy"), Song("other", "Other")), group = "g", title = "G")
                store.awaitIdle()
                val handle = assertNotNull(store.open("busy"))
                val file = audioFile(dir, "busy")

                store.remove("busy")
                store.awaitIdle()
                assertEquals(listOf("other"), store.state.value.saved.map { it.song.videoId })
                assertEquals(listOf("other"), store.state.value.groups["g"]?.ids)
                assertNull(store.open("busy"), "removed track cannot be opened again")
                assertTrue(Files.exists(file), "file with an active reader must not be deleted on Windows")
                val buf = ByteArray(8)
                handle.read(0, buf, 8)
                assertTrue(buf.copyOfRange(0, 4).contentEquals(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())))

                handle.close()
                assertFalse(Files.exists(file), "file is deleted when the last reader closes")
                handle.close() // idempotent, must not delete other files
                assertTrue(Files.exists(audioFile(dir, "other")))
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun redownloadWhileRemovedFileIsStillOpenResurrectsFileAndSurvivesOldHandleClose() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val downloader = RecordingDownloader({ id -> webmOpus(id, 128) })
            val store = store(dir, downloader::download)
            try {
                store.awaitInitialized()
                val song = Song("again", "Again")
                store.save(listOf(song))
                store.awaitIdle()
                val file = audioFile(dir, "again")
                val original = Files.readAllBytes(file)
                val oldHandle = assertNotNull(store.open("again"))

                // Removing an open track defers file deletion until the last reader closes.
                store.remove("again")
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                assertTrue(Files.exists(file))
                assertNull(store.open("again"))

                // Re-download while the old reader still holds the file: resurrect the intact file instead of
                // overwriting a possibly locked file; closing the old reader must not delete the re-saved track.
                store.save(listOf(song))
                store.awaitIdle()
                assertEquals(listOf("again"), store.state.value.saved.map { it.song.videoId })
                assertTrue(Files.exists(file), "resurrected file must stay on disk")
                assertTrue(Files.readAllBytes(file).contentEquals(original), "resurrected bytes must stay intact")
                assertEquals(1, downloader.calls.get(), "resurrecting an intact file must not re-download it")

                // Old reader can still read; closing it must keep the resurrected file.
                val buf = ByteArray(16)
                oldHandle.read(0, buf, 16)
                oldHandle.close()
                assertTrue(Files.exists(file), "closing the superseded reader must not delete the re-saved file")

                val current = assertNotNull(store.open("again"))
                val whole = ByteArray(original.size)
                current.read(0, whole, original.size)
                current.close()
                assertTrue(whole.contentEquals(original), "new reader sees the complete valid audio")
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun shutdownCancelsMidTransferAndRemovesPartialFile() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val started = CompletableDeferred<Unit>()
            val store = store(dir, { _, _, _, write ->
                write(webmOpus("partial"), 16)
                started.complete(Unit)
                awaitCancellation()
            })
            assertEquals(DownloadsInitState.READY, store.awaitInitialized())
            store.save(listOf(Song("slow", "Slow")))
            started.await()
            // The partial file exists while the transfer is in flight.
            val downloads = dir.resolve("downloads")
            assertTrue(Files.list(downloads).use { s -> s.anyMatch { it.fileName.toString().endsWith(".part") } })

            val begin = System.nanoTime()
            store.closeAndJoin(2_000)
            val elapsedMs = (System.nanoTime() - begin) / 1_000_000
            assertTrue(elapsedMs < 3_000, "closeAndJoin must stay bounded ($elapsedMs ms)")
            assertTrue(store.state.value.saved.isEmpty(), "interrupted save must not be published")
            assertFalse(Files.exists(audioFile(dir, "slow")))
            assertTrue(Files.list(downloads).use { s -> s.noneMatch { it.fileName.toString().endsWith(".part") } })

            // Closed store ignores later commands.
            store.save(listOf(Song("late", "Late")))
            store.awaitIdle()
            assertTrue(store.state.value.saved.isEmpty())
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun headerValidationRequiresEbmlOpusAndNoVideoTrack() {
        val valid = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + "A_OPUS".toByteArray()
        assertTrue(isOpusWebmHeader(valid))
        assertFalse(isOpusWebmHeader(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())), "missing A_OPUS")
        assertFalse(isOpusWebmHeader("A_OPUS".toByteArray()), "missing EBML magic")
        assertFalse(isOpusWebmHeader(valid + "V_VP9".toByteArray()), "video track rejected")
        assertFalse(isOpusWebmHeader(valid + "V_AV1".toByteArray()), "AV1 video track rejected")
        assertFalse(isOpusWebmHeader(ByteArray(0)))
    }

    /** Fake audio track that records bytes fed by StreamLoader and exposes them incrementally via nextFetch(). */
    private class RecordingTrack(override val id: Long, private val length: Long) : AudioTrack {
        private val data = ByteArray(length.toInt())
        @Volatile var nextOffset: Long = 0L
        @Volatile var released: Boolean = false

        override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Int {
            if (offset < 0 || off < 0 || len < 0 || off + len > data.size) return -1
            if (offset + len > length) return -1
            System.arraycopy(data, off, this.data, offset.toInt(), len)
            nextOffset = offset + len
            return 0
        }

        override fun nextFetch(maxLen: Int): LongRange? {
            val from = nextOffset
            if (from >= length) return null
            return from..minOf(length - 1, from + maxLen - 1L)
        }

        override fun setFetchLimitMs(ms: Long) = Unit
        override fun info(): TrackInfo = TrackInfo(
            headerReady = true, error = false, sampleRate = 48_000, channels = 2, preSkip = 0,
            clusters = 1, durationSamples = 48_000, contentLength = length,
            bytesResident = nextOffset, pcmBytes = 0, decodedUntil = 0,
        )
        override fun release() { released = true }
        override fun readBytes(offset: Long, dst: ByteArray, len: Int): Int = 0
        override fun clusterAt(sample: Long): ClusterInfo? = null
        override fun instWrite(epoch: Int, firstSample: Long, pcm: ShortArray, frames: Int, host: Boolean): Boolean = false
        override fun instReset(host: Boolean): Int = 0
        override fun instReadyUntil(from: Long, host: Boolean): Long = 0
        override fun hostInstSelected(): Boolean = false
        fun bytes(): ByteArray = data.copyOf()
    }

    private class RecordingEngine : AudioEngine {
        val tracks = Collections.synchronizedList(ArrayList<RecordingTrack>())
        @Volatile var current: RecordingTrack? = null
        override val version: String = "recording-engine"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack =
            RecordingTrack(7L, contentLength).also { tracks.add(it) }
        override fun setTrack(track: AudioTrack?, startSample: Long) { current = track as? RecordingTrack }
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) = Unit
        override fun pause(fadeMs: Int) = Unit
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus = EngineStatus(
            state = PlayState.PLAYING, buffering = false, cursor = 4_800, framesPlayed = 100, underruns = 0,
            sampleRate = 48_000, vocalMix = 0, trackId = current?.id ?: 0L, softPauses = 0,
        )
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() = Unit
        override fun close() = Unit
    }

    @Test
    fun playerStreamsSavedTrackFromOfflineFileWithoutStreamingResolver() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val audio = webmOpus("offline-song", 2048)
            val store = store(dir, RecordingDownloader({ audio })::download)
            val http = HttpClient()
            try {
                store.awaitInitialized()
                val song = Song("offline-song", "Offline Song")
                store.save(listOf(song))
                store.awaitIdle()
                assertEquals(listOf("offline-song"), store.state.value.saved.map { it.song.videoId })

                val engine = RecordingEngine()
                val yt = InnerTube(http, FilePrefs(dir.resolve("prefs.json")), jsSolver = null)
                val player = Player(yt, http, engine)
                try {
                    player.downloads = store
                    player.playSong(song)
                    val deadline = System.nanoTime() + 5_000_000_000L
                    while (engine.tracks.firstOrNull()?.nextOffset != audio.size.toLong() && System.nanoTime() < deadline) {
                        delay(20)
                    }
                    val track = engine.tracks.firstOrNull()
                    assertNotNull(track, "player must open the saved track locally")
                    assertEquals(audio.size.toLong(), track.nextOffset, "all saved bytes must be fed to the engine")
                    assertTrue(track.bytes().contentEquals(audio), "engine receives the exact saved bytes")
                    assertEquals("offline-song", player.ui.value.current?.videoId)
                } finally {
                    player.shutdown()
                }
            } finally {
                http.close()
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun budgetIsClampedAndReportedHonestly() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val free = 2L * 1024 * 1024 * 1024 + DOWNLOAD_HEADROOM_BYTES
            val store = store(dir, RecordingDownloader({ id -> webmOpus(id) })::download, freeSpace = { free })
            try {
                store.awaitInitialized()
                assertEquals(free, store.state.value.availableBytes, "availableBytes reports actual free space independently")
                assertEquals(500L * 1024 * 1024, store.state.value.maxBytes, "desktop default smart budget is 500 MiB")
                store.setMaxBytes(99L * 1024 * 1024 * 1024)
                store.awaitIdle()
                assertEquals(10L * 1024 * 1024 * 1024, store.state.value.maxBytes, "maximum smart budget is 10 GiB, never disk-capped")
                assertEquals(free, store.state.value.availableBytes, "availableBytes stays actual free space")
                store.setMaxBytes(1L)
                store.awaitIdle()
                assertEquals(100L * 1024 * 1024, store.state.value.maxBytes, "minimum smart budget is 100 MiB")
                store.setMaxBytes(512L * 1024 * 1024)
                store.awaitIdle()
                assertEquals(512L * 1024 * 1024, store.state.value.maxBytes, "configured target is preserved without whole-GB snapping")
                assertEquals(free, store.state.value.availableBytes, "availableBytes stays actual free space")
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }
}
