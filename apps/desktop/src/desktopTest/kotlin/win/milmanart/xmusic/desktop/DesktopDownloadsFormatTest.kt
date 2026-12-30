package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import win.milmanart.xmusic.audio.ADTS_LC
import win.milmanart.xmusic.audio.CachedAudioProbe
import win.milmanart.xmusic.audio.FLAC
import win.milmanart.xmusic.audio.MP3
import win.milmanart.xmusic.audio.MP4_HE
import win.milmanart.xmusic.audio.MP4_LC
import win.milmanart.xmusic.audio.OGG_OPUS
import win.milmanart.xmusic.audio.OGG_VORBIS
import win.milmanart.xmusic.audio.PROBE_INVALID
import win.milmanart.xmusic.audio.PROBE_IO
import win.milmanart.xmusic.audio.PROBE_RUNTIME_MISSING
import win.milmanart.xmusic.audio.PROBE_UNSUPPORTED
import win.milmanart.xmusic.audio.WAV
import win.milmanart.xmusic.audio.WEBM_OPUS
import win.milmanart.xmusic.innertube.AudioFormat
import win.milmanart.xmusic.innertube.FileIdentity
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.DOWNLOAD_HEADROOM_BYTES
import win.milmanart.xmusic.player.DownloadRepresentationLost
import win.milmanart.xmusic.player.DownloadedStream
import win.milmanart.xmusic.player.SMART_ADD_PLAYS
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.channels.FileChannel
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopDownloadsFormatTest {
    private val testJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val now = 5_000_000_000_000L

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-format-test-")

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private fun fileKey(id: String): String =
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun downloadsDir(dir: Path): Path = dir.resolve("downloads")

    private fun audioFile(dir: Path, id: String): Path = downloadsDir(dir).resolve("${fileKey(id)}.audio")

    private fun webmOpus(tag: String, payloadSize: Int = 64): ByteArray {
        val header = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + "A_OPUS".toByteArray(Charsets.US_ASCII)
        val tagBytes = tag.toByteArray(Charsets.US_ASCII)
        val body = ByteArray(payloadSize) { i -> ((tag.hashCode() + i) and 0xFF).toByte() }
        return header + tagBytes + body
    }

    private fun aacBytes(tag: String, fragmented: Boolean = false, payloadSize: Int = 96): ByteArray {
        val prefix = (if (fragmented) "stypmp42" else "ftypmp42").toByteArray(Charsets.US_ASCII)
        val tagBytes = tag.toByteArray(Charsets.US_ASCII)
        val body = ByteArray(payloadSize) { i -> ((tag.hashCode() * 31 + i) and 0xFF).toByte() }
        return prefix + tagBytes + body
    }

    private fun webmFormat(): AudioFormat = AudioFormat(codec = "opus", container = "webm", itag = 0)
    private fun aacFormat(itag: Int = 140): AudioFormat =
        AudioFormat(codec = "aac", container = "mp4", itag = itag, kbps = 128, sampleRateHz = 44_100, profile = "lc")

    private fun identity(videoId: String, itag: Int, format: AudioFormat, length: Long, version: String = "v1"): FileIdentity =
        FileIdentity(videoId, itag, format.codec, format.container, format.profile, length, 0L, version)

    /** Injected probe keyed off real container magic so tests never rely on extension or requested itag. */
    private fun contentProbe(stats: AtomicInteger? = null): (Path, Long) -> CachedAudioProbe = { path, _ ->
        stats?.incrementAndGet()
        val head = runCatching { Files.newInputStream(path).use { it.readNBytes(32) } }.getOrDefault(ByteArray(0))
        val text = String(head, Charsets.ISO_8859_1)
        when {
            text.contains("V_VP") || text.contains("V_AV1") -> CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
            text.contains("ftyp") || text.contains("styp") || text.contains("moof") ->
                CachedAudioProbe(MP4_LC, 44_100, 2, 44_100, 0)
            head.size >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
                head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() &&
                text.contains("A_OPUS") -> CachedAudioProbe(WEBM_OPUS, 48_000, 2, 48_000, 0)
            else -> CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        }
    }

    private class Call(val videoId: String, val maxBytes: Long, val exclude: Set<FileIdentity>)

    private class ScriptedDetailed(
        private val responses: MutableList<suspend (Call, (ByteArray, Int) -> Unit) -> DownloadedStream?>,
    ) {
        val calls = Collections.synchronizedList(ArrayList<Call>())

        val download: suspend (String, Quality, Long, Set<FileIdentity>, (ByteArray, Int) -> Unit) -> DownloadedStream? =
            { videoId, _, maxBytes, exclude, write ->
                val call = Call(videoId, maxBytes, exclude)
                calls.add(call)
                val handler = synchronized(responses) { if (responses.isEmpty()) null else responses.removeAt(0) }
                if (handler == null) null else handler(call, write)
            }
    }

    private fun writeAll(write: (ByteArray, Int) -> Unit, data: ByteArray, chunk: Int = 64) {
        var off = 0
        while (off < data.size) {
            val n = minOf(chunk, data.size - off)
            write(data.copyOfRange(off, off + n), n)
            off += n
        }
    }

    private fun detailedStore(
        dir: Path,
        structured: ScriptedDetailed,
        mask: Int = WEBM_OPUS or MP4_LC,
        probe: (Path, Long) -> CachedAudioProbe = contentProbe(),
        freeSpace: () -> Long = { 10L * 1024 * 1024 * 1024 + DOWNLOAD_HEADROOM_BYTES },
        cacheAccess: DesktopCacheAccess? = null,
    ): DesktopDownloads = DesktopDownloads(
        profileDir = dir,
        downloadAudio = { _, _, _, _ -> 0L },
        qualityProvider = { Quality.HIGH },
        toast = {},
        nowMs = { now },
        freeSpace = { freeSpace() },
        downloadDetailed = structured.download,
        maskProvider = { mask },
        cachedProbe = probe,
        cacheAccess = cacheAccess,
    )

    /** Windows-style cache backend over a real temporary tree for deterministic startup fault injection. */
    private class ShellWinBackend : WinFileBackend {
        private class Handle(val path: Path, val id: Long) : MusicHandle

        var failLeafOpen: (Path) -> Boolean = { false }
        var queryPathAttributesOverride: ((Path) -> PathAttributesQuery?)? = null
        private val ids = HashMap<String, Int>()
        private var nextId = 0

        private fun normalized(raw: String): Path? = try {
            Paths.get(raw).toAbsolutePath().normalize()
        } catch (_: Throwable) {
            null
        }

        private fun idFor(path: Path): Long = synchronized(ids) {
            ids.getOrPut(FolderPathPolicy.comparisonText(path)) { ++nextId }.toLong()
        }

        override fun driveType(rootPath: String): Int = WinFileFlags.DRIVE_FIXED

        override fun queryPathAttributes(path: String): PathAttributesQuery {
            val p = normalized(path) ?: return PathAttributesQuery.Indeterminate(-1)
            queryPathAttributesOverride?.invoke(p)?.let { return it }
            return try {
                if (!Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    PathAttributesQuery.Missing
                } else {
                    val directory = Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    PathAttributesQuery.Present(
                        PathAttributes(
                            rawAttributes = if (directory) WinAttributes.DIRECTORY else 0,
                            size = if (directory) 0L else Files.size(p),
                            lastWriteTime = 0L,
                        ),
                    )
                }
            } catch (_: Throwable) {
                PathAttributesQuery.Indeterminate(-1)
            }
        }

        override fun pathAttributes(path: String): PathAttributes? =
            (queryPathAttributes(path) as? PathAttributesQuery.Present)?.attributes

        override fun open(
            path: String,
            desiredAccess: Int,
            shareMode: Int,
            disposition: Int,
            flags: Int,
        ): MusicHandle? {
            val p = normalized(path) ?: return null
            if (!Files.exists(p)) return null
            val directory = Files.isDirectory(p)
            if (!directory && desiredAccess == WinFileFlags.GENERIC_READ && failLeafOpen(p)) return null
            return Handle(p, idFor(p))
        }

        override fun handleInfo(handle: MusicHandle): FileStamp? {
            val h = handle as? Handle ?: return null
            if (!Files.exists(h.path)) return null
            val directory = Files.isDirectory(h.path)
            if (!directory && !Files.isRegularFile(h.path)) return null
            return FileStamp(
                volumeSerial = 7L,
                fileId = h.id,
                size = if (directory) 0L else Files.size(h.path),
                lastWriteTime = if (directory) 0L else Files.getLastModifiedTime(h.path).toMillis(),
                attributes = if (directory) WinAttributes.DIRECTORY else 0,
                linkCount = 1,
            )
        }

        override fun finalPath(handle: MusicHandle): String? = (handle as? Handle)?.path?.toString()
        override fun read(handle: MusicHandle, buffer: ByteArray, offset: Int, length: Int): Int = 0
        override fun write(handle: MusicHandle, buffer: ByteArray, offset: Int, length: Int): Int = 0
        override fun flush(handle: MusicHandle): Boolean = true
        override fun close(handle: MusicHandle) = Unit
    }

    private fun legacyStore(
        dir: Path,
        downloader: suspend (String, Quality, Long, (ByteArray, Int) -> Unit) -> Long,
        mask: Int = WEBM_OPUS,
        freeSpace: () -> Long = { 10L * 1024 * 1024 * 1024 + DOWNLOAD_HEADROOM_BYTES },
    ): DesktopDownloads = DesktopDownloads(
        profileDir = dir,
        downloadAudio = downloader,
        qualityProvider = { Quality.HIGH },
        toast = {},
        nowMs = { now },
        freeSpace = { freeSpace() },
        maskProvider = { mask },
    )

    private fun legacyDownloader(bytesFor: (String) -> ByteArray): suspend (String, Quality, Long, (ByteArray, Int) -> Unit) -> Long =
        { videoId, _, max, write ->
            val data = bytesFor(videoId)
            if (data.size > max) {
                0L
            } else {
                writeAll(write, data)
                data.size.toLong()
            }
        }

    private fun indexJson(dir: Path): JsonObject =
        testJson.parseToJsonElement(Files.readString(downloadsDir(dir).resolve("index.json"))).jsonObject

    @Test
    fun legacySyntheticWebmStoreWritesV2FormatSourceAndReopensAfterRestart() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val data = webmOpus("legacy", 96)
            val store = legacyStore(dir, legacyDownloader({ data }))
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("legacy-id", "Legacy")))
                store.awaitIdle()
                val state = store.state.value
                assertEquals(1, state.saved.size)
                val row = state.saved.single()
                assertEquals(webmFormat(), row.format)
                assertEquals("network", row.source)
                assertEquals(data.size.toLong(), row.bytes)
                assertTrue(state.unavailableIds.isEmpty())

                val index = indexJson(dir)
                assertEquals(2, index["version"]!!.jsonPrimitive.int)
                assertFalse(index["budgetConfigured"]!!.jsonPrimitive.boolean)
                val saved = index["saved"]!!.jsonObject
                val savedRow = saved["legacy-id"]!!.jsonObject
                assertEquals("opus", savedRow["format"]!!.jsonObject["codec"]!!.jsonPrimitive.content)
                assertEquals("webm", savedRow["format"]!!.jsonObject["container"]!!.jsonPrimitive.content)
                assertEquals(0, savedRow["format"]!!.jsonObject["itag"]!!.jsonPrimitive.int)
                assertEquals("network", savedRow["source"]!!.jsonPrimitive.content)

                val handle = assertNotNull(store.open("legacy-id"))
                assertEquals(webmFormat(), handle.format)
                assertEquals("network", handle.source)
                val whole = ByteArray(data.size)
                handle.read(0, whole, data.size)
                assertTrue(whole.contentEquals(data))
                handle.close()
            } finally {
                store.closeAndJoin()
            }

            val reopened = legacyStore(dir, { _, _, _, _ -> error("no network expected") })
            try {
                assertEquals(DownloadsInitState.READY, reopened.awaitInitialized())
                assertEquals(listOf("legacy-id"), reopened.state.value.saved.map { it.song.videoId })
                val handle = assertNotNull(reopened.open("legacy-id"))
                assertEquals(webmFormat(), handle.format)
                val whole = ByteArray(data.size)
                handle.read(0, whole, data.size)
                assertTrue(whole.contentEquals(data))
                handle.close()
            } finally {
                reopened.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun progressiveAndFragmentedAacUseInjectedProbeAndPersistExactFormat() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val webm = webmOpus("webm-track", 80)
            val prog = aacBytes("progressive", fragmented = false)
            val frag = aacBytes("fragmented", fragmented = true)
            val webmFmt = webmFormat()
            val aacFmt = aacFormat(140)
            val script = ScriptedDetailed(
                mutableListOf(
                    { _, write ->
                        writeAll(write, webm)
                        DownloadedStream(webm.size.toLong(), webmFmt, identity("webm-one", 251, webmFmt, webm.size.toLong()))
                    },
                    { _, write ->
                        writeAll(write, prog)
                        DownloadedStream(prog.size.toLong(), aacFmt, identity("aac-prog", 140, aacFmt, prog.size.toLong(), "prog-v1"))
                    },
                    { _, write ->
                        writeAll(write, frag)
                        DownloadedStream(frag.size.toLong(), aacFmt, identity("aac-frag", 140, aacFmt, frag.size.toLong(), "frag-v1"))
                    },
                ),
            )
            val probes = AtomicInteger()
            val store = detailedStore(dir, script, WEBM_OPUS or MP4_LC, contentProbe(probes))
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("webm-one", "WebM"), Song("aac-prog", "AAC Prog"), Song("aac-frag", "AAC Frag")))
                store.awaitIdle()
                val saved = store.state.value.saved.associateBy { it.song.videoId }
                assertEquals(setOf("webm-one", "aac-prog", "aac-frag"), saved.keys)
                assertEquals(webmFmt, saved.getValue("webm-one").format)
                assertEquals(aacFmt, saved.getValue("aac-prog").format)
                assertEquals(aacFmt, saved.getValue("aac-frag").format)
                assertTrue(saved.values.all { it.source == "network" })
                assertTrue(probes.get() >= 3, "each completed representation must be probed")
                assertEquals(3, script.calls.size)

                val index = indexJson(dir)
                val savedJson = index["saved"]!!.jsonObject
                val aacJson = savedJson["aac-prog"]!!.jsonObject["format"]!!.jsonObject
                assertEquals("aac", aacJson["codec"]!!.jsonPrimitive.content)
                assertEquals("mp4", aacJson["container"]!!.jsonPrimitive.content)
                assertEquals("lc", aacJson["profile"]!!.jsonPrimitive.content)
                assertEquals(140, aacJson["itag"]!!.jsonPrimitive.int)
                assertEquals(128, aacJson["kbps"]!!.jsonPrimitive.int)
                assertEquals(44_100, aacJson["sampleRateHz"]!!.jsonPrimitive.int)
                val fragJson = savedJson["aac-frag"]!!.jsonObject["format"]!!.jsonObject
                assertEquals("lc", fragJson["profile"]!!.jsonPrimitive.content)

                val handle = assertNotNull(store.open("aac-prog"))
                assertEquals(aacFmt, handle.format)
                assertEquals("network", handle.source)
                val whole = ByteArray(prog.size)
                handle.read(0, whole, prog.size)
                assertTrue(whole.contentEquals(prog))
                handle.close()
            } finally {
                store.closeAndJoin()
            }

            val probesAfterRestart = AtomicInteger()
            val offlineScript = ScriptedDetailed(mutableListOf())
            val reopened = detailedStore(dir, offlineScript, WEBM_OPUS or MP4_LC, contentProbe(probesAfterRestart))
            try {
                assertEquals(DownloadsInitState.READY, reopened.awaitInitialized())
                assertTrue(reopened.state.value.unavailableIds.isEmpty())
                val handle = assertNotNull(reopened.open("aac-frag"))
                assertEquals(aacFormat(140), handle.format)
                val whole = ByteArray(frag.size)
                handle.read(0, whole, frag.size)
                assertTrue(whole.contentEquals(frag))
                handle.close()
                assertEquals(1, probesAfterRestart.get(), "first open after restart validates once on the injected probe")
                assertTrue(offlineScript.calls.isEmpty(), "no transfer on open/reopen")
            } finally {
                reopened.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun invalidVideoEncryptedOrTruncatedRepresentationsAreRejectedAndOnlyTempIsDeleted() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            // Legacy video rejection stays intact.
            assertFalse(isOpusWebmHeader(webmOpus("v") + "V_VP9".toByteArray()))
            assertFalse(isOpusWebmHeader(webmOpus("v") + "V_AV1".toByteArray()))
            assertFalse(isOpusWebmHeader("ftypmp42".toByteArray()))

            val aacFmt = aacFormat(141).copy(profile = "lc")
            val invalidBytes = (webmOpus("video") + "V_VP9".toByteArray())
            val script = ScriptedDetailed(
                mutableListOf(
                    // Probe-validated MP4 format requested, but the completed bytes are a video WebM/truncated blob.
                    { _, write ->
                        writeAll(write, invalidBytes)
                        DownloadedStream(invalidBytes.size.toLong(), aacFmt, identity("bad-one", 141, aacFmt, invalidBytes.size.toLong(), "bad-v1"))
                    },
                    // Second resolution still invalid: no third attempt, nothing published, no leftovers.
                    { _, write ->
                        writeAll(write, "not-a-container".toByteArray())
                        DownloadedStream(15L, aacFmt, identity("bad-two", 141, aacFmt, 15L, "bad-v2"))
                    },
                    // Truncated / reported-byte mismatch on another track: reject without restart.
                    { _, write ->
                        writeAll(write, aacBytes("short", payloadSize = 10))
                        DownloadedStream(999_999L, aacFmt, identity("short", 140, aacFmt, 999_999L))
                    },
                    // Valid WebM whose probe reports AAC (contradictory evidence) is rejected.
                    { _, write ->
                        val w = webmOpus("mismatch")
                        writeAll(write, w)
                        DownloadedStream(w.size.toLong(), aacFmt, identity("mismatch", 140, aacFmt, w.size.toLong()))
                    },
                ),
            )
            val store = detailedStore(dir, script)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("bad-one", "Bad")))
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                assertEquals(2, script.calls.size, "verification rejection allows exactly one fresh resolution")
                val firstIdentity = identity("bad-one", 141, aacFmt, invalidBytes.size.toLong(), "bad-v1")
                assertEquals(emptySet(), script.calls[0].exclude)
                assertEquals(setOf(firstIdentity), script.calls[1].exclude, "invalid candidate identity is excluded")
                assertFalse(Files.exists(audioFile(dir, "bad-one")))
                assertEquals(0L, Files.list(downloadsDir(dir)).use { s ->
                    s.filter { it.fileName.toString().endsWith(".part") || it.fileName.toString().endsWith(".audio") }.count()
                })

                store.save(listOf(Song("short", "Short")))
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                val callsAfterShort = script.calls.size
                store.save(listOf(Song("mismatch", "Mismatch")))
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                assertEquals(callsAfterShort + 2, script.calls.size, "contradictory probe kind allows one fresh resolution then fails")
                assertEquals(
                    setOf(identity("mismatch", 140, aacFmt, (webmOpus("mismatch").size).toLong())),
                    script.calls[callsAfterShort + 1].exclude,
                )
                assertEquals(0L, Files.list(downloadsDir(dir)).use { s ->
                    s.filter { it.fileName.toString().endsWith(".part") || it.fileName.toString().endsWith(".audio") }.count()
                })
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun representationLostAndVerificationFailureRestartOnceWithExcludedIdentityAndNeverMixBytes() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val fmt = aacFormat(140)
            val good = aacBytes("good", payloadSize = 128)
            val bad = aacBytes("bad", payloadSize = 64)
            val idA = identity("lost-track", 140, fmt, bad.size.toLong(), "a")
            val idB = identity("lost-track", 140, fmt, good.size.toLong(), "b")
            val script = ScriptedDetailed(
                mutableListOf(
                    { _, _ -> throw DownloadRepresentationLost(idA) },
                    { call, write ->
                        writeAll(write, good)
                        DownloadedStream(good.size.toLong(), fmt, idB)
                    },
                    // Second track: lost twice (different identities) -> one restart total then failure.
                    { _, _ -> throw DownloadRepresentationLost(idA) },
                    { _, _ -> throw DownloadRepresentationLost(idB) },
                    // Third track: server ignores exclude and returns the excluded identity -> rejected.
                    { _, _ -> throw DownloadRepresentationLost(idA) },
                    { _, write ->
                        writeAll(write, good)
                        DownloadedStream(good.size.toLong(), fmt, idA)
                    },
                    // Fourth track: verification failure without identity fails closed (no second call).
                    { _, write ->
                        val invalid = "invalid-not-aac!".toByteArray()
                        writeAll(write, invalid)
                        DownloadedStream(invalid.size.toLong(), fmt, null)
                    },
                ),
            )
            // Mixed probe: invalid bytes currently fail probe only when content is not valid AAC; use a probe that
            // rejects the first "bad" attempt once to exercise completed-transfer verification failure remains.
            val store = detailedStore(dir, script)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("lost-track", "Lost")))
                store.awaitIdle()
                val saved = store.state.value.saved.singleOrNull()
                assertNotNull(saved)
                assertEquals(fmt, saved.format)
                assertEquals(good.size.toLong(), saved.bytes)
                assertEquals(setOf(idA), script.calls[1].exclude)
                val bytes = Files.readAllBytes(audioFile(dir, "lost-track"))
                assertTrue(bytes.contentEquals(good), "only the completed new representation may be published")

                val callsBefore = script.calls.size
                store.save(listOf(Song("twice-lost", "Twice")))
                store.awaitIdle()
                assertFalse(store.state.value.saved.any { it.song.videoId == "twice-lost" })
                assertEquals(callsBefore + 2, script.calls.size, "only one restart total")

                val callsBeforeRepeat = script.calls.size
                store.save(listOf(Song("repeat-id", "Repeat")))
                store.awaitIdle()
                assertFalse(store.state.value.saved.any { it.song.videoId == "repeat-id" })
                assertEquals(callsBeforeRepeat + 2, script.calls.size, "excluded identity returned again is rejected")
                assertEquals(setOf(idA), script.calls[callsBeforeRepeat + 1].exclude)

                val callsBeforeNull = script.calls.size
                store.save(listOf(Song("null-identity", "Null")))
                store.awaitIdle()
                assertFalse(store.state.value.saved.any { it.song.videoId == "null-identity" })
                assertEquals(callsBeforeNull + 1, script.calls.size, "identity absent on verification failure fails closed")
            } finally {
                store.closeAndJoin()
            }

            // Completed bytes that fail verification with identity present: restart once excluding that candidate.
            val dir2 = tempDir()
            try {
                val valid = aacBytes("valid", payloadSize = 120)
                val idInvalid = identity("verify-fail", 140, fmt, 16L, "invalid")
                val idValid = identity("verify-fail", 140, fmt, valid.size.toLong(), "valid")
                val verifyProbe = AtomicInteger()
                val script2 = ScriptedDetailed(
                    mutableListOf(
                        { _, write ->
                            writeAll(write, "this-is-not-aac!".toByteArray())
                            DownloadedStream(16L, fmt, idInvalid)
                        },
                        { _, write ->
                            writeAll(write, valid)
                            DownloadedStream(valid.size.toLong(), fmt, idValid)
                        },
                    ),
                )
                val store2 = detailedStore(dir2, script2, WEBM_OPUS or MP4_LC, { path, bytes ->
                    val count = verifyProbe.incrementAndGet()
                    if (count == 1) CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
                    else contentProbe().invoke(path, bytes)
                })
                try {
                    assertEquals(DownloadsInitState.READY, store2.awaitInitialized())
                    store2.save(listOf(Song("verify-fail", "Verify")))
                    store2.awaitIdle()
                    val saved = store2.state.value.saved.singleOrNull()
                    assertNotNull(saved)
                    assertEquals(fmt, saved.format)
                    assertEquals(valid.size.toLong(), saved.bytes)
                    assertEquals(2, script2.calls.size)
                    assertEquals(setOf(idInvalid), script2.calls[1].exclude)
                    assertTrue(Files.readAllBytes(audioFile(dir2, "verify-fail")).contentEquals(valid))
                } finally {
                    store2.closeAndJoin()
                }
            } finally {
                deleteRecursively(dir2)
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun cancellationDuringDetailedTransferDeletesOnlyTempAndKeepsExistingRows() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val fmt = webmFormat()
            val good = webmOpus("already-saved", 64)
            val partial = webmOpus("cancelled", 64)
            val started = CompletableDeferred<Unit>()
            val script = ScriptedDetailed(
                mutableListOf(
                    { _, write ->
                        writeAll(write, good)
                        DownloadedStream(good.size.toLong(), fmt, identity("good-track", 251, fmt, good.size.toLong()))
                    },
                    { _, write ->
                        write(partial, 16)
                        started.complete(Unit)
                        awaitCancellation()
                    },
                ),
            )
            val store = detailedStore(dir, script, WEBM_OPUS, contentProbe())
            assertEquals(DownloadsInitState.READY, store.awaitInitialized())
            store.save(listOf(Song("good-track", "Good")))
            store.awaitIdle()
            assertTrue(Files.exists(audioFile(dir, "good-track")))
            val before = Files.readAllBytes(audioFile(dir, "good-track"))

            val cancelled = launch { store.save(listOf(Song("cancel-track", "Cancel"))) }
            started.await()
            store.closeAndJoin(2_000)
            cancelled.join()
            assertTrue(store.state.value.saved.any { it.song.videoId == "good-track" }, "cancelled attempt keeps prior rows")
            assertEquals(listOf("good-track"), store.state.value.saved.map { it.song.videoId })
            assertTrue(Files.readAllBytes(audioFile(dir, "good-track")).contentEquals(before), "prior good copy intact")
            assertFalse(Files.exists(audioFile(dir, "cancel-track")), "partial transfer is never published")
            assertEquals(0L, Files.list(downloadsDir(dir)).use { s ->
                s.filter { it.fileName.toString().endsWith(".part") }.count()
            })
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun v1MigrationRetainsRowsOrderFlagsGroupsPlaysBudgetAndBackup() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val downloads = downloadsDir(dir)
            Files.createDirectories(downloads)
            val m1 = webmOpus("m1", 40)
            val m2 = webmOpus("m2", 48)
            Files.write(audioFile(dir, "m1"), m1)
            Files.write(audioFile(dir, "m2"), m2)
            val maxBytes = 2L * 1024 * 1024 * 1024
            val recent = now - 5_000L
            val raw = """
                {
                  "version": 1,
                  "smart": true,
                  "maxBytes": $maxBytes,
                  "saved": {
                    "m2": {"song": {"video_id": "m2", "title": "M2"}, "bytes": ${m2.size}, "manual": true},
                    "m1": {"song": {"video_id": "m1", "title": "M1"}, "bytes": ${m1.size}, "manual": true}
                  },
                  "groups": {"g1": {"title": "Group", "ids": ["m2", "m1"]}},
                  "plays": {"m2": {"song": {"video_id": "m2", "title": "M2"}, "times": [$recent]}}
                }
            """.trimIndent()
            Files.writeString(downloads.resolve("index.json"), raw)
            val store = legacyStore(dir, { _, _, _, _ -> error("no network expected during migration") })
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                val state = store.state.value
                assertEquals(listOf("m2", "m1"), state.saved.map { it.song.videoId }, "row order preserved")
                assertTrue(state.smart)
                assertTrue(state.saved.all { it.manual })
                assertTrue(state.saved.all { it.format == webmFormat() && it.source == "network" })
                assertEquals(listOf("m2", "m1"), state.groups["g1"]?.ids)
                assertEquals("Group", state.groups["g1"]?.title)

                val index = indexJson(dir)
                assertEquals(2, index["version"]!!.jsonPrimitive.int)
                assertEquals(maxBytes, index["maxBytes"]!!.jsonPrimitive.long)
                assertTrue(index["budgetConfigured"]!!.jsonPrimitive.boolean, "stored v1 maxBytes marks an explicit budget")
                assertTrue(index["plays"]!!.jsonObject.containsKey("m2"))
                val savedJson = index["saved"]!!.jsonObject
                assertEquals(listOf("m2", "m1"), savedJson.keys.toList())
                assertTrue(Files.exists(downloads.resolve(DesktopDownloads.INDEX_V1_BACKUP_NAME)))
                assertEquals(raw, Files.readString(downloads.resolve(DesktopDownloads.INDEX_V1_BACKUP_NAME)))
                assertTrue(Files.readAllBytes(audioFile(dir, "m1")).contentEquals(m1))
                assertTrue(Files.readAllBytes(audioFile(dir, "m2")).contentEquals(m2))

                // Routine writes preserve the explicit-budget flag.
                store.smart(false)
                store.awaitIdle()
                assertTrue(indexJson(dir)["budgetConfigured"]!!.jsonPrimitive.boolean)
                val handle = assertNotNull(store.open("m2"))
                assertEquals(webmFormat(), handle.format)
                handle.close()
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }

        // Historical v1 without a version field or stored maxBytes migrates as implicit budget (budgetConfigured=false).
        val dir2 = tempDir()
        try {
            val downloads = downloadsDir(dir2)
            Files.createDirectories(downloads)
            val data = webmOpus("old", 40)
            Files.write(audioFile(dir2, "old-id"), data)
            val raw = """
                {
                  "smart": false,
                  "saved": {"old-id": {"song": {"video_id": "old-id", "title": "Old"}, "bytes": ${data.size}, "manual": false}}
                }
            """.trimIndent()
            Files.writeString(downloads.resolve("index.json"), raw)
            val store = legacyStore(dir2, { _, _, _, _ -> error("no network") })
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                val index = indexJson(dir2)
                assertEquals(2, index["version"]!!.jsonPrimitive.int)
                assertEquals(1024L * 1024 * 1024, index["maxBytes"]!!.jsonPrimitive.long)
                assertFalse(index["budgetConfigured"]!!.jsonPrimitive.boolean)
                assertEquals(raw, Files.readString(downloads.resolve(DesktopDownloads.INDEX_V1_BACKUP_NAME)))
                assertTrue(store.state.value.saved.single().format == webmFormat())
                store.smart(true)
                store.awaitIdle()
                assertFalse(indexJson(dir2)["budgetConfigured"]!!.jsonPrimitive.boolean)
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir2)
        }

        // A stored former 1 GiB default in v1 counts as an explicit target.
        val dir3 = tempDir()
        try {
            val downloads = downloadsDir(dir3)
            Files.createDirectories(downloads)
            val data = webmOpus("former-default", 32)
            Files.write(audioFile(dir3, "old-id2"), data)
            val raw = """
                {
                  "version": 1,
                  "smart": false,
                  "maxBytes": 1073741824,
                  "saved": {"old-id2": {"song": {"video_id": "old-id2", "title": "Old2"}, "bytes": ${data.size}, "manual": true}}
                }
            """.trimIndent()
            Files.writeString(downloads.resolve("index.json"), raw)
            val store = legacyStore(dir3, { _, _, _, _ -> error("no network") })
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                val index = indexJson(dir3)
                assertTrue(index["budgetConfigured"]!!.jsonPrimitive.boolean)
                assertEquals(1073741824L, index["maxBytes"]!!.jsonPrimitive.long)
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir3)
        }
    }

    @Test
    fun newProfileBudgetConfiguredFalseAndSetMaxBytesMarksTrueAndPersists() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val data = webmOpus("budget", 48)
            val store = legacyStore(dir, legacyDownloader({ data }), freeSpace = { 10L * 1024 * 1024 * 1024 + DOWNLOAD_HEADROOM_BYTES })
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("budget-id", "Budget")))
                store.awaitIdle()
                val before = indexJson(dir)
                assertEquals(2, before["version"]!!.jsonPrimitive.int)
                assertFalse(before["budgetConfigured"]!!.jsonPrimitive.boolean)
                store.smart(true)
                store.awaitIdle()
                assertFalse(indexJson(dir)["budgetConfigured"]!!.jsonPrimitive.boolean, "routine writes preserve false")
                store.setMaxBytes(2L * 1024 * 1024 * 1024)
                store.awaitIdle()
                val after = indexJson(dir)
                assertTrue(after["budgetConfigured"]!!.jsonPrimitive.boolean)
                assertEquals(2L * 1024 * 1024 * 1024, after["maxBytes"]!!.jsonPrimitive.long)
            } finally {
                store.closeAndJoin()
            }
            val restarted = legacyStore(dir, { _, _, _, _ -> error("no network") })
            try {
                assertEquals(DownloadsInitState.READY, restarted.awaitInitialized())
                val index = indexJson(dir)
                assertTrue(index["budgetConfigured"]!!.jsonPrimitive.boolean)
                assertEquals(2L * 1024 * 1024 * 1024, index["maxBytes"]!!.jsonPrimitive.long)
            } finally {
                restarted.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun v2FutureAndInvalidRowsFailUntouchedWhileMalformedJsonQuarantinesAndPreservesMedia() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val downloads = downloadsDir(dir)
            Files.createDirectories(downloads)
            val media = webmOpus("keep", 64)
            val mediaPath = audioFile(dir, "abc")
            Files.write(mediaPath, media)
            val stalePart = downloads.resolve("stale.part")
            Files.write(stalePart, ByteArray(12))
            val future = """{"version":3,"saved":{}}"""
            Files.writeString(downloads.resolve("index.json"), future)
            val failed = legacyStore(dir, { _, _, _, _ -> error("no network") })
            try {
                assertEquals(DownloadsInitState.FAILED, failed.awaitInitialized())
                assertTrue(failed.state.value.saved.isEmpty())
                assertEquals(future, Files.readString(downloads.resolve("index.json")), "future index must stay untouched")
                assertTrue(Files.exists(mediaPath), "media must stay untouched on future version")
                assertTrue(Files.exists(stalePart), "tree must stay untouched on future version")
                assertEquals(0L, Files.list(downloads).use { s ->
                    s.filter { it.fileName.toString().startsWith("index.json.corrupt-") }.count()
                })
                assertFalse(Files.exists(downloads.resolve(DesktopDownloads.RECOVERY_MARKER_NAME)))
                // Failed store ignores commands.
                failed.save(listOf(Song("abc", "ABC")))
                failed.awaitIdle()
                assertTrue(failed.state.value.saved.isEmpty())
            } finally {
                failed.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }

        // Invalid v2 rows: unreadable valid index -> FAILED, untouched, no quarantine marker.
        val invalidRows = listOf(
            // missing format evidence
            """{"version":2,"saved":{"abc":{"song":{"video_id":"abc","title":"T"},"bytes":8,"manual":true,"source":"network"}}}""",
            // format object without codec/container must not default to Opus/WebM
            """{"version":2,"saved":{"abc":{"song":{"video_id":"abc","title":"T"},"bytes":8,"manual":true,"source":"network","format":{}}}}""",
            // AAC without profile defaults incorrectly
            """{"version":2,"saved":{"abc":{"song":{"video_id":"abc","title":"T"},"bytes":8,"manual":true,"source":"network","format":{"codec":"aac","container":"mp4"}}}}""",
            // contradictory pair
            """{"version":2,"saved":{"abc":{"song":{"video_id":"abc","title":"T"},"bytes":8,"manual":true,"source":"network","format":{"codec":"aac","container":"webm","profile":"lc"}}}}""",
            // id mismatch
            """{"version":2,"saved":{"abc":{"song":{"video_id":"other","title":"T"},"bytes":8,"manual":true,"source":"network","format":{"codec":"opus","container":"webm","itag":0}}}}""",
            // unknown source
            """{"version":2,"saved":{"abc":{"song":{"video_id":"abc","title":"T"},"bytes":8,"manual":true,"source":"elsewhere","format":{"codec":"opus","container":"webm","itag":0}}}}""",
            // negative total/format value
            """{"version":2,"saved":{"abc":{"song":{"video_id":"abc","title":"T"},"bytes":8,"manual":true,"source":"network","format":{"codec":"opus","container":"webm","itag":-1}}}}""",
            // version field not numeric -> unsupported/unreadable, untouched
            """{"version":"2","saved":{}}""",
        )
        for ((indexCase, raw) in invalidRows.withIndex()) {
            val caseDir = tempDir()
            try {
                val downloads = downloadsDir(caseDir)
                Files.createDirectories(downloads)
                val media = webmOpus("case", 48)
                val mediaPath = audioFile(caseDir, "abc")
                Files.write(mediaPath, media)
                Files.writeString(downloads.resolve("index.json"), raw)
                val store = legacyStore(caseDir, { _, _, _, _ -> error("no network") })
                try {
                    assertEquals(DownloadsInitState.FAILED, store.awaitInitialized(), "case $indexCase must fail")
                    assertEquals(raw, Files.readString(downloads.resolve("index.json")), "case $indexCase untouched")
                    assertTrue(Files.exists(mediaPath), "case $indexCase media untouched")
                    assertEquals(0L, Files.list(downloads).use { s ->
                        s.filter { it.fileName.toString().startsWith("index.json.corrupt-") }.count()
                    }, "case $indexCase no quarantine")
                    assertFalse(Files.exists(downloads.resolve(DesktopDownloads.RECOVERY_MARKER_NAME)), "case $indexCase no marker")
                } finally {
                    store.closeAndJoin()
                }
            } finally {
                deleteRecursively(caseDir)
            }
        }

        // Malformed JSON: quarantine + persistent recovery marker; orphaned media is isolated across restarts.
        val malformedDir = tempDir()
        try {
            val downloads = downloadsDir(malformedDir)
            Files.createDirectories(downloads)
            val mediaPath = audioFile(malformedDir, "keep")
            val media = webmOpus("kept")
            Files.write(mediaPath, media)
            Files.writeString(downloads.resolve("index.json"), "{ not json")
            val first = legacyStore(malformedDir, { _, _, _, _ -> error("no network") })
            try {
                assertEquals(DownloadsInitState.READY, first.awaitInitialized())
                assertTrue(first.state.value.saved.isEmpty())
                assertEquals(1L, Files.list(downloads).use { s ->
                    s.filter { it.fileName.toString().startsWith("index.json.corrupt-") }.count()
                })
                assertTrue(Files.exists(downloads.resolve(DesktopDownloads.RECOVERY_MARKER_NAME)))
                assertTrue(Files.exists(mediaPath), "orphan media preserved after malformed index")
            } finally {
                first.closeAndJoin()
            }
            val second = legacyStore(malformedDir, { _, _, _, _ -> error("no network") })
            try {
                assertEquals(DownloadsInitState.READY, second.awaitInitialized())
                assertTrue(Files.exists(mediaPath), "restart with recovery marker must not sweep media")
                assertEquals(1L, Files.list(downloads).use { s ->
                    s.filter { it.fileName.toString().startsWith("index.json.corrupt-") }.count()
                }, "second startup must not quarantine again")
            } finally {
                second.closeAndJoin()
            }
        } finally {
            deleteRecursively(malformedDir)
        }
    }

    @Test
    fun noMfRestartPreservesSavedAacUnavailableRemovalAndRecovery() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val fmt = aacFormat(140)
            val bytes = aacBytes("aac-saved")
            val backup = aacBytes("aac-remove")
            val script = ScriptedDetailed(
                mutableListOf(
                    { _, write ->
                        writeAll(write, bytes)
                        DownloadedStream(bytes.size.toLong(), fmt, identity("aac-saved", 140, fmt, bytes.size.toLong()))
                    },
                    { _, write ->
                        writeAll(write, backup)
                        DownloadedStream(backup.size.toLong(), fmt, identity("aac-remove", 140, fmt, backup.size.toLong()))
                    },
                ),
            )
            val store = detailedStore(dir, script)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("aac-saved", "Saved"), Song("aac-remove", "Remove")))
                store.awaitIdle()
                assertEquals(2, store.state.value.saved.size)
                assertTrue(store.state.value.unavailableIds.isEmpty())
            } finally {
                store.closeAndJoin()
            }

            // Restart with MF/LC unavailable: rows are never erased; they become unavailable and unreadable.
            val noMf = detailedStore(dir, ScriptedDetailed(mutableListOf()), WEBM_OPUS, contentProbe())
            try {
                assertEquals(DownloadsInitState.READY, noMf.awaitInitialized())
                assertEquals(setOf("aac-saved", "aac-remove"), noMf.state.value.saved.map { it.song.videoId }.toSet())
                assertEquals(setOf("aac-saved", "aac-remove"), noMf.state.value.unavailableIds)
                assertNull(noMf.open("aac-saved"))
                // Removal stays available while unavailable.
                noMf.remove("aac-remove")
                noMf.awaitIdle()
                assertEquals(listOf("aac-saved"), noMf.state.value.saved.map { it.song.videoId })
                assertFalse(Files.exists(audioFile(dir, "aac-remove")))
                assertTrue(Files.exists(audioFile(dir, "aac-saved")))
            } finally {
                noMf.closeAndJoin()
            }

            // Support returns: the preserved AAC file is available again without any transfer.
            val recoveredScript = ScriptedDetailed(mutableListOf())
            val recovered = detailedStore(dir, recoveredScript, WEBM_OPUS or MP4_LC, contentProbe())
            try {
                assertEquals(DownloadsInitState.READY, recovered.awaitInitialized())
                assertEquals(listOf("aac-saved"), recovered.state.value.saved.map { it.song.videoId })
                assertTrue(recovered.state.value.unavailableIds.isEmpty())
                val handle = assertNotNull(recovered.open("aac-saved"))
                assertEquals(fmt, handle.format)
                val read = ByteArray(bytes.size)
                handle.read(0, read, bytes.size)
                assertTrue(read.contentEquals(bytes))
                handle.close()
                assertTrue(recoveredScript.calls.isEmpty(), "recovery must not use network")
            } finally {
                recovered.closeAndJoin()
            }

            // Same-process runtime loss and return through refreshDecoderAvailability.
            val liveScript = ScriptedDetailed(mutableListOf())
            val live = detailedStore(dir, liveScript, WEBM_OPUS or MP4_LC, contentProbe())
            try {
                assertEquals(DownloadsInitState.READY, live.awaitInitialized())
                assertTrue(live.state.value.unavailableIds.isEmpty())
                live.refreshDecoderAvailability(WEBM_OPUS)
                live.awaitIdle()
                assertEquals(setOf("aac-saved"), live.state.value.unavailableIds)
                assertNull(live.open("aac-saved"))
                assertEquals(listOf("aac-saved"), live.state.value.saved.map { it.song.videoId }, "never erase saved AAC")
                live.refreshDecoderAvailability(WEBM_OPUS or MP4_LC)
                live.awaitIdle()
                assertTrue(live.state.value.unavailableIds.isEmpty())
                val handle = assertNotNull(live.open("aac-saved"))
                handle.close()
                assertTrue(liveScript.calls.isEmpty())
            } finally {
                live.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun startupTransientVerificationFailurePreservesRowAndRecovers() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val fmt = webmFormat()
            val bytes = webmOpus("transient", 80)
            val initialScript = ScriptedDetailed(
                mutableListOf(
                    { _, write ->
                        writeAll(write, bytes)
                        DownloadedStream(bytes.size.toLong(), fmt, identity("transient-id", 251, fmt, bytes.size.toLong()))
                    },
                ),
            )
            val initial = detailedStore(dir, initialScript, WEBM_OPUS, contentProbe())
            try {
                assertEquals(DownloadsInitState.READY, initial.awaitInitialized())
                initial.save(listOf(Song("transient-id", "Transient")))
                initial.awaitIdle()
            } finally {
                initial.closeAndJoin()
            }
            val file = audioFile(dir, "transient-id")
            assertTrue(Files.exists(file))

            // Phase 1: the leaf exists (attributes present) but opening it fails as a transient sharing violation.
            val backend = ShellWinBackend()
            backend.failLeafOpen = { p -> FolderPathPolicy.samePath(p, file) }
            val cache1 = DesktopCacheAccess(downloadsDir(dir), backend = backend)
            val probes1 = AtomicInteger()
            val store1 = detailedStore(
                dir, ScriptedDetailed(mutableListOf()), WEBM_OPUS, contentProbe(probes1), cacheAccess = cache1,
            )
            try {
                assertEquals(DownloadsInitState.READY, store1.awaitInitialized())
                assertEquals(listOf("transient-id"), store1.state.value.saved.map { it.song.videoId })
                assertTrue(Files.exists(file), "transient leaf-open failure must not delete indexed media")
                assertEquals(0, probes1.get(), "startup identity inspection must not probe content")
                backend.failLeafOpen = { false }
                val handle = assertNotNull(store1.open("transient-id"))
                val read = ByteArray(bytes.size)
                handle.read(0, read, bytes.size)
                assertTrue(read.contentEquals(bytes))
                handle.close()
            } finally {
                store1.closeAndJoin()
            }

            // Phase 2: attributes/handle open succeed, but reader-channel acquisition fails transiently.
            val backend2 = ShellWinBackend()
            val cache2 = DesktopCacheAccess(downloadsDir(dir), backend = backend2)
            cache2.openReadChannelForTest = { p ->
                if (FolderPathPolicy.samePath(p, file)) throw java.io.IOException("sharing violation")
                FileChannel.open(p, StandardOpenOption.READ)
            }
            val probes2 = AtomicInteger()
            val store2 = detailedStore(
                dir, ScriptedDetailed(mutableListOf()), WEBM_OPUS, contentProbe(probes2), cacheAccess = cache2,
            )
            try {
                assertEquals(DownloadsInitState.READY, store2.awaitInitialized())
                assertEquals(listOf("transient-id"), store2.state.value.saved.map { it.song.videoId })
                assertTrue(Files.exists(file), "reader-channel failure must preserve indexed media")
                assertEquals(0, probes2.get())
                cache2.openReadChannelForTest = null
                val handle = assertNotNull(store2.open("transient-id"))
                val read = ByteArray(bytes.size)
                handle.read(0, read, bytes.size)
                assertTrue(read.contentEquals(bytes))
                handle.close()
            } finally {
                cache2.openReadChannelForTest = null
                store2.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun resurrectionReusesFormatSourceAndDefersNonIntactReplacementUntilReadersDrain() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val fmt = aacFormat(140)
            val bytes = aacBytes("resurrect")
            val script = ScriptedDetailed(
                mutableListOf(
                    { _, write ->
                        writeAll(write, bytes)
                        DownloadedStream(bytes.size.toLong(), fmt, identity("res", 140, fmt, bytes.size.toLong()))
                    },
                ),
            )
            val store = detailedStore(dir, script)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("res", "Resurrection")))
                store.awaitIdle()
                val oldHandle = assertNotNull(store.open("res"))
                val original = Files.readAllBytes(audioFile(dir, "res"))
                store.remove("res")
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                assertTrue(Files.exists(audioFile(dir, "res")))

                // Temporarily unsupported decoder still resurrects the intact pending file with original format/source.
                store.refreshDecoderAvailability(WEBM_OPUS)
                store.awaitIdle()
                store.save(listOf(Song("res", "Resurrection")))
                store.awaitIdle()
                val resurrected = store.state.value.saved.singleOrNull()
                assertNotNull(resurrected)
                assertEquals(fmt, resurrected.format)
                assertEquals("network", resurrected.source)
                assertEquals(1, script.calls.size, "resurrection cancels deferred delete without a transfer")
                assertEquals(setOf("res"), store.state.value.unavailableIds)
                assertEquals(original.size.toLong(), oldHandle.length)
                val read = ByteArray(original.size)
                oldHandle.read(0, read, original.size)
                assertTrue(read.contentEquals(original))
                oldHandle.close()
                assertTrue(Files.exists(audioFile(dir, "res")), "old reader close must keep resurrected file")
                store.refreshDecoderAvailability(WEBM_OPUS or MP4_LC)
                store.awaitIdle()
                val current = assertNotNull(store.open("res"))
                assertEquals(fmt, current.format)
                assertEquals("network", current.source)
                current.close()
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }

        // Non-intact pending file: replacement downloads into a fresh part and defers the swap until readers drain.
        val dir2 = tempDir()
        try {
            val fmt = webmFormat()
            val oldBytes = webmOpus("old", 96)
            val replacement = webmOpus("new", 160)
            val script = ScriptedDetailed(
                mutableListOf(
                    { _, write ->
                        writeAll(write, oldBytes)
                        DownloadedStream(oldBytes.size.toLong(), fmt, identity("defer", 251, fmt, oldBytes.size.toLong(), "old"))
                    },
                    { _, write ->
                        writeAll(write, replacement)
                        DownloadedStream(replacement.size.toLong(), fmt, identity("defer", 251, fmt, replacement.size.toLong(), "new"))
                    },
                ),
            )
            val store = detailedStore(dir2, script, WEBM_OPUS, contentProbe())
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("defer", "Defer")))
                store.awaitIdle()
                val reader = assertNotNull(store.open("defer"))
                store.remove("defer")
                store.awaitIdle()
                val dest = audioFile(dir2, "defer")
                // Make the pending file non-intact (wrong size/content) while the old reader still exists.
                val truncated = webmOpus("x", 8)
                Files.write(dest, truncated)
                store.save(listOf(Song("defer", "Defer")))
                store.awaitIdle()
                assertEquals(2, script.calls.size, "replacement was downloaded")
                assertTrue(store.state.value.saved.isEmpty(), "row commits only after the deferred data rename")
                assertTrue(Files.readAllBytes(dest).contentEquals(truncated), "live pending file is not replaced while held")
                assertTrue(Files.exists(dest))
                reader.close()
                // Wait for the deferred replacement job queued on the store worker.
                store.awaitIdle()
                val committed = store.state.value.saved.singleOrNull()
                assertNotNull(committed)
                assertEquals(replacement.size.toLong(), committed.bytes)
                assertEquals(fmt, committed.format)
                assertTrue(Files.readAllBytes(dest).contentEquals(replacement))
                assertFalse(Files.list(downloadsDir(dir2)).use { s -> s.anyMatch { it.fileName.toString().endsWith(".part") } })
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir2)
        }
    }

    @Test
    fun promotionUnderTemporaryFailureDoesNotBlessUnprobedBytes() = runBlocking<Unit> {
        for (mode in listOf("mask_off", "runtime_missing")) {
            val dir = tempDir()
            try {
                val fmt = aacFormat(140)
                val bytes = aacBytes("promo-$mode", payloadSize = 96)
                val script = ScriptedDetailed(
                    mutableListOf(
                        { _, write ->
                            writeAll(write, bytes)
                            DownloadedStream(bytes.size.toLong(), fmt, identity("promo-$mode", 140, fmt, bytes.size.toLong()))
                        },
                    ),
                )
                val probes = AtomicInteger()
                val failProbe = AtomicBoolean(false)
                val baseProbe = contentProbe(probes)
                val probe: (Path, Long) -> CachedAudioProbe = { path, len ->
                    if (failProbe.get()) CachedAudioProbe(0, 0, 0, 0, PROBE_RUNTIME_MISSING)
                    else baseProbe(path, len)
                }
                val mask = WEBM_OPUS or MP4_LC
                val store = detailedStore(dir, script, mask, probe)
                try {
                    assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                    store.smart(true)
                    store.awaitIdle()
                    val song = Song("promo-$mode", "Promotion")
                    repeat(SMART_ADD_PLAYS) {
                        store.heard(song, allowNetwork = false)
                        store.awaitIdle()
                    }
                    store.heard(song, allowNetwork = true)
                    store.awaitIdle()
                    val smartRow = assertNotNull(store.state.value.saved.singleOrNull())
                    assertFalse(smartRow.manual)
                    assertEquals(1, script.calls.size)
                    val file = audioFile(dir, "promo-$mode")
                    val original = Files.readAllBytes(file)
                    if (mode == "mask_off") {
                        store.refreshDecoderAvailability(WEBM_OPUS)
                        store.awaitIdle()
                        assertEquals(setOf("promo-$mode"), store.state.value.unavailableIds)
                    } else {
                        failProbe.set(true)
                    }
                    // Same-size corruption happens while the decoder/probe is unavailable, before promotion.
                    val corrupt = ByteArray(original.size) { 0x2a }
                    Files.write(file, corrupt)
                    store.save(listOf(Song("promo-$mode", "Promotion Manual")))
                    store.awaitIdle()
                    val promoted = assertNotNull(store.state.value.saved.singleOrNull())
                    assertTrue(promoted.manual)
                    assertEquals(fmt, promoted.format)
                    assertEquals(1, script.calls.size, "promotion must not transfer")
                    assertTrue(Files.readAllBytes(file).contentEquals(corrupt))

                    // Capability restoration must probe the corrupt file under the pinned lease on first open.
                    failProbe.set(false)
                    store.refreshDecoderAvailability(mask)
                    store.awaitIdle()
                    val probesBeforeOpen = probes.get()
                    assertNull(store.open("promo-$mode"), "unprobed corrupt bytes must be rejected after recovery")
                    assertEquals(probesBeforeOpen + 1, probes.get(), "first open after recovery must re-probe")
                } finally {
                    store.closeAndJoin()
                }
            } finally {
                deleteRecursively(dir)
            }
        }
    }

    @Test
    fun resurrectionUnderTemporaryFailureDoesNotBlessUnprobedBytes() = runBlocking<Unit> {
        for (mode in listOf("mask_off", "runtime_missing")) {
            val dir = tempDir()
            try {
                val fmt = aacFormat(140)
                val bytes = aacBytes("res-$mode", payloadSize = 96)
                val script = ScriptedDetailed(
                    mutableListOf(
                        { _, write ->
                            writeAll(write, bytes)
                            DownloadedStream(bytes.size.toLong(), fmt, identity("res-$mode", 140, fmt, bytes.size.toLong()))
                        },
                    ),
                )
                val probes = AtomicInteger()
                val failProbe = AtomicBoolean(false)
                val baseProbe = contentProbe(probes)
                val probe: (Path, Long) -> CachedAudioProbe = { path, len ->
                    if (failProbe.get()) CachedAudioProbe(0, 0, 0, 0, PROBE_RUNTIME_MISSING)
                    else baseProbe(path, len)
                }
                val mask = WEBM_OPUS or MP4_LC
                val store = detailedStore(dir, script, mask, probe)
                try {
                    assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                    val song = Song("res-$mode", "Resurrect")
                    store.save(listOf(song))
                    store.awaitIdle()
                    val reader = assertNotNull(store.open("res-$mode"))
                    store.remove("res-$mode")
                    store.awaitIdle()
                    assertTrue(store.state.value.saved.isEmpty())
                    val file = audioFile(dir, "res-$mode")
                    val original = Files.readAllBytes(file)
                    if (mode == "mask_off") {
                        store.refreshDecoderAvailability(WEBM_OPUS)
                        store.awaitIdle()
                    } else {
                        failProbe.set(true)
                    }
                    val corrupt = ByteArray(original.size) { 0x2b }
                    Files.write(file, corrupt)
                    store.save(listOf(song))
                    store.awaitIdle()
                    val resurrected = assertNotNull(store.state.value.saved.singleOrNull())
                    assertEquals(fmt, resurrected.format)
                    assertEquals(1, script.calls.size, "resurrection must not transfer")
                    assertTrue(Files.readAllBytes(file).contentEquals(corrupt))
                    reader.close()

                    failProbe.set(false)
                    store.refreshDecoderAvailability(mask)
                    store.awaitIdle()
                    val probesBeforeOpen = probes.get()
                    assertNull(store.open("res-$mode"), "unprobed corrupt bytes must be rejected after resurrection")
                    assertEquals(probesBeforeOpen + 1, probes.get(), "first open after recovery must re-probe")
                } finally {
                    store.closeAndJoin()
                }
            } finally {
                deleteRecursively(dir)
            }
        }
    }

    @Test
    fun swappedStagedPartIsRejectedAndPreviousRowAndFileRestored() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val fmt = webmFormat()
            val oldBytes = webmOpus("old", 64)
            val newBytes = webmOpus("new", 80)
            val swappedBytes = webmOpus("swap", 79)
            assertEquals(newBytes.size, swappedBytes.size)
            val script = ScriptedDetailed(
                mutableListOf(
                    { _, write ->
                        writeAll(write, oldBytes)
                        DownloadedStream(oldBytes.size.toLong(), fmt, identity("swap-id", 251, fmt, oldBytes.size.toLong(), "old"))
                    },
                    { _, write ->
                        writeAll(write, newBytes)
                        DownloadedStream(newBytes.size.toLong(), fmt, identity("swap-id", 251, fmt, newBytes.size.toLong(), "new"))
                    },
                ),
            )
            val store = detailedStore(dir, script, WEBM_OPUS, contentProbe())
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("swap-id", "Swap")))
                store.awaitIdle()
                assertEquals(1, script.calls.size)
                val dest = audioFile(dir, "swap-id")
                assertTrue(Files.readAllBytes(dest).contentEquals(oldBytes))

                // Make the existing copy unverifiable in place (same size, invalid container) and preserve the
                // original modification timestamp so its verified cache identity would still look current.
                val previousBytes = ByteArray(oldBytes.size) { 0x33 }
                val originalStamp = Files.getLastModifiedTime(dest)
                Files.write(dest, previousBytes)
                Files.setLastModifiedTime(dest, originalStamp)
                var hookCalls = 0
                var swapCompleted = false
                var swapError: Throwable? = null
                store.beforeCommitMove = {
                    hookCalls++
                    val result = runCatching {
                        val part = Files.list(downloadsDir(dir)).use { stream ->
                            stream.filter { it.fileName.toString().endsWith(".part") }.findFirst().orElse(null)
                        } ?: error("staged part missing")
                        val swapped = Files.createTempFile(dir, "swapped-", ".bin")
                        Files.write(swapped, swappedBytes)
                        Files.move(swapped, part, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    }
                    if (result.isSuccess) swapCompleted = true else swapError = result.exceptionOrNull()
                }
                store.save(listOf(Song("swap-id", "Swap")))
                store.awaitIdle()
                assertEquals(1, hookCalls)
                assertTrue(swapCompleted, "staged part swap must complete: $swapError")
                assertEquals(2, script.calls.size)
                val row = assertNotNull(store.state.value.saved.singleOrNull())
                assertEquals(oldBytes.size.toLong(), row.bytes, "swapped commit must not replace the row")
                assertTrue(Files.readAllBytes(dest).contentEquals(previousBytes), "previous file restored on identity mismatch")
                assertFalse(
                    Files.list(downloadsDir(dir)).use { stream ->
                        stream.anyMatch {
                            val name = it.fileName.toString()
                            name.endsWith(".part") || name.endsWith(".rollback")
                        }
                    },
                )
                // The rollback restored the pre-save bytes, which were deliberately corrupted to force the
                // replacement download, so opening them fails closed until a healthy file is present again.
                assertNull(store.open("swap-id"), "restored unverified bytes stay fail-closed")
                Files.write(dest, oldBytes)
                val handle = assertNotNull(store.open("swap-id"))
                val read = ByteArray(oldBytes.size)
                handle.read(0, read, oldBytes.size)
                assertTrue(read.contentEquals(oldBytes))
                handle.close()
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun failedRevalidationInvalidatesCachedTrustWhenReplacementFails() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val fmt = webmFormat()
            val bytes = webmOpus("reval", 80)
            val script = ScriptedDetailed(
                mutableListOf(
                    { _, write ->
                        writeAll(write, bytes)
                        DownloadedStream(bytes.size.toLong(), fmt, identity("reval-id", 251, fmt, bytes.size.toLong()))
                    },
                ),
            )
            val probes = AtomicInteger()
            val store = detailedStore(dir, script, WEBM_OPUS, contentProbe(probes))
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("reval-id", "Reval")))
                store.awaitIdle()
                val dest = audioFile(dir, "reval-id")
                val original = Files.readAllBytes(dest)
                val originalStamp = Files.getLastModifiedTime(dest)
                val corrupt = ByteArray(original.size) { 0x44 }
                Files.write(dest, corrupt)
                Files.setLastModifiedTime(dest, originalStamp)
                val probesBeforeSave = probes.get()
                store.save(listOf(Song("reval-id", "Reval")))
                store.awaitIdle()
                assertEquals(2, script.calls.size, "replacement download attempt was made and failed")
                assertTrue(probes.get() > probesBeforeSave, "save revalidated the existing cached file")
                val row = assertNotNull(store.state.value.saved.singleOrNull())
                assertEquals(original.size.toLong(), row.bytes)
                assertTrue(Files.readAllBytes(dest).contentEquals(corrupt))
                assertNull(
                    store.open("reval-id"),
                    "failed revalidation must clear cached trust even when timestamp/size are preserved",
                )
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun lastReaderCloseDuringResurrectionPersistDoesNotDeletePendingFile() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val fmt = webmFormat()
            val bytes = webmOpus("resurrect-race", 96)
            val script = ScriptedDetailed(
                mutableListOf(
                    { _, write ->
                        writeAll(write, bytes)
                        DownloadedStream(bytes.size.toLong(), fmt, identity("resurrect-race", 251, fmt, bytes.size.toLong()))
                    },
                ),
            )
            val store = detailedStore(dir, script, WEBM_OPUS, contentProbe())
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                val song = Song("resurrect-race", "Race")
                store.save(listOf(song))
                store.awaitIdle()
                val reader = assertNotNull(store.open("resurrect-race"))
                val file = audioFile(dir, "resurrect-race")
                val original = Files.readAllBytes(file)
                store.remove("resurrect-race")
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                assertTrue(Files.exists(file))

                val persistEntered = CountDownLatch(1)
                val releasePersist = CountDownLatch(1)
                store.beforeIndexPersist = {
                    persistEntered.countDown()
                    releasePersist.await(5, TimeUnit.SECONDS)
                }
                try {
                    store.save(listOf(song))
                    assertTrue(persistEntered.await(5, TimeUnit.SECONDS), "resurrection reached index persist")
                    // Last reader closes while resurrection holds the pending generation reservation.
                    reader.close()
                    releasePersist.countDown()
                    store.awaitIdle()
                } finally {
                    releasePersist.countDown()
                    store.beforeIndexPersist = null
                }
                val row = assertNotNull(store.state.value.saved.singleOrNull())
                assertEquals("resurrect-race", row.song.videoId)
                assertTrue(Files.exists(file), "pending deletion must stay reserved through resurrection persist")
                assertTrue(Files.readAllBytes(file).contentEquals(original))
                val handle = assertNotNull(store.open("resurrect-race"))
                val read = ByteArray(original.size)
                handle.read(0, read, original.size)
                assertTrue(read.contentEquals(original))
                handle.close()
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun failedResurrectionAfterLastReaderCloseRestoresPendingDeletion() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val fmt = webmFormat()
            val bytes = webmOpus("resurrect-fail", 80)
            val script = ScriptedDetailed(
                mutableListOf(
                    { _, write ->
                        writeAll(write, bytes)
                        DownloadedStream(bytes.size.toLong(), fmt, identity("resurrect-fail", 251, fmt, bytes.size.toLong()))
                    },
                ),
            )
            val store = detailedStore(dir, script, WEBM_OPUS, contentProbe())
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                val song = Song("resurrect-fail", "Race Fail")
                store.save(listOf(song))
                store.awaitIdle()
                val reader = assertNotNull(store.open("resurrect-fail"))
                val file = audioFile(dir, "resurrect-fail")
                store.remove("resurrect-fail")
                store.awaitIdle()
                assertTrue(Files.exists(file))

                val persistEntered = CountDownLatch(1)
                val releasePersist = CountDownLatch(1)
                store.beforeIndexPersist = {
                    persistEntered.countDown()
                    releasePersist.await(5, TimeUnit.SECONDS)
                    throw java.io.IOException("persist failure")
                }
                try {
                    store.save(listOf(song))
                    assertTrue(persistEntered.await(5, TimeUnit.SECONDS))
                    reader.close()
                    releasePersist.countDown()
                    store.awaitIdle()
                } finally {
                    releasePersist.countDown()
                    store.beforeIndexPersist = null
                }
                assertTrue(store.state.value.saved.isEmpty())
                assertEquals(1, script.calls.size, "failed resurrection must not fall back to a network transfer")
                assertFalse(Files.exists(file), "failed resurrection must restore pending deletion eligibility")
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun heardWithoutNetworkRecordsBookkeepingOnlyAndQualifiesLater() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val fmt = webmFormat()
            val bytes = webmOpus("smart-track", 64)
            val script = ScriptedDetailed(
                mutableListOf(
                    { _, write ->
                        writeAll(write, bytes)
                        DownloadedStream(bytes.size.toLong(), fmt, identity("smart-book", 251, fmt, bytes.size.toLong()))
                    },
                ),
            )
            val store = detailedStore(dir, script, WEBM_OPUS, contentProbe())
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.smart(true)
                store.awaitIdle()
                val song = Song("smart-book", "Smart Bookkeeping")
                repeat(4) {
                    store.heard(song, allowNetwork = false)
                    store.awaitIdle()
                }
                assertTrue(script.calls.isEmpty(), "allowNetwork=false must never start a transfer")
                assertTrue(store.state.value.saved.isEmpty(), "bookkeeping alone does not save a smart track")
                val plays = indexJson(dir)["plays"]!!.jsonObject["smart-book"]!!.jsonObject["times"]!!.jsonArray
                assertEquals(4, plays.size, "all four qualifying plays are recorded")

                // A later allowed listen uses the recorded plays to qualify and transfer.
                store.heard(song, allowNetwork = true)
                store.awaitIdle()
                assertEquals(1, script.calls.size)
                val saved = store.state.value.saved.singleOrNull()
                assertNotNull(saved)
                assertEquals("smart-book", saved.song.videoId)
                assertFalse(saved.manual)
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun firstOpenAfterRestartValidatesStoredFormatAndReplaysOnlyWhenRestored() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val fmt = aacFormat(140)
            val bytes = aacBytes("restart-open", payloadSize = 80)
            val script = ScriptedDetailed(
                mutableListOf(
                    { _, write ->
                        writeAll(write, bytes)
                        DownloadedStream(bytes.size.toLong(), fmt, identity("restart-open-id", 140, fmt, bytes.size.toLong()))
                    },
                ),
            )
            val store = detailedStore(dir, script, WEBM_OPUS or MP4_LC, contentProbe())
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("restart-open-id", "Restart Open")))
                store.awaitIdle()
                assertEquals(1, store.state.value.saved.size)
            } finally {
                store.closeAndJoin()
            }
            val file = audioFile(dir, "restart-open-id")
            val original = Files.readAllBytes(file)
            // Same length but WebM bytes: stored AAC expectation and actual probe kind contradict.
            val replaced = ByteArray(original.size)
            val webm = webmOpus("x", 1)
            System.arraycopy(webm, 0, replaced, 0, minOf(webm.size, replaced.size))
            Files.write(file, replaced)
            val probes = AtomicInteger()
            val reopened = detailedStore(dir, ScriptedDetailed(mutableListOf()), WEBM_OPUS or MP4_LC, contentProbe(probes))
            try {
                assertEquals(DownloadsInitState.READY, reopened.awaitInitialized())
                assertEquals(listOf("restart-open-id"), reopened.state.value.saved.map { it.song.videoId })
                assertNull(reopened.open("restart-open-id"), "first open validates stored format against the real file")
                assertEquals(1, probes.get())
                assertTrue(reopened.state.value.saved.any { it.song.videoId == "restart-open-id" }, "row is not erased")
                // Restore valid bytes: the next open validates and succeeds without any transfer.
                Files.write(file, original)
                val handle = assertNotNull(reopened.open("restart-open-id"))
                assertEquals(fmt, handle.format)
                handle.close()
                assertEquals(2, probes.get())
            } finally {
                reopened.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun indexPersistFailureRestoresFileRowAndDoesNotPublishUnpersistedRow() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val fmt = webmFormat()
            val bytes = webmOpus("persist-fail", 80)
            val script = ScriptedDetailed(
                mutableListOf(
                    { _, write ->
                        writeAll(write, bytes)
                        DownloadedStream(bytes.size.toLong(), fmt, identity("persist", 251, fmt, bytes.size.toLong()))
                    },
                ),
            )
            val store = detailedStore(dir, script, WEBM_OPUS, contentProbe())
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                // Seed one good track first.
                store.save(listOf(Song("good-existing", "Good")))
                store.awaitIdle()
                val indexFile = downloadsDir(dir).resolve("index.json")
                val oldBytes = Files.readAllBytes(audioFile(dir, "good-existing"))
                // Block the index path so durable persists fail after this point.
                Files.delete(indexFile)
                Files.createDirectories(indexFile)
                Files.writeString(indexFile.resolve("block"), "x")
                store.save(listOf(Song("persist", "Persist")))
                store.awaitIdle()
                assertTrue(store.state.value.saved.none { it.song.videoId == "persist" }, "failed persist must not publish the row")
                assertFalse(Files.exists(audioFile(dir, "persist")), "renamed data is rolled back on persist failure")
                // Removing the existing good track must restore both the row and its file on persist failure.
                store.remove("good-existing")
                store.awaitIdle()
                assertTrue(store.state.value.saved.any { it.song.videoId == "good-existing" }, "failed removal persist keeps the row")
                assertTrue(Files.readAllBytes(audioFile(dir, "good-existing")).contentEquals(oldBytes), "failed removal persist restores the file")
                assertEquals(0L, Files.list(downloadsDir(dir)).use { s ->
                    s.filter { it.fileName.toString().endsWith(".part") || it.fileName.toString().endsWith(".remove") }.count()
                })
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun inspectCachedMapsAllKindsProfilesAndTypedFailureReasons() {
        val dir = tempDir()
        try {
            val file = dir.resolve("probe.bin")
            val webm = webmOpus("probe", 32)
            Files.write(file, webm)

            fun kindProbe(kind: Int, rate: Int, error: Int = 0): (Path, Long) -> CachedAudioProbe =
                { _, _ ->
                    CachedAudioProbe(
                        kind = if (error == 0) kind else 0,
                        rate = if (error == 0) rate else 0,
                        channels = if (error == 0) 2 else 0,
                        frames48 = 0,
                        error = error,
                    )
                }
            // Every canonical pair maps to its §1.3 wire pair and requires the matching active bit.
            val expectations = listOf(
                Triple(WEBM_OPUS, AudioFormat("opus", "webm", 0), "opus" to "webm"),
                Triple(MP4_LC, AudioFormat("aac", "mp4", 140, 128, 44_100, "lc"), "aac" to "mp4"),
                Triple(MP4_HE, AudioFormat("aac", "mp4", 139, 128, 44_100, "he"), "aac" to "mp4"),
                Triple(win.milmanart.xmusic.audio.ADTS_LC, AudioFormat("aac", "adts", 0, 0, 0, "lc"), "aac" to "adts"),
                Triple(win.milmanart.xmusic.audio.WAV, AudioFormat("pcm", "wav", 0), "pcm" to "wav"),
                Triple(win.milmanart.xmusic.audio.FLAC, AudioFormat("flac", "flac", 0), "flac" to "flac"),
                Triple(win.milmanart.xmusic.audio.MP3, AudioFormat("mp3", "mp3", 0), "mp3" to "mp3"),
                Triple(win.milmanart.xmusic.audio.OGG_OPUS, AudioFormat("opus", "ogg", 0), "opus" to "ogg"),
                Triple(win.milmanart.xmusic.audio.OGG_VORBIS, AudioFormat("vorbis", "ogg", 0), "vorbis" to "ogg"),
            )
            for ((kind, format, _) in expectations) {
                val validated = inspectCached(file, webm.size.toLong(), format, kind, kindProbe(kind, 48_000))
                assertEquals(format.copy(codec = format.codec.lowercase(), container = format.container.lowercase()), validated, "kind $kind with mask")
                assertNull(inspectCached(file, webm.size.toLong(), format, 0, kindProbe(kind, 48_000)), "mask off for $kind")
                val inferred = inspectCached(file, webm.size.toLong(), null, kind, kindProbe(kind, 44_100))
                assertNotNull(inferred)
                assertEquals(format.codec, inferred.codec)
                assertEquals(format.container, inferred.container)
                assertEquals(format.profile, inferred.profile)
                assertEquals(44_100, inferred.sampleRateHz)
            }

            val aacLc = AudioFormat("aac", "mp4", 140, 128, 44_100, "lc")
            fun details(error: Int, kind: Int = 0): CachedInspectResult =
                inspectCachedDetailed(file, webm.size.toLong(), aacLc, MP4_LC or MP4_HE, kindProbe(kind, 44_100, error))
            assertEquals(CachedFormatFailure.INVALID, (details(PROBE_INVALID) as CachedInspectResult.Failed).reason)
            assertEquals(CachedFormatFailure.UNSUPPORTED, (details(PROBE_UNSUPPORTED) as CachedInspectResult.Failed).reason)
            assertEquals(CachedFormatFailure.RUNTIME_MISSING, (details(PROBE_RUNTIME_MISSING) as CachedInspectResult.Failed).reason)
            assertEquals(CachedFormatFailure.IO, (details(PROBE_IO) as CachedInspectResult.Failed).reason)
            assertTrue((details(PROBE_IO) as CachedInspectResult.Failed).reason.isTemporarilyUnsupported)
            assertTrue((details(PROBE_RUNTIME_MISSING) as CachedInspectResult.Failed).reason.isTemporarilyUnsupported)
            assertFalse((details(PROBE_INVALID) as CachedInspectResult.Failed).reason.isTemporarilyUnsupported)

            // Missing/contradictory evidence never becomes Opus/AAC through defaults.
            assertEquals(
                CachedFormatFailure.FORMAT_MISMATCH,
                (inspectCachedDetailed(file, webm.size.toLong(), AudioFormat("aac", "mp4", 140, 128, 44_100, ""), MP4_LC, kindProbe(MP4_LC, 44_100)) as CachedInspectResult.Failed).reason,
            )
            assertEquals(
                CachedFormatFailure.MASK_OFF,
                (inspectCachedDetailed(file, webm.size.toLong(), aacLc, WEBM_OPUS, kindProbe(MP4_LC, 44_100)) as CachedInspectResult.Failed).reason,
            )
            assertEquals(
                CachedFormatFailure.KIND_MISMATCH,
                (inspectCachedDetailed(file, webm.size.toLong(), AudioFormat("aac", "mp4", 139, 128, 44_100, "he"), MP4_LC or MP4_HE, kindProbe(MP4_LC, 44_100)) as CachedInspectResult.Failed).reason,
            )
            assertEquals(
                CachedFormatFailure.BAD_PROBE,
                (inspectCachedDetailed(file, webm.size.toLong(), null, WEBM_OPUS, { _, _ -> CachedAudioProbe(3, 48_000, 2, 0, 0) }) as CachedInspectResult.Failed).reason,
            )
            assertEquals(
                CachedFormatFailure.INVALID,
                (inspectCachedDetailed(file, 0L, null, WEBM_OPUS, kindProbe(WEBM_OPUS, 48_000)) as CachedInspectResult.Failed).reason,
            )

            // Generic runtime-missing (OOM, MF loss, portable stub) never falls back to path-based legacy headers,
            // not even for WebM/unknown rows; that structural path lives only behind confirmed missing symbols.
            val runtimeWebm = inspectCachedDetailed(file, webm.size.toLong(), AudioFormat("opus", "webm", 0), WEBM_OPUS, kindProbe(0, 0, PROBE_RUNTIME_MISSING))
            val runtimeFailed = assertIs<CachedInspectResult.Failed>(runtimeWebm)
            assertEquals(CachedFormatFailure.RUNTIME_MISSING, runtimeFailed.reason)
            assertTrue(runtimeFailed.reason.isTemporarilyUnsupported)
            val legacyAac = inspectCachedDetailed(file, webm.size.toLong(), aacLc, MP4_LC, kindProbe(0, 0, PROBE_RUNTIME_MISSING))
            assertEquals(CachedFormatFailure.RUNTIME_MISSING, (legacyAac as CachedInspectResult.Failed).reason)
            val videoFile = dir.resolve("video.webm")
            Files.write(videoFile, webmOpus("v", 16) + "V_VP9".toByteArray())
            assertEquals(
                CachedFormatFailure.RUNTIME_MISSING,
                (inspectCachedDetailed(videoFile, Files.size(videoFile), AudioFormat("opus", "webm", 0), WEBM_OPUS, kindProbe(0, 0, PROBE_RUNTIME_MISSING)) as CachedInspectResult.Failed).reason,
            )
            // Legacy header check is a pure helper over already-read verified bytes; it never opens a path.
            val headerOk = inspectLegacyWebmHeader(webm, AudioFormat("opus", "webm", 0), WEBM_OPUS)
            assertIs<CachedInspectResult.Valid>(headerOk)
            assertIs<CachedInspectResult.Failed>(
                inspectLegacyWebmHeader(webmOpus("v", 16) + "V_VP9".toByteArray(), AudioFormat("opus", "webm", 0), WEBM_OPUS),
            )

            // Probe path canonicalization normalizes aliases (. / ..) without following the parent through links;
            // an explicit trusted root resolves only the root alias (8.3 short path) while keeping child components.
            val nested = dir.resolve("nested")
            Files.createDirectories(nested)
            val alias = nested.resolve("..").resolve("probe.bin")
            assertEquals(file.toAbsolutePath().normalize(), canonicalProbePath(alias))
            assertTrue(canonicalProbePath(alias).isAbsolute)
            assertFalse(canonicalProbePath(alias).toString().contains(".."))
            assertEquals(file.toRealPath(), canonicalProbePath(alias, dir))

            // Format availability and support bits map only real mask bits; HE stays off unless proven.
            assertEquals(WEBM_OPUS, formatRequiredKind(null))
            assertTrue(isFormatUnavailable(null, 0))
            assertFalse(isFormatUnavailable(null, WEBM_OPUS))
            assertTrue(isFormatUnavailable(aacLc, WEBM_OPUS))
            val support = streamSupportForMask(WEBM_OPUS or MP4_LC)
            assertEquals(win.milmanart.xmusic.innertube.StreamSupport(aacLc = true, heAac = false), support)
            assertEquals(win.milmanart.xmusic.innertube.StreamSupport(aacLc = false, heAac = false), streamSupportForMask(WEBM_OPUS))

            // Expanded 3b baseline excludes optional HE and labels MP4/AAC separately from ADTS/AAC.
            assertFalse(MP4_HE in DESKTOP_3A_BASELINE_KINDS)
            assertEquals(
                setOf(WEBM_OPUS, MP4_LC, ADTS_LC, WAV, FLAC, MP3, OGG_OPUS, OGG_VORBIS),
                DESKTOP_3A_BASELINE_KINDS,
            )
            val fullMask = WEBM_OPUS or MP4_LC or ADTS_LC or WAV or FLAC or MP3 or OGG_OPUS or OGG_VORBIS
            assertTrue(desktopBaselineComplete(fullMask))
            assertTrue(desktopBaselineComplete(fullMask or MP4_HE), "optional HE does not affect baseline completeness")
            assertFalse(desktopBaselineComplete(0xfb), "0xfb lacks Vorbis and must be honestly degraded")
            assertTrue(desktopFormatNotice(0xfb, adapterAvailable = true)!!.contains("Vorbis (Ogg)"))
            assertFalse(desktopBaselineComplete(WEBM_OPUS or MP4_LC))
            assertTrue(desktopFormatNotice(WEBM_OPUS or MP4_LC, adapterAvailable = true)!!.contains("Vorbis (Ogg)"))
            assertEquals("MP4/AAC", desktopFormatLabel(MP4_LC))
            assertEquals("ADTS/AAC", desktopFormatLabel(ADTS_LC))
            assertEquals("MP4/AAC HE", desktopFormatLabel(MP4_HE))
            assertTrue(desktopFormatLabel(MP4_LC) != desktopFormatLabel(ADTS_LC))
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun indeterminateIndexOrRecoveryMarkerLookupFailsClosedWithoutDeletingMedia() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val fmt = webmFormat()
            val bytes = webmOpus("h1", 80)
            val script = ScriptedDetailed(
                mutableListOf(
                    { _, write ->
                        writeAll(write, bytes)
                        DownloadedStream(bytes.size.toLong(), fmt, identity("h1-id", 251, fmt, bytes.size.toLong()))
                    },
                ),
            )
            val initial = detailedStore(dir, script, WEBM_OPUS, contentProbe())
            try {
                assertEquals(DownloadsInitState.READY, initial.awaitInitialized())
                initial.save(listOf(Song("h1-id", "H1")))
                initial.awaitIdle()
            } finally {
                initial.closeAndJoin()
            }
            val downloads = downloadsDir(dir)
            val indexFile = downloads.resolve("index.json")
            val marker = downloads.resolve(DesktopDownloads.RECOVERY_MARKER_NAME)
            val media = audioFile(dir, "h1-id")
            val indexText = Files.readString(indexFile)
            val orphan = downloads.resolve("${"0".repeat(64)}.audio")
            Files.write(orphan, bytes)

            // Indeterminate index presence must abort initialization instead of opening an empty index and sweeping.
            val indexBackend = ShellWinBackend().also { backend ->
                backend.queryPathAttributesOverride = { p ->
                    if (FolderPathPolicy.samePath(p, indexFile)) PathAttributesQuery.Indeterminate(5) else null
                }
            }
            val indexCache = DesktopCacheAccess(downloads, backend = indexBackend)
            val indexStore = detailedStore(
                dir, ScriptedDetailed(mutableListOf()), WEBM_OPUS, contentProbe(), cacheAccess = indexCache,
            )
            try {
                assertEquals(DownloadsInitState.FAILED, indexStore.awaitInitialized())
                assertEquals(indexText, Files.readString(indexFile))
                assertTrue(Files.readAllBytes(media).contentEquals(bytes))
                assertTrue(Files.exists(orphan), "indeterminate index lookup must not sweep media")
            } finally {
                indexStore.closeAndJoin()
            }
            Files.deleteIfExists(orphan)

            // Indeterminate recovery-marker presence must similarly abort before any destructive recovery/sweep.
            Files.writeString(marker, "recovery")
            Files.write(orphan, bytes)
            val markerBackend = ShellWinBackend().also { backend ->
                backend.queryPathAttributesOverride = { p ->
                    if (FolderPathPolicy.samePath(p, marker)) PathAttributesQuery.Indeterminate(5) else null
                }
            }
            val markerCache = DesktopCacheAccess(downloads, backend = markerBackend)
            val markerStore = detailedStore(
                dir, ScriptedDetailed(mutableListOf()), WEBM_OPUS, contentProbe(), cacheAccess = markerCache,
            )
            try {
                assertEquals(DownloadsInitState.FAILED, markerStore.awaitInitialized())
                assertEquals(indexText, Files.readString(indexFile))
                assertTrue(Files.readAllBytes(media).contentEquals(bytes))
                assertTrue(Files.exists(orphan), "indeterminate marker lookup must not sweep media")
                assertTrue(Files.exists(marker))
            } finally {
                markerStore.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun inaccessibleSoleTransactionBackupPreservesRowAcrossTwoRestarts() = runBlocking<Unit> {
        for (suffix in listOf(".remove", ".rollback")) {
            val dir = tempDir()
            try {
                val fmt = webmFormat()
                val bytes = webmOpus("h2$suffix", 80)
                val script = ScriptedDetailed(
                    mutableListOf(
                        { _, write ->
                            writeAll(write, bytes)
                            DownloadedStream(bytes.size.toLong(), fmt, identity("h2-id", 251, fmt, bytes.size.toLong()))
                        },
                    ),
                )
                val initial = detailedStore(dir, script, WEBM_OPUS, contentProbe())
                try {
                    assertEquals(DownloadsInitState.READY, initial.awaitInitialized())
                    initial.save(listOf(Song("h2-id", "H2")))
                    initial.awaitIdle()
                } finally {
                    initial.closeAndJoin()
                }
                val downloads = downloadsDir(dir)
                val file = audioFile(dir, "h2-id")
                val backup = downloads.resolve("${fileKey("h2-id")}.123$suffix")
                Files.move(file, backup)
                assertTrue(Files.exists(backup))
                assertFalse(Files.exists(file))

                // Restart 1: the sole backup cannot be opened transiently; the row and backup must both survive.
                val backend = ShellWinBackend().also { b ->
                    b.failLeafOpen = { p -> FolderPathPolicy.samePath(p, backup) }
                }
                val cache = DesktopCacheAccess(downloads, backend = backend)
                val store1 = detailedStore(
                    dir, ScriptedDetailed(mutableListOf()), WEBM_OPUS, contentProbe(), cacheAccess = cache,
                )
                try {
                    assertEquals(DownloadsInitState.READY, store1.awaitInitialized())
                    assertEquals(listOf("h2-id"), store1.state.value.saved.map { it.song.videoId })
                    assertTrue(Files.exists(backup), "inaccessible transaction backup must remain for recovery")
                    assertFalse(Files.exists(file))
                } finally {
                    store1.closeAndJoin()
                }

                // Restart 2: healthy access restores the backup and keeps the indexed media.
                val store2 = detailedStore(dir, ScriptedDetailed(mutableListOf()), WEBM_OPUS, contentProbe())
                try {
                    assertEquals(DownloadsInitState.READY, store2.awaitInitialized())
                    assertEquals(listOf("h2-id"), store2.state.value.saved.map { it.song.videoId })
                    assertTrue(Files.exists(file))
                    assertTrue(Files.readAllBytes(file).contentEquals(bytes))
                    assertFalse(Files.exists(backup))
                } finally {
                    store2.closeAndJoin()
                }
            } finally {
                deleteRecursively(dir)
            }
        }
    }

    @Test
    fun lastReaderCloseDuringRemovalPersistDeletesOnlyAfterCommitAndFailureRetainsFile() = runBlocking<Unit> {
        // Success outcome: reservation blocks early delete; release after commit deletes the file.
        val okDir = tempDir()
        try {
            val fmt = webmFormat()
            val bytes = webmOpus("h3-ok", 80)
            val script = ScriptedDetailed(
                mutableListOf(
                    { _, write ->
                        writeAll(write, bytes)
                        DownloadedStream(bytes.size.toLong(), fmt, identity("h3-ok", 251, fmt, bytes.size.toLong()))
                    },
                ),
            )
            val store = detailedStore(okDir, script, WEBM_OPUS, contentProbe())
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("h3-ok", "H3 Ok")))
                store.awaitIdle()
                val file = audioFile(okDir, "h3-ok")
                val reader = assertNotNull(store.open("h3-ok"))
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                store.beforeIndexPersist = {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                try {
                    store.remove("h3-ok")
                    assertTrue(entered.await(5, TimeUnit.SECONDS), "removal reached index persist")
                    reader.close()
                    release.countDown()
                    store.awaitIdle()
                } finally {
                    release.countDown()
                    store.beforeIndexPersist = null
                }
                assertTrue(store.state.value.saved.isEmpty())
                assertFalse(Files.exists(file), "successful removal deletes media after persistence commits")
                assertEquals(
                    0L,
                    Files.list(downloadsDir(okDir)).use { s ->
                        s.filter {
                            val name = it.fileName.toString()
                            name.endsWith(".audio") || name.endsWith(".remove")
                        }.count()
                    },
                )
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(okDir)
        }

        // Failure outcome: rollback cancels pending deletion and keeps both row and file intact.
        val failDir = tempDir()
        try {
            val fmt = webmFormat()
            val bytes = webmOpus("h3-fail", 88)
            val script = ScriptedDetailed(
                mutableListOf(
                    { _, write ->
                        writeAll(write, bytes)
                        DownloadedStream(bytes.size.toLong(), fmt, identity("h3-fail", 251, fmt, bytes.size.toLong()))
                    },
                ),
            )
            val store = detailedStore(failDir, script, WEBM_OPUS, contentProbe())
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("h3-fail", "H3 Fail")))
                store.awaitIdle()
                val file = audioFile(failDir, "h3-fail")
                val reader = assertNotNull(store.open("h3-fail"))
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                store.beforeIndexPersist = {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    throw java.io.IOException("persist failure")
                }
                try {
                    store.remove("h3-fail")
                    assertTrue(entered.await(5, TimeUnit.SECONDS), "removal reached index persist")
                    reader.close()
                    release.countDown()
                    store.awaitIdle()
                } finally {
                    release.countDown()
                    store.beforeIndexPersist = null
                }
                val row = assertNotNull(store.state.value.saved.singleOrNull())
                assertEquals("h3-fail", row.song.videoId)
                assertTrue(Files.exists(file), "failed removal rollback must retain the pending file")
                assertTrue(Files.readAllBytes(file).contentEquals(bytes))
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(failDir)
        }
    }

    @Test
    fun transientExistingPinFailurePreservesSmartRowAndAccountsBytesForBothPins() = runBlocking<Unit> {
        val bigSize = 60L * 1024 * 1024
        val smallSize = 50L * 1024 * 1024
        val target = 100L * 1024 * 1024
        for (failOnCall in listOf(1, 2)) {
            val dir = tempDir()
            try {
                val downloads = Files.createDirectories(downloadsDir(dir))
                val big = audioFile(dir, "m2-big")
                val small = audioFile(dir, "m2-small")
                RandomAccessFile(big.toFile(), "rw").use { it.setLength(bigSize) }
                RandomAccessFile(small.toFile(), "rw").use { it.setLength(smallSize) }
                val recent = now - 1_000L
                val older = now - 2_000L
                val raw = """
                    {
                      "version": 2,
                      "smart": true,
                      "maxBytes": $target,
                      "budgetConfigured": true,
                      "saved": {
                        "m2-big": {
                          "song": {"video_id": "m2-big", "title": "Big"},
                          "bytes": $bigSize,
                          "manual": false,
                          "format": {"codec": "opus", "container": "webm", "itag": 0},
                          "source": "network"
                        },
                        "m2-small": {
                          "song": {"video_id": "m2-small", "title": "Small"},
                          "bytes": $smallSize,
                          "manual": false,
                          "format": {"codec": "opus", "container": "webm", "itag": 0},
                          "source": "network"
                        }
                      },
                      "groups": {},
                      "plays": {
                        "m2-big": {"song": {"video_id": "m2-big", "title": "Big"}, "times": [$older, $recent]},
                        "m2-small": {"song": {"video_id": "m2-small", "title": "Small"}, "times": [$recent]}
                      }
                    }
                """.trimIndent()
                Files.writeString(downloads.resolve("index.json"), raw)
                val backend = ShellWinBackend()
                val failActive = AtomicBoolean(false)
                val pinCalls = AtomicInteger()
                backend.failLeafOpen = { p ->
                    failActive.get() && FolderPathPolicy.samePath(p, big) && pinCalls.incrementAndGet() == failOnCall
                }
                val cache = DesktopCacheAccess(downloads, backend = backend)
                val script = ScriptedDetailed(mutableListOf())
                val store = detailedStore(dir, script, WEBM_OPUS, contentProbe(), cacheAccess = cache)
                try {
                    assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                    assertEquals(listOf("m2-big", "m2-small"), store.state.value.saved.map { it.song.videoId })
                    failActive.set(true)
                    store.smart(true)
                    store.awaitIdle()
                    assertEquals(
                        listOf("m2-big"),
                        store.state.value.saved.map { it.song.videoId },
                        "temporarily inaccessible eligible row stays in keep (pin call $failOnCall)",
                    )
                    assertEquals(failOnCall, pinCalls.get(), "one-shot failure hit the expected pin acquisition")
                    assertTrue(Files.exists(big), "preserved smart row keeps its media")
                    assertFalse(Files.exists(small), "remaining bytes account for the preserved inaccessible row")
                    assertTrue(script.calls.isEmpty(), "transient pin failure must not download a replacement")
                } finally {
                    store.closeAndJoin()
                }
            } finally {
                deleteRecursively(dir)
            }
        }
    }

    @Test
    fun failedOpenPinClearsGenerationMatchedValidation() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val fmt = webmFormat()
            val bytes = webmOpus("m3", 96)
            val script = ScriptedDetailed(
                mutableListOf(
                    { _, write ->
                        writeAll(write, bytes)
                        DownloadedStream(bytes.size.toLong(), fmt, identity("m3-id", 251, fmt, bytes.size.toLong()))
                    },
                ),
            )
            val probes = AtomicInteger()
            val store = detailedStore(dir, script, WEBM_OPUS, contentProbe(probes))
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("m3-id", "M3")))
                store.awaitIdle()
                val file = audioFile(dir, "m3-id")
                val original = Files.readAllBytes(file)
                val originalStamp = Files.getLastModifiedTime(file)
                val first = assertNotNull(store.open("m3-id"))
                first.close()

                // Truncate -> failed open pin must clear cached validation for this generation.
                Files.write(file, original.copyOf(original.size / 2))
                assertNull(store.open("m3-id"), "wrong-size file must fail the open pin")

                // Same-size corrupt rewrite with restored timestamp must not bypass probing via stale trust.
                val corrupt = ByteArray(original.size) { 0x5a }
                Files.write(file, corrupt)
                Files.setLastModifiedTime(file, originalStamp)
                val probesBefore = probes.get()
                assertNull(store.open("m3-id"), "failed pin must have cleared cached validation")
                assertTrue(probes.get() > probesBefore, "open must re-probe after the failed pin")

                Files.write(file, original)
                Files.setLastModifiedTime(file, originalStamp)
                val handle = assertNotNull(store.open("m3-id"))
                handle.close()
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun lastReaderCloseAtDeferredReplacementBoundaryFinalizesImmediately() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val fmt = webmFormat()
            val oldBytes = webmOpus("m4-old", 80)
            val newBytes = webmOpus("m4-new", 96)
            val script = ScriptedDetailed(
                mutableListOf(
                    { _, write ->
                        writeAll(write, oldBytes)
                        DownloadedStream(oldBytes.size.toLong(), fmt, identity("m4-id", 251, fmt, oldBytes.size.toLong(), "old"))
                    },
                    { _, write ->
                        writeAll(write, newBytes)
                        DownloadedStream(newBytes.size.toLong(), fmt, identity("m4-id", 251, fmt, newBytes.size.toLong(), "new"))
                    },
                ),
            )
            val cache = DesktopCacheAccess(downloadsDir(dir))
            val store = detailedStore(dir, script, WEBM_OPUS, contentProbe(), cacheAccess = cache)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("m4-id", "M4")))
                store.awaitIdle()
                val file = audioFile(dir, "m4-id")
                val reader = assertNotNull(store.open("m4-id"))
                val original = Files.readAllBytes(file)
                val originalStamp = Files.getLastModifiedTime(file)
                val corrupt = ByteArray(original.size) { 0x66 }
                Files.write(file, corrupt)
                Files.setLastModifiedTime(file, originalStamp)
                val partOpens = AtomicInteger()
                cache.openReadChannelForTest = { p ->
                    if (p.fileName.toString().endsWith(".part") && partOpens.incrementAndGet() == 3) {
                        reader.close()
                    }
                    FileChannel.open(p, StandardOpenOption.READ)
                }
                try {
                    store.save(listOf(Song("m4-id", "M4")))
                    store.awaitIdle()
                } finally {
                    cache.openReadChannelForTest = null
                }
                assertEquals(2, script.calls.size)
                val row = assertNotNull(store.state.value.saved.singleOrNull())
                assertEquals(newBytes.size.toLong(), row.bytes)
                assertTrue(Files.readAllBytes(file).contentEquals(newBytes))
                assertFalse(
                    Files.list(downloadsDir(dir)).use { s -> s.anyMatch { it.fileName.toString().endsWith(".part") } },
                    "already-drained replacement must finalize without leaving a staged part",
                )
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }
}
