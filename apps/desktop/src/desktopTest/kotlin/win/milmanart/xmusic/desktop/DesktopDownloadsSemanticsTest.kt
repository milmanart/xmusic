package win.milmanart.xmusic.desktop

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import win.milmanart.xmusic.audio.CachedAudioProbe
import win.milmanart.xmusic.audio.MP4_LC
import win.milmanart.xmusic.audio.PROBE_INVALID
import win.milmanart.xmusic.audio.WEBM_OPUS
import win.milmanart.xmusic.innertube.AudioFormat
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.DOWNLOAD_HEADROOM_BYTES
import win.milmanart.xmusic.player.MONTH_MS
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DesktopDownloadsSemanticsTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-semantics-")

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

    private fun webmOpus(tag: String, payloadSize: Int = 64): ByteArray {
        val header = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + "A_OPUS".toByteArray(Charsets.US_ASCII)
        val body = ByteArray(payloadSize) { i -> ((tag.hashCode() + i) and 0xFF).toByte() }
        return header + tag.toByteArray(Charsets.US_ASCII) + body
    }

    /** Supports fake large lengths on disk without allocating sparse clusters. */
    private fun writeSparseAudio(dir: Path, id: String, size: Long, prefix: ByteArray) {
        Files.createDirectories(downloadsDir(dir))
        val path = audioFile(dir, id)
        FileChannel.open(
            path,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
            StandardOpenOption.SPARSE,
        ).use { ch ->
            if (prefix.isNotEmpty()) ch.write(ByteBuffer.wrap(prefix), 0)
            if (size > prefix.size.toLong()) {
                ch.write(ByteBuffer.wrap(byteArrayOf(0x5A)), size - 1L)
            }
        }
        assertEquals(size, Files.size(path))
    }

    private fun writeAacLike(dir: Path, id: String, size: Long, tag: String = id) {
        val prefix = "ftypmp42".toByteArray(Charsets.US_ASCII) + tag.toByteArray(Charsets.US_ASCII)
        if (size <= 4L * 1024 * 1024) {
            Files.createDirectories(downloadsDir(dir))
            val data = ByteArray(size.toInt()) { i -> if (i < prefix.size) prefix[i] else 0 }
            Files.write(audioFile(dir, id), data)
            assertEquals(size, Files.size(audioFile(dir, id)))
        } else {
            writeSparseAudio(dir, id, size, prefix)
        }
    }

    private fun contentProbe(): (Path, Long) -> CachedAudioProbe = { path, bytes ->
        val head = runCatching { Files.newInputStream(path).use { it.readNBytes(32) } }.getOrDefault(ByteArray(0))
        val text = String(head, Charsets.ISO_8859_1)
        when {
            text.contains("ftyp") || text.contains("styp") -> CachedAudioProbe(MP4_LC, 44_100, 2, 44_100, 0)
            head.size >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
                head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() && text.contains("A_OPUS") ->
                CachedAudioProbe(WEBM_OPUS, 48_000, 2, 48_000, 0)
            else -> if (bytes > 0) CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID) else CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        }
    }

    private data class SeedRow(
        val bytes: Long,
        val manual: Boolean,
        val format: AudioFormat = AudioFormat("opus", "webm", 0),
        val source: String = "network",
        val title: String = "",
    )

    private fun writeIndex(
        dir: Path,
        smart: Boolean = false,
        maxBytes: Long = DEFAULT_SMART_BYTES,
        budgetConfigured: Boolean = false,
        saved: Map<String, SeedRow> = emptyMap(),
        groups: Map<String, Pair<String, List<String>>> = emptyMap(),
        plays: Map<String, List<Long>> = emptyMap(),
    ) {
        val downloads = downloadsDir(dir)
        Files.createDirectories(downloads)
        val root = buildJsonObject {
            put("version", 2)
            put("smart", smart)
            put("maxBytes", maxBytes)
            put("budgetConfigured", budgetConfigured)
            put("saved", buildJsonObject {
                for ((id, row) in saved) {
                    put(id, buildJsonObject {
                        put("song", buildJsonObject {
                            put("video_id", id)
                            put("title", row.title.ifBlank { "Title $id" })
                        })
                        put("bytes", row.bytes)
                        put("manual", row.manual)
                        put("source", row.source)
                        put("format", buildJsonObject {
                            put("codec", row.format.codec)
                            put("container", row.format.container)
                            put("itag", row.format.itag)
                            put("kbps", row.format.kbps)
                            put("sampleRateHz", row.format.sampleRateHz)
                            put("profile", row.format.profile)
                        })
                    })
                }
            })
            put("groups", buildJsonObject {
                for ((gid, entry) in groups) {
                    put(gid, buildJsonObject {
                        put("title", entry.first)
                        put("ids", buildJsonArray { entry.second.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                    })
                }
            })
            put("plays", buildJsonObject {
                for ((id, times) in plays) {
                    put(id, buildJsonObject {
                        put("song", buildJsonObject {
                            put("video_id", id)
                            put("title", "Title $id")
                        })
                        put("times", buildJsonArray { times.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                    })
                }
            })
        }
        Files.writeString(downloads.resolve("index.json"), root.toString(), Charsets.UTF_8)
    }

    private fun indexJson(dir: Path): JsonObject =
        Json.parseToJsonElement(Files.readString(downloadsDir(dir).resolve("index.json"))).jsonObject

    private class RecordingDownloader(
        private val bytesFor: (String, Long) -> ByteArray? = { id, _ -> null },
    ) {
        val requested: MutableList<String> = Collections.synchronizedList(ArrayList())
        val calls: Int get() = requested.size

        val download: suspend (String, Quality, Long, (ByteArray, Int) -> Unit) -> Long =
            { id, _, maxBytes, write ->
                requested.add(id)
                val data = bytesFor(id, maxBytes)
                if (data == null || data.size > maxBytes) {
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

    private fun store(
        dir: Path,
        downloader: RecordingDownloader,
        toasts: MutableList<String> = ArrayList(),
        nowMs: () -> Long = { System.currentTimeMillis() },
        freeSpace: () -> Long = { 10L * GiB },
        perTrackMaxBytes: Long = DesktopDownloads.MAX_TRACK_FILE_BYTES,
        probe: (Path, Long) -> CachedAudioProbe = contentProbe(),
    ): DesktopDownloads = DesktopDownloads(
        profileDir = dir,
        downloadAudio = downloader.download,
        qualityProvider = { Quality.HIGH },
        toast = { toasts.add(it) },
        nowMs = nowMs,
        freeSpace = { freeSpace() },
        perTrackMaxBytes = perTrackMaxBytes,
        cachedProbe = probe,
    )

    private fun audioSize(id: String, dir: Path): Long = Files.size(audioFile(dir, id))

    @Test
    fun desktopBudgetConstantsAndCapBoundaries() {
        assertEquals(1_048_576L, MiB)
        assertEquals(1_073_741_824L, GiB)
        assertEquals(100L * MiB, clampSmartBytes(1L))
        assertEquals(100L * MiB, clampSmartBytes(50L * MiB))
        assertEquals(500L * MiB, clampSmartBytes(500L * MiB))
        assertEquals(512L * MiB, clampSmartBytes(512L * MiB))
        assertEquals(10L * GiB, clampSmartBytes(10L * GiB))
        assertEquals(10L * GiB, clampSmartBytes(99L * GiB))
        assertEquals(25, smartTrackCap(100L * MiB))
        assertEquals(25, smartTrackCap(500L * MiB))
        assertEquals(25, smartTrackCap(512L * MiB))
        assertEquals(51, smartTrackCap(GiB))
        assertEquals(512, smartTrackCap(10L * GiB))
        assertEquals(512, smartTrackCap(99L * GiB))
        val cache = HashMap<String, win.milmanart.xmusic.player.Plays>()
        val now = 1_000_000_000_000L
        cache["x"] = win.milmanart.xmusic.player.Plays(Song("x", "X"), listOf(now - MONTH_MS, now - MONTH_MS + 1))
        assertEquals(listOf(now - MONTH_MS + 1), pruneExpiredPlays(cache, now)["x"]?.times)
    }

    @Test
    fun manualOutsideTargetBesideFullSmartBudgetAndActualFreeBytes() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val now = 2_000_000_000_000L
            val manualBytes = 800L * MiB
            val smartBytes = 500L * MiB
            writeAacLike(dir, "manual-big", manualBytes, "manual-big")
            writeSparseAudio(dir, "smart-big", smartBytes, "ftypmp42smart".toByteArray(Charsets.US_ASCII))
            writeIndex(
                dir,
                smart = true,
                maxBytes = 500L * MiB,
                budgetConfigured = false,
                saved = mapOf(
                    "manual-big" to SeedRow(manualBytes, manual = true, format = AudioFormat("aac", "mp4", 140, 128, 44_100, "lc")),
                    "smart-big" to SeedRow(smartBytes, manual = false, format = AudioFormat("aac", "mp4", 140, 128, 44_100, "lc")),
                ),
                plays = mapOf("smart-big" to listOf(now - 1_000L)),
            )
            val free = 10L * GiB
            val downloader = RecordingDownloader { id, _ -> webmOpus(id) }
            val store = store(dir, downloader, nowMs = { now }, freeSpace = { free })
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.awaitIdle()
                val state = store.state.value
                assertEquals(500L * MiB, state.maxBytes, "default smart target is 500 MiB")
                assertEquals(free, state.availableBytes, "availableBytes is actual usable free space, never free + manual")
                assertEquals(smartBytes, state.smartBytes, "only smart rows count toward smartBytes")
                assertEquals(manualBytes, state.manualBytes)
                assertEquals(1, state.manualCount)
                assertEquals(2, state.saved.size)

                // A manual save outside the 500 MiB smart target still succeeds within file cap and disk reserve.
                store.save(listOf(Song("extra-manual", "Extra")))
                store.awaitIdle()
                val after = store.state.value
                val extra = assertNotNull(after.saved.firstOrNull { it.song.videoId == "extra-manual" })
                assertTrue(extra.manual)
                assertEquals(2, after.manualCount)
                assertEquals(manualBytes + extra.bytes, after.manualBytes)
                assertEquals(smartBytes, after.smartBytes)
                assertEquals(1, downloader.calls)
                assertTrue(after.saved.any { it.song.videoId == "smart-big" }, "manual save never evicts smart/manual rows")
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun smartCapBoundaryKeepsHighestRankedWithin25AndUsesDeterministicIdTiebreak() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val now = 3_000_000_000_000L
            val ids = (0 until 26).map { "cap-%02d".format(it) }
            val plays = ids.associateWith { id -> List(4) { i -> now - 10_000L + i } }
            writeIndex(dir, smart = true, maxBytes = 500L * MiB, budgetConfigured = false, plays = plays)
            val downloader = RecordingDownloader { id, _ -> webmOpus(id) }
            val store = store(dir, downloader, nowMs = { now })
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.smart(true)
                store.awaitIdle()
                val saved = store.state.value.saved
                assertEquals(25, saved.size, "500 MiB caps smart tracks at 25")
                assertTrue(saved.all { !it.manual })
                assertEquals(ids.take(25), downloader.requested.toList(), "ties resolve by deterministic videoId asc")
                assertFalse(saved.any { it.song.videoId == "cap-25" })
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun smallerCandidateAfterOversizedStillFitsRemainingBudget() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val now = 4_000_000_000_000L
            val plays = mapOf(
                "big" to List(6) { i -> now - 5_000L + i },
                "small" to List(4) { i -> now - 4_000L + i },
            )
            writeIndex(dir, smart = true, plays = plays)
            val downloader = RecordingDownloader { id, _ ->
                if (id == "big") null else webmOpus(id)
            }
            val store = store(dir, downloader, nowMs = { now })
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.smart(true)
                store.awaitIdle()
                assertEquals(listOf("big", "small"), downloader.requested.toList())
                val saved = store.state.value.saved
                assertEquals(listOf("small"), saved.map { it.song.videoId })
                assertFalse(saved.single().manual)
                assertEquals(audioSize("small", dir), store.state.value.smartBytes)
                assertEquals(saved.single().bytes, store.state.value.smartBytes, "remaining bytes update only on success")
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun rolling30DayAddKeepBoundaryAndDeterministicRanking() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val now = 5_000_000_000_000L
            val keepBytes = webmOpus("keep1").size.toLong()
            Files.createDirectories(downloadsDir(dir))
            Files.write(audioFile(dir, "keep1"), webmOpus("keep1"))
            writeIndex(
                dir,
                smart = true,
                saved = mapOf(
                    "keep1" to SeedRow(keepBytes, manual = false),
                    "boundary" to SeedRow(keepBytes, manual = false),
                    "zero" to SeedRow(keepBytes, manual = false),
                ),
                plays = mapOf(
                    "keep1" to listOf(now - 1_000L),
                    "boundary" to List(4) { now - MONTH_MS },
                    "freshEdge" to List(4) { i -> now - MONTH_MS + 1 + i },
                    "add4" to List(4) { i -> now - 2_000L + i },
                    "add3" to List(3) { i -> now - 1_500L + i },
                ),
            )
            val downloader = RecordingDownloader { id, _ -> webmOpus(id) }
            val store = store(dir, downloader, nowMs = { now })
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                // Startup prune: strict > now - MONTH_MS drops boundary/zero rows, keeps keep1 only.
                assertEquals(listOf("keep1"), store.state.value.saved.map { it.song.videoId })
                assertFalse(audioFile(dir, "boundary").exists())
                assertFalse(audioFile(dir, "zero").exists())
                val playsJson = indexJson(dir)["plays"]!!.jsonObject
                assertFalse(playsJson.containsKey("boundary"))
                assertTrue(playsJson.containsKey("freshEdge"))
                store.awaitIdle()

                store.smart(true)
                store.awaitIdle()
                val savedIds = store.state.value.saved.map { it.song.videoId }.toSet()
                assertEquals(setOf("keep1", "add4", "freshEdge"), savedIds)
                // Order: add4 (newer of the two 4-play entries) then freshEdge; existing keep1 needs no download.
                assertEquals(listOf("add4", "freshEdge"), downloader.requested.toList())
                assertEquals(2, downloader.calls)
                assertFalse(store.state.value.saved.any { it.song.videoId == "add3" })
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun smartOffStopsPlaysAndFetchHonorsLimitTrimAndReenableRevalidates() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val now = 6_000_000_000_000L
            val rowSize = 40L * MiB
            val manualSize = 50L * MiB
            writeAacLike(dir, "manual", manualSize, "manual")
            writeSparseAudio(dir, "hi", rowSize, "ftypmp42hi".toByteArray(Charsets.US_ASCII))
            writeSparseAudio(dir, "mid", rowSize, "ftypmp42mid".toByteArray(Charsets.US_ASCII))
            writeSparseAudio(dir, "lo", rowSize, "ftypmp42lo".toByteArray(Charsets.US_ASCII))
            writeIndex(
                dir,
                smart = true,
                maxBytes = 500L * MiB,
                budgetConfigured = true,
                saved = mapOf(
                    "manual" to SeedRow(manualSize, manual = true, format = AudioFormat("aac", "mp4", 140, 128, 44_100, "lc")),
                    "hi" to SeedRow(rowSize, manual = false, format = AudioFormat("aac", "mp4", 140, 128, 44_100, "lc")),
                    "mid" to SeedRow(rowSize, manual = false, format = AudioFormat("aac", "mp4", 140, 128, 44_100, "lc")),
                    "lo" to SeedRow(rowSize, manual = false, format = AudioFormat("aac", "mp4", 140, 128, 44_100, "lc")),
                ),
                plays = mapOf(
                    "hi" to List(4) { now - 3000L + it },
                    "mid" to List(2) { now - 2000L + it },
                    "lo" to listOf(now - 1000L),
                ),
            )
            val downloader = RecordingDownloader { id, _ -> webmOpus(id) }
            val store = store(dir, downloader, nowMs = { now })
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.awaitIdle()
                assertEquals(setOf("manual", "hi", "mid", "lo"), store.state.value.saved.map { it.song.videoId }.toSet())

                store.smart(false)
                store.awaitIdle()
                assertFalse(store.state.value.smart)
                assertEquals(setOf("manual", "hi", "mid", "lo"), store.state.value.saved.map { it.song.videoId }.toSet())

                // No play is counted while smart is off even with network allowed; no auto-fetch either.
                val newcomer = Song("new", "New")
                repeat(4) {
                    store.heard(newcomer, allowNetwork = true)
                    store.awaitIdle()
                }
                assertFalse(indexJson(dir)["plays"]!!.jsonObject.containsKey("new"))
                assertEquals(0, downloader.calls)
                assertEquals(setOf("manual", "hi", "mid", "lo"), store.state.value.saved.map { it.song.videoId }.toSet())

                // Explicit limit reduction while off trims lowest-ranked smart row; manual is never evicted.
                store.setMaxBytes(100L * MiB)
                store.awaitIdle()
                assertEquals(100L * MiB, store.state.value.maxBytes)
                assertEquals(setOf("manual", "hi", "mid"), store.state.value.saved.map { it.song.videoId }.toSet())
                assertFalse(audioFile(dir, "lo").exists(), "trimmed lowest-ranked smart file is deleted")
                assertTrue(audioFile(dir, "manual").exists(), "manual file survives trim")
                assertTrue(audioFile(dir, "hi").exists())
                assertTrue(audioFile(dir, "mid").exists())
                assertEquals(0, downloader.calls)
                assertEquals(80L * MiB, store.state.value.smartBytes)
                assertEquals(50L * MiB, store.state.value.manualBytes)
                assertEquals(1, store.state.value.manualCount)

                // Re-enable validates/reranks existing smart copies without network or a folder scan.
                store.smart(true)
                store.awaitIdle()
                assertTrue(store.state.value.smart)
                assertEquals(setOf("manual", "hi", "mid"), store.state.value.saved.map { it.song.videoId }.toSet())
                assertEquals(0, downloader.calls)
                assertFalse(store.state.value.saved.any { it.song.videoId == "new" })
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun promotionKeepsFormatSourceAndFreesSmartBudgetImmediately() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val now = 7_000_000_000_000L
            Files.createDirectories(downloadsDir(dir))
            val data = ByteArray(256) { 0 }.also { arr ->
                val prefix = "ftypmp42promo".toByteArray(Charsets.US_ASCII)
                prefix.copyInto(arr)
            }
            Files.write(audioFile(dir, "promo"), data)
            val fmt = AudioFormat("aac", "mp4", 140, 128, 44_100, "lc")
            writeIndex(
                dir,
                smart = true,
                saved = mapOf("promo" to SeedRow(data.size.toLong(), manual = false, format = fmt, source = "network", title = "Catalog")),
                plays = mapOf("promo" to listOf(now - 1000L, now - 2000L)),
            )
            val downloader = RecordingDownloader { _, _ -> error("promotion must not download") }
            val store = store(dir, downloader, nowMs = { now })
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.awaitIdle()
                assertEquals(data.size.toLong(), store.state.value.smartBytes)
                assertEquals(0, store.state.value.manualBytes)
                assertEquals(0, store.state.value.manualCount)

                store.save(listOf(Song("promo", "Promoted Request")))
                store.awaitIdle()
                val row = assertNotNull(store.state.value.saved.singleOrNull())
                assertTrue(row.manual)
                assertEquals(fmt, row.format, "promotion preserves stored format intact")
                assertEquals("network", row.source, "promotion preserves source intact")
                assertEquals("Catalog", row.song.title, "promotion reuses the stored row")
                assertEquals(0L, store.state.value.smartBytes, "smart budget is freed immediately")
                assertEquals(data.size.toLong(), store.state.value.manualBytes)
                assertEquals(1, store.state.value.manualCount)
                assertEquals(0, downloader.calls)
                val persisted = indexJson(dir)["saved"]!!.jsonObject["promo"]!!.jsonObject
                assertTrue(persisted["manual"]!!.jsonPrimitive.content.toBoolean())
                assertEquals("aac", persisted["format"]!!.jsonObject["codec"]!!.jsonPrimitive.content)
                assertEquals("network", persisted["source"]!!.jsonPrimitive.content)
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun partialGroupReplacementAndFailedOrEmptyRequestLeavesPreviousList() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val toasts = ArrayList<String>()
            val downloader = RecordingDownloader { id, _ ->
                if (id == "fail") null else webmOpus(id)
            }
            val store = store(dir, downloader, toasts)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("ok1", "One"), Song("ok2", "Two")), group = "g", title = "First")
                store.awaitIdle()
                assertEquals("First", store.state.value.groups["g"]?.title)
                assertEquals(listOf("ok1", "ok2"), store.state.value.groups["g"]?.ids)

                toasts.clear()
                store.save(listOf(Song("ok2", "Two"), Song("fail", "Fail")), group = "g", title = "Second")
                store.awaitIdle()
                val group = assertNotNull(store.state.value.groups["g"])
                assertEquals("Second", group.title)
                assertEquals(listOf("ok2"), group.ids, "partial success replaces membership with successes only")
                assertTrue(audioFile(dir, "ok1").exists(), "removed membership never deletes the file")
                assertTrue(store.state.value.saved.any { it.song.videoId == "ok1" })
                assertTrue(toasts.isNotEmpty())
                assertTrue(toasts.last().contains("1") && toasts.last().contains("2"), "toast reports saved/requested: ${toasts.last()}")

                val callsBefore = downloader.calls
                store.save(listOf(Song("fail", "Fail")), group = "g", title = "Third")
                store.awaitIdle()
                assertEquals("Second", store.state.value.groups["g"]?.title, "failed request leaves previous list")
                assertEquals(listOf("ok2"), store.state.value.groups["g"]?.ids)
                store.save(emptyList(), group = "g", title = "Fourth")
                store.awaitIdle()
                assertEquals("Second", store.state.value.groups["g"]?.title, "empty request leaves previous list")
                assertEquals(listOf("ok2"), store.state.value.groups["g"]?.ids)
                assertEquals(callsBefore + 1, downloader.calls, "failed request tries once and never retries")
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun duplicateRemoveIsIdempotentClearsStaleBookkeepingAndNeedsFourFreshPlays() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val now = AtomicLong(8_000_000_000_000L)
            val downloader = RecordingDownloader { id, _ -> webmOpus(id) }
            val store = store(dir, downloader, nowMs = { now.get() })
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.smart(true)
                store.awaitIdle()
                val song = Song("req", "Requalify")
                repeat(4) {
                    store.heard(song, allowNetwork = true)
                    store.awaitIdle()
                }
                assertEquals(listOf("req"), store.state.value.saved.map { it.song.videoId })
                assertEquals(1, downloader.calls)

                store.remove("req")
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                val callsAfterRemove = downloader.calls
                store.remove("req")
                store.awaitIdle()
                store.remove("never-saved")
                store.awaitIdle()
                assertEquals(callsAfterRemove, downloader.calls, "repeated/unknown remove must not trigger a transfer")
                assertTrue(store.state.value.saved.isEmpty())
                val indexAfterRemove = indexJson(dir)
                assertFalse(indexAfterRemove["plays"]!!.jsonObject.containsKey("req"))

                // Old plays were cleared: three fresh plays are not enough to requalify.
                repeat(3) {
                    store.heard(song, allowNetwork = true)
                    store.awaitIdle()
                }
                assertTrue(store.state.value.saved.isEmpty())
                assertEquals(1, downloader.calls)
                store.heard(song, allowNetwork = true)
                store.awaitIdle()
                assertEquals(listOf("req"), store.state.value.saved.map { it.song.videoId })
                assertEquals(2, downloader.calls, "four fresh plays requalify the track")
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun removeMissingRowCleansStalePlaysAndGroupsWithoutTransfer() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val now = 9_000_000_000_000L
            val data = webmOpus("present")
            Files.createDirectories(downloadsDir(dir))
            Files.write(audioFile(dir, "present"), data)
            writeIndex(
                dir,
                smart = false,
                saved = mapOf("present" to SeedRow(data.size.toLong(), manual = true)),
                groups = mapOf("g" to ("G" to listOf("present"))),
                plays = mapOf("ghost" to listOf(now - 1_000L)),
            )
            val downloader = RecordingDownloader { _, _ -> error("no transfer expected") }
            val store = store(dir, downloader, nowMs = { now })
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.awaitIdle()
                assertTrue(indexJson(dir)["plays"]!!.jsonObject.containsKey("ghost"))
                store.remove("ghost")
                store.awaitIdle()
                assertFalse(indexJson(dir)["plays"]!!.jsonObject.containsKey("ghost"), "missing-row remove clears stale plays")
                assertEquals(0, downloader.calls)
                assertEquals(listOf("present"), store.state.value.saved.map { it.song.videoId })
                // Repeated remove remains idempotent.
                store.remove("ghost")
                store.awaitIdle()
                assertEquals(0, downloader.calls)
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun targetIsPreservedWhenDiskIsTightAndDiskReserveBlocksWrite() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val tight = 200L * MiB
            val toasts = ArrayList<String>()
            val downloader = RecordingDownloader { id, _ -> webmOpus(id) }
            val store = store(dir, downloader, toasts, freeSpace = { tight })
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                assertEquals(500L * MiB, store.state.value.maxBytes, "tight disk never clamps the requested target")
                assertEquals(tight, store.state.value.availableBytes)
                store.setMaxBytes(2L * GiB)
                store.awaitIdle()
                assertEquals(2L * GiB, store.state.value.maxBytes)
                assertEquals(tight, store.state.value.availableBytes)
                // 200 MiB free is below the 256 MiB network reserve: no transfer may start.
                store.save(listOf(Song("blocked-disk", "Blocked")))
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                assertEquals(0, downloader.calls)
                assertTrue(toasts.isNotEmpty())
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }
}

private fun Path.exists(): Boolean = Files.exists(this)
