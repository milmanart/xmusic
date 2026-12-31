package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import win.milmanart.xmusic.audio.CachedAudioProbe
import win.milmanart.xmusic.audio.FLAC
import win.milmanart.xmusic.audio.MP4_LC
import win.milmanart.xmusic.audio.OGG_OPUS
import win.milmanart.xmusic.audio.OGG_VORBIS
import win.milmanart.xmusic.audio.PROBE_INVALID
import win.milmanart.xmusic.audio.PROBE_UNSUPPORTED
import win.milmanart.xmusic.audio.WAV
import win.milmanart.xmusic.audio.WEBM_OPUS
import win.milmanart.xmusic.innertube.AudioFormat
import win.milmanart.xmusic.innertube.FileIdentity
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.DOWNLOAD_HEADROOM_BYTES
import win.milmanart.xmusic.player.DownloadRepresentationLost
import win.milmanart.xmusic.player.FolderStatus
import win.milmanart.xmusic.player.SaveIssue
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopFolderImportTest {
    private val maskAll = WEBM_OPUS or MP4_LC or WAV or FLAC or OGG_OPUS or OGG_VORBIS

    private fun tempDir(prefix: String = "xmusic-folder-import-"): Path = Files.createTempDirectory(prefix)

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

    private fun wavBytes(tag: String, payload: Int = 24): ByteArray =
        "WAVDATA".toByteArray(Charsets.US_ASCII) + tag.toByteArray(Charsets.US_ASCII) + ByteArray(payload) { it.toByte() }

    private fun webmBytes(tag: String, payload: Int = 32): ByteArray =
        byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) +
            "A_OPUS".toByteArray(Charsets.US_ASCII) + tag.toByteArray(Charsets.US_ASCII) + ByteArray(payload) { (it * 7).toByte() }

    private fun unsupportedBytes(tag: String = "u"): ByteArray = "UNSUPPORTED".toByteArray(Charsets.US_ASCII) + tag.toByteArray(Charsets.US_ASCII)

    private fun invalidBytes(tag: String = "bad"): ByteArray = "not-audio".toByteArray(Charsets.US_ASCII) + tag.toByteArray(Charsets.US_ASCII)

    private fun contentProbe(): (Path, Long) -> CachedAudioProbe = { path, bytes ->
        val head = runCatching { Files.newInputStream(path).use { it.readNBytes(32) } }.getOrDefault(ByteArray(0))
        val text = String(head, Charsets.ISO_8859_1)
        when {
            text.startsWith("WAVDATA") -> CachedAudioProbe(WAV, 44_100, 2, 480_000, 0)
            text.contains("ftyp") || text.contains("styp") -> CachedAudioProbe(MP4_LC, 44_100, 2, 44_100, 0)
            text.startsWith("UNSUPPORTED") -> CachedAudioProbe(0, 0, 0, 0, PROBE_UNSUPPORTED)
            head.size >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
                head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() && text.contains("A_OPUS") ->
                CachedAudioProbe(WEBM_OPUS, 48_000, 2, 48_000, 0)
            else -> if (bytes > 0) CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID) else CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        }
    }

    private class RecordingDownloader {
        val requested: MutableList<String> = Collections.synchronizedList(ArrayList())
        val calls: Int get() = requested.size

        val download: suspend (String, Quality, Long, (ByteArray, Int) -> Unit) -> Long =
            { id, _, maxBytes, write ->
                requested.add(id)
                val data = (
                    byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) +
                        "A_OPUS".toByteArray(Charsets.US_ASCII) + id.toByteArray(Charsets.US_ASCII) + ByteArray(24) { 1.toByte() }
                    )
                if (data.size > maxBytes) {
                    0L
                } else {
                    var off = 0
                    while (off < data.size) {
                        val n = minOf(16, data.size - off)
                        write(data.copyOfRange(off, off + n), n)
                        off += n
                    }
                    data.size.toLong()
                }
            }
    }

    private fun scanner(
        fs: MusicFileSystem = WindowsMusicFileAccess(),
        freeSpace: (Path) -> Long = { dir ->
            runCatching { Files.getFileStore(dir).usableSpace }.getOrDefault(0L)
        },
    ): DesktopMusicFolderScanner = DesktopMusicFolderScanner(
        fs = fs,
        forbiddenRoots = { emptyList() },
        freeSpace = freeSpace,
    )

    private fun store(
        dir: Path,
        downloader: RecordingDownloader = RecordingDownloader(),
        scanner: DesktopMusicFolderScanner = scanner(),
        folderSettings: DesktopFolderSettings? = null,
        freeSpace: () -> Long = { 10L * DesktopDownloads.MAX_TRACK_FILE_BYTES + DOWNLOAD_HEADROOM_BYTES },
        perTrackMaxBytes: Long = DesktopDownloads.MAX_TRACK_FILE_BYTES,
        mask: Int = maskAll,
        mono: () -> Long = { System.nanoTime() / 1_000_000L },
        toasts: MutableList<String> = ArrayList(),
    ): DesktopDownloads = DesktopDownloads(
        profileDir = dir,
        downloadAudio = downloader.download,
        qualityProvider = { Quality.HIGH },
        toast = { toasts.add(it) },
        freeSpace = { freeSpace() },
        perTrackMaxBytes = perTrackMaxBytes,
        maskProvider = { mask },
        cachedProbe = contentProbe(),
        folderSettings = folderSettings,
        scanner = scanner,
        ioDispatcher = Dispatchers.IO.limitedParallelism(1),
        monoNowMs = mono,
    )

    private fun partCount(dir: Path): Long =
        if (!Files.isDirectory(downloadsDir(dir))) 0L
        else Files.list(downloadsDir(dir)).use { s -> s.filter { it.fileName.toString().endsWith(".part") }.count() }

    @Test
    fun preferredFolderCopiesImportsPersistsFormatAndNeverMutatesSourceOrUsesNetwork() = runBlocking<Unit> {
        val profile = tempDir()
        val root = tempDir("xmusic-library-")
        try {
            val bytes = wavBytes("song")
            val source = root.resolve("vid-folder.wav")
            Files.write(source, bytes)
            val beforeModified = Files.getLastModifiedTime(source)
            val downloader = RecordingDownloader()
            val store = store(profile, downloader)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.selectMusicFolder(root)
                store.awaitIdle()
                val ready = store.state.value.folder
                assertEquals(root.toRealPath().fileName.toString(), ready.name, "only sanitized basename is exposed")
                assertEquals(FolderStatus.READY, ready.status)
                assertFalse(ready.networkFallback)
                assertNull(ready.issue)

                store.save(listOf(Song("vid-folder", "Catalog Title", artists = listOf("Artist"), durationMs = 0)))
                store.awaitIdle()
                assertEquals(0, downloader.calls, "preferred folder import never asks the network")
                val row = assertNotNull(store.state.value.saved.singleOrNull())
                assertTrue(row.manual)
                assertEquals("folder", row.source)
                val fmt = assertNotNull(row.format)
                assertEquals(AudioFormat("pcm", "wav", 0, 0, 44_100, ""), fmt)
                assertFalse(fmt.premium, "folder rows are never premium (itag 0)")
                assertEquals(10_000L, row.song.durationMs, "catalog duration filled from probe frames")
                assertEquals("Catalog Title", row.song.title)
                assertEquals(listOf("Artist"), row.song.artists)
                assertEquals(bytes.size.toLong(), row.bytes)
                assertTrue(Files.readAllBytes(audioFile(profile, "vid-folder")).contentEquals(bytes))
                assertTrue(Files.readAllBytes(source).contentEquals(bytes), "source bytes are untouched")
                assertEquals(beforeModified, Files.getLastModifiedTime(source), "source timestamps are untouched")
                assertEquals(0L, partCount(profile))
                assertEquals(0, store.state.value.unavailableIds.size)

                val indexText = Files.readString(downloadsDir(profile).resolve("index.json"))
                val index = Json.parseToJsonElement(indexText).jsonObject
                val savedRow = index["saved"]!!.jsonObject["vid-folder"]!!.jsonObject
                assertEquals("folder", savedRow["source"]!!.jsonPrimitive.content)
                assertEquals("pcm", savedRow["format"]!!.jsonObject["codec"]!!.jsonPrimitive.content)
                assertEquals("wav", savedRow["format"]!!.jsonObject["container"]!!.jsonPrimitive.content)
                assertEquals(0, savedRow["format"]!!.jsonObject["itag"]!!.jsonPrimitive.content.toInt())
                assertFalse(indexText.contains(root.toString()), "index never stores folder paths")
                assertFalse(indexText.contains("vid-folder.wav"), "index never stores source file names")
            } finally {
                store.closeAndJoin()
            }

            // Reopen without a folder configured: persisted format/source replay locally; no network.
            val reopenDownloader = RecordingDownloader()
            val reopened = store(profile, reopenDownloader)
            try {
                assertEquals(DownloadsInitState.READY, reopened.awaitInitialized())
                reopened.awaitIdle()
                val handle = assertNotNull(reopened.open("vid-folder"))
                assertEquals(AudioFormat("pcm", "wav", 0, 0, 44_100, ""), handle.format)
                assertEquals("folder", handle.source)
                val read = ByteArray(bytes.size)
                handle.read(0, read, bytes.size)
                assertTrue(read.contentEquals(bytes))
                handle.close()
                assertEquals(0, reopenDownloader.calls)

                // Losing the decoder bit keeps the row pinned/visible, marks unavailable, removal still works.
                reopened.refreshDecoderAvailability(WEBM_OPUS)
                reopened.awaitIdle()
                assertEquals(setOf("vid-folder"), reopened.state.value.unavailableIds)
                assertNull(reopened.open("vid-folder"))
                assertEquals(listOf("vid-folder"), reopened.state.value.saved.map { it.song.videoId })
                reopened.refreshDecoderAvailability(maskAll)
                reopened.awaitIdle()
                assertTrue(reopened.state.value.unavailableIds.isEmpty())
            } finally {
                reopened.closeAndJoin()
            }
        } finally {
            deleteRecursively(profile)
            deleteRecursively(root)
        }
    }

    @Test
    fun explicitFallbackOnlyForUnsuitableMatchesAndNoFolderUsesNetwork() = runBlocking<Unit> {
        val profile = tempDir()
        val root = tempDir("xmusic-library-fallback-")
        try {
            Files.write(root.resolve("ambig.wav"), wavBytes("a"))
            Files.write(root.resolve("AMBIG.flac"), wavBytes("b"))
            Files.write(root.resolve("unsupported.wav"), unsupportedBytes())
            Files.write(root.resolve("invalid.wav"), invalidBytes())
            val downloader = RecordingDownloader()
            val store = store(profile, downloader)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.selectMusicFolder(root)
                store.awaitIdle()
                assertEquals(FolderStatus.READY, store.state.value.folder.status)

                store.save(listOf(Song("missing", "Missing")))
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                assertEquals(0, downloader.calls)
                assertEquals(SaveIssue.NO_MATCH, store.state.value.folder.issue)

                store.save(listOf(Song("ambig", "Ambiguous")))
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                assertEquals(0, downloader.calls)
                assertEquals(SaveIssue.AMBIGUOUS, store.state.value.folder.issue)

                store.save(listOf(Song("unsupported", "Unsupported")))
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                assertEquals(0, downloader.calls)
                assertEquals(SaveIssue.UNSUPPORTED, store.state.value.folder.issue)

                store.save(listOf(Song("invalid", "Invalid")))
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                assertEquals(0, downloader.calls)
                assertEquals(SaveIssue.INVALID, store.state.value.folder.issue)

                // Explicit user consent enables network fallback for missing/ambiguous/unsupported/malformed.
                store.setFolderNetworkFallback(true)
                store.awaitIdle()
                assertTrue(store.state.value.folder.networkFallback)
                for (id in listOf("missing", "ambig", "unsupported", "invalid")) {
                    store.save(listOf(Song(id, "Fallback $id")))
                    store.awaitIdle()
                }
                assertEquals(4, downloader.calls)
                val saved = store.state.value.saved.associateBy { it.song.videoId }
                assertEquals(setOf("missing", "ambig", "unsupported", "invalid"), saved.keys)
                assertTrue(saved.values.all { it.source == "network" && it.manual })
                assertNull(store.state.value.folder.issue, "successful fallback clears the folder issue")
            } finally {
                store.closeAndJoin()
            }

            // No folder selected: original network mode works without any consent flag.
            val noFolderProfile = tempDir()
            try {
                val netDownloader = RecordingDownloader()
                val netStore = store(noFolderProfile, netDownloader)
                try {
                    assertEquals(DownloadsInitState.READY, netStore.awaitInitialized())
                    netStore.awaitIdle()
                    assertEquals(FolderStatus.NONE, netStore.state.value.folder.status)
                    assertNull(netStore.state.value.folder.name)
                    netStore.save(listOf(Song("plain-net", "Plain")))
                    netStore.awaitIdle()
                    assertEquals(1, netDownloader.calls)
                    assertEquals("network", netStore.state.value.saved.single().source)
                } finally {
                    netStore.closeAndJoin()
                }
            } finally {
                deleteRecursively(noFolderProfile)
            }
        } finally {
            deleteRecursively(profile)
            deleteRecursively(root)
        }
    }

    @Test
    fun fileTooLargeSpaceAndLostRootNeverFallbackAndKeepExistingGoodEntry() = runBlocking<Unit> {
        val profile = tempDir()
        val root = tempDir("xmusic-library-limits-")
        try {
            Files.write(root.resolve("big.wav"), wavBytes("big", payload = 512))
            Files.write(root.resolve("space.wav"), wavBytes("space"))
            Files.write(root.resolve("keep.wav"), wavBytes("keep"))
            val downloader = RecordingDownloader()
            val tightScanner = scanner(freeSpace = { 10L * 1024 * 1024 })
            val store = store(profile, downloader, scanner = tightScanner, perTrackMaxBytes = 128L)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.selectMusicFolder(root)
                store.awaitIdle()
                store.setFolderNetworkFallback(true)
                store.awaitIdle()

                // Space: scanner free-space headroom fails with SPACE and never touches the network.
                store.save(listOf(Song("space", "Space")))
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                assertEquals(0, downloader.calls)
                assertEquals(SaveIssue.SPACE, store.state.value.folder.issue)

            } finally {
                store.closeAndJoin()
            }

            val profile2 = tempDir()
            try {
                val bigDownloader = RecordingDownloader()
                val bigStore = store(profile2, bigDownloader, perTrackMaxBytes = 64L)
                try {
                    assertEquals(DownloadsInitState.READY, bigStore.awaitInitialized())
                    bigStore.selectMusicFolder(root)
                    bigStore.awaitIdle()
                    bigStore.setFolderNetworkFallback(true)
                    bigStore.awaitIdle()
                    bigStore.save(listOf(Song("big", "Big")))
                    bigStore.awaitIdle()
                    assertTrue(bigStore.state.value.saved.isEmpty())
                    assertEquals(0, bigDownloader.calls)
                    assertEquals(SaveIssue.INVALID, bigStore.state.value.folder.issue)
                } finally {
                    bigStore.closeAndJoin()
                }
            } finally {
                deleteRecursively(profile2)
            }

            // Valid entry stays reachable even after the folder root disappears and on a failed replacement attempt.
            val profile3 = tempDir()
            try {
                val goodDownloader = RecordingDownloader()
                val goodStore = store(profile3, goodDownloader)
                try {
                    assertEquals(DownloadsInitState.READY, goodStore.awaitInitialized())
                    goodStore.selectMusicFolder(root)
                    goodStore.awaitIdle()
                    goodStore.save(listOf(Song("keep", "Keep")))
                    goodStore.awaitIdle()
                    val before = assertNotNull(goodStore.state.value.saved.singleOrNull())
                    assertEquals("folder", before.source)
                    val cached = Files.readAllBytes(audioFile(profile3, "keep"))
                    // Remove the source root entirely (lost permission/unavailable); cached copy still wins.
                    deleteRecursively(root)
                    goodStore.save(listOf(Song("keep", "Keep Again")))
                    goodStore.awaitIdle()
                    val after = assertNotNull(goodStore.state.value.saved.singleOrNull())
                    assertEquals(before.format, after.format)
                    assertEquals("folder", after.source)
                    assertTrue(Files.readAllBytes(audioFile(profile3, "keep")).contentEquals(cached))
                    assertEquals(0, goodDownloader.calls)
                    // A different uncached id fails (root lost, no implicit fallback even with consent).
                    goodStore.setFolderNetworkFallback(true)
                    goodStore.awaitIdle()
                    goodStore.rescanMusicFolder()
                    goodStore.awaitIdle()
                    assertEquals(FolderStatus.UNAVAILABLE, goodStore.state.value.folder.status)
                    goodStore.save(listOf(Song("another", "Another")))
                    goodStore.awaitIdle()
                    assertFalse(goodStore.state.value.saved.any { it.song.videoId == "another" })
                    assertEquals(0, goodDownloader.calls)
                } finally {
                    goodStore.closeAndJoin()
                }
            } finally {
                deleteRecursively(profile3)
            }
        } finally {
            deleteRecursively(profile)
            runCatching { deleteRecursively(root) }
        }
    }

    // ---- deterministic fake filesystem for race/partial/freshness tests ------------------------------------

    private class FakeMusicFs(roots: Map<Path, Map<String, ByteArray>>) : MusicFileSystem {
        val roots: LinkedHashMap<Path, LinkedHashMap<String, ByteArray>> = LinkedHashMap<Path, LinkedHashMap<String, ByteArray>>().also { map ->
            for ((root, files) in roots) map[root.toAbsolutePath().normalize()] = LinkedHashMap(files)
        }
        val listCalls = AtomicInteger()
        val copyCalls = AtomicInteger()
        @Volatile var validateFailure: FolderException? = null
        @Volatile var partialDirectories: Set<String> = emptySet()
        @Volatile var deniedDirectories: Set<String> = emptySet()
        @Volatile var copyStarted: CompletableDeferred<Unit>? = null
        @Volatile var copyGate: CountDownLatch? = null
        @Volatile var copyFailure: FolderException? = null
        @Volatile var copyFreeSpaceOverride: Long? = null
        @Volatile var rootFileId: Long = 1L
        @Volatile var gateOnListCall: Int? = null
        @Volatile var listEntered: CompletableDeferred<Unit>? = null
        @Volatile var listGate: CountDownLatch? = null
        @Volatile var listGateOutcome: Boolean? = null
        @Volatile var copyGateOutcome: Boolean? = null

        fun removeRoot(root: Path) {
            roots.keys.removeAll { FolderPathPolicy.samePath(it, root) }
        }

        private fun locate(path: Path): Pair<Path, LinkedHashMap<String, ByteArray>>? {
            val norm = path.toAbsolutePath().normalize()
            for ((root, files) in roots) {
                if (FolderPathPolicy.isSameOrDescendant(norm, root)) return root to files
            }
            return null
        }

        private fun relative(root: Path, path: Path): String {
            val norm = path.toAbsolutePath().normalize()
            val rel = root.toAbsolutePath().normalize().relativize(norm)
            return (0 until rel.nameCount).joinToString("/") { rel.getName(it).toString() }
        }

        override fun validateRoot(root: Path, forbiddenRoots: List<Path>): ValidatedRoot {
            validateFailure?.let { throw it }
            val norm = root.toAbsolutePath().normalize()
            val match = roots.keys.firstOrNull { FolderPathPolicy.samePath(it, norm) }
                ?: throw FolderException(SaveIssue.IO)
            val chain = FolderPathPolicy.parentChain(match).map { component ->
                StampedPath(component, stamp(component) ?: FileStamp(7L, 1000L + component.nameCount, 0L, 1000L, WinAttributes.DIRECTORY, 1))
            }
            return ValidatedRoot(match, chain, 7L)
        }

        override fun attributes(path: Path): PathAttributes? {
            val (root, files) = locate(path) ?: return null
            val rel = relative(root, path)
            if (rel.isEmpty()) return PathAttributes(WinAttributes.DIRECTORY, 0L, 1000L)
            files[rel]?.let { return PathAttributes(WinAttributes.ARCHIVE, it.size.toLong(), 1000L + it.size) }
            if (files.keys.any { it.startsWith("$rel/") }) return PathAttributes(WinAttributes.DIRECTORY, 0L, 1000L)
            return null
        }

        override fun listDirectory(directory: Path): List<String>? {
            val call = listCalls.incrementAndGet()
            if (gateOnListCall == call) {
                listEntered?.complete(Unit)
                listGateOutcome = listGate?.await(10, TimeUnit.SECONDS)
            }
            val (root, files) = locate(directory) ?: return null
            val rel = relative(root, directory)
            if (rel in partialDirectories) throw FolderException(SaveIssue.IO)
            if (rel in deniedDirectories) return null
            val prefix = if (rel.isEmpty()) "" else "$rel/"
            val names = LinkedHashSet<String>()
            for (key in files.keys) {
                if (!key.startsWith(prefix)) continue
                val remainder = key.substring(prefix.length)
                if (remainder.isEmpty()) continue
                names.add(remainder.substringBefore('/'))
            }
            return names.toList()
        }

        override fun stamp(path: Path): FileStamp? {
            val attrs = attributes(path) ?: return null
            val (root, _) = locate(path) ?: return null
            val rel = relative(root, path)
            val id = when {
                rel.isEmpty() -> rootFileId
                attrs.rawAttributes and WinAttributes.DIRECTORY != 0 -> 10_000L + rel.hashCode().toLong()
                else -> 20_000L + rel.hashCode().toLong()
            }
            return FileStamp(
                volumeSerial = 7L,
                fileId = id,
                size = attrs.size,
                lastWriteTime = attrs.lastWriteTime,
                attributes = attrs.rawAttributes,
                linkCount = 1,
            )
        }

        override fun copyVerified(
            validatedRoot: ValidatedRoot,
            directoryStamps: Map<String, FileStamp>,
            sourcePath: Path,
            expectedFileStamp: FileStamp,
            part: Path,
            limit: Long,
            freeSpace: (Path) -> Long,
            stillCurrent: () -> Boolean,
            checkCancelled: () -> Unit,
        ): Long {
            copyCalls.incrementAndGet()
            val rootKey = roots.keys.firstOrNull { FolderPathPolicy.samePath(it, validatedRoot.canonical) }
                ?: throw FolderException(SaveIssue.INVALID)
            val files = roots.getValue(rootKey)
            val rel = relative(rootKey, sourcePath)
            val data = files[rel] ?: throw FolderException(SaveIssue.INVALID)
            if (Files.exists(part)) throw FolderException(SaveIssue.INVALID)
            checkCancelled()
            if (!stillCurrent()) throw FolderException(SaveIssue.INVALID)
            copyFailure?.let { throw it }
            val available = copyFreeSpaceOverride ?: freeSpace(part.parent)
            if (available < data.size.toLong() + MusicFolderLimits.FREE_SPACE_HEADROOM_BYTES) throw FolderException(SaveIssue.SPACE)
            if (data.size.toLong() > minOf(limit, MusicFolderLimits.MAX_COPY_BYTES)) throw FolderException(SaveIssue.INVALID)
            val channel = FileChannel.open(part, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            try {
                channel.write(ByteBuffer.wrap(data))
                channel.force(true)
            } finally {
                channel.close()
            }
            // Signal only after the part file exists with its bytes; the test inspects the in-flight part
            // while copy() is blocked on the gate below.
            copyStarted?.complete(Unit)
            copyGateOutcome = copyGate?.await(10, TimeUnit.SECONDS)
            checkCancelled()
            if (!stillCurrent()) throw FolderException(SaveIssue.INVALID)
            return data.size.toLong()
        }
    }

    private fun fakeFolderPath(name: String): Path = Paths.get("C:\\$name")

    @Test
    fun incompleteScanAndLostPermissionNeverFallbackEvenWithConsent() = runBlocking<Unit> {
        val root = fakeFolderPath("PartialLibrary")
        val fs = FakeMusicFs(mapOf(root to mapOf("song.wav" to wavBytes("song"))))
        fs.partialDirectories = setOf("blocked") // unused unless a subdir exists; force failure via extra directory file
        // Make the tree have a directory "blocked" whose listing fails, leaving matches complete=false.
        fs.roots[root]!!["blocked/x.wav"] = wavBytes("x")
        val downloader = RecordingDownloader()
        val profile = tempDir()
        val store = store(profile, downloader, scanner = scanner(fs))
        try {
            assertEquals(DownloadsInitState.READY, store.awaitInitialized())
            store.selectMusicFolder(root)
            store.awaitIdle()
            assertEquals(FolderStatus.PARTIAL, store.state.value.folder.status)
            store.setFolderNetworkFallback(true)
            store.awaitIdle()
            store.save(listOf(Song("song", "Song")))
            store.awaitIdle()
            assertTrue(store.state.value.saved.isEmpty())
            assertEquals(0, downloader.calls, "incomplete scan never implicitly starts a network transfer")
            assertEquals(SaveIssue.INVALID, store.state.value.folder.issue)

            fs.validateFailure = FolderException(SaveIssue.IO)
            store.rescanMusicFolder()
            store.awaitIdle()
            assertEquals(FolderStatus.UNAVAILABLE, store.state.value.folder.status)
            assertEquals(SaveIssue.IO, store.state.value.folder.issue)
            store.save(listOf(Song("song", "Song")))
            store.awaitIdle()
            assertTrue(store.state.value.saved.isEmpty())
            assertEquals(0, downloader.calls, "lost permission never falls back to the network")
        } finally {
            store.closeAndJoin()
            deleteRecursively(profile)
        }
    }

    @Test
    fun deniedRootListingFailsScanAsUnavailableAndNeverFallsBack() = runBlocking<Unit> {
        val root = fakeFolderPath("DeniedLibrary")
        val fs = FakeMusicFs(mapOf(root to mapOf("song.wav" to wavBytes("song"))))
        fs.deniedDirectories = setOf("")
        val downloader = RecordingDownloader()
        val profile = tempDir()
        val store = store(profile, downloader, scanner = scanner(fs))
        try {
            assertEquals(DownloadsInitState.READY, store.awaitInitialized())
            store.selectMusicFolder(root)
            store.awaitIdle()
            assertEquals(FolderStatus.UNAVAILABLE, store.state.value.folder.status)
            assertEquals(SaveIssue.IO, store.state.value.folder.issue)
            store.setFolderNetworkFallback(true)
            store.awaitIdle()
            store.save(listOf(Song("song", "Song")))
            store.awaitIdle()
            assertTrue(store.state.value.saved.isEmpty())
            assertEquals(0, downloader.calls, "denied root enumeration must never use hybrid fallback")
        } finally {
            store.closeAndJoin()
            deleteRecursively(profile)
        }
    }

    @Test
    fun unpluggedRootWithFreshIndexIsRevalidatedBeforeHybridFallbackWithoutRescan() = runBlocking<Unit> {
        val root = fakeFolderPath("UnplugLibrary")
        val fs = FakeMusicFs(mapOf(root to mapOf("song.wav" to wavBytes("song"))))
        val downloader = RecordingDownloader()
        val profile = tempDir()
        val store = store(profile, downloader, scanner = scanner(fs))
        try {
            assertEquals(DownloadsInitState.READY, store.awaitInitialized())
            store.selectMusicFolder(root)
            store.awaitIdle()
            assertEquals(FolderStatus.READY, store.state.value.folder.status)
            store.setFolderNetworkFallback(true)
            store.awaitIdle()
            assertTrue(store.state.value.folder.networkFallback)

            // The drive disappears while the freshly scanned index remains cached and no rescan runs.
            fs.removeRoot(root)
            store.save(listOf(Song("missing", "Missing")))
            store.awaitIdle()
            assertTrue(store.state.value.saved.isEmpty())
            assertEquals(0, downloader.calls, "unplugged drive must never fall back to the network")
            assertEquals(FolderStatus.UNAVAILABLE, store.state.value.folder.status)
            assertEquals(SaveIssue.IO, store.state.value.folder.issue)
        } finally {
            store.closeAndJoin()
            deleteRecursively(profile)
        }
    }

    @Test
    fun staleRootSwapAndClearDuringCopyDiscardStaleWorkAndCleanParts() = runBlocking<Unit> {
        val rootA = fakeFolderPath("LibraryA")
        val rootB = fakeFolderPath("LibraryB")
        val bytesA = wavBytes("A")
        val bytesB = wavBytes("B")
        val fs = FakeMusicFs(
            mapOf(
                rootA to mapOf("song.wav" to bytesA),
                rootB to mapOf("song.wav" to bytesB),
            ),
        )
        val downloader = RecordingDownloader()
        val profile = tempDir()
        val started = CompletableDeferred<Unit>()
        val gate = CountDownLatch(1)
        fs.copyStarted = started
        fs.copyGate = gate
        val store = store(profile, downloader, scanner = scanner(fs))
        try {
            assertEquals(DownloadsInitState.READY, store.awaitInitialized())
            store.selectMusicFolder(rootA)
            store.awaitIdle()
            assertEquals(FolderStatus.READY, store.state.value.folder.status)

            store.save(listOf(Song("song", "Song")))
            withTimeout(10_000L) { started.await() }
            assertTrue(partCount(profile) >= 1L, "copy has an in-flight part")
            // User changes the folder while the copy is blocked inside H.
            store.selectMusicFolder(rootB)
            gate.countDown()
            store.awaitIdle()
            assertTrue(fs.copyGateOutcome == true, "copy gate must be released by countDown, not timeout")
            assertTrue(store.state.value.saved.isEmpty(), "stale root A copy must not commit")
            assertEquals(FolderStatus.READY, store.state.value.folder.status)
            assertEquals("LibraryB", store.state.value.folder.name)
            assertEquals(0L, partCount(profile), "canceled copy part is removed")
            assertEquals(0, downloader.calls, "stale copy never falls back to network")

            // Fresh save after swap uses root B bytes.
            fs.copyStarted = null
            fs.copyGate = null
            fs.copyGateOutcome = null
            store.save(listOf(Song("song", "Song")))
            store.awaitIdle()
            val row = assertNotNull(store.state.value.saved.singleOrNull())
            assertEquals("folder", row.source)
            assertTrue(Files.readAllBytes(audioFile(profile, "song")).contentEquals(bytesB))
            assertEquals(0, downloader.calls, "network is still unused")

            // Clear during copy: fallback was enabled, yet a cleared stale copy must neither commit nor download.
            val rootC = fakeFolderPath("LibraryC")
            fs.roots[rootC] = linkedMapOf("other.wav" to wavBytes("C"))
            val started2 = CompletableDeferred<Unit>()
            val gate2 = CountDownLatch(1)
            fs.copyStarted = started2
            fs.copyGate = gate2
            store.selectMusicFolder(rootC)
            store.awaitIdle()
            store.setFolderNetworkFallback(true)
            store.awaitIdle()
            store.save(listOf(Song("other", "Other")))
            withTimeout(10_000L) { started2.await() }
            store.clearMusicFolder()
            gate2.countDown()
            store.awaitIdle()
            assertTrue(fs.copyGateOutcome == true, "second copy gate must be released by countDown, not timeout")
            assertTrue(store.state.value.saved.none { it.song.videoId == "other" })
            assertEquals(FolderStatus.NONE, store.state.value.folder.status)
            assertNull(store.state.value.folder.name)
            assertEquals(0, downloader.calls)
            assertEquals(0L, partCount(profile))
        } finally {
            fs.copyGate?.countDown()
            fs.copyGate = null
            store.closeAndJoin()
            deleteRecursively(profile)
        }
    }

    @Test
    fun saveTriggersScanWhenIndexOlderThanFiveMinutesAndCoalescesConcurrentScans() = runBlocking<Unit> {
        val root = fakeFolderPath("FreshLibrary")
        val fs = FakeMusicFs(mapOf(root to emptyMap()))
        val mono = AtomicLong(10_000L)
        val downloader = RecordingDownloader()
        val profile = tempDir()
        val store = store(profile, downloader, scanner = scanner(fs), mono = { mono.get() })
        try {
            assertEquals(DownloadsInitState.READY, store.awaitInitialized())
            store.selectMusicFolder(root)
            store.awaitIdle()
            assertEquals(FolderStatus.READY, store.state.value.folder.status)
            val initialLists = fs.listCalls.get()
            assertTrue(initialLists >= 1)

            // Add a new track after the scan. A fresh index (<5 min) does not rescan on save.
            fs.roots[root]!!["fresh.wav"] = wavBytes("fresh")
            store.save(listOf(Song("fresh", "Fresh")))
            store.awaitIdle()
            assertTrue(store.state.value.saved.isEmpty())
            assertEquals(SaveIssue.NO_MATCH, store.state.value.folder.issue)
            // A fresh index is reused without a rescan; only the required root availability revalidation lists the root.
            assertEquals(initialLists + 1, fs.listCalls.get(), "fresh index is reused without rescanning")

            // Older than 5 minutes: the save triggers a new generation-stamped scan and then matches.
            mono.addAndGet(5L * 60L * 1000L + 1L)
            store.save(listOf(Song("fresh", "Fresh")))
            store.awaitIdle()
            assertTrue(fs.listCalls.get() > initialLists, "stale index is refreshed by a save")
            val row = assertNotNull(store.state.value.saved.singleOrNull { it.song.videoId == "fresh" })
            assertEquals("folder", row.source)
            assertEquals(0, downloader.calls)
        } finally {
            store.closeAndJoin()
            deleteRecursively(profile)
        }
    }

    // ---- real settings integration (protected folder preferences) -------------------------------------------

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

    @Test
    fun folderSettingsPersistSelectFallbackRescanAndClearWithProtectedBlob() = runBlocking<Unit> {
        val profile = tempDir()
        val root1 = tempDir("xmusic-sett-root1-")
        val root2 = tempDir("xmusic-sett-root2-")
        try {
            Files.write(root1.resolve("one.wav"), wavBytes("one"))
            Files.write(root2.resolve("two.wav"), wavBytes("two"))
            val prefs = FilePrefs(profile.resolve("prefs.json"))
            val protector = FakeProtector()
            val settings = DesktopFolderSettings(prefs, protector, MemoryFolderRevocationPersistence())
            val downloader = RecordingDownloader()
            val store = store(profile, downloader, folderSettings = settings)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.selectMusicFolder(root1)
                store.awaitIdle()
                assertEquals(root1.toRealPath(), settings.load().root)
                assertEquals("0", prefs.get(DesktopFolderSettings.KEY_NETWORK))
                val rawPrefs = Files.readString(profile.resolve("prefs.json"))
                assertFalse(rawPrefs.contains(root1.toString()), "folder path is never stored in plaintext")
                assertFalse(rawPrefs.contains(root1.fileName.toString()), "raw folder name is not stored")
                assertNotNull(prefs.get(DesktopFolderSettings.KEY_FOLDER))
                assertTrue(Base64.getDecoder().decode(prefs.get(DesktopFolderSettings.KEY_FOLDER)!!).isNotEmpty())

                store.setFolderNetworkFallback(true)
                store.awaitIdle()
                assertEquals("1", prefs.get(DesktopFolderSettings.KEY_NETWORK))
                assertTrue(store.state.value.folder.networkFallback)

                // Choosing a new folder starts with fallback disabled.
                store.selectMusicFolder(root2)
                store.awaitIdle()
                assertEquals(root2.toRealPath(), settings.load().root)
                assertEquals("0", prefs.get(DesktopFolderSettings.KEY_NETWORK))
                assertFalse(store.state.value.folder.networkFallback)
                assertEquals(root2.toRealPath().fileName.toString(), store.state.value.folder.name)

                // Persisted folder restores on a fresh store; initialization is not blocked on tree walking.
                store.closeAndJoin()
                val restoreSettings = DesktopFolderSettings(FilePrefs(profile.resolve("prefs.json")), protector, MemoryFolderRevocationPersistence())
                val restoreStore = store(profile, RecordingDownloader(), folderSettings = restoreSettings)
                try {
                    assertEquals(DownloadsInitState.READY, restoreStore.awaitInitialized())
                    restoreStore.awaitIdle()
                    assertEquals(FolderStatus.READY, restoreStore.state.value.folder.status)
                    assertEquals(root2.toRealPath().fileName.toString(), restoreStore.state.value.folder.name)
                } finally {
                    restoreStore.closeAndJoin()
                }

                val thirdSettings = DesktopFolderSettings(FilePrefs(profile.resolve("prefs.json")), protector, MemoryFolderRevocationPersistence())
                val thirdStore = store(profile, RecordingDownloader(), folderSettings = thirdSettings)
                try {
                    assertEquals(DownloadsInitState.READY, thirdStore.awaitInitialized())
                    thirdStore.awaitIdle()
                    thirdStore.clearMusicFolder()
                    thirdStore.awaitIdle()
                    assertEquals(FolderStatus.NONE, thirdStore.state.value.folder.status)
                    assertNull(thirdSettings.load().root)
                    val clearedPrefs = FilePrefs(profile.resolve("prefs.json"))
                    assertNull(clearedPrefs.get(DesktopFolderSettings.KEY_FOLDER))
                    assertNull(clearedPrefs.get(DesktopFolderSettings.KEY_NETWORK))
                } finally {
                    thirdStore.closeAndJoin()
                }
            } finally {
                runCatching { store.closeAndJoin() }
            }
        } finally {
            deleteRecursively(profile)
            deleteRecursively(root1)
            deleteRecursively(root2)
        }
    }

    @Test
    fun cachedIndexWithDeniedRootListingNeverFallsBackEvenWithConsent() = runBlocking<Unit> {
        val root = fakeFolderPath("DeniedCachedLibrary")
        val fs = FakeMusicFs(mapOf(root to mapOf("song.wav" to wavBytes("song"))))
        val downloader = RecordingDownloader()
        val profile = tempDir()
        val store = store(profile, downloader, scanner = scanner(fs))
        try {
            assertEquals(DownloadsInitState.READY, store.awaitInitialized())
            store.selectMusicFolder(root)
            store.awaitIdle()
            assertEquals(FolderStatus.READY, store.state.value.folder.status)
            store.setFolderNetworkFallback(true)
            store.awaitIdle()
            assertTrue(store.state.value.folder.networkFallback)

            // Revoke enumeration permission after the successful scan while the cached index is still fresh.
            fs.deniedDirectories = setOf("")
            store.save(listOf(Song("missing", "Missing")))
            store.awaitIdle()
            assertTrue(store.state.value.saved.isEmpty())
            assertEquals(0, downloader.calls, "denied root enumeration must never permit cached-index fallback")
            assertEquals(FolderStatus.UNAVAILABLE, store.state.value.folder.status)
            assertEquals(SaveIssue.IO, store.state.value.folder.issue)
        } finally {
            store.closeAndJoin()
            deleteRecursively(profile)
        }
    }

    @Test
    fun swappedRootIdentityInvalidatesCachedIndexBeforeFallback() = runBlocking<Unit> {
        val root = fakeFolderPath("SwappedRootLibrary")
        val fs = FakeMusicFs(mapOf(root to mapOf("song.wav" to wavBytes("song"))))
        val downloader = RecordingDownloader()
        val profile = tempDir()
        val store = store(profile, downloader, scanner = scanner(fs))
        try {
            assertEquals(DownloadsInitState.READY, store.awaitInitialized())
            store.selectMusicFolder(root)
            store.awaitIdle()
            assertEquals(FolderStatus.READY, store.state.value.folder.status)
            store.setFolderNetworkFallback(true)
            store.awaitIdle()

            // Same lexical root path now resolves to a different directory identity.
            fs.rootFileId = 99L
            store.save(listOf(Song("missing", "Missing")))
            store.awaitIdle()
            assertTrue(store.state.value.saved.isEmpty())
            assertEquals(0, downloader.calls, "replaced root identity must not reuse the cached index")
            assertEquals(FolderStatus.UNAVAILABLE, store.state.value.folder.status)
            assertEquals(SaveIssue.IO, store.state.value.folder.issue)
        } finally {
            store.closeAndJoin()
            deleteRecursively(profile)
        }
    }

    @Test
    fun withdrawalDuringSuspendedRootRevalidationPreventsNetworkAttempt() = runBlocking<Unit> {
        val root = fakeFolderPath("WithdrawDuringValidation")
        val fs = FakeMusicFs(mapOf(root to mapOf("song.wav" to wavBytes("song"))))
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val downloader = RecordingDownloader()
        val profile = tempDir()
        val store = store(profile, downloader, scanner = scanner(fs))
        try {
            assertEquals(DownloadsInitState.READY, store.awaitInitialized())
            store.selectMusicFolder(root)
            store.awaitIdle()
            assertEquals(FolderStatus.READY, store.state.value.folder.status)
            store.setFolderNetworkFallback(true)
            store.awaitIdle()
            assertTrue(store.state.value.folder.networkFallback)

            // Gate exactly the second root listing (the fallback validation after authorization was captured).
            val secondValidation = fs.listCalls.get() + 2
            fs.gateOnListCall = secondValidation
            fs.listEntered = entered
            fs.listGate = release
            store.save(listOf(Song("missing", "Missing")))
            withTimeout(10_000L) { entered.await() }
            assertEquals(secondValidation, fs.listCalls.get(), "gate must hold the second root listing")
            // Withdraw consent while root revalidation is suspended.
            store.setFolderNetworkFallback(false)
            assertFalse(store.state.value.folder.networkFallback)
            release.countDown()
            store.awaitIdle()
            assertTrue(fs.listGateOutcome == true, "list gate must be released by countDown, not timeout")
            assertTrue(store.state.value.saved.isEmpty())
            assertEquals(0, downloader.calls, "withdrawal during validation must prevent the network attempt")
        } finally {
            release.countDown()
            fs.gateOnListCall = null
            store.closeAndJoin()
            deleteRecursively(profile)
        }
    }

    @Test
    fun withdrawalDuringTransferPreventsRepresentationRetryNetworkAttempt() = runBlocking<Unit> {
        val root = fakeFolderPath("RetryWithdrawLibrary")
        val fs = FakeMusicFs(mapOf(root to mapOf("song.wav" to wavBytes("song"))))
        val profile = tempDir()
        val firstAttemptEntered = CompletableDeferred<Unit>()
        val releaseFirstAttempt = CountDownLatch(1)
        val firstAttemptReleased = AtomicBoolean(false)
        val detailedCalls = AtomicInteger()
        val store = DesktopDownloads(
            profileDir = profile,
            downloadAudio = { _, _, _, _ -> 0L },
            qualityProvider = { Quality.HIGH },
            toast = {},
            freeSpace = { 10L * DesktopDownloads.MAX_TRACK_FILE_BYTES + DOWNLOAD_HEADROOM_BYTES },
            maskProvider = { maskAll },
            cachedProbe = contentProbe(),
            scanner = scanner(fs),
            ioDispatcher = Dispatchers.IO.limitedParallelism(1),
            downloadDetailed = { videoId, _, _, _, _ ->
                detailedCalls.incrementAndGet()
                firstAttemptEntered.complete(Unit)
                if (releaseFirstAttempt.await(10, TimeUnit.SECONDS)) firstAttemptReleased.set(true)
                throw DownloadRepresentationLost(
                    FileIdentity(videoId, 251, "opus", "webm", "opus", 1000L, 0L, "v1"),
                )
            },
        )
        try {
            assertEquals(DownloadsInitState.READY, store.awaitInitialized())
            store.selectMusicFolder(root)
            store.awaitIdle()
            assertEquals(FolderStatus.READY, store.state.value.folder.status)
            store.setFolderNetworkFallback(true)
            store.awaitIdle()
            assertTrue(store.state.value.folder.networkFallback)

            store.save(listOf(Song("missing", "Missing")))
            withTimeout(10_000L) { firstAttemptEntered.await() }
            // Withdraw consent while the first network representation attempt is suspended.
            store.setFolderNetworkFallback(false)
            assertFalse(store.state.value.folder.networkFallback)
            releaseFirstAttempt.countDown()
            store.awaitIdle()
            assertTrue(firstAttemptReleased.get(), "first attempt gate must be released by countDown, not timeout")
            assertEquals(1, detailedCalls.get(), "superseded consent must prevent the representation retry")
            assertTrue(store.state.value.saved.isEmpty())
        } finally {
            releaseFirstAttempt.countDown()
            store.closeAndJoin()
            deleteRecursively(profile)
        }
    }

    @Test
    fun accessLossDuringFirstAttemptPreventsRepresentationRetry() = runBlocking<Unit> {
        for (scenario in listOf("denied", "unplug", "rescan-unavailable")) {
            val root = fakeFolderPath("Retry-${scenario.replace('-', '_')}-Library")
            val fs = FakeMusicFs(mapOf(root to mapOf("song.wav" to wavBytes("song"))))
            val profile = tempDir()
            val firstAttemptEntered = CompletableDeferred<Unit>()
            val releaseFirstAttempt = CountDownLatch(1)
            val firstAttemptReleased = AtomicBoolean(false)
            val detailedCalls = AtomicInteger()
            val store = DesktopDownloads(
                profileDir = profile,
                downloadAudio = { _, _, _, _ -> 0L },
                qualityProvider = { Quality.HIGH },
                toast = {},
                freeSpace = { 10L * DesktopDownloads.MAX_TRACK_FILE_BYTES + DOWNLOAD_HEADROOM_BYTES },
                maskProvider = { maskAll },
                cachedProbe = contentProbe(),
                scanner = scanner(fs),
                ioDispatcher = Dispatchers.IO.limitedParallelism(1),
                downloadDetailed = { videoId, _, _, _, _ ->
                    detailedCalls.incrementAndGet()
                    firstAttemptEntered.complete(Unit)
                    if (releaseFirstAttempt.await(10, TimeUnit.SECONDS)) firstAttemptReleased.set(true)
                    throw DownloadRepresentationLost(
                        FileIdentity(videoId, 251, "opus", "webm", "opus", 1000L, 0L, "v1"),
                    )
                },
            )
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.selectMusicFolder(root)
                store.awaitIdle()
                assertEquals(FolderStatus.READY, store.state.value.folder.status)
                store.setFolderNetworkFallback(true)
                store.awaitIdle()
                assertTrue(store.state.value.folder.networkFallback)

                store.save(listOf(Song("missing", "Missing")))
                withTimeout(10_000L) { firstAttemptEntered.await() }
                when (scenario) {
                    "denied" -> fs.deniedDirectories = setOf("")
                    "unplug" -> fs.removeRoot(root)
                    else -> {
                        // Rescan reports UNAVAILABLE while the first representation attempt is still in flight.
                        fs.deniedDirectories = setOf("")
                        val rescan = assertNotNull(store.rescanMusicFolder())
                        rescan.join()
                        assertEquals(FolderStatus.UNAVAILABLE, store.state.value.folder.status)
                    }
                }
                releaseFirstAttempt.countDown()
                store.awaitIdle()
                assertTrue(firstAttemptReleased.get(), "$scenario: first attempt gate must be released by countDown")
                assertEquals(1, detailedCalls.get(), "$scenario: access loss must prevent the representation retry")
                assertTrue(store.state.value.saved.isEmpty())
                assertEquals(FolderStatus.UNAVAILABLE, store.state.value.folder.status)
            } finally {
                releaseFirstAttempt.countDown()
                store.closeAndJoin()
                deleteRecursively(profile)
            }
        }
    }

    @Test
    fun delayedGrantFollowedByWithdrawalNeverEnablesNetworkAndPersistsZero() = runBlocking<Unit> {
        val profile = tempDir()
        val root = tempDir("xmusic-sett-order-root-")
        try {
            Files.write(root.resolve("keep.wav"), wavBytes("keep"))
            val prefsFile = profile.resolve("prefs.json")
            val prefs = FilePrefs(prefsFile)
            val protector = FakeProtector()
            val settings = DesktopFolderSettings(prefs, protector, MemoryFolderRevocationPersistence())
            val downloader = RecordingDownloader()
            val store = store(profile, downloader, folderSettings = settings)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.selectMusicFolder(root)
                store.awaitIdle()
                assertEquals(FolderStatus.READY, store.state.value.folder.status)
                val gen = store.folderGeneration

                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val blockFirst = java.util.concurrent.atomic.AtomicBoolean(true)
                val releaseReturnedTrue = AtomicBoolean(false)
                prefs.beforeWriteSnapshotForTest = {
                    if (blockFirst.compareAndSet(true, false)) {
                        entered.countDown()
                        if (release.await(10, TimeUnit.SECONDS)) releaseReturnedTrue.set(true)
                    }
                }
                val grantJob = assertNotNull(store.setFolderNetworkFallback(true, expectedGeneration = gen))
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                // Pending grant must not authorize fallback or network access.
                assertFalse(store.state.value.folder.networkFallback)
                assertTrue(store.state.value.folder.networkFallbackRequested)
                store.save(listOf(Song("missing", "Missing")))
                val deadline = System.nanoTime() + 5_000_000_000L
                while (store.state.value.folder.issue != SaveIssue.NO_MATCH && System.nanoTime() < deadline) {
                    kotlinx.coroutines.delay(10)
                }
                assertEquals(SaveIssue.NO_MATCH, store.state.value.folder.issue)
                assertEquals(0, downloader.calls, "pending grant must not authorize network fallback")

                // Withdraw immediately while the grant write is still delayed.
                val withdrawJob = assertNotNull(store.setFolderNetworkFallback(false, expectedGeneration = gen))
                assertFalse(store.state.value.folder.networkFallback)
                assertFalse(store.state.value.folder.networkFallbackRequested)
                release.countDown()
                grantJob.join()
                withdrawJob.join()
                store.awaitIdle()
                assertTrue(releaseReturnedTrue.get(), "grant write gate must be released by countDown, not timeout")
                assertFalse(store.state.value.folder.networkFallback)
                assertEquals("0", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
                val restarted = DesktopFolderSettings(FilePrefs(prefsFile), protector, MemoryFolderRevocationPersistence()).load()
                assertEquals(root.toRealPath(), restarted.root)
                assertFalse(restarted.allowNetwork)
                assertEquals(0, downloader.calls)
            } finally {
                runCatching { store.closeAndJoin() }
            }
        } finally {
            deleteRecursively(profile)
            deleteRecursively(root)
        }
    }

    @Test
    fun acceptedWithdrawalCompletesAcrossShutdownAndFailedReplacementAfterTempSync() = runBlocking<Unit> {
        for (mode in listOf("shutdown", "failed-replacement")) {
            val profile = tempDir()
            val root = tempDir("xmusic-h6-root-")
            val prefsFile = profile.resolve("prefs.json")
            val prefs = FilePrefs(prefsFile)
            val protector = FakeProtector()
            val fs = LocalTestMusicFileSystem()
            val settings = DesktopFolderSettings(prefs, protector, MemoryFolderRevocationPersistence(), access = fs)
            val store = store(
                profile,
                RecordingDownloader(),
                scanner = scanner(fs, freeSpace = { Long.MAX_VALUE }),
                folderSettings = settings,
            )
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val blockFirst = AtomicBoolean(true)
            val releaseReturnedTrue = AtomicBoolean(false)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.selectMusicFolder(root)
                store.awaitIdle()
                assertEquals(FolderStatus.READY, store.state.value.folder.status)
                val gen = store.folderGeneration

                prefs.afterTempFileSyncForTest = {
                    if (blockFirst.compareAndSet(true, false)) {
                        entered.countDown()
                        if (release.await(10, TimeUnit.SECONDS)) releaseReturnedTrue.set(true)
                    }
                }
                val grantJob = assertNotNull(store.setFolderNetworkFallback(true, expectedGeneration = gen))
                assertTrue(entered.await(10, TimeUnit.SECONDS), "$mode: grant should reach temp-file sync")
                // The grant has passed the pre-write guard and synced a temp file; withdraw before commit.
                val withdrawJob = assertNotNull(store.setFolderNetworkFallback(false, expectedGeneration = gen))
                assertFalse(store.state.value.folder.networkFallback)
                assertFalse(store.state.value.folder.networkFallbackRequested)

                when (mode) {
                    "shutdown" -> {
                        val closing = async(start = CoroutineStart.UNDISPATCHED) {
                            store.closeAndJoin(5_000L)
                        }
                        release.countDown()
                        assertTrue(withTimeout(10_000L) { closing.await() }, "$mode: closeAndJoin must complete cleanly")
                        withTimeout(10_000L) {
                            grantJob.join()
                            withdrawJob.join()
                        }
                    }
                    else -> {
                        val missing = profile.resolve("missing-replacement-root")
                        val replacement = store.selectMusicFolder(missing, expectedGeneration = gen)
                        release.countDown()
                        withTimeout(10_000L) { replacement?.join() }
                        withTimeout(10_000L) { store.awaitIdle() }
                    }
                }
                assertTrue(releaseReturnedTrue.get(), "$mode: temp-sync gate must be released by countDown, not timeout")
                assertFalse(grantJob.isActive, "$mode: grant job must finish")
                assertFalse(withdrawJob.isActive, "$mode: withdrawal job must finish")

                // Reconstruct from disk without an intervening manual flush.
                val reconstructed = DesktopFolderSettings(
                    FilePrefs(prefsFile),
                    protector,
                    MemoryFolderRevocationPersistence(),
                    access = fs,
                ).load()
                assertEquals(root.toRealPath(), reconstructed.root, "$mode: old root stays configured")
                assertFalse(reconstructed.allowNetwork, "$mode: accepted withdrawal must survive reconstruction")
                assertFalse(reconstructed.blocked)
                assertEquals("0", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
            } finally {
                prefs.afterTempFileSyncForTest = null
                release.countDown()
                runCatching { store.closeAndJoin(5_000L) }
                deleteRecursively(profile)
                deleteRecursively(root)
            }
        }
    }

    @Test
    fun outstandingClearDoesNotEraseSubsequentlySelectedFolderPersistence() = runBlocking<Unit> {
        val profile = tempDir()
        val rootA = tempDir("xmusic-sett-clear-a-")
        val rootB = tempDir("xmusic-sett-clear-b-")
        try {
            Files.write(rootA.resolve("a.wav"), wavBytes("a"))
            Files.write(rootB.resolve("b.wav"), wavBytes("b"))
            val prefsFile = profile.resolve("prefs.json")
            val prefs = FilePrefs(prefsFile)
            val protector = FakeProtector()
            val settings = DesktopFolderSettings(prefs, protector, MemoryFolderRevocationPersistence())
            val store = store(profile, RecordingDownloader(), folderSettings = settings)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.selectMusicFolder(rootA)
                store.awaitIdle()
                assertEquals(FolderStatus.READY, store.state.value.folder.status)

                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val blockFirst = java.util.concurrent.atomic.AtomicBoolean(true)
                val releaseReturnedTrue = AtomicBoolean(false)
                prefs.beforeWriteSnapshotForTest = {
                    if (blockFirst.compareAndSet(true, false)) {
                        entered.countDown()
                        if (release.await(10, TimeUnit.SECONDS)) releaseReturnedTrue.set(true)
                    }
                }
                val clearJob = assertNotNull(store.clearMusicFolder())
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                // Select a new folder while the clear job is still outstanding.
                val selectJob = assertNotNull(store.selectMusicFolder(rootB))
                release.countDown()
                clearJob.join()
                selectJob.join()
                store.awaitIdle()
                assertTrue(releaseReturnedTrue.get(), "clear write gate must be released by countDown, not timeout")

                val persisted = DesktopFolderSettings(FilePrefs(prefsFile), protector, MemoryFolderRevocationPersistence()).load()
                assertEquals(rootB.toRealPath(), persisted.root)
                assertFalse(persisted.allowNetwork)
                assertEquals("0", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
                assertTrue(store.state.value.folder.name == rootB.toRealPath().fileName.toString())
            } finally {
                runCatching { store.closeAndJoin() }
            }
        } finally {
            deleteRecursively(profile)
            deleteRecursively(rootA)
            deleteRecursively(rootB)
        }
    }

    @Test
    fun failedDisconnectKeepsNetworkRoutingBlockedForManualAndSmartSaves() = runBlocking<Unit> {
        val profile = tempDir()
        val root = tempDir("xmusic-sett-clearfail-root-")
        try {
            Files.write(root.resolve("keep.wav"), wavBytes("keep"))
            val prefsFile = profile.resolve("prefs.json")
            val prefs = FilePrefs(prefsFile)
            val protector = FakeProtector()
            val settings = DesktopFolderSettings(prefs, protector, MemoryFolderRevocationPersistence())
            val downloader = RecordingDownloader()
            val store = store(profile, downloader, folderSettings = settings)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.selectMusicFolder(root)
                store.awaitIdle()
                assertEquals(FolderStatus.READY, store.state.value.folder.status)
                val gen = store.folderGeneration

                prefs.writeFailureForTest = { true }
                val clearJob = assertNotNull(store.clearMusicFolder(expectedGeneration = gen))
                clearJob.join()
                store.awaitIdle()
                assertEquals(FolderStatus.BLOCKED, store.state.value.folder.status)
                assertNull(store.state.value.folder.name)

                // Manual save must not take the root==null network route while clear persistence is failed.
                store.save(listOf(Song("manual-missing", "Manual Missing")))
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                assertEquals(0, downloader.calls)

                // Smart refresh/save is equally blocked.
                store.smart(true)
                store.awaitIdle()
                repeat(4) {
                    store.heard(Song("smart-missing", "Smart Missing"), allowNetwork = true)
                    store.awaitIdle()
                }
                assertTrue(store.state.value.saved.isEmpty())
                assertEquals(0, downloader.calls, "failed clear must block network routing for manual and smart saves")
            } finally {
                prefs.writeFailureForTest = null
                runCatching { store.closeAndJoin() }
            }
        } finally {
            deleteRecursively(profile)
            deleteRecursively(root)
        }
    }

    @Test
    fun closeAndJoinDuringFolderCopyCancelsAndDeletesOwnedPart() = runBlocking<Unit> {
        val root = fakeFolderPath("CloseLibrary")
        val fs = FakeMusicFs(mapOf(root to mapOf("slow.wav" to wavBytes("slow"))))
        val started = CompletableDeferred<Unit>()
        val gate = CountDownLatch(1)
        fs.copyStarted = started
        fs.copyGate = gate
        val profile = tempDir()
        val store = store(profile, RecordingDownloader(), scanner = scanner(fs))
        assertEquals(DownloadsInitState.READY, store.awaitInitialized())
        store.selectMusicFolder(root)
        store.awaitIdle()
        store.save(listOf(Song("slow", "Slow")))
        withTimeout(10_000L) { started.await() }
        assertTrue(partCount(profile) >= 1L)
        val closer = launch {
            val begin = System.nanoTime()
            store.closeAndJoin(2_500L)
            assertTrue((System.nanoTime() - begin) / 1_000_000L < 4_000L)
        }
        gate.countDown()
        closer.join()
        assertTrue(fs.copyGateOutcome == true, "copy gate must be released by countDown, not timeout")
        assertTrue(store.state.value.saved.isEmpty())
        assertEquals(0L, partCount(profile), "closing cancels folder copy and removes owned part")
        deleteRecursively(profile)
    }

    @Test
    fun slowRestoreScanDoesNotBlockCacheInitializationReady() = runBlocking<Unit> {
        val profile = tempDir()
        val root = tempDir("xmusic-slow-root-")
        try {
            Files.write(root.resolve("slow.wav"), wavBytes("slow"))
            val prefs = FilePrefs(profile.resolve("prefs.json"))
            val settings = DesktopFolderSettings(prefs, FakeProtector(), MemoryFolderRevocationPersistence())
            assertTrue(settings.save(FolderConfig(root = root.toRealPath(), allowNetwork = false)))
            val canonicalRoot = root.toRealPath()
            val fs = FakeMusicFs(mapOf(canonicalRoot to linkedMapOf("slow.wav" to wavBytes("slow"))))
            val listEntered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val releaseReturnedTrue = AtomicBoolean(false)
            // Wrap listDirectory so root listing blocks until the test releases it.
            val gateFs = object : MusicFileSystem by fs {
                override fun listDirectory(directory: Path): List<String>? {
                    listEntered.complete(Unit)
                    if (release.await(10, TimeUnit.SECONDS)) releaseReturnedTrue.set(true)
                    return fs.listDirectory(directory)
                }
            }
            val restoreSettings = DesktopFolderSettings(FilePrefs(profile.resolve("prefs.json")), FakeProtector(), MemoryFolderRevocationPersistence())
            val store = store(profile, RecordingDownloader(), scanner = scanner(gateFs), folderSettings = restoreSettings)
            try {
                // Cache init reaches READY while the folder tree walk is still blocked.
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                withTimeout(10_000L) { listEntered.await() }
                assertEquals(FolderStatus.SCANNING, store.state.value.folder.status)
                assertEquals(canonicalRoot.fileName.toString(), store.state.value.folder.name)
                release.countDown()
                store.awaitIdle()
                assertTrue(releaseReturnedTrue.get(), "restore scan gate must be released by countDown, not timeout")
                assertEquals(FolderStatus.READY, store.state.value.folder.status)
            } finally {
                release.countDown()
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(profile)
            deleteRecursively(root)
        }
    }
}
