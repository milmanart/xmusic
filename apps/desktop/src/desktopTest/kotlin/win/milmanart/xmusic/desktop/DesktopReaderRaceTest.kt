package win.milmanart.xmusic.desktop

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.audio.ADTS_LC
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.CachedAudioProbe
import win.milmanart.xmusic.audio.ClusterInfo
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.FLAC
import win.milmanart.xmusic.audio.LocalDecoderException
import win.milmanart.xmusic.audio.MP3
import win.milmanart.xmusic.audio.MP4_LC
import win.milmanart.xmusic.audio.OGG_OPUS
import win.milmanart.xmusic.audio.OGG_VORBIS
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.audio.PROBE_INVALID
import win.milmanart.xmusic.audio.TrackInfo
import win.milmanart.xmusic.audio.WAV
import win.milmanart.xmusic.audio.WEBM_OPUS
import win.milmanart.xmusic.innertube.AudioFormat
import win.milmanart.xmusic.innertube.FileIdentity
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.DOWNLOAD_HEADROOM_BYTES
import win.milmanart.xmusic.player.DownloadedStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class DesktopReaderRaceTest {
    private val maskAll = WEBM_OPUS or MP4_LC or WAV or FLAC or MP3 or ADTS_LC or OGG_OPUS or OGG_VORBIS

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-reader-race-")

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        runCatching {
            Files.walk(dir).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
            }
        }
    }

    private fun fileKey(id: String): String =
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun downloadsDir(dir: Path): Path = dir.resolve("downloads")

    private fun audioFile(dir: Path, id: String): Path = downloadsDir(dir).resolve("${fileKey(id)}.audio")

    private fun webmBytes(tag: String, payloadSize: Int = 64): ByteArray {
        val header = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + "A_OPUS".toByteArray(Charsets.US_ASCII)
        val body = ByteArray(payloadSize) { i -> ((tag.hashCode() + i) and 0xFF).toByte() }
        return header + tag.toByteArray(Charsets.US_ASCII) + body
    }

    private fun wavBytes(tag: String, payload: Int = 24): ByteArray =
        "WAVDATA".toByteArray(Charsets.US_ASCII) + tag.toByteArray(Charsets.US_ASCII) + ByteArray(payload) { it.toByte() }

    private fun vorbisBytes(tag: String): ByteArray =
        "OggS-vorbis".toByteArray(Charsets.US_ASCII) + tag.toByteArray(Charsets.US_ASCII) + ByteArray(24) { 3 }

    private fun aacBytes(tag: String): ByteArray =
        "ftypmp42".toByteArray(Charsets.US_ASCII) + tag.toByteArray(Charsets.US_ASCII) + ByteArray(64) { 9 }

    private fun contentProbe(): (Path, Long) -> CachedAudioProbe = { path, bytes ->
        val head = runCatching { Files.newInputStream(path).use { it.readNBytes(32) } }.getOrDefault(ByteArray(0))
        val text = String(head, Charsets.ISO_8859_1)
        when {
            text.startsWith("WAVDATA") -> CachedAudioProbe(WAV, 44_100, 2, 480_000, 0)
            text.startsWith("OggS-vorbis") -> CachedAudioProbe(OGG_VORBIS, 44_100, 2, 88_200, 0)
            text.contains("ftyp") -> CachedAudioProbe(MP4_LC, 44_100, 2, 44_100, 0)
            head.size >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
                head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() && text.contains("A_OPUS") ->
                CachedAudioProbe(WEBM_OPUS, 48_000, 2, 48_000, 0)
            else -> if (bytes > 0) CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID) else CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        }
    }

    private inner class RecordingDownloader(private val dataFor: (String) -> ByteArray = { id -> webmBytes(id) }) {
        val requested: MutableList<String> = Collections.synchronizedList(ArrayList())
        val calls: Int get() = requested.size

        val download: suspend (String, Quality, Long, (ByteArray, Int) -> Unit) -> Long =
            { id, _, maxBytes, write ->
                requested.add(id)
                val data = dataFor(id)
                if (data.size > maxBytes) {
                    0L
                } else {
                    var off = 0
                    while (off < data.size) {
                        val n = minOf(32, data.size - off)
                        write(data.copyOfRange(off, off + n), n)
                        off += n
                    }
                    data.size.toLong()
                }
            }
    }

    private class LocalCall(val engine: AudioEngine, val path: Path, val bytes: Long, val kind: Int)

    private class FakeAudioTrack : AudioTrack {
        @Volatile var released = false
        override val id: Long = 77L
        override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Int = 0
        override fun nextFetch(maxLen: Int): LongRange? = null
        override fun setFetchLimitMs(ms: Long) = Unit
        override fun info(): TrackInfo = TrackInfo(
            headerReady = true, error = false, sampleRate = 48_000, channels = 2, preSkip = 0,
            clusters = 0, durationSamples = 0, contentLength = 0, bytesResident = 0,
            pcmBytes = 0, decodedUntil = 0,
        )
        override fun release() { released = true }
        override fun readBytes(offset: Long, dst: ByteArray, len: Int): Int = 0
        override fun clusterAt(sample: Long): ClusterInfo? = null
        override fun instWrite(epoch: Int, firstSample: Long, pcm: ShortArray, frames: Int, host: Boolean): Boolean = false
        override fun instReset(host: Boolean): Int = 0
        override fun instReadyUntil(from: Long, host: Boolean): Long = 0
        override fun hostInstSelected(): Boolean = false
    }

    private class FakeEngine : AudioEngine {
        override val version: String = "fake"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = FakeAudioTrack()
        override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) = Unit
        override fun pause(fadeMs: Int) = Unit
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus = EngineStatus(
            state = PlayState.PAUSED, buffering = false, cursor = 0, framesPlayed = 0, underruns = 0,
            sampleRate = 48_000, vocalMix = 0, trackId = 0, softPauses = 0,
        )
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() = Unit
        override fun close() = Unit
    }

    private fun store(
        dir: Path,
        downloader: RecordingDownloader,
        toasts: MutableList<String> = ArrayList(),
        mask: Int = maskAll,
        freeSpace: () -> Long = { 10L * DesktopDownloads.MAX_TRACK_FILE_BYTES + DOWNLOAD_HEADROOM_BYTES },
        localCreator: ((AudioEngine, Path, Long, Int) -> AudioTrack)? = null,
    ): DesktopDownloads = DesktopDownloads(
        profileDir = dir,
        downloadAudio = downloader.download,
        qualityProvider = { Quality.HIGH },
        toast = { toasts.add(it) },
        freeSpace = { freeSpace() },
        maskProvider = { mask },
        cachedProbe = contentProbe(),
        localTrackCreator = localCreator ?: { _, _, _, _ -> fail("unexpected local track creation") },
    )

    private fun detailedStore(
        dir: Path,
        data: ByteArray,
        fmt: AudioFormat,
        calls: MutableList<String> = ArrayList(),
    ): DesktopDownloads = DesktopDownloads(
        profileDir = dir,
        downloadAudio = { _, _, _, _ -> 0L },
        qualityProvider = { Quality.HIGH },
        toast = {},
        freeSpace = { 10L * DesktopDownloads.MAX_TRACK_FILE_BYTES + DOWNLOAD_HEADROOM_BYTES },
        downloadDetailed = { videoId, _, _, _, write ->
            calls.add(videoId)
            var off = 0
            while (off < data.size) {
                val n = minOf(32, data.size - off)
                write(data.copyOfRange(off, off + n), n)
                off += n
            }
            DownloadedStream(data.size.toLong(), fmt, FileIdentity(videoId, fmt.itag, fmt.codec, fmt.container, fmt.profile, data.size.toLong(), 0L, "v1"))
        },
        maskProvider = { maskAll },
        cachedProbe = contentProbe(),
    )

    private fun writeIndexRow(
        dir: Path,
        id: String,
        bytes: Long,
        format: AudioFormat,
        source: String = "network",
        manual: Boolean = true,
    ) {
        Files.createDirectories(downloadsDir(dir))
        val formatJson = buildString {
            append("{\"codec\":\"").append(format.codec).append("\",\"container\":\"").append(format.container)
            append("\",\"itag\":").append(format.itag).append(",\"kbps\":").append(format.kbps)
            append(",\"sampleRateHz\":").append(format.sampleRateHz).append(",\"profile\":\"").append(format.profile).append("\"}")
        }
        val raw = """
            {
              "version": 2,
              "smart": false,
              "maxBytes": 524288000,
              "budgetConfigured": false,
              "saved": {
                "$id": {
                  "song": {"video_id": "$id", "title": "Local"},
                  "bytes": $bytes,
                  "manual": $manual,
                  "source": "$source",
                  "format": $formatJson
                }
              },
              "groups": {},
              "plays": {}
            }
        """.trimIndent()
        Files.writeString(downloadsDir(dir).resolve("index.json"), raw, Charsets.UTF_8)
    }

    @Test
    fun twoReadersRemoveHidesAtCommitAndOnlyLastCloseDeletes() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val downloader = RecordingDownloader()
            val store = store(dir, downloader)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("busy", "Busy"), Song("other", "Other")), group = "g", title = "G")
                store.awaitIdle()
                val r1 = assertNotNull(store.open("busy"))
                val r2 = assertNotNull(store.open("busy"))
                val file = audioFile(dir, "busy")

                store.remove("busy")
                store.awaitIdle()
                assertEquals(listOf("other"), store.state.value.saved.map { it.song.videoId })
                assertEquals(listOf("other"), store.state.value.groups["g"]?.ids)
                assertNull(store.open("busy"), "removed row cannot be reopened before resurrection")
                assertTrue(Files.exists(file), "deferred physical deletion keeps the held file")
                val idx = Files.readString(downloadsDir(dir).resolve("index.json"))
                assertFalse(idx.contains("\"busy\""), "row and group membership hidden at durable commit")

                val buf = ByteArray(4)
                r1.read(0, buf, 4)
                assertTrue(buf.contentEquals(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())))
                r2.read(0, buf, 4)
                r1.close()
                assertTrue(Files.exists(file), "second reader still holds the file")
                r1.close() // idempotent
                r2.close()
                assertFalse(Files.exists(file), "last reader close removes the deferred file")
                r2.close()
                assertTrue(Files.exists(audioFile(dir, "other")))
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun pausedAndPreloadedSlotsResurrectSameFormatWithoutTransfer() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val downloader = RecordingDownloader()
            val store = store(dir, downloader)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("slot", "Slot")))
                store.awaitIdle()
                val original = Files.readAllBytes(audioFile(dir, "slot"))
                val paused = assertNotNull(store.open("slot")) // currently playing paused slot
                val preloaded = assertNotNull(store.open("slot")) // preloaded next slot
                assertEquals(1, downloader.calls)

                store.remove("slot")
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                assertTrue(Files.exists(audioFile(dir, "slot")))
                paused.close()
                assertTrue(Files.exists(audioFile(dir, "slot")), "preloaded slot still holds the file")

                // Resave while the preloaded reader is open: same-file resurrection cancels the pending delete.
                store.save(listOf(Song("slot", "Slot")))
                store.awaitIdle()
                val resurrected = assertNotNull(store.state.value.saved.singleOrNull())
                assertEquals("opus", resurrected.format?.codec)
                assertEquals("webm", resurrected.format?.container)
                assertEquals("network", resurrected.source)
                assertEquals(1, downloader.calls, "resurrection uses the intact file, no transfer")
                assertTrue(Files.readAllBytes(audioFile(dir, "slot")).contentEquals(original))
                val fresh = assertNotNull(store.open("slot"))
                preloaded.close()
                assertTrue(Files.exists(audioFile(dir, "slot")), "old preloaded close must not delete resurrected file")
                fresh.close()
                assertTrue(Files.exists(audioFile(dir, "slot")))
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun createLocalTrackDelegatesForSupportedKindsHoldsLeaseAndReturnsNullForSparseKinds() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            // WAV row: local delegation and lease.
            Files.createDirectories(downloadsDir(dir))
            val wav = wavBytes("local")
            Files.write(audioFile(dir, "local-wav"), wav)
            writeIndexRow(dir, "local-wav", wav.size.toLong(), AudioFormat("pcm", "wav", 0, 0, 44_100, ""), source = "folder")
            val calls = ArrayList<LocalCall>()
            val fakeTrack = FakeAudioTrack()
            val engine = FakeEngine()
            val store = store(dir, RecordingDownloader(), localCreator = { e, p, b, k ->
                calls.add(LocalCall(e, p, b, k))
                fakeTrack
            })
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.awaitIdle()
                val handle = assertNotNull(store.open("local-wav"))
                assertEquals(AudioFormat("pcm", "wav", 0, 0, 44_100, ""), handle.format)
                val track = assertNotNull(handle.createLocalTrack(engine))
                assertTrue(track === fakeTrack)
                assertEquals(1, calls.size)
                assertTrue(calls.single().engine === engine)
                assertEquals(audioFile(dir, "local-wav"), calls.single().path)
                assertEquals(wav.size.toLong(), calls.single().bytes)
                assertEquals(WAV, calls.single().kind)

                // Active OfflineFile lease: removal is deferred while the slot holds the file.
                store.remove("local-wav")
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                assertTrue(Files.exists(audioFile(dir, "local-wav")))

                // Missing decoder bit after the fact makes the mandatory local decoder unavailable.
                store.refreshDecoderAvailability(WEBM_OPUS)
                store.awaitIdle()
                val failed = runCatching { handle.createLocalTrack(engine) }
                assertTrue(failed.exceptionOrNull() is LocalDecoderException, "missing local decoder raises typed error")
                assertEquals(1, calls.size, "decoder-unavailable call is not delegated")

                handle.close()
                assertFalse(Files.exists(audioFile(dir, "local-wav")), "closing the lease releases deferred delete")
            } finally {
                store.closeAndJoin()
            }

            // WebM and MP4 return null for D's sparse feeding without calling the local creator.
            val dir2 = tempDir()
            try {
                val calls2 = ArrayList<LocalCall>()
                val downloader2 = RecordingDownloader()
                val store2 = store(dir2, downloader2, localCreator = { e, p, b, k ->
                    calls2.add(LocalCall(e, p, b, k))
                    FakeAudioTrack()
                })
                try {
                    assertEquals(DownloadsInitState.READY, store2.awaitInitialized())
                    store2.save(listOf(Song("webm-row", "WebM")))
                    store2.awaitIdle()
                    val webmHandle = assertNotNull(store2.open("webm-row"))
                    assertNull(webmHandle.createLocalTrack(engine), "WebM stays on sparse range-fed path")
                    webmHandle.close()
                    assertEquals(0, calls2.size)
                } finally {
                    store2.closeAndJoin()
                }

                val dir3 = tempDir()
                try {
                    Files.createDirectories(downloadsDir(dir3))
                    val aac = aacBytes("aac-row")
                    Files.write(audioFile(dir3, "aac-row"), aac)
                    writeIndexRow(dir3, "aac-row", aac.size.toLong(), AudioFormat("aac", "mp4", 140, 128, 44_100, "lc"))
                    val store3 = store(dir3, RecordingDownloader(), localCreator = { e, p, b, k ->
                        calls2.add(LocalCall(e, p, b, k))
                        FakeAudioTrack()
                    })
                    try {
                        assertEquals(DownloadsInitState.READY, store3.awaitInitialized())
                        store3.awaitIdle()
                        val handle = assertNotNull(store3.open("aac-row"))
                        assertEquals(AudioFormat("aac", "mp4", 140, 128, 44_100, "lc"), handle.format)
                        assertNull(handle.createLocalTrack(engine), "MP4 stays on sparse range-fed path")
                        handle.close()
                        assertEquals(0, calls2.size)
                    } finally {
                        store3.closeAndJoin()
                    }
                } finally {
                    deleteRecursively(dir3)
                }
            } finally {
                deleteRecursively(dir2)
            }

            // Ogg Vorbis local kind delegates with its own single bit too.
            val dir4 = tempDir()
            try {
                Files.createDirectories(downloadsDir(dir4))
                val vorbis = vorbisBytes("vorbis")
                Files.write(audioFile(dir4, "vorbis-row"), vorbis)
                writeIndexRow(dir4, "vorbis-row", vorbis.size.toLong(), AudioFormat("vorbis", "ogg", 0, 0, 44_100, ""))
                val calls4 = ArrayList<LocalCall>()
                val store4 = store(dir4, RecordingDownloader(), localCreator = { e, p, b, k ->
                    calls4.add(LocalCall(e, p, b, k))
                    FakeAudioTrack()
                })
                try {
                    assertEquals(DownloadsInitState.READY, store4.awaitInitialized())
                    store4.awaitIdle()
                    val handle = assertNotNull(store4.open("vorbis-row"))
                    assertNotNull(handle.createLocalTrack(engine))
                    assertEquals(OGG_VORBIS, calls4.single().kind)
                    handle.close()
                } finally {
                    store4.closeAndJoin()
                }
            } finally {
                deleteRecursively(dir4)
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun deferredDeleteRetriesBoundedAfterLastCloseAndRefresh() = runBlocking<Unit> {
        if (DesktopOs.current() != DesktopOs.WINDOWS) return@runBlocking
        val dir = tempDir()
        try {
            val downloader = RecordingDownloader()
            val store = store(dir, downloader)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("mapped", "Mapped"), Song("refresh", "Refresh")))
                store.awaitIdle()

                // Simulate a lingering native mapping blocking physical deletion: DOS readonly blocks DeleteFileW.
                val mapped = audioFile(dir, "mapped")
                Files.setAttribute(mapped, "dos:readonly", true)
                val handle = assertNotNull(store.open("mapped"))
                store.remove("mapped")
                store.awaitIdle()
                assertTrue(store.state.value.saved.none { it.song.videoId == "mapped" })
                handle.close()
                assertTrue(Files.exists(mapped), "failed immediate delete retains pending delete")
                delay(120)
                assertTrue(Files.exists(mapped), "still blocked while the mapping/readonly persists")
                // Releasing the simulated mapping lets the bounded deferred retry finish without a new save.
                Files.setAttribute(mapped, "dos:readonly", false)
                val deadline = System.nanoTime() + 3_000_000_000L
                while (Files.exists(mapped) && System.nanoTime() < deadline) delay(30)
                assertFalse(Files.exists(mapped), "bounded retry removes the file after the reader/mapping releases")
                store.awaitIdle()
                assertEquals(listOf("refresh"), store.state.value.saved.map { it.song.videoId })

                // Explicit refresh/retry path.
                val refreshFile = audioFile(dir, "refresh")
                Files.setAttribute(refreshFile, "dos:readonly", true)
                val refreshHandle = assertNotNull(store.open("refresh"))
                store.remove("refresh")
                store.awaitIdle()
                refreshHandle.close()
                assertTrue(Files.exists(refreshFile))
                Files.setAttribute(refreshFile, "dos:readonly", false)
                store.refreshStorage()
                store.awaitIdle()
                assertFalse(Files.exists(refreshFile), "refresh retries pending deletes")
                assertTrue(store.state.value.saved.isEmpty())
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun resurrectionReusesSameFormatAndSourceWithoutDetailedTransfer() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val fmt = AudioFormat("aac", "mp4", 140, 128, 44_100, "lc")
            val data = aacBytes("aac-res")
            val calls = ArrayList<String>()
            val store = detailedStore(dir, data, fmt, calls)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("aac-res", "AAC")))
                store.awaitIdle()
                assertEquals(1, calls.size)
                val old = assertNotNull(store.open("aac-res"))
                val original = Files.readAllBytes(audioFile(dir, "aac-res"))
                store.remove("aac-res")
                store.awaitIdle()
                store.save(listOf(Song("aac-res", "AAC")))
                store.awaitIdle()
                assertEquals(1, calls.size, "same-file resurrection must not transfer")
                val row = assertNotNull(store.state.value.saved.singleOrNull())
                assertEquals(fmt, row.format)
                assertEquals("network", row.source)
                assertTrue(Files.readAllBytes(audioFile(dir, "aac-res")).contentEquals(original))
                old.close()
                assertTrue(Files.exists(audioFile(dir, "aac-res")))
                val current = assertNotNull(store.open("aac-res"))
                assertEquals(fmt, current.format)
                current.close()
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun failedIndexPersistRollsBackReplacementAndRemovalStaging() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val downloader = RecordingDownloader()
            val store = store(dir, downloader)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("rep", "Replacement")))
                store.awaitIdle()
                val dest = audioFile(dir, "rep")
                val rowBefore = assertNotNull(store.state.value.saved.singleOrNull())
                // Replace cached bytes with same-length invalid content so validation fails and a replacement stages.
                val invalid = ByteArray(rowBefore.bytes.toInt()) { 0x11 }
                Files.write(dest, invalid)
                val indexFile = downloadsDir(dir).resolve("index.json")
                Files.delete(indexFile)
                Files.createDirectories(indexFile)
                Files.writeString(indexFile.resolve("block"), "x")

                store.save(listOf(Song("rep", "Replacement")))
                store.awaitIdle()
                val after = assertNotNull(store.state.value.saved.singleOrNull())
                assertEquals(rowBefore.bytes, after.bytes)
                assertTrue(Files.readAllBytes(dest).contentEquals(invalid), "failed index persist restores the previous file copy")
                assertFalse(Files.exists(dest.resolveSibling(dest.fileName.toString() + ".part")))
                assertEquals(0L, Files.list(downloadsDir(dir)).use { s ->
                    s.filter {
                        val name = it.fileName.toString()
                        name.endsWith(".part") || name.endsWith(".rollback") || name.endsWith(".remove")
                    }.count()
                }, "no staged rollback files remain after rollback")
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }

        // Removal rollback keeps the good manual file and row reachable; retry after unblocking succeeds.
        val dir2 = tempDir()
        try {
            val downloader = RecordingDownloader()
            val store = store(dir2, downloader)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("good", "Good")), group = "g", title = "G")
                store.awaitIdle()
                val file = audioFile(dir2, "good")
                val original = Files.readAllBytes(file)
                val indexFile = downloadsDir(dir2).resolve("index.json")
                Files.delete(indexFile)
                Files.createDirectories(indexFile)
                Files.writeString(indexFile.resolve("block"), "x")

                store.remove("good")
                store.awaitIdle()
                assertEquals(listOf("good"), store.state.value.saved.map { it.song.videoId })
                assertEquals(listOf("good"), store.state.value.groups["g"]?.ids)
                assertTrue(Files.readAllBytes(file).contentEquals(original), "removal rollback restores the good manual file")
                assertEquals(0L, Files.list(downloadsDir(dir2)).use { s ->
                    s.filter { it.fileName.toString().endsWith(".remove") || it.fileName.toString().endsWith(".part") }.count()
                })

                // Unblock the index write path and retry removal.
                Files.delete(indexFile.resolve("block"))
                Files.delete(indexFile)
                store.remove("good")
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                assertFalse(Files.exists(file))
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir2)
        }
    }

    @Test
    fun processRestartCleansOrphanedPendingDeletesAndStagedPartsWhilePreservingLiveRows() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val downloader = RecordingDownloader()
            val first = store(dir, downloader)
            var heldHandle: win.milmanart.xmusic.player.OfflineFile? = null
            try {
                assertEquals(DownloadsInitState.READY, first.awaitInitialized())
                first.save(listOf(Song("live", "Live"), Song("removed", "Removed")), group = "g", title = "G")
                first.awaitIdle()
                heldHandle = assertNotNull(first.open("removed"))
                first.remove("removed")
                first.awaitIdle()
                assertTrue(Files.exists(audioFile(dir, "live")))
                assertTrue(Files.exists(audioFile(dir, "removed")), "pending-delete file remains while handle is open")
                // Stale in-flight part left as a crash simulation.
                Files.writeString(downloadsDir(dir).resolve("stale.part"), "partial")
            } finally {
                first.closeAndJoin()
            }
            // Simulate process restart: new store instance over the same healthy profile.
            val second = store(dir, RecordingDownloader { _, -> error("no network on restart") })
            try {
                assertEquals(DownloadsInitState.READY, second.awaitInitialized())
                second.awaitIdle()
                assertEquals(listOf("live"), second.state.value.saved.map { it.song.videoId })
                assertEquals(listOf("live"), second.state.value.groups["g"]?.ids)
                assertFalse(Files.exists(downloadsDir(dir).resolve("stale.part")), "stale part cleaned on restart")
                assertFalse(Files.exists(audioFile(dir, "removed")), "orphaned pending-delete file cleaned on restart")
                val handle = assertNotNull(second.open("live"))
                handle.close()
            } finally {
                runCatching { heldHandle?.close() }
                second.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }
}
